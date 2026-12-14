package cn.wbphone.agent

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * 卡片详情页（一期：每日单词）。整页自绘、盖在拓展 tab 上，返回回到卡片列表——
 * 和设置页同一套覆盖页路数，不进底栏。
 *
 * 一条链在这里闭环：读缓存 → 未命中就调工具 → 解析信封 → 落缓存 → 渲染 → 记进度。
 * 「加载中 / 失败 / 未启用」三种样子都有：失败不白屏，未启用给一个去设置的口子。
 */
class ExtCardPage(
    private val act: Activity,
    private val store: ExtensionStore,
    /** (服务, 工具, 参数) → 工具信封原文（AgentHost.callCardTool）。 */
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    /** 生词本变了 / 当天缓存变了，通知列表页刷新封面摘要。 */
    private val onChanged: () -> Unit,
    /** 底部「生词本 N 个词」点进去看列表 / 复习。 */
    private val onVocab: () -> Unit,
) : CardPage {

    override val root: View
    private val bodyHolder = Ui.column(act)
    private var learnBtn: Button? = null
    private var footNote: TextView? = null
    private var audio: MediaPlayer? = null
    private var lastWord: DailyWord? = null
    private var alive = true

    private val dp = { v: Int -> Ui.dp(act, v) }

    init {
        root = build()
        load(force = false)
    }

    /** 页面被关掉时调：停发音、挡掉还在飞的线程回调。 */
    override fun dispose() {
        alive = false
        runCatching { audio?.release() }
        audio = null
    }

    /** 生词本页回来：底部计数重新算（那里可能标了掌握/移出）。 */
    override fun refresh() {
        syncFooter(lastWord ?: return)
    }

    // ---------------------------------------------------------------- 骨架

    private fun build(): View {
        val page = Ui.column(act)
        page.background = Ui.screen(act)

        val head = Ui.row(act)
        head.setPadding(dp(14), dp(14), dp(16), dp(2))
        head.addView(Ui.text(act, "←", 17f, Ui.INK).apply {
            gravity = Gravity.CENTER
            contentDescription = "返回"
            background = Ui.solid(act, Ui.GLASS, 20)
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(Ui.text(act, "每日单词", 20f, Ui.INK, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(head)

        val scroll = ScrollView(act).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        bodyHolder.setPadding(dp(16), dp(10), dp(16), dp(16))
        scroll.addView(bodyHolder)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 底部固定：主操作 + 生词本计数
        val foot = Ui.column(act)
        foot.setPadding(dp(16), dp(6), dp(16), dp(14))
        learnBtn = Ui.primaryButton(act, "已学会") { markLearned() }
        foot.addView(learnBtn)
        footNote = Ui.text(act, "", 10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
            // 生词本入口：整行可点（没词也能进——空态有引导）
            setOnClickListener { onVocab() }
        }
        foot.addView(footNote)
        page.addView(foot)
        return page
    }

    // ---------------------------------------------------------------- 取数

    private fun load(force: Boolean) {
        val category = store.wordCategory()
        if (!force) {
            val cached = store.cachedDailyWord(category)
            if (cached != null) {
                lastWord = cached
                renderContent(cached, fromCache = true)
                return
            }
        }
        renderLoading()
        val args = ExtCards.dailyWordArgs(category)
        val b = ExtCards.DAILY_WORD
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!alive) return@runOnUiThread
                try {
                    val body = CardTool.unwrap(raw, "每日单词")
                    val w = DailyWord.fromBody(body)
                        ?: throw CardToolError("EMPTY", "今天的词是空的，稍后再试")
                    store.saveDailyWord(body, category)
                    lastWord = w
                    renderContent(w, fromCache = false)
                    onChanged()
                } catch (e: CardToolError) {
                    renderError(e.message, retryable = !isConfigError(e.code), settings = isConfigError(e.code))
                } catch (e: Exception) {
                    renderError("出了点问题：${e.message ?: e.javaClass.simpleName}", retryable = true, settings = false)
                }
            }
        }.start()
    }

    /** 这三种是「用户得去设置里动手」的，重试没用——给跳设置的口子。 */
    private fun isConfigError(code: String) =
        code == "MCP_OFF" || code == "SERVICE_OFF" || code == "TOOL_OFF"

    // ---------------------------------------------------------------- 三种状态

    private fun renderLoading() {
        bodyHolder.removeAllViews()
        bodyHolder.addView(Ui.spacer(act, dp(70)))
        bodyHolder.addView(Ui.text(act, "正在取今天的词…", 13f, Ui.INK3).apply {
            gravity = Gravity.CENTER
        })
        syncFooter(null)
    }

    private fun renderError(message: String, retryable: Boolean, settings: Boolean) {
        bodyHolder.removeAllViews()
        bodyHolder.addView(Ui.spacer(act, dp(56)))
        bodyHolder.addView(Ui.text(act, "没取到", 15f, Ui.INK, true).apply {
            gravity = Gravity.CENTER
        })
        bodyHolder.addView(Ui.text(act, message, 12f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), 0)
        })
        val row = Ui.row(act).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        if (retryable) row.addView(Ui.textButton(act, "重试", Ui.BRAND, 13f) { load(true) })
        if (settings) row.addView(Ui.textButton(act, "去 设置 · MCP", Ui.BRAND, 13f) { onSettings() })
        bodyHolder.addView(row)
        syncFooter(null)
    }

    private fun renderContent(w: DailyWord, fromCache: Boolean) {
        bodyHolder.removeAllViews()

        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 18, Ui.LINE, 1)
        card.setPadding(dp(18), dp(16), dp(18), dp(16))

        val top = Ui.row(act)
        val wordCol = Ui.column(act)
        wordCol.addView(Ui.text(act, w.word, 30f, Ui.INK, true))
        if (w.phonetic.isNotEmpty()) {
            wordCol.addView(Ui.text(act, w.phonetic, 12.5f, Ui.INK3).apply {
                setPadding(0, dp(5), 0, 0)
            })
        }
        top.addView(wordCol, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Ui.text(act, "🔊", 15f, Ui.BRAND).apply {
            gravity = Gravity.CENTER
            contentDescription = "听发音"
            background = Ui.solid(act, Ui.GLASS, 20)
            setOnClickListener { play(w.word) }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        card.addView(top)

        if (w.translation.isNotEmpty()) {
            card.addView(Ui.text(act, w.translation, 13.5f, Ui.INK2).apply {
                setPadding(0, dp(14), 0, 0)
                setLineSpacing(dp(4).toFloat(), 1f)
            })
        }

        if (w.example.isNotEmpty()) {
            val ex = Ui.column(act)
            ex.background = Ui.solid(act, Ui.GLASS, 12)
            ex.setPadding(dp(12), dp(10), dp(12), dp(10))
            ex.addView(Ui.text(act, w.example, 12.5f, Ui.INK2).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
            })
            if (w.exampleZh.isNotEmpty()) {
                ex.addView(Ui.text(act, w.exampleZh, 11.5f, Ui.INK3).apply {
                    setPadding(0, dp(4), 0, 0)
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
            }
            card.addView(ex, Ui.margin(act, top = dp(14)))
        }
        bodyHolder.addView(card)

        // 词库切换：换词库当天缓存作废，重新拉一个（同一天不同词库是两个词）
        val catLabel = Ui.row(act).apply { setPadding(dp(4), dp(16), dp(4), dp(6)) }
        catLabel.addView(Ui.text(act, "词库", 10.5f, Ui.INK4))
        catLabel.addView(Ui.text(act,
            if (fromCache) " · 今日已取" else " · 刚取的", 10.5f, Ui.INK4).apply {
            setPadding(dp(4), 0, 0, 0)
        })
        bodyHolder.addView(catLabel)

        val chips = Ui.row(act).apply { setPadding(dp(2), 0, 0, 0) }
        val current = store.wordCategory()
        val names = mapOf(
            "cet4" to "四级", "cet6" to "六级", "ielts" to "雅思",
            "toefl" to "托福", "all" to "全部",
        )
        for (c in ExtensionStore.WORD_CATEGORIES) {
            val on = c == current
            chips.addView(Ui.text(act, names[c] ?: c, 11.5f,
                if (on) Ui.ON_BRAND_BG else Ui.INK3, on).apply {
                gravity = Gravity.CENTER
                background = if (on) Ui.solid(act, Ui.BRAND_BG, 12)
                else Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    if (store.wordCategory() == c) return@setOnClickListener
                    store.setWordCategory(c)
                    load(force = true)
                }
            // Ui.margin 默认 MATCH_PARENT 宽——五个 chip 会一个占一行，其余被挤出屏幕
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) })
        }
        bodyHolder.addView(chips)

        syncFooter(w)
    }

    // ---------------------------------------------------------------- 动作

    private fun markLearned() {
        val w = lastWord ?: return
        if (store.master(w.word)) onChanged()
        syncFooter(w)
        Toast.makeText(act, "已记入生词本", Toast.LENGTH_SHORT).show()
    }

    private fun syncFooter(w: DailyWord?) {
        val mastered = w != null && store.isMastered(w.word)
        learnBtn?.apply {
            isEnabled = !mastered
            text = if (mastered) "已掌握 ✓" else "已学会"
            background = if (mastered) Ui.solid(act, Ui.OK_BG, 15) else Ui.brand(act, 15)
            setTextColor(if (mastered) Ui.OK else 0xFFFFFFFF.toInt())
        }
        footNote?.text = if (store.wordCount() > 0) "生词本 ${store.wordCount()} 个词 · 点开看列表 ›" else "学过的词会攒进生词本 · 点开 ›"
    }

    /**
     * 发音：直接放 uapis 的 REST 音频流（`/api/v1/dictionary/audio`，返回 mp3）。
     * 为什么不走 MCP：那条通道只收 text 块，音频会被丢掉（设计文档 5.3）。
     */
    private fun play(word: String) {
        runCatching { audio?.release() }
        val url = "https://uapis.cn/api/v1/dictionary/audio?word=" +
            Uri.encode(word) + "&accent=uk"
        val mp = MediaPlayer()
        runCatching {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(url)
            mp.setOnPreparedListener { it.start() }
            mp.setOnCompletionListener { runCatching { it.release() } }
            mp.setOnErrorListener { p, _, _ ->
                runCatching { p.release() }
                Toast.makeText(act, "发音加载失败", Toast.LENGTH_SHORT).show()
                true
            }
            mp.prepareAsync()
            audio = mp
        }.onFailure {
            runCatching { mp.release() }
            Toast.makeText(act, "发音加载失败", Toast.LENGTH_SHORT).show()
        }
    }
}
