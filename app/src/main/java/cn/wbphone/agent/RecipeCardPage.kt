package cn.wbphone.agent

import android.app.Activity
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject

/**
 * 「搜菜谱」卡：想吃什么搜什么（菜名或食材），结果带封面图；
 * 点进详情是图文步骤教程。豆果数据源，封面/步骤图是 http 明文
 * （清单已开 cleartext），加载走 [Img]（磁盘缓存 + 内存 LRU）。
 *
 * 搜索和详情都先读本机缓存（[RecipeBook]），命中不出网、不耗额度。
 */
class RecipeCardPage(
    private val act: Activity,
    private val book: RecipeBook,
    /** (服务, 工具, 参数) → 工具信封原文。 */
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    /** 搜过东西了，通知列表页刷新封面摘要。 */
    private val onChanged: () -> Unit,
) : CardPage {

    override val root: View

    private val frame = CardFrame(act, "搜菜谱", onBack)
    private val dp = { v: Int -> Ui.dp(act, v) }
    private val main = Handler(Looper.getMainLooper())

    private var input: EditText? = null
    private var alive = true

    /** 搜索请求只认最后一次；详情请求按 id 认。 */
    private var searchSeq = 0
    private var detailSeq = 0

    private var inputKeyword = ""

    init {
        root = frame.root
        // 图片磁盘缓存根目录（幂等，重复调只是重设指针）
        Img.initCacheDir(act.externalCacheDir ?: act.cacheDir)
        buildToolbar()
        renderIdle()
    }

    override fun dispose() {
        alive = false
    }

    // ---------------------------------------------------------------- 搜索条

    private fun buildToolbar() {
        val bar = Ui.row(act)
        bar.setPadding(dp(16), dp(2), dp(16), dp(10))

        val edit = EditText(act).apply {
            hint = "菜名或食材，如「番茄 鸡蛋」"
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
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    // 只记用户敲的关键词；程序回填走 search(keyword) 不经过这里
                    inputKeyword = s?.toString().orEmpty().trim()
                }
            })
        }
        input = edit
        bar.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val go = Ui.text(act, "搜", 14f, Ui.BRAND, true).apply {
            gravity = Gravity.CENTER
            background = Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
            setOnClickListener { submit(input?.text?.toString().orEmpty()) }
        }
        bar.addView(go, LinearLayout.LayoutParams(dp(56), dp(46)).apply { leftMargin = dp(8) })

        frame.addToolbar(bar)
    }

    // ---------------------------------------------------------------- 搜索

    private fun submit(raw: String) {
        val kw = raw.trim()
        if (kw.isEmpty()) {
            Toast.makeText(act, "先想吃点啥", Toast.LENGTH_SHORT).show()
            return
        }
        search(kw)
    }

    /** 程序性搜索（chips 点进来的）：回填输入框但不当「用户改输入」处理。 */
    private fun search(keyword: String) {
        searchSeq++
        input?.let { e ->
            if (e.text.toString().trim() != keyword) e.setText(keyword)
            e.setSelection(e.text.length)
        }

        val cached = runCatching { book.cachedSearch(keyword) }.getOrNull()
        if (cached != null) {
            renderResults(keyword, cached, fromCache = true)
            return
        }

        frame.showLoading("正在找「$keyword」…")
        val seq = searchSeq
        val b = ExtCards.RECIPE_SEARCH
        val args = ExtCards.recipeSearchArgs(keyword)
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!alive || seq != searchSeq) return@runOnUiThread
                try {
                    val body = CardTool.unwrap(raw, "菜谱搜索")
                    val items = Recipes.summaries(body)
                        ?: throw CardToolError("BAD_RESULT", "菜谱搜索返回了不认识的内容")
                    if (items.isEmpty()) {
                        renderHint("没找到「$keyword」相关的菜谱", "换个说法试试，比如直接写食材名")
                        return@runOnUiThread
                    }
                    runCatching { book.saveSearch(keyword, body) }
                    onChanged()
                    renderResults(keyword, items, fromCache = false)
                } catch (e: CardToolError) {
                    renderError(e.message, retryable = !isConfigError(e.code),
                        settings = isConfigError(e.code)) { search(keyword) }
                } catch (e: Exception) {
                    renderError("出了点问题：${e.message ?: e.javaClass.simpleName}", true, false) {
                        search(keyword)
                    }
                }
            }
        }.start()
    }

    private fun renderResults(keyword: String, items: List<Recipes.Summary>, fromCache: Boolean) {
        frame.body.removeAllViews()
        frame.body.addView(Ui.text(act,
            "「$keyword」${items.size} 道菜${if (fromCache) " · 缓存" else ""}",
            10.5f, Ui.INK4).apply {
            setPadding(dp(2), dp(6), 0, dp(8))
        })
        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        items.forEachIndexed { i, s ->
            val row = Ui.row(act, Gravity.CENTER_VERTICAL)
            row.setPadding(dp(12), dp(10), dp(12), dp(10))

            val iv = ImageView(act).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = Ui.solid(act, Ui.SOFT, 10)
            }
            iv.layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            row.addView(iv)

            val title = Ui.column(act).apply {
                setPadding(dp(12), 0, 0, 0)
                addView(Ui.text(act, s.title, 13.5f, Ui.INK, true).apply {
                    maxLines = 2
                    setLineSpacing(dp(2).toFloat(), 1f)
                })
            }
            row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Ui.text(act, "›", 16f, Ui.INK4))

            Img.load(iv, s.cover, dp(64))
            row.setOnClickListener { openDetail(s.id) }
            card.addView(row)
            if (i != items.lastIndex) {
                card.addView(View(act).apply { setBackgroundColor(Ui.LINE) },
                    LinearLayout.LayoutParams(dp(180), dp(1)).apply { leftMargin = dp(12) })
            }
        }
        frame.body.addView(card)
        frame.foot.removeAllViews()
        frame.foot.addView(Ui.text(act, "点开一道菜看图文做法 · 搜过的先走缓存不耗额度",
            10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        })
    }

    // ---------------------------------------------------------------- 详情

    private fun openDetail(id: String) {
        detailSeq++
        val seq = detailSeq

        val cached = runCatching { book.cachedDetail(id) }.getOrNull()
        if (cached != null) {
            renderDetail(cached, fromCache = true)
            return
        }

        frame.showLoading("正在打开菜谱…")
        val b = ExtCards.RECIPE_DETAIL
        val args = ExtCards.recipeDetailArgs(id)
        Thread {
            val raw = runCatching { call(b.server, b.tool, args) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!alive || seq != detailSeq) return@runOnUiThread
                try {
                    val body = CardTool.unwrap(raw, "菜谱详情")
                    val d = Recipes.detail(body)
                        ?: throw CardToolError("BAD_RESULT", "菜谱详情返回了不认识的内容")
                    runCatching { book.saveDetail(body) }
                    renderDetail(d, fromCache = false)
                } catch (e: CardToolError) {
                    renderError(e.message, retryable = !isConfigError(e.code),
                        settings = isConfigError(e.code)) { openDetail(id) }
                } catch (e: Exception) {
                    renderError("出了点问题：${e.message ?: e.javaClass.simpleName}", true, false) {
                        openDetail(id)
                    }
                }
            }
        }.start()
    }

    private fun renderDetail(d: Recipes.Detail, fromCache: Boolean) {
        frame.body.removeAllViews()

        // 封面大图（约屏宽 2/3 高）
        if (d.cover.isNotEmpty()) {
            val cover = ImageView(act).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = Ui.solid(act, Ui.SOFT, 14)
            }
            cover.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(190)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            Img.load(cover, d.cover, act.resources.displayMetrics.widthPixels - dp(32))
            frame.body.addView(cover)
        }

        // 标题 + 分类/评分
        val hero = Ui.column(act)
        hero.setPadding(dp(4), dp(12), dp(4), 0)
        val top = Ui.row(act, Gravity.CENTER_VERTICAL)
        top.addView(Ui.text(act, d.title, 19f, Ui.INK, true).apply {
            maxLines = 2
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (fromCache) top.addView(Ui.text(act, "已看过", 10.5f, Ui.INK4))
        hero.addView(top)

        val meta = mutableListOf<String>()
        if (d.category.isNotEmpty()) meta += d.category
        val r = d.ratingText()
        if (r.isNotEmpty()) meta += r
        if (meta.isNotEmpty()) {
            hero.addView(Ui.text(act, meta.joinToString(" · "), 11f, Ui.INK3).apply {
                setPadding(0, dp(5), 0, 0)
            })
        }
        if (d.description.isNotBlank()) {
            hero.addView(Ui.text(act, d.description.trim(), 12f, Ui.INK3).apply {
                setPadding(0, dp(8), 0, 0)
                setLineSpacing(dp(3).toFloat(), 1f)
            })
        }
        frame.body.addView(hero)

        // 食材
        if (d.ingredients.isNotEmpty()) {
            section("食材（${d.ingredients.size}）")
            val card = Ui.column(act)
            card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(16), dp(4), dp(16), dp(4))
            d.ingredients.forEach { ing ->
                card.addView(Ui.text(act, ing, 12.5f, Ui.INK2).apply {
                    setPadding(0, dp(7), 0, dp(7))
                })
            }
            frame.body.addView(card)
        }

        // 步骤
        if (d.steps.isNotEmpty()) {
            section("做法（${d.steps.size} 步）")
            d.steps.forEach { (n, pair) ->
                val (text, image) = pair
                val card = Ui.column(act)
                card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
                card.setPadding(dp(14), dp(12), dp(14), dp(12))
                card.addView(Ui.row(act).apply {
                    addView(Ui.text(act, n.toString(), 11f, Ui.BRAND, true).apply {
                        gravity = Gravity.CENTER
                        background = Ui.solid(act, Ui.SOFT, 12)
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                    }, LinearLayout.LayoutParams(dp(26), dp(26)))
                    addView(Ui.text(act, text, 12.5f, Ui.INK2).apply {
                        setLineSpacing(dp(3).toFloat(), 1f)
                        setPadding(dp(10), 0, 0, 0)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                })
                if (image.isNotEmpty()) {
                    val iv = ImageView(act).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = Ui.solid(act, Ui.SOFT, 10)
                    }
                    iv.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply {
                        topMargin = dp(10); gravity = Gravity.CENTER_HORIZONTAL
                    }
                    Img.load(iv, image, act.resources.displayMetrics.widthPixels - dp(64))
                    card.addView(iv)
                }
                frame.body.addView(card)
            }
        } else {
            section("做法")
            frame.body.addView(Ui.text(act, "这道菜没有步骤图解，凭食材发挥吧。", 12f, Ui.INK3)
                .apply { setPadding(dp(4), 0, 0, 0) })
        }

        frame.foot.removeAllViews()
        frame.foot.addView(Ui.text(act, "豆果美食数据 · 想常吃就截图存着",
            10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        })
    }

    // ---------------------------------------------------------------- 空闲/提示

    private fun renderIdle() {
        frame.body.removeAllViews()
        frame.body.addView(Ui.spacer(act, dp(26)))
        frame.body.addView(Ui.text(act, "今晚吃啥", 18f, Ui.INK, true).apply {
            gravity = Gravity.CENTER
        })
        frame.body.addView(Ui.text(act,
            "写菜名或冰箱里有的食材；搜过的先走缓存，不耗调用次数。",
            11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), 0)
        })

        val recent = runCatching { book.recentKeywords(8) }.getOrDefault(emptyList())
        if (recent.isNotEmpty()) {
            frame.body.addView(Ui.text(act, "最近搜过", 10.5f, Ui.INK4).apply {
                setPadding(dp(2), dp(22), 0, dp(8))
            })
            val strip = Ui.row(act)
            val scroll = HorizontalScrollView(act).apply {
                isHorizontalScrollBarEnabled = false
                addView(strip)
            }
            recent.forEach { kw ->
                strip.addView(Ui.text(act, kw, 12.5f, Ui.INK2).apply {
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = Ui.solid(act, Ui.CARD, 14, Ui.LINE, 1)
                    setOnClickListener { search(kw) }
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
            frame.body.addView(scroll)
        }
        frame.foot.removeAllViews()
    }

    private fun renderHint(title: String, sub: String) {
        frame.body.removeAllViews()
        frame.body.addView(Ui.spacer(act, dp(56)))
        frame.body.addView(Ui.text(act, title, 15f, Ui.INK, true).apply { gravity = Gravity.CENTER })
        frame.body.addView(Ui.text(act, sub, 11.5f, Ui.INK3).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), 0)
        })
        frame.foot.removeAllViews()
    }

    private fun renderError(message: String, retryable: Boolean, settings: Boolean, retry: () -> Unit) {
        frame.showError(message, retryable, retry, if (settings) onSettings else null)
        frame.foot.removeAllViews()
    }

    private fun section(title: String) {
        frame.body.addView(Ui.text(act, title, 10.5f, Ui.INK4).apply {
            setPadding(dp(2), dp(18), 0, dp(7))
        })
    }

    private fun isConfigError(code: String) =
        code == "MCP_OFF" || code == "SERVICE_OFF" || code == "TOOL_OFF"
}
