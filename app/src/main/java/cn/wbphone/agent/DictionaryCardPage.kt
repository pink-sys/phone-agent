package cn.wbphone.agent

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject

/**
 * 「查词」卡：输入框边打边联想（suggest），选中后查完整词条（lookup），
 * 查到的词自动进生词本——和「每日单词」共用同一本 progress.json。
 *
 * 发音不走 MCP（那条通道只收 text 块，mp3 会被丢），直接放 uapis 的 REST 音频流；
 * 词条里本来就有英/美两条发音，不额外请求。
 */
class DictionaryCardPage(
    private val act: Activity,
    private val store: ExtensionStore,
    private val book: DictBook,
    /** (服务, 工具, 参数) → 工具信封原文。 */
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    /** 生词本变了，通知列表页刷新封面摘要。 */
    private val onChanged: () -> Unit,
    /** 底部「生词本 N 个词」点进去看列表 / 复习。 */
    private val onVocab: () -> Unit,
) : CardPage {

    override val root: View

    private val frame = CardFrame(act, "查词", onBack)
    private val dp = { v: Int -> Ui.dp(act, v) }
    private val main = Handler(Looper.getMainLooper())

    private var input: EditText? = null
    private var audio: MediaPlayer? = null
    private var alive = true

    /** 联想防抖：打字期间只认最后一次输入（接口有速率限制，见 visitor-rate）。 */
    private var suggestJob: Runnable? = null
    private var suggestSeq = 0
    private val suggestCache = HashMap<String, WordSuggest>()
    private var lastSuggestPrefix = ""

    /** lookup 回填输入框时置上：这次「打字」是程序干的，不要触发联想。 */
    private var suppressSuggestFor: String? = null

    /** 当前展示的词条（点发音要用），以及词组是否展开。 */
    private var current: WordEntry? = null
    private var phrasesExpanded = false

    init {
        root = frame.root
        buildToolbar()
        renderIdle()
    }

    override fun dispose() {
        alive = false
        suggestJob?.let { main.removeCallbacks(it) }
        suggestJob = null
        runCatching { audio?.release() }
        audio = null
    }

    /** 生词本页回来：底部计数重新算（那里可能移出/标掌握过）。 */
    override fun refresh() {
        syncFoot()
    }

    // ---------------------------------------------------------------- 输入条

    private fun buildToolbar() {
        val bar = Ui.row(act)
        bar.setPadding(dp(16), dp(2), dp(16), dp(10))

        val edit = EditText(act).apply {
            hint = "输英文单词，边打边联想"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = Ui.solid(act, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    submit(text.toString())
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    onTyped(s?.toString().orEmpty())
                }
            })
        }
        input = edit
        bar.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val go = Ui.text(act, "查", 14f, Ui.BRAND, true).apply {
            gravity = Gravity.CENTER
            background = Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
            setOnClickListener { submit(input?.text?.toString().orEmpty()) }
        }
        bar.addView(go, LinearLayout.LayoutParams(dp(56), dp(46)).apply { leftMargin = dp(8) })

        frame.addToolbar(bar)
    }

    // ---------------------------------------------------------------- 联想

    private fun onTyped(raw: String) {
        val q = raw.trim()
        // lookup 回填的同一次输入：不是用户在打字，别把刚渲染的词条冲掉
        val suppressed = suppressSuggestFor
        if (suppressed != null && q.equals(suppressed, ignoreCase = true)) {
            suppressSuggestFor = null
            return
        }
        suppressSuggestFor = null
        current = null
        phrasesExpanded = false
        suggestJob?.let { main.removeCallbacks(it) }
        suggestJob = null

        if (q.length < 2) {
            lastSuggestPrefix = ""
            renderIdle()
            return
        }
        if (q.equals(lastSuggestPrefix, ignoreCase = true)) return

        // 只认字母：单号 / 中文直接提示，不去打接口（也省额度）
        if (!q.all { it.isLetter() || it == '-' || it == '\'' }) {
            renderHint("输入英文单词再联想", "查词只认英文单词")
            return
        }

        val job = Runnable { requestSuggest(q) }
        suggestJob = job
        main.postDelayed(job, 350)
    }

    private fun requestSuggest(q: String) {
        val key = q.lowercase()
        val hit = suggestCache[key]
        if (hit != null) {
            lastSuggestPrefix = q
            renderSuggestions(q, hit.items)
            return
        }
        val seq = ++suggestSeq
        val b = ExtCards.DICT_SUGGEST
        val args = ExtCards.suggestArgs(q)
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", it.message ?: "调用异常") }
            val body = runCatching { CardTool.unwrap(raw, "联想") }.getOrNull()
            val suggest = WordSuggest.fromBody(body)
            act.runOnUiThread {
                if (!alive || seq != suggestSeq) return@runOnUiThread
                if (suggest == null) return@runOnUiThread // 联想失败不吵：用户按「查」照样能查
                suggestCache[key] = suggest
                // 用户可能已经改了输入：只在当前输入还是这个词的前缀时才画
                val now = input?.text?.toString()?.trim().orEmpty()
                if (!now.equals(q, ignoreCase = true)) return@runOnUiThread
                lastSuggestPrefix = q
                renderSuggestions(q, suggest.items)
            }
        }.start()
    }

    private fun renderSuggestions(q: String, items: List<WordSuggestion>) {
        frame.body.removeAllViews()
        if (items.isEmpty()) {
            renderHint("没有以「$q」开头的词", "换个拼写试试，或直接按「查」")
            return
        }
        frame.body.addView(Ui.text(act, "候选 ${items.size} 个", 10.5f, Ui.INK4).apply {
            setPadding(dp(2), dp(4), 0, dp(6))
        })
        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        items.forEachIndexed { i, s ->
            val row = Ui.row(act)
            row.setPadding(dp(14), dp(12), dp(14), dp(12))
            val left = Ui.column(act)
            left.addView(Ui.text(act, s.word, 15f, Ui.INK, true))
            if (s.meaning.isNotEmpty()) {
                left.addView(Ui.text(act, s.meaning, 11.5f, Ui.INK3).apply {
                    setPadding(0, dp(3), 0, 0)
                })
            }
            row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Ui.text(act, "›", 16f, Ui.INK4))
            row.setOnClickListener { lookup(s.word) }
            card.addView(row)
            if (i != items.lastIndex) {
                card.addView(View(act).apply { setBackgroundColor(Ui.LINE) },
                    LinearLayout.LayoutParams(dp(160), dp(1)).apply { leftMargin = dp(14) })
            }
        }
        frame.body.addView(card)
    }

    // ---------------------------------------------------------------- 查词

    private fun submit(raw: String) {
        val w = raw.trim()
        if (w.isEmpty()) {
            Toast.makeText(act, "先输一个单词", Toast.LENGTH_SHORT).show()
            return
        }
        lookup(w)
    }

    private fun lookup(word: String) {
        suggestJob?.let { main.removeCallbacks(it) }
        suggestJob = null
        suggestSeq++ // 掐掉还在飞的联想回调
        suppressSuggestFor = word // setText 会触发 TextWatcher，这次别当打字
        input?.let { e ->
            if (!e.text.toString().equals(word, ignoreCase = true)) {
                e.setText(word)
                e.setSelection(e.text.length)
            }
        }
        suppressSuggestFor = null

        val cached = book.cachedWord(word)
        if (cached != null) {
            renderEntry(cached, fromCache = true)
            learn(cached)
            return
        }

        current = null
        frame.showLoading("正在查 $word …")
        val b = ExtCards.DICT_LOOKUP
        val args = ExtCards.lookupArgs(word)
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!alive) return@runOnUiThread
                try {
                    val body = CardTool.unwrap(raw, "查词")
                    val entry = WordEntry.fromBody(body)
                        ?: throw CardToolError("WORD_NOT_FOUND", "词典里没有「$word」")
                    book.saveWord(body)
                    renderEntry(entry, fromCache = false)
                    learn(entry)
                } catch (e: CardToolError) {
                    if (e.code == "WORD_NOT_FOUND") renderNotFound(word, e.message)
                    else renderError(e.message, retryable = !isConfigError(e.code), settings = isConfigError(e.code), retry = { lookup(word) })
                } catch (e: Exception) {
                    renderError("出了点问题：${e.message ?: e.javaClass.simpleName}", true, false) { lookup(word) }
                }
            }
        }.start()
    }

    /** 查到的词自动进生词本（状态「在学」）；新加的才提示一句。 */
    private fun learn(entry: WordEntry) {
        val added = runCatching { store.learn(entry.word, entry.headline()) }.getOrDefault(false)
        if (added) Toast.makeText(act, "「${entry.word}」已加入生词本", Toast.LENGTH_SHORT).show()
        onChanged()
    }

    private fun isConfigError(code: String) =
        code == "MCP_OFF" || code == "SERVICE_OFF" || code == "TOOL_OFF"

    // ---------------------------------------------------------------- 三种状态

    private fun renderIdle() {
        frame.body.removeAllViews()
        frame.body.addView(Ui.spacer(act, dp(26)))
        frame.body.addView(Ui.text(act, "查一个词", 18f, Ui.INK, true).apply {
            gravity = Gravity.CENTER
        })
        frame.body.addView(Ui.text(act,
            "边打边联想；查到的词自动进生词本，和每日单词同一本。",
            11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), 0)
        })

        val recent = runCatching { book.recentWords(8) }.getOrDefault(emptyList())
        if (recent.isNotEmpty()) {
            frame.body.addView(Ui.text(act, "最近查过", 10.5f, Ui.INK4).apply {
                setPadding(dp(2), dp(22), 0, dp(8))
            })
            val strip = Ui.row(act)
            val scroll = HorizontalScrollView(act).apply {
                isHorizontalScrollBarEnabled = false
                addView(strip)
            }
            recent.forEach { w ->
                strip.addView(Ui.text(act, w, 12.5f, Ui.INK2).apply {
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = Ui.solid(act, Ui.CARD, 14, Ui.LINE, 1)
                    setOnClickListener { lookup(w) }
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            frame.body.addView(scroll)
        }
        syncFoot()
    }

    private fun renderHint(title: String, sub: String) {
        frame.body.removeAllViews()
        frame.body.addView(Ui.spacer(act, dp(56)))
        frame.body.addView(Ui.text(act, title, 15f, Ui.INK, true).apply { gravity = Gravity.CENTER })
        frame.body.addView(Ui.text(act, sub, 11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
        })
        syncFoot()
    }

    private fun renderNotFound(word: String, message: String) {
        current = null
        frame.body.removeAllViews()
        frame.body.addView(Ui.spacer(act, dp(56)))
        frame.body.addView(Ui.text(act, "词典里没有这个词", 15f, Ui.INK, true).apply {
            gravity = Gravity.CENTER
        })
        frame.body.addView(Ui.text(act, "$message\n换个拼写，或从联想里挑一个。", 11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
        })
        syncFoot()
    }

    private fun renderError(message: String, retryable: Boolean, settings: Boolean, retry: () -> Unit) {
        current = null
        frame.showError(message, retryable, retry, if (settings) onSettings else null)
        syncFoot()
    }

    private fun syncFoot() {
        frame.foot.removeAllViews()
        val n = runCatching { store.wordCount() }.getOrDefault(0)
        frame.foot.addView(Ui.text(act,
            if (n > 0) "生词本 $n 个词 · 点开看列表 ›" else "查过的词都会收进生词本 · 点开 ›",
            10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener { onVocab() }
        })
    }

    // ---------------------------------------------------------------- 词条渲染

    private fun renderEntry(e: WordEntry, fromCache: Boolean) {
        current = e
        frame.body.removeAllViews()

        val hero = Ui.column(act)
        hero.background = Ui.solid(act, Ui.CARD, 18, Ui.LINE, 1)
        hero.setPadding(dp(18), dp(16), dp(18), dp(14))

        val top = Ui.row(act, Gravity.CENTER_VERTICAL)
        top.addView(Ui.text(act, e.word, 30f, Ui.INK, true), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (fromCache) top.addView(Ui.text(act, "已查过", 10.5f, Ui.INK4))
        hero.addView(top)

        val pronunciations = mutableListOf<Pair<String, String>>() // 标签 to 音标
        if (e.phoneticUk.isNotEmpty()) pronunciations += "英" to e.phoneticUk
        if (e.phoneticUs.isNotEmpty() && e.phoneticUs != e.phoneticUk) pronunciations += "美" to e.phoneticUs
        if (e.phoneticUk.isEmpty() && e.phoneticUs.isNotEmpty()) pronunciations += "音" to e.phoneticUs

        if (pronunciations.isNotEmpty()) {
            val row = Ui.row(act)
            row.setPadding(0, dp(8), 0, 0)
            pronunciations.forEachIndexed { i, p ->
                val accent = if (i == 1) "us" else "uk"
                val chip = Ui.row(act).apply {
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = Ui.solid(act, Ui.SOFT, 10)
                    addView(Ui.text(act, p.first, 10f, Ui.INK4).apply {
                        setPadding(0, 0, dp(6), 0)
                    })
                    addView(Ui.text(act, "/${p.second}/", 12.5f, Ui.INK2))
                    addView(Ui.text(act, "▶", 10f, Ui.BRAND).apply {
                        setPadding(dp(6), 0, 0, 0)
                    })
                    setOnClickListener { play(e.word, accent) }
                }
                row.addView(chip, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            hero.addView(row)
        }

        if (e.tags.isNotEmpty()) {
            val tags = Ui.row(act)
            tags.setPadding(0, dp(10), 0, 0)
            e.tags.forEach { t ->
                tags.addView(Ui.text(act, t, 9.5f, Ui.INK3).apply {
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    background = Ui.solid(act, Ui.GLASS, 8)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
            hero.addView(tags)
        }
        frame.body.addView(hero)

        // 释义
        if (e.meanings.isNotEmpty()) {
            section("释义")
            val card = Ui.column(act)
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(16), dp(6), dp(16), dp(6))
            e.meanings.forEach { m ->
                card.addView(Ui.text(act, m, 13f, Ui.INK2).apply {
                    setPadding(0, dp(8), 0, dp(8))
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
            }
            frame.body.addView(card)
        }

        // 变形
        if (e.forms.isNotEmpty()) {
            section("变形")
            val card = Ui.column(act)
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(16), dp(4), dp(16), dp(4))
            e.forms.forEach { f ->
                val row = Ui.row(act)
                row.setPadding(0, dp(7), 0, dp(7))
                row.addView(Ui.text(act, f.first, 11.5f, Ui.INK4), LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(Ui.text(act, f.second, 13f, Ui.INK2))
                card.addView(row)
            }
            frame.body.addView(card)
        }

        // 词组：默认 6 条，多的收起来
        if (e.phrases.isNotEmpty()) {
            section(if (e.phrases.size > 6) "词组（${e.phrases.size}）" else "词组")
            val card = Ui.column(act)
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(16), dp(4), dp(16), dp(4))
            val shown = if (phrasesExpanded) e.phrases else e.phrases.take(6)
            shown.forEach { p ->
                val row = Ui.column(act)
                row.setPadding(0, dp(7), 0, dp(7))
                row.addView(Ui.text(act, p.first, 12.5f, Ui.INK2))
                if (p.second.isNotEmpty()) {
                    row.addView(Ui.text(act, p.second, 11f, Ui.INK4).apply {
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                card.addView(row)
            }
            frame.body.addView(card)
            if (e.phrases.size > 6) {
                frame.body.addView(Ui.textButton(act,
                    if (phrasesExpanded) "收起" else "展开全部 ${e.phrases.size} 条",
                    Ui.BRAND, 12f) {
                    phrasesExpanded = !phrasesExpanded
                    renderEntry(e, fromCache)
                })
            }
        }

        // 例句
        if (e.examples.isNotEmpty()) {
            section("例句")
            val card = Ui.column(act)
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(16), dp(6), dp(16), dp(6))
            e.examples.take(4).forEach { s ->
                card.addView(Ui.text(act, s, 12f, Ui.INK3).apply {
                    setPadding(0, dp(6), 0, dp(6))
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
            }
            frame.body.addView(card)
        }

        syncFoot()
    }

    private fun section(title: String) {
        frame.body.addView(Ui.text(act, title, 10.5f, Ui.INK4).apply {
            setPadding(dp(2), dp(18), 0, dp(7))
        })
    }

    /** 发音：REST 音频流直放（词条里本来就有，不额外调接口）。 */
    private fun play(word: String, accent: String) {
        runCatching { audio?.release() }
        val mp = MediaPlayer()
        runCatching {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(DictBook.audioUrl(word, accent))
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
