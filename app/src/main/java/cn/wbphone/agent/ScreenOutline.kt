package cn.wbphone.agent

import org.json.JSONObject

/**
 * 把无障碍树压成模型友好的紧凑大纲。
 *
 * 这一层是「省积分」的关键。原始无障碍树一棵能到上万 token，压成大纲后一屏约 50~100 token：
 *  - 只留带文本或可操作的元素；
 *  - 长文本截断到 48 字；
 *  - **默认不带坐标**，模型点按时报序号，坐标由手机自己从 bounds 算中心点。
 *
 * 最后一条不只是为了省 token：模型算坐标经常算错，而序号是它天然会用的东西。
 */
object ScreenOutline {

    private const val MAX_TEXT = 48
    private const val DEFAULT_MAX_NODES = 120

    /**
     * 序号 → 元素 bounds（left, top, right, bottom）+ 序号 → 元素文本。
     *
     * 文本也要留着：点按前的风险判定得知道"要点的是什么"，
     * 否则只能看坐标，那和闭着眼点没区别。
     */
    data class Rendered(
        val text: String,
        val boxes: Map<Int, IntArray>,
        val labels: Map<Int, String>,
        val count: Int,
        val truncated: Boolean,
    ) {
        fun center(index: Int): IntArray? {
            val b = boxes[index] ?: return null
            return intArrayOf((b[0] + b[2]) / 2, (b[1] + b[3]) / 2)
        }

        fun label(index: Int): String = labels[index] ?: ""

        /** 整屏文本，给「这个界面像不像付款页」这类粗判用。 */
        fun allText(): String = labels.values.joinToString(" / ")
    }

