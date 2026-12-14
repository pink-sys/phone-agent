package cn.wbphone.agent

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 卡片详情页的共用接口：MainActivity 只认这两件事——拿出根视图、关掉时清理。
 * 各卡片自己的模板、状态、线程都在实现里。
 */
interface CardPage {
    val root: View

    /** 页面被关掉：停播放器、掐掉还在飞的线程回调。 */
    fun dispose()

    /** 数据可能变了（如生词本页标了掌握，盖回来的卡要刷新计数）：默认不动。 */
    fun refresh() {}
}

/**
 * 卡片详情页的共用骨架：顶栏（← + 标题 + 右侧文字动作）+ 可滚动正文 + 底部固定区。
 *
 * 与 [ExtCardPage] 的版式逐处对齐（同样的内边距、同样的滚动区权重），
 * 这样三张卡的详情页看起来是同一个应用而不是三个拼起来的页面。
 */
class CardFrame(
    private val act: Activity,
    title: String,
    onBack: () -> Unit,
) {

    val root: LinearLayout
    /** 正文容器，每次渲染前 removeAllViews。 */
    val body: LinearLayout
    /** 底部固定区（主操作 + 说明），由各卡片自己填。 */
    val foot: LinearLayout
    /** 右上角的文字动作（天气：换城市；热榜：暂无）。不需要就留空。 */
    val action: TextView

    private val dp = { v: Int -> Ui.dp(act, v) }

    /** 卡片页被关掉时置 false，异步回调看见它就丢弃结果。 */
    var alive = true
        private set

    init {
        root = Ui.column(act).apply { background = Ui.screen(act) }

        val head = Ui.row(act)
        head.setPadding(dp(14), dp(14), dp(16), dp(2))
        head.addView(Ui.text(act, "←", 17f, Ui.INK).apply {
            gravity = Gravity.CENTER
            contentDescription = "返回"
            background = Ui.solid(act, Ui.GLASS, 20)
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(Ui.text(act, title, 20f, Ui.INK, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        action = Ui.text(act, "", 12f, Ui.BRAND).apply {
            setPadding(dp(10), dp(8), 0, dp(8))
        }
        head.addView(action)
        root.addView(head)

        val scroll = ScrollView(act).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        body = Ui.column(act)
        body.setPadding(dp(16), dp(10), dp(16), dp(16))
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        foot = Ui.column(act)
        foot.setPadding(dp(16), dp(6), dp(16), dp(14))
        root.addView(foot)
    }

    fun dispose() {
        alive = false
    }

    /** 顶栏下方、滚动区上方的一条固定工具条（热榜的平台切换）：不随正文滚走。 */
    fun addToolbar(v: View) {
        root.addView(v, 1, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** 统一的「加载中」正文。 */
    fun showLoading(text: String) {
        body.removeAllViews()
        body.addView(Ui.spacer(act, dp(70)))
        body.addView(Ui.text(act, text, 13f, Ui.INK3).apply { gravity = Gravity.CENTER })
    }

    /** 统一的失败正文：一句人话 + 一个/两个出口（重试、去设置）。 */
    fun showError(message: String, retryable: Boolean, onRetry: () -> Unit, onSettings: (() -> Unit)?) {
        body.removeAllViews()
        body.addView(Ui.spacer(act, dp(56)))
        body.addView(Ui.text(act, "没取到", 15f, Ui.INK, true).apply { gravity = Gravity.CENTER })
        body.addView(Ui.text(act, message, 12f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), 0)
        })
        val row = Ui.row(act).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        if (retryable) row.addView(Ui.textButton(act, "重试", Ui.BRAND, 13f) { onRetry() })
        if (onSettings != null) {
            row.addView(Ui.textButton(act, "去 设置 · MCP", Ui.BRAND, 13f) { onSettings() })
        }
        body.addView(row)
    }
}
