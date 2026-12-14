package cn.wbphone.agent

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 热榜卡详情页：平台横切 + 榜单列表。
 *
 * 缓存 30 分钟（热榜变得快，缓存设长了打开全是旧闻），每个平台各存一份，
 * 切回看过的平台立刻出内容。点一条走系统浏览器——不在应用里嵌网页（设计文档 3.3）。
 */
class HotboardCardPage(
    private val act: Activity,
    private val store: ExtensionStore,
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    private val onChanged: () -> Unit,
) : CardPage {

    private val frame = CardFrame(act, "热榜", onBack)
    override val root: View get() = frame.root

    private val dp = { v: Int -> Ui.dp(act, v) }
    private val chips = LinkedHashMap<String, TextView>()
    private val refreshBtn: Button
    private val note: TextView

    private var platform: String = store.hotboardPlatform()
    private var busy = false

    init {
        frame.addToolbar(buildPlatformBar())
        refreshBtn = Ui.ghostButton(act, "刷新", height = 46) { load(force = true) }
        frame.foot.addView(refreshBtn)
        note = Ui.text(act, "", 10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        }
        frame.foot.addView(note)
        load(force = false)
    }

    override fun dispose() {
        frame.dispose()
    }

    // ---------------------------------------------------------------- 平台条

    private fun buildPlatformBar(): View {
        val bar = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(16), dp(4), dp(16), dp(6))
            clipToPadding = false
        }
        val row = Ui.row(act)
        for (p in ExtensionStore.HOTBOARD_PLATFORMS) {
            val chip = Ui.text(act, ExtensionStore.platformName(p), 12f, Ui.INK3, false).apply {
                gravity = Gravity.CENTER
                setPadding(dp(13), dp(6), dp(13), dp(6))
                setOnClickListener {
                    if (platform == p) return@setOnClickListener
                    platform = p
                    store.setHotboardPlatform(p)
                    updateChips()
                    load(force = false)
                }
            }
            chips[p] = chip
            row.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) })
        }
        bar.addView(row)
        updateChips()
        return bar
    }

    private fun updateChips() {
        for ((p, chip) in chips) {
            val on = p == platform
            chip.setTextColor(if (on) Ui.ON_BRAND_BG else Ui.INK3)
            chip.typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT,
                if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            chip.background = if (on) Ui.solid(act, Ui.BRAND_BG, 12)
            else Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
        }
    }

    // ---------------------------------------------------------------- 取数

    private fun load(force: Boolean) {
        if (!frame.alive) return
        if (!force) {
            val cached = store.cachedHotboard(platform)
            if (cached != null) {
                render(cached, fresh = true)
                return
            }
        }
        frame.showLoading("正在看${ExtensionStore.platformName(platform)}的热榜…")
        fetch()
    }

    private fun fetch() {
        if (busy) return
        setBusy(true)
        val b = ExtCards.HOTBOARD
        val args = ExtCards.hotboardArgs(platform)
        val type = platform
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!frame.alive) return@runOnUiThread
                setBusy(false)
                if (type != platform) return@runOnUiThread   // 请求飞在路上时用户又切了平台
                try {
                    val body = CardTool.unwrap(raw, "热榜")
                    val board = HotBoard.fromBody(body, type)
                        ?: throw CardToolError("EMPTY", "这个平台现在没有榜单")
                    store.saveHotboard(body, type)
                    render(board, fresh = true)
                    onChanged()
                } catch (e: CardToolError) {
                    if (isConfigError(e.code)) {
                        // 配置类错误要给「去设置」的出口，比摆旧榜单更有用
                        frame.showError(e.message, retryable = !isConfigError(e.code),
                            onRetry = { load(force = true) },
                            onSettings = if (isConfigError(e.code)) onSettings else null)
                        note.text = ""
                    } else {
                        // 网络/服务端问题：有旧榜单就先摆旧的，别让断网把整页打成报错
                        failToStale(type, e.message ?: "刷新没成")
                    }
                } catch (e: Exception) {
                    failToStale(type, "出了点问题：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    private fun isConfigError(code: String) =
        code == "MCP_OFF" || code == "SERVICE_OFF" || code == "TOOL_OFF"

    /** 刷新失败但有旧缓存（不限期）就摆旧榜单，顶部备注里说清是旧数据、为什么没刷成。 */
    private fun failToStale(type: String, msg: String) {
        val stale = store.cachedHotboard(type, maxAgeMs = Long.MAX_VALUE)
        if (stale == null) {
            frame.showError(msg, retryable = true, onRetry = { load(force = true) }, onSettings = null)
            note.text = ""
            return
        }
        render(stale, fresh = false)
        note.text = "刷新没成（$msg），先给你上次 ${hmOf(stale)} 的榜单"
    }

    private fun hmOf(b: HotBoard): String {
        val ts = store.hotboardUpdatedAt(b.type)
        return if (ts > 0) SimpleDateFormat("HH:mm", Locale.US).format(Date(ts)) else "更早"
    }

    private fun setBusy(v: Boolean) {
        busy = v
        refreshBtn.isEnabled = !v
        refreshBtn.text = if (v) "更新中…" else "刷新"
        refreshBtn.alpha = if (v) 0.6f else 1f
    }

    // ---------------------------------------------------------------- 渲染

    private fun render(b: HotBoard, fresh: Boolean) {
        frame.body.removeAllViews()
        val list = b.items.take(25)

        val head = Ui.row(act)
        head.setPadding(dp(4), dp(2), dp(4), dp(6))
        head.addView(Ui.text(act, "${ExtensionStore.platformName(b.type)} · ${list.size} 条", 10.5f, Ui.INK4),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(act, "点开原帖", 10.5f, Ui.INK4))
        frame.body.addView(head)

        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        card.setPadding(dp(14), dp(2), dp(14), dp(2))
        for ((i, item) in list.withIndex()) {
            val row = Ui.row(act, Gravity.TOP)
            row.setPadding(0, dp(11), 0, dp(11))
            row.addView(Ui.text(act, item.rank.toString(), 12.5f,
                if (item.rank <= 3) Ui.BRAND else Ui.INK4, item.rank <= 3).apply {
                gravity = Gravity.TOP
            }, LinearLayout.LayoutParams(dp(26), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(Ui.text(act, item.title, 13f, Ui.INK).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(dp(3).toFloat(), 1f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (item.hot.isNotEmpty()) {
                row.addView(Ui.text(act, item.hot, 10f, Ui.INK4).apply {
                    setPadding(dp(8), dp(2), 0, 0)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            if (item.url.isNotEmpty()) row.setOnClickListener { openUrl(item.url) }
            card.addView(row)
            if (i < list.size - 1) {
                card.addView(View(act).apply { setBackgroundColor(Ui.LINE) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
        }
        frame.body.addView(card)

        val ts = store.hotboardUpdatedAt(b.type)
        val hm = if (ts > 0) SimpleDateFormat("HH:mm", Locale.US).format(Date(ts)) else ""
        note.text = when {
            hm.isEmpty() -> "30 分钟内不再请求"
            fresh -> "${hm} 更新 · 30 分钟内不再请求"
            else -> "上次 $hm"
        }
    }

    private fun openUrl(url: String) {
        runCatching {
            act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(act, "打不开这个链接", Toast.LENGTH_SHORT).show()
        }
    }
}
