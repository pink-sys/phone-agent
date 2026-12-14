package cn.wbphone.agent

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 天气卡详情页。
 *
 * 一条链：读城市 → 读缓存（1 小时）→ 没命中就调 `get_misc_weather` → 落缓存 → 渲染。
 * 城市没设过时不请求、不猜定位，正文里直接放一个输入框（设计文档：不弹系统对话框、不接定位）。
 * 缓存过期时先把上一次的天气摆出来再后台刷新——打开就白屏等 3 秒是最差的手感。
 */
class WeatherCardPage(
    private val act: Activity,
    private val store: ExtensionStore,
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    private val onChanged: () -> Unit,
) : CardPage {

    private val frame = CardFrame(act, "天气", onBack)
    override val root: View get() = frame.root

    private val dp = { v: Int -> Ui.dp(act, v) }
    private val refreshBtn: Button
    private val note: TextView

    /** 当前画在屏幕上的天气：刷新失败时判断「有没有旧内容可留」。 */
    private var current: WeatherInfo? = null
    private var busy = false

    init {
        refreshBtn = Ui.ghostButton(act, "刷新", height = 46) { load(force = true) }
        frame.foot.addView(refreshBtn)
        note = Ui.text(act, "", 10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        }
        frame.foot.addView(note)
        frame.action.setOnClickListener { renderCityInput(store.weatherCity()) }
        load(force = false)
    }

    override fun dispose() {
        frame.dispose()
    }

    // ---------------------------------------------------------------- 取数

    private fun load(force: Boolean) {
        if (!frame.alive) return
        val city = store.weatherCity()
        if (city.isEmpty()) {
            renderCityInput("")
            return
        }
        frame.action.text = "换城市"
        if (!force) {
            val fresh = store.cachedWeather(city)
            if (fresh != null) {
                render(fresh, fresh = true)
                return
            }
            val old = store.lastWeather(city)
            if (old != null) render(old, fresh = false) else frame.showLoading("正在看 $city 的天…")
        } else {
            val old = store.lastWeather(city)
            if (old == null) frame.showLoading("正在看 $city 的天…")
        }
        fetch(city)
    }

    private fun fetch(city: String) {
        if (busy) return
        setBusy(true)
        val b = ExtCards.WEATHER
        val args = ExtCards.weatherArgs(city)
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!frame.alive) return@runOnUiThread
                setBusy(false)
                try {
                    val body = CardTool.unwrap(raw, "天气")
                    val w = WeatherInfo.fromBody(body)
                        ?: throw CardToolError("EMPTY", "没拿到 $city 的天气")
                    store.saveWeather(body, city)
                    render(w, fresh = true)
                    onChanged()
                } catch (e: CardToolError) {
                    fail(e.message, isConfigError(e.code))
                } catch (e: Exception) {
                    fail("出了点问题：${e.message ?: e.javaClass.simpleName}", false)
                }
            }
        }.start()
    }

    private fun fail(message: String, config: Boolean) {
        // 手里已经有内容就不白屏：底下一行小字说刷新失败，比整页换成错误页强
        if (current != null) {
            note.text = "刷新失败：$message"
            return
        }
        frame.showError(message, retryable = !config, onRetry = { load(force = true) },
            onSettings = if (config) onSettings else null)
        note.text = ""
    }

    private fun isConfigError(code: String) =
        code == "MCP_OFF" || code == "SERVICE_OFF" || code == "TOOL_OFF"

    private fun setBusy(v: Boolean) {
        busy = v
        refreshBtn.isEnabled = !v
        refreshBtn.text = if (v) "更新中…" else "刷新"
        refreshBtn.alpha = if (v) 0.6f else 1f
    }

    // ---------------------------------------------------------------- 城市

    /** 没设过城市 / 点「换城市」：正文里放输入框，不弹系统对话框。 */
    private fun renderCityInput(prefill: String) {
        frame.body.removeAllViews()
        frame.action.text = ""
        frame.body.addView(Ui.spacer(act, dp(48)))
        frame.body.addView(Ui.text(act, "先存一个城市", 18f, Ui.INK, true).apply {
            gravity = Gravity.CENTER
        })
        frame.body.addView(Ui.text(act,
            "天气不接定位，输一次就一直用（中文名即可，如 杭州 / 北京）。",
            11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), 0)
        })

        val input = EditText(act).apply {
            setText(prefill)
            hint = "城市名"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            background = Ui.solid(act, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setSelectAllOnFocus(prefill.isNotEmpty())
        }
        frame.body.addView(input, Ui.margin(act, top = 20))

        val submit = {
            val city = input.text.toString().trim()
            if (city.isEmpty()) {
                Toast.makeText(act, "先输一个城市名", Toast.LENGTH_SHORT).show()
            } else {
                store.setWeatherCity(city)
                current = null
                load(force = true)
            }
        }
        frame.body.addView(Ui.primaryButton(act, "看看天气") { submit() },
            Ui.margin(act, top = 12))
        if (store.weatherCity().isNotEmpty()) {
            frame.body.addView(Ui.textButton(act, "取消", Ui.INK3, 12.5f) { load(force = false) }.apply {
                gravity = Gravity.CENTER
            }, Ui.margin(act, top = 8))
        }
    }

    // ---------------------------------------------------------------- 渲染

    private fun render(w: WeatherInfo, fresh: Boolean) {
        current = w
        frame.action.text = "换城市"
        frame.body.removeAllViews()

        val hero = Ui.column(act)
        hero.background = Ui.solid(act, Ui.CARD, 18, Ui.LINE, 1)
        hero.setPadding(dp(18), dp(16), dp(18), dp(16))

        val top = Ui.row(act)
        top.addView(Ui.text(act, w.city, 14f, Ui.INK2, true), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Ui.text(act, "未来 ${w.days.size} 天", 10.5f, Ui.INK4))
        hero.addView(top)

        val tempRow = Ui.row(act, Gravity.BOTTOM)
        tempRow.setPadding(0, dp(6), 0, 0)
        tempRow.addView(Ui.text(act, if (w.temp.isEmpty()) "--" else w.temp, 56f, Ui.INK, true))
        tempRow.addView(Ui.text(act, "°", 26f, Ui.INK2, true).apply {
            setPadding(0, 0, dp(12), dp(12))
        })
        tempRow.addView(Ui.text(act, w.weather, 17f, Ui.INK2).apply {
            setPadding(0, 0, 0, dp(14))
        })
        hero.addView(tempRow)

        val range = ArrayList<String>()
        if (w.tempMax.isNotEmpty() || w.tempMin.isNotEmpty()) {
            range.add("最高 ${w.tempMax}° · 最低 ${w.tempMin}°")
        }
        if (w.feelsLike.isNotEmpty()) range.add("体感 ${w.feelsLike}°")
        if (w.wind.isNotEmpty()) range.add(w.wind)
        if (range.isNotEmpty()) {
            hero.addView(Ui.text(act, range.joinToString("   "), 11.5f, Ui.INK3).apply {
                setPadding(0, dp(8), 0, 0)
            })
        }
        frame.body.addView(hero)

        // 指标两列一行：有值才排，缺的跳过（不硬凑「--」）
        val cells = ArrayList<Pair<String, String>>()
        if (w.humidity.isNotEmpty()) cells.add("湿度" to "${w.humidity}%")
        if (w.aqi.isNotEmpty()) {
            cells.add("空气" to (if (w.aqiCategory.isNotEmpty()) "${w.aqi} ${w.aqiCategory}" else w.aqi))
        }
        if (w.visibility.isNotEmpty()) cells.add("能见度" to "${w.visibility} km")
        if (w.pressure.isNotEmpty()) cells.add("气压" to "${w.pressure} hPa")
        if (cells.isNotEmpty()) {
            val grid = Ui.column(act)
            var i = 0
            while (i < cells.size) {
                val row = Ui.row(act)
                for (k in 0..1) {
                    val cell = Ui.column(act)
                    val pair = cells.getOrNull(i + k)
                    if (pair != null) {
                        cell.background = Ui.solid(act, Ui.CARD, 14, Ui.LINE, 1)
                        cell.setPadding(dp(14), dp(11), dp(14), dp(11))
                        cell.addView(Ui.text(act, pair.first, 10.5f, Ui.INK4))
                        cell.addView(Ui.text(act, pair.second, 14.5f, Ui.INK, true).apply {
                            setPadding(0, dp(4), 0, 0)
                        })
                    }
                    row.addView(cell, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (k == 0) rightMargin = dp(9)
                    })
                }
                grid.addView(row, if (i == 0) Ui.margin(act, top = 10) else Ui.margin(act, top = 9))
                i += 2
            }
            frame.body.addView(grid)
        }

        if (w.days.size > 1) {
            frame.body.addView(Ui.text(act, "接下来", 10.5f, Ui.INK4).apply {
                setPadding(dp(4), dp(16), 0, dp(6))
            })
            val list = Ui.column(act)
            list.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            list.setPadding(dp(14), dp(4), dp(14), dp(4))
            for ((idx, d) in w.days.drop(1).withIndex()) {
                val row = Ui.row(act)
                row.setPadding(0, dp(10), 0, dp(10))
                row.addView(Ui.text(act, d.label, 12.5f, Ui.INK2).apply {
                    gravity = Gravity.CENTER_VERTICAL
                }, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(Ui.text(act, d.day, 12.5f, Ui.INK3), LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(Ui.text(act, "${d.max}° / ${d.min}°", 12.5f, Ui.INK, true))
                list.addView(row)
                if (idx < w.days.size - 2) {
                    list.addView(View(act).apply { setBackgroundColor(Ui.LINE) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
                }
            }
            frame.body.addView(list)
        }

        val ts = store.weatherUpdatedAt()
        val hm = if (ts > 0) SimpleDateFormat("HH:mm", Locale.US).format(Date(ts)) else ""
        note.text = when {
            !fresh -> if (hm.isEmpty()) "离线内容" else "离线内容 · 上次 $hm"
            hm.isEmpty() -> "1 小时内不再请求"
            else -> "${hm} 更新 · 1 小时内不再请求"
        }
        if (w.reportTime.isNotEmpty() && !fresh) {
            note.text = note.text.toString() + " · 观测 ${w.reportTime.takeLast(8).take(5)}"
        }
    }
}
