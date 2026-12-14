package cn.wbphone.agent

import org.json.JSONObject

/**
 * 前台浏览器的「纯逻辑 + 页面脚本」层。
 *
 * 为什么不和 WebView 写在同一个文件里：Workbench 和它的整个工具层是纯 JVM 的，
 * 靠这条约束才能在桌面 harness 里对工具做真断言（而不是等真机才发现路径拼错）。
 * WebView 只能在 Android 主线程上碰，一旦混进来，这一整套就编不进测试了。
 * 所以切成两半：这里只有字符串、JSON 和校验规则（可测），浏览器页在 BrowserPage.kt。
 *
 * ## 编号为什么会错位（这里最重要的约束）
 *
 * 模型看到的 `[12] button 登录` 和 `browser_act(click=12)` 要落到同一个元素上。
 * 两次调用是两次独立的 `evaluateJavascript`，脚本里的局部变量不共享，所以**编号
 * 必须由同一段收集表达式算出来**——[pickJs] 就是那段唯一的真源，[stateJs] 和
 * [clickJs]/[typeJs] 全部拼接它。
 *
 * 另一条同样致命：**不能"没文字的就不编号"**。那样显示的编号和数组下标就错开了，
 * 模型点 12 会落到第 13 个元素上。现在无文字的元素照样占号，只是显示成「（无文字）」。
 */
object BrowserKit {

    /** 5 个工具名，Workbench 的 schema/分发和测试都以这列为准。 */
    val TOOLS = listOf(
        "browser_open", "browser_state", "browser_act", "browser_shot", "browser_takeover",
    )

    /**
     * DOM 摘要上限。
     *
     * 20,000 那会儿长页面只看到前半段，后面的内容模型读不到，只能靠截图猜。
     * 抬到 40,000 是「适度扩容」：翻倍就够，再高就是往上下文里灌水，
     * 反而把别的工具结果挤出去。定向细读（[stateJs] 的 selector）才是省上下文的正路。
     */
    const val DOM_MAX_CHARS = 40_000

    /** 单页最多给多少个可交互元素编号。超过就只列前面这些，并明说还有更多。 */
    const val MAX_ELEMENTS = 300

    /**
     * 单个元素的文本留多少字。
     *
     * 60 字那会儿按钮和段落都只剩半句，模型看不出这一行是不是它要找的那条。
     * 120 字够放下完整的一行标题/一段提示，又不至于让 300 行摘要撑爆。
     */
    const val ELEMENT_TEXT_MAX = 120

    /** selector 最长多少个字符。再长基本是模型把整段 JS 当选择器塞进来了。 */
    const val SELECTOR_MAX = 120

    // ------------------------------------------------------------------ 校验

    /**
     * 只收 http/https。
     *
     * 不是洁癖：`file://` 能让页面读本机文件，`javascript:` 能直接执行脚本，
     * 而模型给出的 URL 来自网页内容（可能是别人写的），这条口子绝不能开。
     * 缺 scheme 的（`www.xx.com`）补 https——和 LinkTaps.open 同一口径，
     * 模型写的裸域名很常见。
     */
    fun normalizeUrl(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val u = if (t.startsWith("http://") || t.startsWith("https://")) t
        else if (t.contains("://")) return null   // file: / javascript: / data: 一律拒
        else "https://$t"
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        // 光有 scheme 不算网址：https:// 后面得有主机名
        val host = u.substringAfter("://").substringBefore('/')
        if (host.isEmpty() || !host.contains('.') && host != "localhost") return null
        return u
    }

    /** browser_act 的三种动作。解析出来的是规范化后的形态，执行层只管拼 JS。 */
    sealed class Act {
        /** 点第 n 个（1 起，和 state 显示的一致）。 */
        data class Click(val index: Int) : Act()

        /** 往第 n 个输入框里写 text。 */
        data class Type(val index: Int, val text: String) : Act()

        /** 滚动一屏。up / down。 */
        data class Scroll(val dir: String) : Act()
    }