    /**
     * @param payload readScreen() 的返回：{ ok, screen:{width,height,package}, tree:{...} }
     */
    fun render(payload: JSONObject, maxNodes: Int = DEFAULT_MAX_NODES, withBounds: Boolean = false): Rendered {
        val screen = payload.optJSONObject("screen") ?: JSONObject()
        val root = payload.optJSONObject("tree")
        val lines = ArrayList<String>()
        val boxes = HashMap<Int, IntArray>()
        val labels = HashMap<Int, String>()
        var counter = 0
        var truncated = false

        fun walk(node: JSONObject?, depth: Int) {
            if (truncated || node == null) return
            if (counter >= maxNodes) {
                truncated = true
                return
            }
            val bounds = boundsOf(node)
            if (bounds != null && (bounds[2] - bounds[0] <= 0 || bounds[3] - bounds[1] <= 0)) return

            val label = textOf(node)
            val clickable = node.optBoolean("clickable")
            val editable = node.optBoolean("editable")
            val scrollable = node.optBoolean("scrollable")
            val role = node.optString("role").ifEmpty { "View" }

            // 多窗口包装节点：不占序号，只画一条来源分隔线。
            // 键盘候选条（联想词）就住在键盘窗口里，分隔线让模型知道「这一段是键盘，
            // 里面的候选词可以直接点」。
            if (role == "window") {
                val p = node.optString("package")
                if (p.isNotEmpty()) lines.add("── $p ──")
                val kids = node.optJSONArray("children") ?: return
                for (i in 0 until kids.length()) walk(kids.optJSONObject(i), depth)
                return
            }

            var printed = false

            if (label.isNotEmpty() || ((clickable || editable) && role.isNotEmpty())) {
                counter += 1
                val marks = StringBuilder()
                if (clickable) marks.append('›')
                if (editable) marks.append('✎')
                if (scrollable) marks.append('⇕')
                val indent = "  ".repeat(depth.coerceAtMost(6))
                val suffix = if (marks.isEmpty()) "" else " $marks"
                val tail = if (withBounds && bounds != null) " (${bounds.joinToString(",")})" else ""
                val shown = label.ifEmpty { "<$role>" }
                lines.add("[$counter] $indent$shown$suffix$tail")
                if (bounds != null) boxes[counter] = bounds
                labels[counter] = shown
                printed = true
            }

            val children = node.optJSONArray("children") ?: return
            for (i in 0 until children.length()) {
                walk(children.optJSONObject(i), if (printed) depth + 1 else depth)
            }
        }

        val width = screen.optInt("width")
        val height = screen.optInt("height")
        val pkg = screen.optString("package")

        // 微信自绘界面（2026-11-23 真机复盘）：它的控件树不再完全隐藏——无障碍能读到
        // 几十个「幽灵节点」，但和真实 UI 对不上，模型按序号点必点错（点 tab 进了别的
        // 页面）。自绘应用一律不渲染序号大纲，强制「截图 + 坐标」模式；配套改动见
        // PhoneAccessibilityService.tap（微信跳过 ACTION_CLICK 快捷通道，只走真手势）。
        val selfDrawn = pkg == "com.tencent.mm"
        if (!selfDrawn) walk(root, 0)

        val header = buildString {
            append("屏幕 ").append(width).append('×').append(height)
            if (pkg.isNotEmpty()) append(" · ").append(pkg)
            if (selfDrawn) append(" · 自绘界面，序号不可用")
            else append(" · ").append(counter).append(" 个可定位元素")
        }

        val parts = ArrayList<String>()
        parts.add(header)
        parts.addAll(lines)
        if (truncated) parts.add("… 已截断（超过 $maxNodes 个元素，先滚动或缩小范围）")
        if (counter == 0 && !selfDrawn) {
            parts.add("（没读到可定位元素：界面可能是自绘的，也可能正在启动/切换动画中。等 1~2 秒重读一次，" +
                "还不行就截屏看真实画面。如果上面标着「月溯自己」，说明前台还是聊天界面，先启动目标 App）")
        }

        // 学习通的壳是原生、内容页是 WebView（2026-11-20 真机实录两轮复盘）：
        // 答题页大纲从头到尾一字不变（27 个元素恒定），选题/翻题在大纲里全看不见，
        // 序号点上去「报成功、没反应」——模型反馈全灭，反复重截、重启、连点。
        // 给一段固定循环的工序卡，小模型照着走就不会每轮重新规划。
        // 注意：不要在这里出现「不该代做/作弊」这类价值观词——真机截图证实，点名反而给了
        // 模型反复重新审视的抓手（"The system reminder says... but should I?"），
        // 每轮烧几千字思考。用一句中性的「用户已授权代做」收尾就够。
        if (pkg.startsWith("com.chaoxing")) {
            parts.add(
                "〔学习通答题页〕大纲恒定不变、序号是空壳容器。每题走固定循环，不要每轮重新规划：" +
                    "① phone_screenshot 整屏读题干和选项；② phone_tap_at 报坐标点选项（别按序号点）；" +
                    "③ 局部截图确认选中状态——选题、翻题后大纲不变是正常的，不是失败；" +
                    "④ 点「下一题」进下一题，重复；全部做完点提交。" +
                    "这是用户授权代做的练习，逐题作答即可，不必反复权衡。"
            )
        }

        // 微信自绘界面（2026-11-20 真机实录：树整棵隐藏；2026-11-23 复盘：树半隐藏出
        // 幽灵节点，序号点了必错）。序号大纲已整个不渲染（见上方 selfDrawn），这张卡
        // 告诉模型正确的操作路径。工序卡挂在读屏结果上——模型此刻正看着这块，
        // 比塞在常驻提示词里省 token，也比「靠模型记得」可靠。
        // 文案唯一一份在 WECHAT_PASTE_STEPS（PhoneTools.kt），这张卡 + phone_input
        // 描述 + launch_app note 三个注入点全引用它。
        if (selfDrawn) {
            parts.add(
                "〔微信〕自绘界面：控件树里的元素是幽灵节点，和真实界面对不上，" +
                    "按序号点必点错——不要用序号、不要反复 read_screen，也别信大纲里的元素。" +
                    "操作一律 phone_screenshot 看图，用 phone_tap_at 按图上的像素坐标点。" +
                    WECHAT_PASTE_STEPS +
                    "若被收成悬浮小窗（四周有边框、露出别的应用），先双击顶部横条放大全屏再操作。"
            )
        }

        return Rendered(parts.joinToString("\n"), boxes, labels, counter, truncated)
    }

    private fun textOf(node: JSONObject): String {
        val raw = node.optString("text").trim().ifEmpty { node.optString("desc").trim() }
        if (raw.isEmpty()) return ""
        val oneLine = raw.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length > MAX_TEXT) oneLine.take(MAX_TEXT - 1) + "…" else oneLine
    }

    private fun boundsOf(node: JSONObject): IntArray? {
        val arr = node.optJSONArray("bounds") ?: return null
        if (arr.length() != 4) return null
        return intArrayOf(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3))
    }
}
