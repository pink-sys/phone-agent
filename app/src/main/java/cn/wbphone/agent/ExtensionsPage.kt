package cn.wbphone.agent

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 拓展页：底部第三个 tab。
 *
 * 卡片的活/灰由注册表 [ExtCards] 决定：活卡可点、带箭头，灰卡「即将上线」——
 * 不留点了没反应的入口。加下一张卡只需要：注册表改 live + 写一个详情模板，
 * 不动这里的分页逻辑。
 */
object ExtensionsPage {

    /** 页面实例 + 一个刷新口：切回 tab 时把封面摘要重算一遍（详情页里学会一个词要反映出来）。 */
    class Page(val root: View, private val refreshBlock: () -> Unit) {
        fun refresh() = refreshBlock()
    }

    fun build(
        act: Activity,
        onOpen: (String) -> Unit,
        onManage: () -> Unit,
        settings: AgentSettings,
    ): Page {
        val dp = { v: Int -> Ui.dp(act, v) }
        val store = ExtensionStore(AgentHost.workDir())
        val parcels = ParcelBook(AgentHost.workDir())
        // 顺手清掉 7 天前的每日单词缓存：一天一个文件，不清迟早要手工删
        runCatching { store.cleanWordCaches() }

        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        col.background = Ui.screen(act)

        // ---- 顶栏：大标题 + 一行定位说明 + 「管理」入口（工具勾选复用 设置 · MCP）
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        head.setPadding(dp(16), dp(16), dp(16), dp(4))
        head.gravity = Gravity.BOTTOM
        val headCol = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        headCol.addView(Ui.text(act, "拓展", 20f, Ui.INK, true))
        headCol.addView(Ui.text(act, "把接好的工具钉成随手可用的卡片", 11f, Ui.INK3).apply {
            setPadding(0, dp(4), 0, 0)
        })
        head.addView(headCol, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(act, "管理 ›", 11.5f, Ui.BRAND).apply {
            setPadding(dp(8), dp(6), 0, dp(4))
            setOnClickListener { onManage() }
        })
        col.addView(head)

        val scroll = android.widget.ScrollView(act).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        body.setPadding(dp(16), dp(10), dp(16), dp(24))

        // ---- 卡片列表：一张卡一行（标题 + 摘要 + 箭头），活卡可点。
        // 顺序与显隐来自管理页（settings.cardOrder/cardOff），灰卡垫底。
        val specs = ExtCards.ordered(settings.cardOrder, settings.cardOff)
        val summaries = HashMap<String, TextView>()
        for ((i, spec) in specs.withIndex()) {
            val card = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(15), dp(13), dp(14), dp(13))
            card.gravity = Gravity.CENTER_VERTICAL

            val textCol = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(Ui.text(act, spec.title, 14.5f, if (spec.live) Ui.INK else Ui.INK2, true))
            val summary = Ui.text(act, "", 10.5f, Ui.INK3).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            textCol.addView(summary)
            summaries[spec.id] = summary
            card.addView(textCol, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (spec.live) {
                card.addView(Ui.text(act, "›", 18f, Ui.INK4).apply {
                    setPadding(dp(10), 0, 0, 0)
                })
                card.setOnClickListener { onOpen(spec.id) }
            } else {
                card.addView(Ui.text(act, "即将上线", 10f, Ui.INK4))
                card.alpha = 0.62f
            }
            body.addView(card, Ui.margin(act, top = if (i == 0) dp(2) else dp(9)))
        }

        val refreshBlock = {
            for (spec in specs) {
                val tv = summaries[spec.id] ?: continue
                tv.text = when (spec.id) {
                    "word" -> store.dailyWordHeadline() ?: spec.desc
                    "weather" -> store.weatherHeadline() ?: spec.desc
                    "hotboard" -> store.hotboardHeadline() ?: spec.desc
                    "parcel" -> {
                        val h = parcels.headline() ?: spec.desc
                        val l = parcels.latestLine()
                        if (l == null) h else "$h · $l"
                    }
                    // 查词卡和每日单词共用生词本：有词就报数量，没有就说默认那句
                    "dict" -> {
                        val n = store.wordCount()
                        if (n > 0) "生词本 $n 个词 · 输入即联想" else spec.desc
                    }
                    "recipe" -> {
                        val kws = runCatching { RecipeBook(AgentHost.workDir()).recentKeywords(1) }
                            .getOrDefault(emptyList())
                        if (kws.isNotEmpty()) "上次搜「${kws[0]}」 · 想吃就搜" else spec.desc
                    }
                    else -> spec.desc
                }
            }
            Unit
        }
        refreshBlock()

        body.addView(Ui.text(act,
            "卡片走已接好的 uapis 服务；哪个工具能给卡片用，在 设置 · MCP 里勾。",
            10f, Ui.INK4).apply { setPadding(dp(4), dp(12), dp(4), 0) })
        scroll.addView(body)
        col.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        return Page(col) { refreshBlock() }
    }
}

/**
 * 底栏 tab 图标：Canvas 描边手绘（0=对话气泡 1=文件夹 2=九宫格）。
 * 不用 emoji——彩色位图跟白灰底条不搭（真机反馈，同 ChatUi 的 MicIconView 口径）；
 * 不用文字符号——💬/📁 各机型字形不一，描边几何图形才稳。
 */
class TabIconView(act: Activity, private val shape: Int) : View(act) {

    var tint: Int = Ui.INK3
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = act.resources.displayMetrics.density * 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(c: Canvas) {
        paint.color = tint
        val w = width.toFloat()
        val h = height.toFloat()
        val inset = w * 0.14f
        when (shape) {
            // 对话气泡：圆角矩形 + 左下小尾巴
            0 -> {
                val r = w * 0.22f
                val bottom = h * 0.72f
                c.drawRoundRect(inset, inset, w - inset, bottom, r, r, paint)
                val tail = Path()
                tail.moveTo(inset + w * 0.18f, bottom - 1f)
                tail.lineTo(inset + w * 0.12f, h - inset * 0.6f)
                tail.lineTo(inset + w * 0.38f, bottom - 1f)
                tail.close()
                val fill = Paint(paint).apply { style = Paint.Style.FILL }
                c.drawPath(tail, fill)
            }
            // 文件夹：背板折角 + 前板
            1 -> {
                val mid = h * 0.34f
                val p1 = Path()
                p1.moveTo(inset, h - inset)
                p1.lineTo(inset, mid - w * 0.1f)
                p1.lineTo(inset + w * 0.28f, mid - w * 0.1f)
                p1.lineTo(inset + w * 0.4f, mid)
                p1.lineTo(w - inset, mid)
                p1.lineTo(w - inset, h - inset)
                p1.close()
                c.drawPath(p1, paint)
            }
            // 九宫格：2×2 圆角方块（拓展=一格一格往外接）
            else -> {
                val gap = w * 0.1f
                val cell = (w - inset * 2 - gap) / 2
                val fill = Paint(paint).apply { style = Paint.Style.FILL }
                for (ix in 0..1) for (iy in 0..1) {
                    val x = inset + ix * (cell + gap)
                    val y = inset + iy * (cell + gap)
                    if (ix == 1 && iy == 1) {
                        // 右下格空着描边——那一格是「下一张卡」的位置
                        c.drawRoundRect(x, y, x + cell, y + cell, cell * 0.3f, cell * 0.3f, paint)
                    } else {
                        c.drawRoundRect(x, y, x + cell, y + cell, cell * 0.3f, cell * 0.3f, fill)
                    }
                }
            }
        }
    }
}
