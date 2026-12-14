package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * PPTX 生成器（纯 JVM，不引 Android API——这样能在 tools/test_agent.py 里跑真断言）。
 *
 * 为什么手写 OOXML 而不引依赖：工程零依赖是铁律，PPTX 本质是个 zip + 一组 XML。
 * 2026-11 改版：从「一种长相（雾蓝封面 + 内容页）」升级为「主题 + 版式」两层——
 * 主题管整套 PPT 长什么样（6 套内置，颜色/字体/卡片全配套），版式管每页怎么排
 * （14 种，按内容类型分：数字/对比/引用/图表/时间线/流程各有专排）。
 *
 * 两条不可破的约定：
 * 1. 老调用不坏：write(out, slides) 签名还在；只传 {title, bullets} 的旧稿，
 *    第 1 页仍是雾蓝封面、其余仍是内容页，连色值都一字不差（AgentHarness 有逐字节断言）。
 * 2. 第一段当标题：OfficeText.pptxToMarkdown 按「XML 里第一段文字 = 标题」抽正文，
 *    所以每个版式的标题框必须是 spTree 里第一个带文字的形状（背景色块不算，它没有文字）。
 *    视觉位置靠坐标排，跟 XML 先后无关——kicker 想画在标题上方，调 y 而不是调顺序。
 *
 * 教训（改版时真踩过）：Kotlin 块注释会嵌套，注释里别出现「路径加星号」的写法，
 * 那个星斜杠会把整个文件注释闭合掉。写「ppt/media 目录」这种就好。
 */
object PptxWriter {

    /** 16:9 幻灯片尺寸（EMU）。1 英寸 = 914400 EMU；13.333 × 7.5 英寸。 */
    private const val SLIDE_W = 12192000
    private const val SLIDE_H = 6858000

    /** 单页要点上限。超出会被截断并明说——模型需要知道「你看的不是全部」。 */
    const val MAX_BULLETS = 12

    /** 页数上限。30 页够一次汇报；再长该拆文件了。 */
    const val MAX_SLIDES = 30
    const val MAX_STATS = 4
    const val MAX_TABLE_ROWS = 12
    const val MAX_TABLE_COLS = 6
    const val MAX_TIMELINE = 5
    const val MAX_STEPS = 4
    const val MAX_AGENDA = 8

    private const val MAX_IMG_BYTES = 8_000_000

    // 常用几何：1 英寸边距，内容区从 914400 到 SLIDE_W-914400
    private const val MX = 914400
    private const val CW = SLIDE_W - 2 * MX
    private const val GAP = 274320

    // ------------------------------------------------------------------ 主题

    /**
     * 一套主题 = 一组配套色 + 一对字体。不是「换个强调色」：封面底、副标题色、
     * 卡片底、卡片边框全在里面——「看着高级」的来源就是这些配套色的一致性。
     */
    data class PptxTheme(
        val id: String,
        val label: String,
        /** 中文别名：模型可能传「墨金」「深绿」，认得出就不该报错。 */
        val aliases: List<String>,
        val coverBg: String,      // 封面/章节/结束页的满版底
        val coverSub: String,     // 满版底上的副标题字色
        val accent: String,       // 强调色：竖条、项目符号、表头、大数字
        val accent2: String,      // 强调色 2：compare 右卡、引用大引号
        val titleInk: String,     // 内容页标题
        val bodyInk: String,      // 正文
        val mutedInk: String,     // 灰色小字（说明行、图注、caption）
        val footInk: String,      // 页脚与页码
        val footLine: String,     // 页脚细线、分隔线
        val cardBg: String,       // 圆角卡片底
        val cardBorder: String,   // 圆角卡片描边
        val latinFont: String,    // 西文字体
        val cjkFont: String,      // 中文字体
    )

    /** 色值总表见设计文档附录；mist 的每个值都和改版前一字不差（兼容断言盯着）。 */
    val THEMES = listOf(
        PptxTheme("mist", "雾蓝", listOf("mist", "雾蓝", "默认", "blue", "雾蓝主题"),
            "14395B", "C9D9F2", "4B67B4", "3D569D", "14395B", "1F2933", "5B6472",
            "8A94A6", "DCE4F2", "F2F5FB", "DCE4F2", "Calibri Light", "微软雅黑"),
        PptxTheme("ink", "墨金", listOf("ink", "墨金", "金色", "黑金"),
            "14161A", "D8C49A", "C9A86A", "8C6D2F", "14161A", "1F2933", "5B6472",
            "8A8478", "E8E2D5", "F9F7F2", "E8E2D5", "Georgia", "宋体"),
        PptxTheme("forest", "森绿", listOf("forest", "森绿", "绿色"),
            "0F2E22", "BFE3D0", "1B7A4D", "14663F", "0F2E22", "1F2933", "5B6472",
            "5B6472", "D5E8DC", "EFF7F1", "D5E8DC", "Calibri Light", "微软雅黑"),
        PptxTheme("warm", "暖阳", listOf("warm", "暖阳", "暖色", "橙色", "食品"),
            "7A2E1D", "F3D9C8", "C2410C", "9A3412", "431407", "292524", "6B625E",
            "6B625E", "F0E2D8", "FDF6F0", "F0E2D8", "Calibri Light", "微软雅黑"),
        PptxTheme("minimal", "极简灰", listOf("minimal", "极简", "极简灰", "黑白", "灰"),
            "111111", "D4D4D4", "111111", "525252", "111111", "262626", "737373",
            "737373", "E5E5E5", "F5F5F5", "E5E5E5", "Calibri Light", "微软雅黑"),
        PptxTheme("berry", "梅紫", listOf("berry", "梅紫", "紫色", "紫"),
            "3B1F3F", "E8C8D8", "8B2E5A", "6B2144", "3B1F3F", "1F2933", "5B6472",
            "5B6472", "EAD9E2", "FBF2F7", "EAD9E2", "Calibri Light", "微软雅黑"),
    )

    val DEFAULT_THEME = THEMES[0]

    /**
     * 按 id / 中文别名找主题；传错、传空一律回落默认雾蓝，不报错。
     * 为什么不报错：颜色是口味问题，猜错方向的代价是「换个颜色重来一次」，
     * 比中断生成轻得多——这和 layout 不一样，layout 错了整页都是错的，要报错。
     */
    fun themeById(id: String?): PptxTheme {
        val k = id?.trim()?.lowercase() ?: return DEFAULT_THEME
        if (k.isEmpty()) return DEFAULT_THEME
        return THEMES.firstOrNull { it.id == k || it.aliases.any { a -> a.equals(k, true) } }
            ?: DEFAULT_THEME
    }

    // ------------------------------------------------------------------ 入口