    /**
     * 解析 browser_act 的参数。
     *
     * 三选一，多给和不给都报错——不是严格癖，是防止模型同时给 click 和 text：
     * 那种情况下真正想干什么是它自己也没想清楚，随便挑一个执行等于替它决定，
     * 出错了还查不出来。
     */
    fun parseAct(args: JSONObject): Any {   // Act 或 错误 JSON 字符串
        val hasClick = args.has("click") && !args.isNull("click")
        val hasType = args.has("type") && !args.isNull("type")
        val hasScroll = args.has("scroll") && !args.isNull("scroll")
        val n = listOf(hasClick, hasType, hasScroll).count { it }
        if (n == 0) return errJson(
            "BAD_ARGS",
            "要给 click（元素编号）或 type（编号 + text）或 scroll（up/down）三选一：" + example(),
        )
        if (n > 1) return errJson("BAD_ARGS", "一次只做一个动作：click / type / scroll 只能给一个，给了 $n 个")
        if (hasClick) {
            // text 只有配 type 才会被用上。给了 click 又给 text 的话，text 会被静默丢掉——
            // 模型以为自己「点开并填好了」，实际只点了一下，错在很远的地方才暴露
            if (args.optString("text", "").isNotEmpty()) {
                return errJson(
                    "BAD_ARGS",
                    "click 和 text 不能一起给：text 只有配 type（第几号输入框）才生效，这次会被忽略。只点不加字就给 click。",
                )
            }
            val i = args.optInt("click", 0)
            if (i < 1) return errJson("BAD_ARGS", "click 是 browser_state 里的元素编号，从 1 开始，收到 $i")
            return Act.Click(i)
        }
        if (hasType) {
            val i = args.optInt("type", 0)
            if (i < 1) return errJson("BAD_ARGS", "type 是 browser_state 里的元素编号，从 1 开始，收到 $i")
            val text = args.optString("text", "")
            if (text.isEmpty()) return errJson("BAD_ARGS", "type 要同时给 text（要填进去的内容）")
            // 一次填一整段，别让模型一个字符一个字符地喂——那是十几轮工具往返。
            if (text.length > 2_000) return errJson("BAD_ARGS", "text 最多 2000 字，收到 ${text.length}")
            return Act.Type(i, text)
        }
        val dir = args.optString("scroll", "").trim().lowercase()
        if (dir != "up" && dir != "down") {
            return errJson("BAD_ARGS", "scroll 只认 up / down，收到「${args.optString("scroll")}」")
        }
        return Act.Scroll(dir)
    }

    private fun example() =
        """例如 {"click": 12}、{"type": 7, "text": "账号"}、{"scroll": "down"}"""

    // ------------------------------------------------------------------ 摘要

    /**
     * 摘要超限留前半段并注明——和 web_fetch 的截断口径一样，不能让模型以为看到了全部。
     *
     * **按行截**，不是 `take(N)`：切半的元素行编号看着还是对的，模型照着点就是错的。
     * 扩容到 4 万字 / 300 元素之后更容易顶到上限，这条才真的会踩上。
     */
    fun clipDom(raw: String): String {
        if (raw.length <= DOM_MAX_CHARS) return raw
        val sb = StringBuilder()
        for (line in raw.lineSequence()) {
            if (sb.isEmpty()) {
                // 单行就超限（一段没有换行的长文）：只能切，但仍要注明
                if (line.length > DOM_MAX_CHARS) {
                    sb.append(line.take(DOM_MAX_CHARS))
                    break
                }
            } else if (sb.length + line.length + 1 > DOM_MAX_CHARS) {
                break
            }
            sb.append(line).append('\n')
        }
        val kept = sb.length
        return sb.toString().trimEnd() + "\n…（DOM 摘要共 ${raw.length} 字，这里只给了前 $kept 字）"
    }

    /**
     * 把 state 脚本返回的 JSON 装配成模型读的文本。
     *
     * 元素行原样保留（`[12] button 登录`）——它们既是给人看的，也是 browser_act
     * 的编号依据，中间不能插任何额外格式，否则模型抄编号容易抄错。
     *
     * [scope] 非空表示这次是「定向细读」：只读了页面上某一块。必须写在最前面，
     * 否则模型会把块内的 1 号当成整页的 1 号，去点一个完全不相干的元素。
     */
    fun renderState(
        url: String, title: String, rows: List<String>, total: Int, iframes: Int,
        scope: String = "",
    ): String {
        val sb = StringBuilder()
        sb.append("网址：").append(url).append('\n')
        if (title.isNotEmpty()) sb.append("标题：").append(title).append('\n')
        if (scope.isNotEmpty()) {
            sb.append("范围：只读了「").append(scope).append("」这一块，下面的编号只在这一块里有效")
                .append("（要读整页就不带 selector 重读一次）\n")
        }
        sb.append("可交互元素（编号点一次就作废，每次 browser_state 重新编号）：\n")
        if (rows.isEmpty()) sb.append("（这一屏没有可交互元素：可能是纯展示页、正在加载，或是自绘界面）\n")
        else for (r in rows) sb.append(r).append('\n')
        if (total > rows.size) {
            sb.append("（还有更多元素没列出，共 $total 个；向下 scroll 再看）\n")
        }
        if (iframes > 0) {
            sb.append("（页面含 $iframes 个 iframe，里面的内容读不到；要操作得先 open 那个 iframe 的地址）\n")
        }
        // 按行计算，超上限时也不会把一个元素行切两半——切半的行编号看着还是对的，
        // 模型照着点就是错的
        return clipDom(sb.toString().trimEnd())
    }

