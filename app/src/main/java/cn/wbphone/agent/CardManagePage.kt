package cn.wbphone.agent

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * 卡片管理页（拓展页右上「管理 ›」进入）：
 * - 每张活卡一行：开关（关掉 = 拓展页不显示，数据保留）+ 上移/下移排序
 * - 灰卡（注册表 live=false）垫底显示「即将上线」，不给按钮
 * - 底部一行跳「工具服务设置」（工具勾选还在 设置 · MCP，两件事分开管）
 *
 * 排序没做长按拖拽：六张卡用箭头足够，拖拽要处理跨行触摸传递和自动滚动，
 * 复杂度全花在没人用的边缘情况上（单人应用原则）。
 */
class CardManagePage(
    private val act: Activity,
    private val settings: AgentSettings,
    private val onBack: () -> Unit,
    /** 关掉/排序变了：MainActivity 重建管理页 + 刷新拓展列表。 */
    private val onChange: () -> Unit,
    /** 工具服务入口：跳 设置 · MCP。 */
    private val onSettings: () -> Unit,
) {

    val root: View
    private val dp = { v: Int -> Ui.dp(act, v) }
    private val frame = CardFrame(act, "卡片管理", onBack)

    init {
        root = frame.root
        frame.action.text = "恢复默认"
        frame.action.setOnClickListener {
            settings.cardOrder = emptyList()
            settings.cardOff = emptySet()
            onChange()
        }
        render()
    }

    private fun render() {
        frame.body.removeAllViews()
        frame.body.addView(Ui.text(act,
            "点每行右边的「开/关」胶囊控制显隐：关掉的卡还在列表里，再点一下「关」就只拨回这一张；▲▼ 调顺序。",
            10.5f, Ui.INK3).apply { setPadding(dp(2), dp(2), 0, dp(10)) })

        // ordered(order, off) 会把关掉的卡整个滤掉——管理页不能这么拿，
        // 要按「全量顺序」（off 传空集）渲染，关掉的卡原地变暗留着，才能单个拨回
        val full = ExtCards.ordered(settings.cardOrder, emptySet()).filter { it.live }
        val gray = ExtCards.ordered(settings.cardOrder, settings.cardOff).filter { !it.live }
        val liveIds = full.map { it.id }

        full.forEach { spec ->
            frame.body.addView(liveRow(spec, liveIds), Ui.margin(act, bottom = dp(9)))
        }
        gray.forEach { spec ->
            frame.body.addView(grayRow(spec), Ui.margin(act, bottom = dp(9)))
        }

        frame.foot.removeAllViews()
        val tool = Ui.row(act, Gravity.CENTER)
        tool.addView(Ui.text(act, "哪个工具能给卡片用，去 ", 10.5f, Ui.INK4))
        tool.addView(Ui.text(act, "设置 · MCP ›", 10.5f, Ui.BRAND).apply {
            setOnClickListener { onSettings() }
        })
        frame.foot.addView(tool)
    }

    /** 活卡行：标题/说明 + ▲▼ + 开关胶囊（关掉的卡还在这，点胶囊拨回，不用恢复默认）。 */
    private fun liveRow(spec: ExtCards.Spec, liveIds: List<String>): View {
        val row = Ui.row(act, Gravity.CENTER_VERTICAL)
        row.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        row.setPadding(dp(15), dp(11), dp(12), dp(11))
        val on = spec.id !in settings.cardOff
        if (!on) row.alpha = 0.72f   // 关掉的卡整体压暗一眼可辨，但胶囊照常可点

        val col = Ui.column(act)
        col.addView(Ui.text(act, spec.title, 14.5f, Ui.INK, true))
        col.addView(Ui.text(act, spec.desc, 10.5f, Ui.INK3).apply {
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // ▲▼：第一个不能上移、最后一个不能下移
        val idx = liveIds.indexOf(spec.id)
        row.addView(arrow("▲", idx > 0) { move(spec.id, -1) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(6) }
        })
        row.addView(arrow("▼", idx < liveIds.lastIndex) { move(spec.id, +1) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(4) }
        })

        // 开关胶囊：状态一眼可见（「开」填充品牌色 /「关」描边灰），点了立即互换
        val pill = Ui.text(act, if (on) "开" else "关", 11.5f,
            if (on) Ui.ON_BRAND_BG else Ui.INK2, true).apply {
            gravity = Gravity.CENTER
            background = if (on) Ui.solid(act, Ui.BRAND, 13)
            else Ui.solid(act, Ui.CARD, 13, Ui.LINE, 1)
            setOnClickListener {
                val off = settings.cardOff.toMutableSet()
                if (spec.id in off) off.remove(spec.id) else off.add(spec.id)
                settings.cardOff = off
                onChange()
            }
        }
        row.addView(pill, LinearLayout.LayoutParams(dp(42), dp(32)).apply { leftMargin = dp(8) })
        return row
    }

    private fun arrow(glyph: String, enabled: Boolean, onClick: () -> Unit): View =
        Ui.text(act, glyph, 12f, if (enabled) Ui.INK2 else Ui.INK4).apply {
            gravity = Gravity.CENTER
            background = Ui.solid(act, Ui.SOFT, 10)
            alpha = if (enabled) 1f else 0.45f
            if (enabled) setOnClickListener { onClick() }
        }

    private fun move(id: String, delta: Int) {
        // 当前完整顺序（用户排过的 + 没排过的默认序，含关掉的卡），交换后整体落盘
        val order = ExtCards.ordered(settings.cardOrder, emptySet())
            .filter { it.live }.map { it.id }.toMutableList()
        val i = order.indexOf(id)
        val j = i + delta
        if (i < 0 || j < 0 || j >= order.size) return
        order[i] = order[j].also { order[j] = order[i] }
        settings.cardOrder = order
        onChange()
    }

    private fun grayRow(spec: ExtCards.Spec): View {
        val row = Ui.row(act, Gravity.CENTER_VERTICAL)
        row.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        row.setPadding(dp(15), dp(11), dp(14), dp(11))
        row.alpha = 0.62f
        val col = Ui.column(act)
        col.addView(Ui.text(act, spec.title, 14.5f, Ui.INK2, true))
        col.addView(Ui.text(act, spec.desc, 10.5f, Ui.INK3).apply { setPadding(0, dp(3), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Ui.text(act, "即将上线", 10f, Ui.INK4))
        return row
    }
}