    /** 老签名：不改也能跑，默认雾蓝。 */
    fun write(out: File, slides: JSONArray): String = write(out, slides, null, null)

    fun write(out: File, slides: JSONArray, themeId: String?): String =
        write(out, slides, themeId, null)

    /**
     * 全量入口。[themeId] 是整套主题（slides[i].theme 可单页覆盖，但技能会劝模型别这么做）；
     * [baseDir] 是工作台沙箱根目录，image 版式从这里解析图片（越界一律拒绝）。
     */
    fun write(out: File, slides: JSONArray, themeId: String?, baseDir: File?): String {
        val n = slides.length()
        if (n == 0) {
            return err("EMPTY", "slides 不能为空。至少给一页 {title, bullets}")
        }
        if (n > MAX_SLIDES) {
            return err("TOO_MANY", "页数上限 $MAX_SLIDES，收到 $n 页。拆成两个文件")
        }
        val base = themeById(themeId)
        val warn = ArrayList<String>()

        // 先收图片再拼 XML（DocxWriter 的老路子）：哪页有图、图合不合法，扫完才知道。
        // 校验不过直接整体报错——绝不出「半份带烂图的 PPT」。
        class Prep(val s: JSONObject?, val layout: String, val t: PptxTheme, val img: Img?)
        val preps = ArrayList<Prep>(n)
        val media = LinkedHashMap<String, ByteArray>()   // zip 内文件名（ppt/media/imageN.png）→ 字节
        for (i in 0 until n) {
            val s = slides.optJSONObject(i)
            val t = if (s != null && s.has("theme")) themeById(s.optString("theme")) else base
            val (layout, layoutErr) = resolveLayout(s, i)
            if (layoutErr != null) return err("BAD_LAYOUT", layoutErr)
            var img: Img? = null
            if (layout == "image" || layout == "image-full") {
                val p = s?.optString("image").orEmpty().trim()
                if (p.isNotEmpty()) {
                    val idx = media.size + 1
                    val (got, e) = loadImg(p, baseDir, idx)
                    if (e != null) return e
                    img = got!!
                    media["ppt/media/image$idx.${img.ext}"] = img.bytes
                    img.rid = "rIdImg$idx"
                    img.zipName = "ppt/media/image$idx.${img.ext}"
                } else if (layout == "image-full") {
                    return err("BAD_ARGS", "image-full 版式必须给 image（工作台里的图片路径），" +
                        "它整页都是图，没图就什么都没有")
                }
            }
            preps.add(Prep(s, layout, t, img))
        }

        val entries = LinkedHashMap<String, Any>()
        entries["[Content_Types].xml"] = contentTypes(n, media.keys)
        entries["_rels/.rels"] = rootRels()
        entries["ppt/presentation.xml"] = presentation(n)
        entries["ppt/_rels/presentation.xml.rels"] = presentationRels(n)
        entries["ppt/slideMasters/slideMaster1.xml"] = master()
        entries["ppt/slideMasters/_rels/slideMaster1.xml.rels"] = masterRels()
        entries["ppt/slideLayouts/slideLayout1.xml"] = layout()
        entries["ppt/slideLayouts/_rels/slideLayout1.xml.rels"] = layoutRels()
        entries["ppt/theme/theme1.xml"] = themeXml(base)
        for (i in 0 until n) {
            val p = preps[i]
            entries["ppt/slides/slide${i + 1}.xml"] = slide(p.s, p.layout, p.t, i, n, p.img, warn)
            entries["ppt/slides/_rels/slide${i + 1}.xml.rels"] = slideRels(p.img?.rid, p.img?.zipName)
        }
        for ((name, bytes) in media) entries[name] = bytes

        try {
            out.parentFile?.mkdirs()
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                for ((name, content) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    when (content) {
                        is String -> zip.write(content.toByteArray(Charsets.UTF_8))
                        is ByteArray -> zip.write(content)
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: Exception) {
            return err("WRITE_FAILED", "写文件失败：${e.message}")
        }

        val layouts = preps.map { it.layout }
        val note = buildString {
            append("主题").append(base.label).append("、共 ").append(n).append(" 页、版式 ")
                .append(layouts.joinToString(" / "))
            append("。文字与表格均可编辑；图表页先用 chart_write 出 PNG 再用 image 版式插")
            if (warn.isNotEmpty()) append("。注意：").append(warn.joinToString("；"))
        }
        return JSONObject()
            .put("ok", true)
            .put("path", out.name)
            .put("slides", n)
            .put("bytes", out.length())
            .put("theme", base.label)
            .put("layouts", JSONArray(layouts))
            .put("note", note)
            .toString()
    }

    // ------------------------------------------------------------------ 版式判定

    private val LAYOUTS = setOf(
        "cover", "section", "content", "stats", "two-col", "quote", "table", "image",
        "image-full", "timeline", "process", "compare", "agenda", "closing",
    )

    /** 显式 layout 优先于推断；推断靠字段（有时间线就是时间线，别拿内容页硬凑）。 */
    private fun inferLayout(s: JSONObject?): String? {
        if (s == null) return null
        return when {
            hasArr(s, "timeline") -> "timeline"
            hasArr(s, "steps") -> "process"
            hasArr(s, "stats") -> "stats"
            s.optJSONObject("table") != null -> "table"
            hasArr(s, "columns") -> "two-col"
            s.optString("quote").trim().isNotEmpty() -> "quote"
            s.optString("image").trim().isNotEmpty() -> "image"
            else -> null
        }
    }

    private fun hasArr(s: JSONObject, k: String): Boolean {
        val a = s.optJSONArray(k) ?: return false
        return a.length() > 0
    }

    /** 返回 (layout, 错误)。layout 为 null 时错误一定非空——显式写错 layout 要报错而不是猜。 */
    private fun resolveLayout(s: JSONObject?, index: Int): Pair<String, String?> {
        val ex = s?.optString("layout").orEmpty().trim().lowercase()
        return when {
            ex.isEmpty() -> Pair(inferLayout(s) ?: if (index == 0) "cover" else "content", null)
            ex in LAYOUTS -> Pair(ex, null)
            else -> Pair("", "layout 只认 cover / section / content / stats / two-col / " +
                "quote / table / image / image-full / timeline / process / compare / agenda / " +
                "closing（收到：$ex）。不写就按内容自动推断")
        }
    }

    // ------------------------------------------------------------------ 图片

    private class Img(val bytes: ByteArray, val pw: Int, val ph: Int, val ext: String) {
        var rid: String = ""
        var zipName: String = ""
    }

    /** 照搬 DocxWriter 的五连检查：越界 / 不存在 / 太大 / 没基准 / 格式不对，错误码保持一致。 */
    private fun loadImg(imgPath: String, baseDir: File?, idx: Int): Pair<Img?, String?> {
        if (baseDir == null) {
            return null to err("NO_BASE", "image 版式需要工作台（找不到图片解析基准目录）")
        }
        val f = runCatching { File(baseDir, imgPath).canonicalFile }.getOrNull()
        val rootPath = baseDir.canonicalFile.path
        if (f == null || (f.path != rootPath && !f.path.startsWith(rootPath + File.separator))) {
            return null to err("IMG_OUTSIDE", "图片路径越界：$imgPath。只能引用工作台目录内的图片")
        }
        if (!f.isFile) {
            return null to err("IMG_MISSING", "图片不存在：$imgPath。先有图再插（chart_write / text_shot 出的图都在工作台里）")
        }
        val bytes = runCatching { f.readBytes() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            return null to err("IMG_MISSING", "图片读不出来：$imgPath")
        }
        if (bytes.size > MAX_IMG_BYTES) {
            return null to err("IMG_TOO_BIG", "图片超过 ${MAX_IMG_BYTES / 1_000_000}MB：$imgPath。压一压或换小图")
        }
        val dim = imageSize(bytes)
            ?: return null to err("IMG_FORMAT", "认不出图片格式（只支持 PNG / JPEG）：$imgPath")
        return Img(bytes, dim[0].coerceAtLeast(1), dim[1].coerceAtLeast(1),
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) "jpg" else "png") to null
    }

    /** 等比缩进框（contain）：图完整显示，居中，可能留白。普通图文页用它。 */
    private fun fitEmu(img: Img, bx: Int, by: Int, bw: Int, bh: Int): IntArray {
        val scale = minOf(bw.toDouble() / img.pw, bh.toDouble() / img.ph)
        val cx = (img.pw * scale).toInt().coerceAtLeast(1)
        val cy = (img.ph * scale).toInt().coerceAtLeast(1)
        return intArrayOf(bx + (bw - cx) / 2, by + (bh - cy) / 2, cx, cy)
    }

    /** 裁边铺满（cover）：图按比例裁掉超出部分，不留白边。全幅图用它（srcRect）。 */
    private fun coverCrop(img: Img, fw: Int, fh: Int): String {
        val frameAr = fw.toDouble() / fh
        val imgAr = img.pw.toDouble() / img.ph
        return if (imgAr > frameAr) {
            val cut = (((1 - frameAr / imgAr) / 2) * 100000).toInt()
            "<a:srcRect l=\"$cut\" r=\"$cut\"/>"
        } else if (imgAr < frameAr) {
            val cut = (((1 - imgAr / frameAr) / 2) * 100000).toInt()
            "<a:srcRect t=\"$cut\" b=\"$cut\"/>"
        } else ""
    }

    private fun pic(img: Img, id: Int, x: Int, y: Int, cx: Int, cy: Int, srcRect: String = ""): String =
        "<p:pic><p:nvPicPr><p:cNvPr id=\"$id\" name=\"Picture$id\"/>" +
            "<p:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>" +
            "<p:blipFill><a:blip r:embed=\"${img.rid}\"/>$srcRect" +
            "<a:stretch><a:fillRect/></a:stretch></p:blipFill>" +
            "<p:spPr><a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>"

    /** PNG 读 IHDR、JPEG 扫 SOFn——和 DocxWriter 同一份手写解析，不引库。 */
    private fun imageSize(bytes: ByteArray): IntArray? {
        if (bytes.size < 24) return null
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return intArrayOf(be32(bytes, 16), be32(bytes, 20))
        }
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < bytes.size) {
                if (bytes[i] != 0xFF.toByte()) { i++; continue }
                val m = bytes[i + 1].toInt() and 0xFF
                if (m == 0xD8 || m == 0x01 || (m in 0xD0..0xD7)) { i += 2; continue }
                if (m == 0xD9) break
                val len = be16(bytes, i + 2)
                if (m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) {
                    return intArrayOf(be16(bytes, i + 7), be16(bytes, i + 5))
                }
                i += 2 + len
            }
        }
        return null
    }

    private fun be32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun be16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    // ------------------------------------------------------------------ 小工具

    private fun esc(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /** 一段文字（run）。字号颜色加粗斜体都在这。 */
    private fun run(text: String, sz: Int, color: String, b: Boolean = false, i: Boolean = false): String =
        "<a:r><a:rPr lang=\"zh-CN\" sz=\"$sz\"" +
            (if (b) " b=\"1\"" else "") + (if (i) " i=\"1\"" else "") + ">" +
            "<a:solidFill><a:srgbClr val=\"$color\"/></a:solidFill></a:rPr>" +
            "<a:t>" + esc(text) + "</a:t></a:r>"

    /** 一个段落。algn 对齐；带 bulletColor 就是项目符号行。 */
    private fun para(runs: String, algn: String? = null, bulletColor: String? = null, spcBef: Int = 0): String {
        val attrs = StringBuilder()
        if (algn != null) attrs.append(" algn=\"$algn\"")
        if (bulletColor != null) attrs.append(" marL=\"292100\" indent=\"-292100\"")
        val inner = StringBuilder()
        if (spcBef > 0) inner.append("<a:spcBef><a:spcPts val=\"$spcBef\"/></a:spcBef>")
        if (bulletColor != null) {
            inner.append("<a:buClr><a:srgbClr val=\"$bulletColor\"/></a:buClr><a:buChar char=\"•\"/>")
        }
        val pPr = if (attrs.isNotEmpty() || inner.isNotEmpty()) "<a:pPr$attrs>$inner</a:pPr>" else ""
        return "<a:p>$pPr$runs</a:p>"
    }

    /**
     * 通用形状：矩形 / 圆角矩形 / 椭圆，可选填充、描边、圆角度、内部文字。
     * 统一成一个函数是因为 14 个版式里「画个底 + 描个边 + 塞几个字」的组合太多了，
     * 每个版式自己拼一遍 XML 迟早写歪一个引号。
     */
    private fun shape(
        id: Int, x: Int, y: Int, cx: Int, cy: Int,
        prst: String = "rect",
        fill: String? = null,
        stroke: String? = null,
        strokeWidth: Int = 12700,
        adj: Int? = null,
        fillAlpha: Int? = null,
        text: String = "",
        anchor: String? = null,
    ): String {
        val geom = when {
            prst == "roundRect" && adj != null ->
                "<a:prstGeom prst=\"roundRect\"><a:avLst><a:gd name=\"adj\" fmla=\"val $adj\"/></a:avLst></a:prstGeom>"
            else -> "<a:prstGeom prst=\"$prst\"><a:avLst/></a:prstGeom>"
        }
        val f = when {
            fill == null -> "<a:noFill/>"
            fillAlpha != null ->
                "<a:solidFill><a:srgbClr val=\"$fill\"><a:alpha val=\"$fillAlpha\"/></a:srgbClr></a:solidFill>"
            else -> "<a:solidFill><a:srgbClr val=\"$fill\"/></a:solidFill>"
        }
        val ln = if (stroke == null) "<a:ln><a:noFill/></a:ln>"
        else "<a:ln w=\"$strokeWidth\"><a:solidFill><a:srgbClr val=\"$stroke\"/></a:solidFill></a:ln>"
        val body = if (text.isEmpty()) "<a:p><a:endParaRPr lang=\"zh-CN\"/></a:p>" else text
        val anchorAttr = if (anchor != null) " anchor=\"$anchor\"" else ""
        return "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"Shape$id\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            geom + f + ln + "</p:spPr>" +
            "<p:txBody><a:bodyPr$anchorAttr/><a:lstStyle/>$body</p:txBody></p:sp>"
    }

    /** 文本框（透明底）。align 由段落自己带。 */
    private fun txBox(id: Int, name: String, x: Int, y: Int, cx: Int, cy: Int, body: String): String =
        "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"$name\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>" +
            "<p:txBody><a:bodyPr wrap=\"square\"/><a:lstStyle/>$body</p:txBody></p:sp>"

    /** bullets 数组解析：元素可以是字符串，也可以是 {text, sub}（主条讲结论、小字讲依据）。 */
    private fun bulletItems(s: JSONObject?): List<Pair<String, String?>> {
        val out = ArrayList<Pair<String, String?>>()
        if (s == null) return out
        val arr = s.optJSONArray("bullets")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o != null) {
                    val t = o.optString("text").trim()
                    if (t.isNotEmpty()) out.add(t to o.optString("sub").trim().ifEmpty { null })
                } else {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) out.add(t to null)
                }
            }
        } else {
            // 模型偶尔把 bullets 写成整句字符串——收下，别让它整页空白
            val t = s.optString("bullets").trim()
            if (t.isNotEmpty()) out.add(t to null)
        }
        return out
    }

    /** 项目符号行 + 灰色小字说明行。 */
    private fun bulletsXml(
        s: JSONObject?, t: PptxTheme, warn: MutableList<String>,
        sz: Int = 2000, spcBef: Int = 1400,
    ): String {
        val items = bulletItems(s)
        val sb = StringBuilder()
        var shown = 0
        for ((text, sub) in items) {
            if (shown >= MAX_BULLETS) break
            sb.append(para(run(text, sz, t.bodyInk), bulletColor = t.accent, spcBef = spcBef))
            if (sub != null) sb.append(para(run(sub, 1200, t.mutedInk), spcBef = 200))
            shown++
        }
        if (items.size > MAX_BULLETS) {
            warn.add("要点超 $MAX_BULLETS 条已截断（收到 ${items.size} 条）")
        }
        if (shown == 0) sb.append("<a:p><a:endParaRPr lang=\"zh-CN\"/></a:p>")
        return sb.toString()
    }

    /**
     * 眉题 + 标题 + 副标题。注意：标题框必须第一个输出（pptxToMarkdown 的
     * 「第一段 = 标题」约定），kicker 想显示在标题上方靠 y 坐标，不靠顺序。
     */
    private fun header(s: JSONObject?, t: PptxTheme): String {
        val title = s?.optString("title").orEmpty().trim()
        val kicker = s?.optString("kicker").orEmpty().trim()
        val subtitle = s?.optString("subtitle").orEmpty().trim()
        val sb = StringBuilder()
        sb.append(txBox(3, "Title", 1143000, 628650, SLIDE_W - 2057400, 900000,
            para(run(title.ifEmpty { "（无标题）" }, 2800, t.titleInk, b = true))))
        if (kicker.isNotEmpty()) {
            sb.append(txBox(20, "Kicker", 1143000, 300000, SLIDE_W - 2057400, 280000,
                para(run(kicker, 1100, t.accent, b = true))))
        }
        if (subtitle.isNotEmpty()) {
            sb.append(txBox(21, "Subtitle", 1143000, 1560000, SLIDE_W - 2057400, 320000,
                para(run(subtitle, 1300, t.mutedInk))))
        }
        return sb.toString()
    }

    /** 有没有副标题：有的话正文往下让一截。 */
    private fun bodyY(s: JSONObject?): Int =
        if (s?.optString("subtitle").orEmpty().trim().isNotEmpty()) 2300000 else 1900000

    /** 页脚细线 + 左侧来源小字 + 右侧页码。页码格式「i / total」是 OfficeText 的过滤约定，别改。 */
    private fun footer(id0: Int, index: Int, total: Int, t: PptxTheme, custom: String?): String {
        val line = shape(id0, MX, SLIDE_H - 460000, SLIDE_W - 1828800, 12700, fill = t.footLine)
        val left = if (custom.orEmpty().isNotEmpty()) {
            txBox(id0 + 1, "Footer", MX, SLIDE_H - 430000, 6500000, 300000,
                para(run(custom!!.trim(), 1000, t.footInk)))
        } else ""
        val page = txBox(id0 + 2, "PageNo", SLIDE_W - 1600000, SLIDE_H - 480000, 900000, 300000,
            para(run("${index + 1} / $total", 1100, t.footInk), algn = "r"))
        return line + left + page
    }

    // ------------------------------------------------------------------ 14 个版式

    private fun slide(
        s: JSONObject?, layout: String, t: PptxTheme, index: Int, total: Int,
        img: Img?, warn: MutableList<String>,
    ): String {
        val inner = when (layout) {
            "cover" -> cover(s, t)
            "section" -> section(s, t)
            "content" -> content(s, t, index, total, warn)
            "stats" -> stats(s, t, index, total, warn)
            "two-col" -> twoCol(s, t, index, total, warn)
            "quote" -> quote(s, t, index, total)
            "table" -> table(s, t, index, total, warn)
            "image" -> image(s, t, index, total, img, warn)
            "image-full" -> imageFull(s, t, img!!)
            "timeline" -> timeline(s, t, index, total, warn)
            "process" -> process(s, t, index, total, warn)
            "compare" -> compare(s, t, index, total, warn)
            "agenda" -> agenda(s, t, index, total, warn)
            "closing" -> closing(s, t)
            else -> content(s, t, index, total, warn)
        }
        val picNs = if (img != null) " xmlns:pic=\"http://schemas.openxmlformats.org/presentationml/2006/main\"" else ""
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"$picNs><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>""" +
            inner + "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
    }

    /** 封面：满版主题底 + 居中大标题 + 副标题行 + 底部品牌色条。 */
    private fun cover(s: JSONObject?, t: PptxTheme): String {
        val title = s?.optString("title").orEmpty().trim().ifEmpty { "（无标题）" }
        val kicker = s?.optString("kicker").orEmpty().trim()
        val subs = ArrayList<String>()
        for ((text, _) in bulletItems(s)) {
            subs.add(text)
            if (subs.size >= 4) break
        }
        val sb = StringBuilder()
        sb.append(shape(2, 0, 0, SLIDE_W, SLIDE_H, fill = t.coverBg))
        if (kicker.isNotEmpty()) {
            sb.append(txBox(10, "CoverKicker", 1371600, 1650000, SLIDE_W - 2743200, 320000,
                para(run(kicker, 1400, t.coverSub), algn = "ctr")))
        }
        // 44pt 白字居中是老断言逐字盯着的（doc_pptx_cover_white_title），别动
        sb.append(txBox(3, "CoverTitle", 914400, 2200000, SLIDE_W - 1828800, 1600000,
            para(run(title, 4400, "FFFFFF", b = true), algn = "ctr")))
        val subBody = if (subs.isEmpty()) "<a:p><a:endParaRPr lang=\"zh-CN\"/></a:p>"
        else subs.joinToString("") { para(run(it, 1600, t.coverSub), algn = "ctr") }
        sb.append(txBox(4, "CoverSub", 1371600, 3900000, SLIDE_W - 2743200, 1600000, subBody))
        sb.append(shape(5, 0, SLIDE_H - 91440, SLIDE_W, 91440, fill = t.accent))
        return sb.toString()
    }

    /** 章节页：满版底 + 左侧竖条 + 大标题，给段与段之间喘口气。 */
    private fun section(s: JSONObject?, t: PptxTheme): String {
        val title = s?.optString("title").orEmpty().trim().ifEmpty { "（无标题）" }
        val sub = s?.optString("subtitle").orEmpty().trim()
        val sb = StringBuilder()
        sb.append(shape(2, 0, 0, SLIDE_W, SLIDE_H, fill = t.coverBg))
        sb.append(shape(3, MX, 2400000, 91440, 1500000, fill = t.accent))
        sb.append(txBox(4, "SectionTitle", 1200000, 2450000, SLIDE_W - 2286000, 1200000,
            para(run(title, 3600, "FFFFFF", b = true))))
        if (sub.isNotEmpty()) {
            sb.append(txBox(5, "SectionSub", 1200000, 3700000, SLIDE_W - 2286000, 500000,
                para(run(sub, 1600, t.coverSub))))
        }
        val k = s?.optString("kicker").orEmpty().trim()
        if (k.isNotEmpty()) {
            sb.append(txBox(6, "SectionKicker", 1200000, 1900000, SLIDE_W - 2286000, 320000,
                para(run(k, 1200, t.coverSub))))
        }
        return sb.toString()
    }

    /** 内容页：品牌色竖条 + 标题 + 彩色项目符号 + 页脚细线 + 页码。老稿子默认落在这里。 */
    private fun content(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val sb = StringBuilder()
        sb.append(header(s, t))
        sb.append(shape(2, MX, 700000, 91440, 740000, fill = t.accent))
        val by = bodyY(s)
        sb.append(txBox(4, "Content", 1000000, by, SLIDE_W - 2000000, SLIDE_H - by - 900000,
            bulletsXml(s, t, warn)))
        sb.append(footer(5, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 统计卡：1 个放大成大数字页；2–4 个并排圆角卡。数字值得单独成页，别埋在要点里。 */
    private fun stats(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val arr = s?.optJSONArray("stats") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (items.isEmpty()) {
            warn.add("stats 版式没收到 stats 字段，退回内容页")
            return content(s, t, index, total, warn)
        }
        var shown = items
        if (shown.size > MAX_STATS) {
            warn.add("stats 超上限，只画前 $MAX_STATS 个（收到 ${shown.size} 个）")
            shown = shown.take(MAX_STATS)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val by = bodyY(s)
        if (shown.size == 1) {
            val st = shown[0]
            sb.append(txBox(30, "StatV", MX, 2300000, CW, 1500000,
                para(run(st.optString("value"), 7200, t.accent, b = true), algn = "ctr")))
            sb.append(txBox(31, "StatL", MX, 3900000, CW, 420000,
                para(run(st.optString("label"), 2000, t.bodyInk, b = true), algn = "ctr")))
            val note = st.optString("note").trim()
            if (note.isNotEmpty()) {
                sb.append(txBox(32, "StatN", MX, 4380000, CW, 320000,
                    para(run(note, 1200, t.mutedInk), algn = "ctr")))
            }
        } else {
            val k = shown.size
            val cardW = (CW - GAP * (k - 1)) / k
            for ((i, st) in shown.withIndex()) {
                val x = MX + i * (cardW + GAP)
                sb.append(shape(30 + i * 3, x, by, cardW, 2400000, prst = "roundRect", adj = 6000,
                    fill = t.cardBg, stroke = t.cardBorder))
                val body = para(run(st.optString("value"), 3200, t.accent, b = true), algn = "ctr", spcBef = 6000) +
                    para(run(st.optString("label"), 1400, t.bodyInk, b = true), algn = "ctr", spcBef = 1000) +
                    (if (st.optString("note").trim().isNotEmpty())
                        para(run(st.optString("note").trim(), 1100, t.mutedInk), algn = "ctr", spcBef = 400)
                    else "")
                sb.append(txBox(31 + i * 3, "Stat${i}", x + 100000, by + 300000,
                    cardW - 200000, 1800000, body))
            }
        }
        // 卡片下面还能跟一排要点补充
        val below = s!!.optJSONArray("bullets")
        if (below != null && below.length() > 0) {
            val y = if (shown.size == 1) 4900000 else by + 2600000
            sb.append(txBox(40, "StatBullets", 1000000, y, SLIDE_W - 2000000,
                SLIDE_H - y - 800000, bulletsXml(s, t, warn, sz = 1600)))
        }
        sb.append(footer(6, index, total, t, s.optString("footer")))
        return sb.toString()
    }

    /** 双栏对比：左右各一个小标题 + 要点，中间一条分隔线。两个方案并排才看得出取舍。 */
    private fun twoCol(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val arr = s?.optJSONArray("columns") ?: JSONArray()
        val cols = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.take(2)
        if (cols.size < 2) {
            warn.add("two-col 版式要 columns 两栏，收到 ${cols.size} 栏，退回内容页")
            return content(s, t, index, total, warn)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val by = bodyY(s)
        val colW = (CW - GAP * 2) / 2
        for ((i, c) in cols.withIndex()) {
            val x = MX + i * (colW + GAP * 2)
            val ink = if (i == 0) t.accent else t.accent2
            val body = para(run(c.optString("title").ifEmpty { "（无标题）" }, 1800, ink, b = true), spcBef = 400) +
                bulletsOf(c, t, sz = 1600, spcBef = 1200)
            sb.append(txBox(30 + i, "Col$i", x, by, colW, SLIDE_H - by - 900000, body))
        }
        sb.append(shape(33, SLIDE_W / 2 - 6350, by, 12700, SLIDE_H - by - 800000, fill = t.footLine))
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 列内要点（two-col/compare 用）：不截断告警（版式内点数本来就少），照收。 */
    private fun bulletsOf(s: JSONObject, t: PptxTheme, sz: Int, spcBef: Int): String {
        val items = bulletItems(s)
        if (items.isEmpty()) return "<a:p><a:endParaRPr lang=\"zh-CN\"/></a:p>"
        return items.take(8).joinToString("") { (text, sub) ->
            para(run(text, sz, t.bodyInk), bulletColor = t.accent, spcBef = spcBef) +
                (if (sub != null) para(run(sub, 1100, t.mutedInk), spcBef = 200) else "")
        }
    }

    /** 引用页：大引号 + 引用正文 + 作者。金句单独成页，留白本身就是强调。 */
    private fun quote(s: JSONObject?, t: PptxTheme, index: Int, total: Int): String {
        val q = s?.optString("quote").orEmpty().trim().ifEmpty {
            s?.optString("title").orEmpty().trim()
        }
        val author = s?.optString("author").orEmpty().trim()
        val sb = StringBuilder()
        // 大引号是装饰不是正文，但为了「第一段是标题」的抽取约定，还是让标题框在前——
        // 没有标题的引用页，quote 本身就是第一段
        sb.append(txBox(3, "QuoteText", 1143000, 2300000, SLIDE_W - 2286000, 2200000,
            para(run(q.ifEmpty { "（无内容）" }, 2400, t.bodyInk))))
        sb.append(txBox(4, "QuoteMark", MX, 1100000, 2000000, 1300000,
            para(run("\u201C", 9600, t.accent2, b = true))))
        if (author.isNotEmpty()) {
            sb.append(txBox(5, "QuoteAuthor", 1143000, 4700000, SLIDE_W - 2286000, 400000,
                para(run("—— $author", 1400, t.mutedInk), algn = "r")))
        }
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 表格页：真表格（DrawingML a:tbl，graphicFrame 装着），打开后能直接改数字。 */
    private fun table(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val tb = s?.optJSONObject("table")
        val head = tb?.optJSONArray("head")
        val rows = tb?.optJSONArray("rows") ?: JSONArray()
        if (tb == null || rows.length() == 0) {
            warn.add("table 版式没收到 table.rows，退回内容页")
            return content(s, t, index, total, warn)
        }
        var nRows = rows.length()
        if (nRows > MAX_TABLE_ROWS) {
            warn.add("表格超 $MAX_TABLE_ROWS 行已截断（收到 $nRows 行）")
            nRows = MAX_TABLE_ROWS
        }
        val nCols0 = head?.length() ?: (rows.optJSONArray(0)?.length() ?: 0)
        val nCols = nCols0.coerceAtMost(MAX_TABLE_COLS)
        if (nCols == 0) {
            warn.add("表格没有列，退回内容页")
            return content(s, t, index, total, warn)
        }
        val by = bodyY(s)
        val headH = 420000
        val rowH = 380000
        val th = headH * (if (head != null && head.length() > 0) 1 else 0) + rowH * nRows
        val colW = CW / nCols

        fun cell(text: String, fill: String, ink: String, bold: Boolean, sz: Int): String {
            val body = para(run(text, sz, ink, b = bold), algn = "ctr")
            return "<a:tc><a:txBody><a:bodyPr/><a:lstStyle/>$body</a:txBody>" +
                "<a:tcPr marL=\"91440\" marR=\"91440\" anchor=\"ctr\">" +
                "<a:solidFill><a:srgbClr val=\"$fill\"/></a:solidFill></a:tcPr></a:tc>"
        }

        val tbl = StringBuilder()
        tbl.append("<a:tbl><a:tblPr firstRow=\"1\" bandRow=\"1\"/>")
        tbl.append("<a:tblGrid>")
        for (c in 0 until nCols) tbl.append("<a:gridCol w=\"$colW\"/>")
        tbl.append("</a:tblGrid>")
        if (head != null && head.length() > 0) {
            tbl.append("<a:tr h=\"$headH\">")
            for (c in 0 until nCols) {
                tbl.append(cell(head.opt(c).toString(), t.accent, "FFFFFF", true, 1400))
            }
            tbl.append("</a:tr>")
        }
        for (r in 0 until nRows) {
            val row = rows.optJSONArray(r)
            tbl.append("<a:tr h=\"$rowH\">")
            for (c in 0 until nCols) {
                val v = row?.opt(c)?.toString() ?: ""
                val fill = if (r % 2 == 1) t.cardBg else "FFFFFF"
                tbl.append(cell(v, fill, t.bodyInk, false, 1200))
            }
            tbl.append("</a:tr>")
        }
        tbl.append("</a:tbl>")

        val sb = StringBuilder()
        sb.append(header(s, t))
        sb.append("<p:graphicFrame><p:nvGraphicFramePr>" +
            "<p:cNvPr id=\"30\" name=\"Table\"/>" +
            "<p:cNvGraphicFramePr><a:graphicFrameLocks noGrp=\"1\"/></p:cNvGraphicFramePr>" +
            "<p:nvPr/></p:nvGraphicFramePr>" +
            "<p:xfrm><a:off x=\"$MX\" y=\"$by\"/><a:ext cx=\"$CW\" cy=\"$th\"/></p:xfrm>" +
            "<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/table\">" +
            tbl.toString() + "</a:graphicData></a:graphic></p:graphicFrame>")
        val cap = tb.optString("caption").trim()
        if (cap.isNotEmpty()) {
            sb.append(txBox(31, "Caption", MX, by + th + 120000, CW, 320000,
                para(run(cap, 1100, t.mutedInk))))
        }
        sb.append(footer(6, index, total, t, s.optString("footer")))
        return sb.toString()
    }

    /** 图文页：左文右图，图等比缩放居中，图注在图下；没图退回内容页。 */
    private fun image(
        s: JSONObject?, t: PptxTheme, index: Int, total: Int, img: Img?, warn: MutableList<String>,
    ): String {
        if (img == null) {
            warn.add("image 版式没给图，退回内容页")
            return content(s, t, index, total, warn)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        // 左半：要点。右半：图 + 图注
        sb.append(txBox(4, "Content", MX, 2000000, 4700000, SLIDE_H - 2000000 - 800000,
            bulletsXml(s, t, warn, sz = 1600)))
        val bx = 6000000
        val bw = SLIDE_W - MX - bx
        val by = 1700000
        val bh = 4100000
        val (x, y, cx, cy) = fitEmu(img, bx, by, bw, bh)
        sb.append(pic(img, 30, x, y, cx, cy))
        val cap = s?.optString("image_caption").orEmpty().trim()
        if (cap.isNotEmpty()) {
            sb.append(txBox(31, "ImageCaption", bx, by + bh + 100000, bw, 320000,
                para(run(cap, 1100, t.mutedInk), algn = "ctr")))
        }
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 全幅图：图片裁边铺满整页不留白边，标题压在底部 55% 不透明深色条上。 */
    private fun imageFull(s: JSONObject?, t: PptxTheme, img: Img): String {
        val sb = StringBuilder()
        sb.append(pic(img, 2, 0, 0, SLIDE_W, SLIDE_H, coverCrop(img, SLIDE_W, SLIDE_H)))
        sb.append(shape(3, 0, SLIDE_H - 1700000, SLIDE_W, 1700000,
            fill = "000000", fillAlpha = 55000))
        val title = s?.optString("title").orEmpty().trim().ifEmpty { "（无标题）" }
        sb.append(txBox(4, "FullTitle", MX, SLIDE_H - 1250000, CW, 800000,
            para(run(title, 2400, "FFFFFF", b = true), algn = "ctr")))
        return sb.toString()
    }

    /** 时间线：横线 + 圆点，日期在上、标题说明在下。最多 5 个节点。 */
    private fun timeline(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val arr = s?.optJSONArray("timeline") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (items.isEmpty()) {
            warn.add("timeline 版式没收到 timeline 字段，退回内容页")
            return content(s, t, index, total, warn)
        }
        var shown = items
        if (shown.size > MAX_TIMELINE) {
            warn.add("时间线超 $MAX_TIMELINE 个节点已截断（收到 ${shown.size} 个）")
            shown = shown.take(MAX_TIMELINE)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val lineY = 3300000
        val x0 = 1200000
        val lineW = SLIDE_W - 2 * x0
        sb.append(shape(2, x0, lineY - 6350, lineW, 12700, fill = t.accent))
        val seg = lineW / shown.size
        for ((i, it) in shown.withIndex()) {
            val cx0 = x0 + seg * i + seg / 2
            val time = it.optString("time").trim()
            val title = it.optString("title").trim()
            val text = it.optString("text").trim()
            if (time.isNotEmpty()) {
                sb.append(txBox(30 + i * 3, "TlTime$i", cx0 - 900000, 2880000, 1800000, 300000,
                    para(run(time, 1300, t.accent, b = true), algn = "ctr")))
            }
            sb.append(shape(31 + i * 3, cx0 - 85000, lineY - 85000, 170000, 170000,
                prst = "ellipse", fill = t.accent))
            val nodeBody = (if (title.isNotEmpty()) para(run(title, 1500, t.bodyInk, b = true), algn = "ctr") else "") +
                (if (text.isNotEmpty()) para(run(text, 1100, t.mutedInk), algn = "ctr", spcBef = 600) else "")
            if (nodeBody.isNotEmpty()) {
                sb.append(txBox(32 + i * 3, "TlNode$i", cx0 - 900000, 3550000, 1800000, 1400000, nodeBody))
            }
        }
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 流程步骤：编号圆圈 + 圆角卡片横排，卡片之间画箭头。最多 4 步。 */
    private fun process(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val arr = s?.optJSONArray("steps") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (items.isEmpty()) {
            warn.add("process 版式没收到 steps 字段，退回内容页")
            return content(s, t, index, total, warn)
        }
        var shown = items
        if (shown.size > MAX_STEPS) {
            warn.add("流程超 $MAX_STEPS 步已截断（收到 ${shown.size} 步）")
            shown = shown.take(MAX_STEPS)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val by = bodyY(s)
        val cardY = by + 300000
        val cardH = 2000000
        val k = shown.size
        val cardW = (CW - GAP * (k - 1)) / k
        for ((i, it) in shown.withIndex()) {
            val x = MX + i * (cardW + GAP)
            sb.append(shape(30 + i * 2, x, cardY, cardW, cardH, prst = "roundRect", adj = 6000,
                fill = t.cardBg, stroke = t.cardBorder))
            val body = para(run(it.optString("title").trim().ifEmpty { "第 ${i + 1} 步" }, 1400, t.bodyInk, b = true), spcBef = 2000) +
                (if (it.optString("text").trim().isNotEmpty())
                    para(run(it.optString("text").trim(), 1100, t.mutedInk), spcBef = 800) else "")
            sb.append(txBox(31 + i * 2, "Step$i", x + 150000, cardY + 420000, cardW - 300000,
                cardH - 520000, body))
            // 编号圆圈压在卡片顶边：后画压住卡片描边，视觉上是「钉」上去的
            sb.append(shape(40 + i, x + cardW / 2 - 180000, cardY - 180000, 360000, 360000,
                prst = "ellipse", fill = t.accent,
                text = para(run("${i + 1}", 1400, "FFFFFF", b = true), algn = "ctr"), anchor = "ctr"))
            if (i < k - 1) {
                sb.append(shape(50 + i, x + cardW + GAP / 2 - 120000, cardY + cardH / 2 - 70000,
                    240000, 140000, prst = "rightArrow", fill = t.accent))
            }
        }
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 对比页：两张圆角卡并排，中间一个 VS 圆；左卡强调色、右卡深色。 */
    private fun compare(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val arr = s?.optJSONArray("columns") ?: JSONArray()
        val cols = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.take(2)
        if (cols.size < 2) {
            warn.add("compare 版式要 columns 两栏，收到 ${cols.size} 栏，退回内容页")
            return content(s, t, index, total, warn)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val by = bodyY(s)
        val cardW = (CW - GAP * 2) / 2
        val cardH = 3100000
        for ((i, c) in cols.withIndex()) {
            val x = MX + i * (cardW + GAP * 2)
            sb.append(shape(30 + i * 2, x, by, cardW, cardH, prst = "roundRect", adj = 5000,
                fill = t.cardBg, stroke = t.cardBorder))
            val ink = if (i == 0) t.accent else t.accent2
            val body = para(run(c.optString("title").ifEmpty { "（无标题）" }, 1600, ink, b = true), algn = "ctr", spcBef = 1200) +
                bulletsOf(c, t, sz = 1300, spcBef = 1000)
            sb.append(txBox(31 + i * 2, "Cmp$i", x + 200000, by + 300000, cardW - 400000,
                cardH - 400000, body))
        }
        sb.append(shape(34, SLIDE_W / 2 - 320000, by + cardH / 2 - 320000, 640000, 640000,
            prst = "ellipse", fill = t.coverBg,
            text = para(run("VS", 1600, "FFFFFF", b = true), algn = "ctr"), anchor = "ctr"))
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 目录页：大序号 + 标题 + 小字说明，行间细线分隔。最多 8 条。 */
    private fun agenda(s: JSONObject?, t: PptxTheme, index: Int, total: Int, warn: MutableList<String>): String {
        val items = bulletItems(s)
        if (items.isEmpty()) {
            warn.add("agenda 版式没收到要点，退回内容页")
            return content(s, t, index, total, warn)
        }
        var shown = items
        if (shown.size > MAX_AGENDA) {
            warn.add("目录超 $MAX_AGENDA 条已截断（收到 ${shown.size} 条）")
            shown = shown.take(MAX_AGENDA)
        }
        val sb = StringBuilder()
        sb.append(header(s, t))
        val y0 = 1900000
        val rowH = 560000
        for ((i, item) in shown.withIndex()) {
            val (text, sub) = item
            val y = y0 + i * rowH
            sb.append(txBox(30 + i * 2, "AgN$i", MX, y, 700000, rowH - 60000,
                para(run("${i + 1}", 2000, t.accent, b = true))))
            val body = para(run(text, 1600, t.bodyInk, b = true)) +
                (if (sub != null) para(run(sub, 1100, t.mutedInk), spcBef = 300) else "")
            sb.append(txBox(31 + i * 2, "AgT$i", MX + 800000, y, CW - 800000, rowH - 60000, body))
            if (i < shown.size - 1) {
                sb.append(shape(50 + i, MX, y + rowH - 40000, CW, 6350, fill = t.footLine))
            }
        }
        sb.append(footer(6, index, total, t, s?.optString("footer")))
        return sb.toString()
    }

    /** 结束页：满版底 + 居中大标题 + 联系行，不带页脚。收尾要有仪式感。 */
    private fun closing(s: JSONObject?, t: PptxTheme): String {
        val title = s?.optString("title").orEmpty().trim().ifEmpty { "谢谢观看" }
        val sb = StringBuilder()
        sb.append(shape(2, 0, 0, SLIDE_W, SLIDE_H, fill = t.coverBg))
        sb.append(txBox(3, "CloseTitle", 914400, 2300000, SLIDE_W - 1828800, 1400000,
            para(run(title, 4000, "FFFFFF", b = true), algn = "ctr")))
        val subs = bulletItems(s).take(4)
        if (subs.isNotEmpty()) {
            sb.append(txBox(4, "CloseSub", 1371600, 3900000, SLIDE_W - 2743200, 1400000,
                subs.joinToString("") { (text, _) -> para(run(text, 1400, t.coverSub), algn = "ctr", spcBef = 600) }))
        }
        sb.append(shape(5, 0, SLIDE_H - 91440, SLIDE_W, 91440, fill = t.accent))
        return sb.toString()
    }

    // ------------------------------------------------------------------ 包结构

    private fun contentTypes(n: Int, mediaNames: Set<String>): String {
        val slides = StringBuilder()
        for (i in 1..n) {
            slides.append("<Override PartName=\"/ppt/slides/slide$i.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>")
        }
        val exts = mediaNames.map { it.substringAfterLast('.') }.toSet()
        val defaults = StringBuilder()
        if ("png" in exts) defaults.append("<Default Extension=\"png\" ContentType=\"image/png\"/>")
        if ("jpg" in exts || "jpeg" in exts) defaults.append("<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>")
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>$defaults<Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/><Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/><Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/><Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>$slides</Types>"""
    }

    private fun rootRels(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/></Relationships>"""

    private fun presentation(n: Int): String {
        val ids = StringBuilder()
        for (i in 1..n) {
            ids.append("<p:sldId id=\"").append(255 + i).append("\" r:id=\"rId").append(i + 1).append("\"/>")
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" saveSubsetFonts="1"><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst><p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="$SLIDE_W" cy="$SLIDE_H"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>"""
    }

    private fun presentationRels(n: Int): String {
        val rels = StringBuilder()
        rels.append("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster\" Target=\"slideMasters/slideMaster1.xml\"/>")
        for (i in 1..n) {
            rels.append("<Relationship Id=\"rId").append(i + 1)
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide")
                .append(i).append(".xml\"/>")
        }
        rels.append("<Relationship Id=\"rId").append(n + 2)
            .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme\" Target=\"theme/theme1.xml\"/>")
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$rels</Relationships>"""
    }

    private fun master(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld><p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/><p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst></p:sldMaster>"""

    private fun masterRels(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/></Relationships>"""

    private fun layout(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank" preserve="1"><p:cSld name="Blank"><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"""

    private fun layoutRels(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideMasters/slideMaster1.xml"/></Relationships>"""

    /** 每页自己的 rels：布局固定一条，有图再加图片那条——每页只挂自己那张图。 */
    private fun slideRels(imgRid: String?, imgTarget: String?): String {
        val sb = StringBuilder()
        sb.append("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout\" Target=\"../slideLayouts/slideLayout1.xml\"/>")
        if (imgRid != null && imgTarget != null) {
            sb.append("<Relationship Id=\"$imgRid\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"$imgTarget\"/>")
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$sb</Relationships>"""
    }

    /** 主题部件：clrScheme / fontScheme 按主题生成，fmtScheme 是骨架（fillStyle 全 phClr）。 */
    private fun themeXml(t: PptxTheme): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="yuesu"><a:themeElements><a:clrScheme name="yuesu"><a:dk1><a:srgbClr val="${t.bodyInk}"/></a:dk1><a:lt1><a:srgbClr val="FFFFFF"/></a:lt1><a:dk2><a:srgbClr val="${t.coverBg}"/></a:dk2><a:lt2><a:srgbClr val="${t.cardBg}"/></a:lt2><a:accent1><a:srgbClr val="${t.accent}"/></a:accent1><a:accent2><a:srgbClr val="${t.accent2}"/></a:accent2><a:accent3><a:srgbClr val="${t.mutedInk}"/></a:accent3><a:accent4><a:srgbClr val="${t.coverSub}"/></a:accent4><a:accent5><a:srgbClr val="E3E7EC"/></a:accent5><a:accent6><a:srgbClr val="${t.footInk}"/></a:accent6><a:hlink><a:srgbClr val="${t.accent}"/></a:hlink><a:folHlink><a:srgbClr val="${t.accent2}"/></a:folHlink></a:clrScheme><a:fontScheme name="yuesu"><a:majorFont><a:latin typeface="${t.latinFont}"/><a:ea typeface="${t.cjkFont}"/><a:cs typeface=""/></a:majorFont><a:minorFont><a:latin typeface="${t.latinFont}"/><a:ea typeface="${t.cjkFont}"/><a:cs typeface=""/></a:minorFont></a:fontScheme><a:fmtScheme name="yuesu"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w="6350"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="12700"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""

    private fun err(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()
}
