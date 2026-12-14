package cn.wbphone.agent

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 生词本页（每日单词 / 查词卡底部「生词本 N 个词」进入）：
 * - 列表：在学的在前（新收的先看），已掌握的垫底压暗；点行弹菜单（标已掌握/移出）
 * - 复习：右上「复习」进入——随机抽一个在学的词，点一下翻面看释义，
 *   「认识」标已掌握、「还没记住」过。队列走完可再来一轮。
 *
 * 数据就是 words/progress.json 一份，这里只做浏览和状态推进，不另立存储。
 */
class VocabPage(
    private val act: Activity,
    private val store: ExtensionStore,
    private val onBack: () -> Unit,
    /** 生词本变了（标掌握/移出/复习认识）：封面摘要和卡片页都要跟着刷。 */
    private val onChanged: () -> Unit,
) {

    val root: View
    private val dp = { v: Int -> Ui.dp(act, v) }
    private val frame = CardFrame(act, "生词本", onBack)
    private val dayFmt = SimpleDateFormat("MM-dd", Locale.getDefault())

    /** 复习态：非 null 表示正在复习（待抽的在学词队列）。 */
    private var reviewQueue: MutableList<ExtensionStore.VocabEntry>? = null
    private var reviewTotal = 0
    private var reviewKnown = 0
    private var revealed = false

    init {
        root = frame.root
        renderList()
    }

    // ------------------------------------------------------------ 列表态

    private fun renderList() {
        reviewQueue = null
        frame.action.text = "复习"
        frame.action.setOnClickListener { startReview() }
        frame.foot.removeAllViews()
        frame.body.removeAllViews()

        val all = runCatching { store.vocabEntries() }.getOrDefault(emptyList())
        if (all.isEmpty()) {
            frame.body.addView(Ui.text(act,
                "还没有生词。查过的词会自动收进来，每日单词点「先攒着」也会。",
                12f, Ui.INK3).apply { setPadding(dp(4), dp(30), dp(4), 0) })
            return
        }
        val learning = all.count { !it.mastered }
        frame.body.addView(Ui.text(act,
            "共 ${all.size} 个词 · 在学 $learning · 已掌握 ${all.size - learning}。点词可标已掌握或移出。",
            10.5f, Ui.INK3).apply { setPadding(dp(2), dp(2), 0, dp(10)) })

        for (e in all) {
            frame.body.addView(row(e), Ui.margin(act, bottom = dp(9)))
        }
    }

    /** 一行生词：词 + 释义首行 + 加入时间 + 状态胶囊。已掌握的整行压暗垫底。 */
    private fun row(e: ExtensionStore.VocabEntry): View {
        val row = Ui.row(act, Gravity.CENTER_VERTICAL)
        row.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        row.setPadding(dp(15), dp(11), dp(12), dp(11))
        if (e.mastered) row.alpha = 0.62f

        val col = Ui.column(act)
        col.addView(Ui.text(act, e.word, 15.5f, Ui.INK, true))
        val first = e.translation.lineSequence().firstOrNull { it.isNotBlank() } ?: ""
        if (first.isNotEmpty()) col.addView(Ui.text(act, first, 11.5f, Ui.INK3).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        row.addView(Ui.text(act, dayFmt.format(Date(e.addedAt)), 10f, Ui.INK4).apply {
            setPadding(0, 0, dp(8), 0)
        })
        row.addView(Ui.text(act, if (e.mastered) "已掌握" else "在学", 11f,
            if (e.mastered) Ui.INK3 else Ui.ON_BRAND_BG, true).apply {
            gravity = Gravity.CENTER
            background = if (e.mastered) Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
            else Ui.solid(act, Ui.BRAND, 12)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        })

        row.setOnClickListener { showMenu(e) }
        return row
    }

    private fun showMenu(e: ExtensionStore.VocabEntry) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (!e.mastered) items.add("标为已掌握" to { markMastered(e) })
        items.add("移出生词本" to { remove(e) })
        Dlg.Builder(act).apply {
            title = e.word
            message = e.translation.lineSequence().take(3).joinToString("\n").ifEmpty { "（没有存释义）" }
            this.items = items
            negative = "取消"
        }.show()
    }

    private fun markMastered(e: ExtensionStore.VocabEntry) {
        runCatching { store.master(e.word) }
        onChanged()
        renderList()
    }

    private fun remove(e: ExtensionStore.VocabEntry) {
        runCatching { store.removeWord(e.word) }
        onChanged()
        renderList()
    }

    // ------------------------------------------------------------ 复习态

    private fun startReview() {
        val learning = runCatching { store.vocabEntries() }.getOrDefault(emptyList())
            .filter { !it.mastered }
        if (learning.isEmpty()) {
            android.widget.Toast.makeText(act, "在学的词都掌握了，去收新词吧", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        reviewQueue = learning.shuffled().toMutableList()
        reviewTotal = learning.size
        reviewKnown = 0
        nextWord()
    }

    /** 抽下一个词；队列空了出总结页。 */
    private fun nextWord() {
        val q = reviewQueue ?: return
        if (q.isEmpty()) { renderReviewDone(); return }
        revealed = false
        renderReviewCard(q.first())
    }

    private fun renderReviewCard(e: ExtensionStore.VocabEntry) {
        frame.body.removeAllViews()
        frame.foot.removeAllViews()

        frame.body.addView(Ui.text(act, "复习 ${reviewTotal - q() + 1} / $reviewTotal · 认识 $reviewKnown",
            10.5f, Ui.INK3).apply { setPadding(dp(2), dp(4), 0, dp(14)) })

        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 18, Ui.LINE, 1)
        card.setPadding(dp(18), dp(26), dp(18), dp(26))
        card.gravity = Gravity.CENTER_HORIZONTAL
        card.addView(Ui.text(act, e.word, 30f, Ui.INK, true).apply { gravity = Gravity.CENTER })
        val hint = Ui.text(act,
            if (revealed) e.translation.ifEmpty { "（这个词条没有存释义）" }
            else "点一下看释义",
            if (revealed) 14.5f else 11.5f,
            if (revealed) Ui.INK else Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        card.addView(hint)
        card.setOnClickListener {
            if (!revealed) { revealed = true; renderReviewCard(e) }
        }
        frame.body.addView(card)

        if (revealed) {
            val btns = Ui.row(act)
            btns.addView(Ui.primaryButton(act, "还没记住") { advance(e, known = false) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            btns.addView(Ui.primaryButton(act, "认识") { advance(e, known = true) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            frame.foot.addView(btns)
        } else {
            frame.foot.addView(Ui.text(act, "想不起来再翻面；记住的点「认识」就标为已掌握",
                10.5f, Ui.INK4).apply { gravity = Gravity.CENTER })
        }
    }

    private fun advance(e: ExtensionStore.VocabEntry, known: Boolean) {
        if (known) {
            runCatching { store.master(e.word) }
            reviewKnown++
            onChanged()
        }
        reviewQueue?.remove(e)
        nextWord()
    }

    /** 还剩几个没过（advance 里 remove 之后队列就是剩余）。 */
    private fun q(): Int = reviewQueue?.size ?: 0

    private fun renderReviewDone() {
        frame.body.removeAllViews()
        frame.foot.removeAllViews()
        frame.body.addView(Ui.text(act, "这轮过完了", 17f, Ui.INK, true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(30), 0, dp(8))
        })
        frame.body.addView(Ui.text(act,
            "共 $reviewTotal 个在学词，标记认识 $reviewKnown 个。剩下的下次再过。",
            12f, Ui.INK3).apply { gravity = Gravity.CENTER })
        frame.foot.addView(Ui.primaryButton(act, "再来一轮") { startReview() })
        // 队列走完回列表看全貌
        frame.foot.addView(Ui.text(act, "返回列表", 12f, Ui.BRAND).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
            setOnClickListener { renderList() }
        })
    }
}