    fun errJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()

    // ------------------------------------------------------------------ 页面脚本

    /**
     * 唯一的元素收集表达式。**state 和 act 必须都拼这一段**，编号才同源。
     *
     * 只收「现在这一屏」的：`r.bottom < 0 || r.top > vh` 排掉视口外的。
     * 这不是偷懒——模型看见的元素列表应该等于用户看见的页面，视口外的元素让它
     * scroll 之后再 state 一次。反过来说，全收的话 200 个名额会被一屏看不见的元素
     * 占满，真正要点的按钮反而没编号。
     */
    /**
     * 唯一的元素收集表达式。**state 和 act 必须都拼这一段**，编号才同源。
     *
     * 只收「现在这一屏」的：`r.bottom < 0 || r.top > vh` 排掉视口外的。
     * 这不是偷懒——模型看见的元素列表应该等于用户看见的页面，视口外的元素让它
     * scroll 之后再 state 一次。反过来说，全收的话几百个名额会被一屏看不见的元素
     * 占满，真正要点的按钮反而没编号。
     *
     * [root] 非空时只在这一块子树里收（定向细读）。这时 **不按视口筛**：
     * 用户想读的那一段往往整段在屏幕外，按视口筛就什么也读不到，正好和目的相反。
     * [inView] 由调用方显式传，让 state 和 act 用同一套筛法——两遍筛法不一样，
     * 编号就会错位，模型点 12 落到第 13 个上，而且看不出错。
     */
    fun pickJs(root: String? = null, inView: Boolean = true): String = """
(function(){
  var SEL = ${JSONObject.quote(root ?: "")};
  var ROOT = document;
  if (SEL) {
    try { ROOT = document.querySelector(SEL); } catch (e) { ROOT = null; }
  }
  if (!ROOT) return [];
  var sel = 'a,button,input,select,textarea,h1,h2,h3,[role=button]';
  var all = ROOT.querySelectorAll(sel), out = [], vh = window.innerHeight;
  /* selector 指的本身就是一个可交互元素时，querySelectorAll 查不到它自己 */
  if (SEL && ROOT.matches && ROOT.matches(sel)) out.push(ROOT);
  for (var i = 0; i < all.length && out.length < $MAX_ELEMENTS; i++) {
    var el = all[i], r = el.getBoundingClientRect();
    if (r.width === 0 || r.height === 0) continue;
    if ($inView && (r.bottom < 0 || r.top > vh)) continue;
    var st = window.getComputedStyle(el);
    if (!st || st.visibility === 'hidden' || st.display === 'none') continue;
    out.push(el);
  }
  return out;
})()
""".trimIndent()

    /**
     * browser_state：读 URL / 标题 / 逐行元素摘要。
     *
     * [root] 是「只读这一块」的选择器。**匹配不到要明确报错**，不能返回空摘要——
     * 空摘要看起来像「这块是空的」，模型会以为页面没内容，然后去截图猜。
     */
    fun stateJs(root: String? = null, inView: Boolean = true): String = """
(function(){
  var SEL = ${JSONObject.quote(root ?: "")};
  if (SEL) {
    var R = null;
    try { R = document.querySelector(SEL); } catch (e) {
      return JSON.stringify({ok: false, code: 'BAD_SELECTOR'});
    }
    if (!R) return JSON.stringify({ok: false, code: 'NO_SUCH_ELEMENT'});
  }
  var ELS = ${pickJs(root, inView)};
  var rows = [], vh = window.innerHeight;
  for (var i = 0; i < ELS.length; i++) {
    var el = ELS[i];
    var tag = el.tagName.toLowerCase();
    var raw = el.innerText || el.value || el.getAttribute('placeholder') ||
              el.getAttribute('aria-label') || el.getAttribute('title') || '';
    var t = String(raw).trim().replace(/\s+/g, ' ').slice(0, $ELEMENT_TEXT_MAX);
    var extra = tag === 'input' ? '(' + (el.type || 'text') + ')' : '';
    if (tag === 'select') extra = '(下拉)';
    if (tag === 'textarea') extra = '(多行)';
    /* 编号 = 数组下标 + 1，空文字也占号：跳过的号会让模型点错元素 */
    rows.push('[' + (i + 1) + '] ' + tag + extra + ' ' + (t || '（无文字）'));
  }
  var frames = document.querySelectorAll('iframe').length;
  return JSON.stringify({
    url: location.href,
    title: document.title || '',
    rows: rows,
    total: ELS.length,
    iframes: frames,
    scrollY: Math.round(window.scrollY || 0),
    viewport: Math.round(window.innerHeight || 0)
  });
})()
""".trimIndent()

    /**
     * 点第 [index] 个。
     *
     * `scrollIntoView` 不是可选项：元素在视口边缘时 click 会被浏览器吃掉（半个像素
     * 也算不中），先居中再点是我在真机网页上踩过的坑。
     */
    fun clickJs(index: Int, root: String? = null, inView: Boolean = true): String = """
(function(){
  var ELS = ${pickJs(root, inView)};
  var el = ELS[$index - 1];
  if (!el) return JSON.stringify({ok: false, code: 'NO_ELEMENT', total: ELS.length});
  try { el.scrollIntoView({block: 'center'}); } catch (e) {}
  el.click();
  return JSON.stringify({ok: true, tag: el.tagName.toLowerCase(),
    text: String(el.innerText || el.value || '').trim().replace(/\s+/g, ' ').slice(0, 40)});
})()
""".trimIndent()

    /**
     * 往第 [index] 个输入框写 [text]。
     *
     * 用原型上的 value setter 而不是 `el.value = …`：React/Vue 的受控组件在
     * 自己的 value 属性上挂了 setter，直接赋值会被它记成「值没变」吞掉，
     * 界面上看不到字、提交上去也是空的。原生 setter 绕开它，再补 input/change
     * 事件让框架知道值变了。这条路是在登录页上试出来的。
     *
     * text 用 JSON 转义后嵌进脚本（[JSONObject.quote] 会处理引号、换行、反斜杠、
     * 控制字符）——不做这个的话，密码里一个双引号就能把整段脚本写坏。
     */
    fun typeJs(index: Int, text: String, root: String? = null, inView: Boolean = true): String {
        val quoted = JSONObject.quote(text)
        return """
(function(){
  var ELS = ${pickJs(root, inView)};
  var el = ELS[$index - 1];
  if (!el) return JSON.stringify({ok: false, code: 'NO_ELEMENT', total: ELS.length});
  try { el.scrollIntoView({block: 'center'}); } catch (e) {}
  try { el.focus(); } catch (e) {}
  var proto = (el.tagName === 'TEXTAREA') ? window.HTMLTextAreaElement.prototype
                                          : window.HTMLInputElement.prototype;
  var d = Object.getOwnPropertyDescriptor(proto, 'value');
  if (d && d.set) d.set.call(el, $quoted); else el.value = $quoted;
  try {
    el.dispatchEvent(new Event('input', {bubbles: true}));
    el.dispatchEvent(new Event('change', {bubbles: true}));
  } catch (e) {}
  return JSON.stringify({ok: true, tag: el.tagName.toLowerCase(),
    value: String(el.value || '').slice(0, 40)});
})()
""".trimIndent()
    }

    /**
     * 滚一屏。
     *
     * 先滚页面本身；滚不动说明内容装在一个内部滚动容器里（侧栏、聊天窗、表格区），
     * 退而找「scrollHeight 明显大于 clientHeight、且不是 hidden」的那个最深的容器。
     * 单滚 window 的话，一半的现代页面会「报成功但没动」。
     */
    fun scrollJs(dir: String): String {
        val sign = if (dir == "up") -1 else 1
        return """
(function(){
  var vh = window.innerHeight || 600;
  var d = $sign * Math.round(vh * 0.8);
  var se = document.scrollingElement || document.documentElement;
  var before = (se ? se.scrollTop : 0) + (window.scrollY || 0);
  window.scrollBy(0, d);
  var moved = ((se ? se.scrollTop : 0) + (window.scrollY || 0)) !== before;
  if (!moved) {
    var nodes = document.querySelectorAll('body *'), best = null;
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      if (n.scrollHeight <= n.clientHeight + 20) continue;
      var st = window.getComputedStyle(n);
      if (st.overflowY !== 'auto' && st.overflowY !== 'scroll') continue;
      if (!best || n.clientHeight < best.clientHeight) best = n;
    }
    if (best) {
      var b2 = best.scrollTop;
      best.scrollTop = b2 + d;
      moved = best.scrollTop !== b2;
    }
  }
  return JSON.stringify({
    ok: true,
    moved: moved,
    scrollY: Math.round(window.scrollY || 0),
    viewport: Math.round(vh)
  });
})()
""".trimIndent()
    }
}
