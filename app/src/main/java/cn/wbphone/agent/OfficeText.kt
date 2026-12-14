package cn.wbphone.agent

import java.io.File
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Office 二进制产物的文本提取：pptx → 每页标题+要点、docx → 段落、zip → 条目清单。
 *
 * pptx/docx 本质是 zip 包着一堆 XML，纯 JVM 就能解出正文——解出来的文本
 * 喂给 ArtifactReader 渲染成阅读视图，用户不用跳出应用就能看到内容。
 * 这不是「按版式渲染」（没有形状定位、没有图片），是内容预览；
 * 要原版式仍然走 ↗ 分享给 WPS。全部正则解析，测试里 JVM 直接跑。
 */
object OfficeText {

    private val XML_ENTITIES = mapOf(
        "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
        "&apos;" to "'", "&amp;" to "&",  // &amp; 必须最后替换，避免二次解码
    )

    fun xmlUnescape(s: String): String {
        var r = s
        for ((k, v) in XML_ENTITIES) r = r.replace(k, v)
        return r
    }

    // ══ PPTX ══════════════════════════════════════════════

    /** 幻灯片文本 → Markdown。失败（不是 zip/没有幻灯片）返回 null，调用方退说明卡。 */
    fun pptxToMarkdown(f: File): String? = try {
        ZipFile(f).use { z ->
            val slideNames = z.entries().asSequence()
                .map { it.name }
                .filter { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
                .sortedBy { it.substringAfterLast("slide").substringBefore('.').toIntOrNull() ?: 0 }
                .toList()
            if (slideNames.isEmpty()) return null
            val sb = StringBuilder("# ${f.name}\n\n")
            for ((i, name) in slideNames.withIndex()) {
                val xml = z.getInputStream(z.getEntry(name)).readBytes().toString(Charsets.UTF_8)
                val paras = extractParagraphs(xml, "a:p", "a:t")
                sb.append("## 第 ${i + 1} 页\n\n")
                if (paras.isEmpty()) {
                    sb.append("（本页没有文字）\n\n")
                    continue
                }
                // 第一段当标题，其余当要点——和 PptxWriter 的版式约定一致
                sb.append("**${paras[0]}**\n\n")
                // 内容页右下角有页码文本框（"2 / 5"），那是版式装饰不是内容，别收
                for (p in paras.drop(1)) {
                    if (p.matches(Regex("\\d+\\s*/\\s*\\d+"))) continue
                    sb.append("- $p\n")
                }
                sb.append("\n")
            }
            sb.toString().trimEnd() + "\n"
        }
    } catch (e: Exception) {
        null
    }

    // ══ DOCX ══════════════════════════════════════════════

    /** Word 正文 → Markdown。失败返回 null。 */
    fun docxToMarkdown(f: File): String? = try {
        ZipFile(f).use { z ->
            val entry = z.getEntry("word/document.xml") ?: return null
            val xml = z.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
            val sb = StringBuilder()
            var anyHeading = false   // 正文里出没出现过标题（决定要不要补文件名当 H1）
            var anyText = false
            // 按书写顺序逐块走。表格必须整块拿走——表格单元格里也是 w:p，逐段抠的
            // 结果就是每个单元格变成一行，两列的封面表被排成一竖条（真机实录，
            // 股票报告的封面表预览成了十几行互不相干的短句）。
            var i = 0
            // 代码段落连排时并进同一个 ``` 围栏，不逐段各开一个
            var inFence = false
            while (i < xml.length) {
                val pOpen = nextOpen(xml, i, "w:p")
                val tOpen = nextOpen(xml, i, "w:tbl")
                if (pOpen < 0 && tOpen < 0) break
                if (tOpen >= 0 && (pOpen < 0 || tOpen < pOpen)) {
                    val tClose = xml.indexOf("</w:tbl>", tOpen)
                    if (tClose < 0) break
                    if (inFence) { sb.append("```\n\n"); inFence = false }
                    sb.append(docxTable(xml.substring(tOpen, tClose + "</w:tbl>".length)))
                    anyText = true
                    i = tClose + "</w:tbl>".length
                } else {
                    val pClose = xml.indexOf("</w:p>", pOpen)
                    if (pClose < 0) break
                    val block = xml.substring(pOpen, pClose + "</w:p>".length)
                    val p = docxParagraph(block)
                    if (p.code) {
                        if (!inFence) { sb.append("```\n"); inFence = true }
                        sb.append(p.md)
                        if (p.md.isNotEmpty()) anyText = true
                    } else {
                        if (inFence) { sb.append("```\n\n"); inFence = false }
                        if (p.md.isNotEmpty()) {
                            sb.append(p.md)
                            anyText = true
                            if (p.heading) anyHeading = true
                        }
                    }
                    i = pClose + "</w:p>".length
                }
            }
            if (inFence) sb.append("```\n\n")
            if (!anyText) return null
            // 正文有自己的标题就不补文件名：顶栏已经有文件名了，正文再放一遍是重复
            if (!anyHeading) sb.insert(0, "# ${f.name}\n\n")
            sb.toString().trimEnd() + "\n"
        }
    } catch (e: Exception) {
        null
    }

    /** 往后找某个标签的下一个开标签（`<tag>` 或 `<tag ...>`；`<w:pPr>` 不会误中 `<w:p`）。 */
    private fun nextOpen(xml: String, from: Int, tag: String): Int {
        val a = xml.indexOf("<$tag>", from)
        val b = xml.indexOf("<$tag ", from)
        return when {
            a < 0 -> b
            b < 0 -> a
            else -> minOf(a, b)
        }
    }

    /** 一个 w:p 块的解析结果：Markdown 片段、是不是标题、是不是代码段落。 */
    private class Para(val md: String, val heading: Boolean, val code: Boolean)

    /**
     * 一个 w:p 块 → 解析结果。正文三级判断：显式标题样式（Heading1-3/Title）>
     * 居中的短行（文档封面的大标题、副标题）> 约定俗成的编号行（「一、」「(二)」）。
     * 项目符号段落转成 Markdown 列表。整段全等宽的段落转成代码围栏（附录源代码）。
     */
    private fun docxParagraph(block: String): Para {
        if (isCodePara(block)) {
            // 缩进与空行都原样保留（xml:space=preserve 写进去的段首空格还在）——
            // 空行是代码的一部分，吞了它，围栏里的代码就不再是那门语言的样子
            return Para(paraLines(block).joinToString("") { it + "\n" }, false, true)
        }
        val text = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL)
            .findAll(block)
            .map { it.value.substringAfter('>').substringBeforeLast('<') }
            .joinToString("")
            .let { xmlUnescape(it) }
            .trim()
        if (text.isEmpty()) return Para("", false, false)
        val pPr = Regex("<w:pPr>.*?</w:pPr>", RegexOption.DOT_MATCHES_ALL)
            .find(block)?.value ?: ""
        val style = Regex("w:pStyle w:val=\"([^\"]*)\"").find(pPr)?.groupValues?.get(1) ?: ""
        val md = when {
            // 内置标题样式：作者（我们自己的 DocxWriter、Word/WPS）都会用
            style.matches(Regex("(Heading|标题)\\d?", RegexOption.IGNORE_CASE)) ->
                (listOf("# ", "## ", "### ", "#### ").getOrElse(
                    style.filter { it.isDigit() }.toIntOrNull()?.coerceIn(1, 3)?.minus(1) ?: 0
                ) { "# " }) + text + "\n\n"
            // 居中的短行是封面的标题/副标题，不是正文——拍成标题层级
            pPr.contains("w:jc w:val=\"center\"") && text.length <= 40 ->
                "## " + text + "\n\n"
            // 项目符号段落 → Markdown 列表（渲染端有自己的列表块）
            pPr.contains("<w:numPr") -> "- " + text + "\n"
            // 没有样式信息的旧文档：编号行当小标题（用户文档里常见）
            text.length <= 30 && Regex("^[（(]?[一二三四五六七八九十0-9]+[）)、.:：]").containsMatchIn(text) ->
                "## $text\n\n"
            else -> text + "\n\n"
        }
        val isHeading = md.startsWith("#") || md.startsWith("##")
        return Para(md, isHeading, false)
    }

    /**
     * 是不是代码段落：显式代码样式，或**所有带字的 run 都是等宽字体**（Consolas/
     * Courier）。判「所有」是刻意的——正文里夹一小段 `行内代码` 的段落是普通正文，
     * 整段都是代码（DocxWriter 的 code 块、python-docx 手搓的旧附录）才是代码。
     */
    private fun isCodePara(block: String): Boolean {
        if (Regex("w:pStyle w:val=\"(?:Code|HTMLPreformatted)\"").find(block) != null) return true
        var withText = 0
        var mono = 0
        for (m in Regex("<w:r[ >].*?</w:r>", RegexOption.DOT_MATCHES_ALL).findAll(block)) {
            val r = m.value
            val t = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL).findAll(r)
                .map { it.value.substringAfter('>').substringBeforeLast('<') }.joinToString("")
            if (t.isEmpty()) continue
            withText++
            if (Regex("w:ascii=\"(?:Consolas|Courier|等宽)", RegexOption.IGNORE_CASE).find(r) != null) mono++
        }
        return withText > 0 && mono == withText ||
            // 没有字的段落：带等宽 rPr 的算代码（code 块里的空行——rPr 在 run 上，
            // 文字是空的）；纯 spacer（连 rPr 都没有）不算
            withText == 0 &&
                Regex("w:ascii=\"(?:Consolas|Courier)", RegexOption.IGNORE_CASE).find(block) != null
    }

    /** 段落 → 行列表：`<w:br/>` 是行界。代码块和带硬换行的段靠它保住分行。 */
    private fun paraLines(block: String): List<String> {
        val re = Regex("<w:t[ >].*?</w:t>|<w:br[^>]*/?>", RegexOption.DOT_MATCHES_ALL)
        val lines = ArrayList<String>()
        val cur = StringBuilder()
        for (m in re.findAll(block)) {
            val v = m.value
            if (v.startsWith("<w:br")) { lines.add(cur.toString()); cur.setLength(0) }
            else cur.append(v.substringAfter('>').substringBeforeLast('<'))
        }
        lines.add(cur.toString())
        return lines.map { xmlUnescape(it) }
    }

    /** 一个 w:tbl 块 → Markdown 管道表。行/列都按 XML 实际结构，空单元格用空串占位保住列对齐。 */
    private fun docxTable(tbl: String): String {
        val rows = ArrayList<List<String>>()
        for (tr in Regex("<w:tr[ >].*?</w:tr>", RegexOption.DOT_MATCHES_ALL).findAll(tbl)) {
            val cells = ArrayList<String>()
            for (tc in Regex("<w:tc[ >].*?</w:tc>", RegexOption.DOT_MATCHES_ALL).findAll(tr.value)) {
                val text = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(tc.value)
                    .map { it.value.substringAfter('>').substringBeforeLast('<') }
                    .joinToString("")
                    .let { xmlUnescape(it).replace("\n", " ").replace("|", "\\|").trim() }
                    .take(160)
                cells.add(text)
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        if (rows.isEmpty()) return ""
        val width = rows.maxOf { it.size }
        val pad = { r: List<String> -> List(width) { r.getOrNull(it) ?: "" } }
        val sb = StringBuilder("\n")
        // 只有表头一行就没有「表」的必要，直接一行加粗；多行才是真表格
        if (rows.size == 1) return "\n**" + pad(rows[0]).joinToString(" · ") + "**\n\n"
        sb.append("| ").append(pad(rows[0]).joinToString(" | ")).append(" |\n")
        sb.append("|").append(List(width) { " --- " }.joinToString("|")).append("|\n")
        for (r in rows.drop(1)) sb.append("| ").append(pad(r).joinToString(" | ")).append(" |\n")
        sb.append("\n")
        return sb.toString()
    }

    // ══ DOCX → 结构化块（docx_to_pdf 转换用） ══════════════════

    /**
     * docxToMarkdown 是给人读的 Markdown——把表格、图片位置这些信息丢一遍再捡回来
     * 是走弯路。转换直接输出 pdf_write 同一套结构化块（h1/h2/h3/p/bullet/number/
     * quote/code/table/image），PdfDoc 拿到就能画。
     *
     * 三块新增能力是 docxToMarkdown 没有的（转换的保真度承诺靠它们撑）：
     *  - **run 级加粗/斜体**：`<w:rPr>` 里的 `<w:b>`/`<w:i>` 拆成 runs（docxToMarkdown
     *    只拼纯文本，格式信息根本没读）；
     *  - **有序/无序区分**：解析 word/numbering.xml 拿 numFmt（decimal → 有序），
     *    docxToMarkdown 一律转 `- ` 无序；
     *  - **表格网格 + 图片**：表格出 head+rows，图片按 document.xml.rels 对 r:embed
     *    位置解包到 mediaDir（docxToMarkdown 不碰 media）。
     */
    class DocxConversion(val blocks: JSONArray, val skipped: List<String>)

    /** 转换时最多收多少张图——防病态文件把工作台塞满。 */
    private const val DOCX_MAX_IMAGES = 200

    /**
     * docx → 结构化块。失败（不是 zip / 没有 document.xml / 空文档）返回 null。
     * [mediaDir] 图片解包目标目录；null 表示只转文本（图片进 skipped）。
     * [mediaPrefix] 块里 image.path 的前缀（工作台相对路径），如 ".docx_media_tmp/报告"。
     */
    fun docxToBlocks(f: File, mediaDir: File?, mediaPrefix: String): DocxConversion? = try {
        ZipFile(f).use { z ->
            val entry = z.getEntry("word/document.xml") ?: return null
            val xml = z.getInputStream(entry).readBytes().toString(Charsets.UTF_8)

            // rels：rId → media 相对路径（word/media/image1.png 这类）
            val rels = HashMap<String, String>()
            z.getEntry("word/_rels/document.xml.rels")?.let { re ->
                val rx = z.getInputStream(re).readBytes().toString(Charsets.UTF_8)
                for (m in Regex("<Relationship\\s[^>]*?/?>", RegexOption.DOT_MATCHES_ALL).findAll(rx)) {
                    val id = attr(m.value, "Id")
                    val tgt = attr(m.value, "Target")
                    if (id.isNotEmpty() && tgt.isNotEmpty()) rels[id] = tgt
                }
            }
            // numbering.xml：numId → (ilvl → numFmt)。没有这个部件的文档全是无序/无列表
            val numFmt = numberingFormats(z)

            val blocks = JSONArray()
            val skipped = ArrayList<String>()
            var imgCount = 0

            // 有序列表计数：同一 numId:ilvl 连续出现才连续编号；标题/表格/代码打断就清零
            // （Word 本身被打断也常继续编号，但按文档语义「新起一节重编号」更接近直觉）
            val counters = HashMap<String, Int>()

            var i = 0
            while (i < xml.length) {
                val pOpen = nextOpen(xml, i, "w:p")
                val tOpen = nextOpen(xml, i, "w:tbl")
                if (pOpen < 0 && tOpen < 0) break
                if (tOpen >= 0 && (pOpen < 0 || tOpen < pOpen)) {
                    val tClose = xml.indexOf("</w:tbl>", tOpen)
                    if (tClose < 0) break
                    counters.clear()
                    val grid = docxTableGrid(xml.substring(tOpen, tClose + "</w:tbl>".length))
                    if (grid.size >= 2) {
                        // 第一行当表头：Word 表格绝大多数首行就是表头，和三线表口径一致
                        val head = JSONArray()
                        for (c in grid[0]) head.put(c)
                        val rows = JSONArray()
                        for (r in grid.drop(1)) {
                            val ra = JSONArray()
                            for (c in r) ra.put(c)
                            rows.put(ra)
                        }
                        blocks.put(JSONObject().put("type", "table").put("head", head).put("rows", rows))
                    } else if (grid.size == 1) {
                        // 单行表没有「表」的必要——和 docxToMarkdown 同一个口径，转一行文本
                        val t = grid[0].filter { it.isNotEmpty() }.joinToString(" · ")
                        if (t.isNotEmpty()) blocks.put(JSONObject().put("type", "p").put("text", t))
                    }
                    i = tClose + "</w:tbl>".length
                } else {
                    val pClose = xml.indexOf("</w:p>", pOpen)
                    if (pClose < 0) break
                    val block = xml.substring(pOpen, pClose + "</w:p>".length)

                    // 段落里内嵌的图片（w:drawing → a:blip r:embed）。浮动的锚定图也走这条
                    // 路径——位置近似到所在段落，重排版不需要像素级还原
                    for (bm in Regex("r:embed=\"([^\"]+)\"").findAll(block)) {
                        val target = rels[bm.groupValues[1]]
                        if (target == null) {
                            // rels 里对不上的引用（手工改过的文档常见）也要明说，不能静默丢
                            skipped.add(bm.groupValues[1])
                            continue
                        }
                        val name = target.substringAfterLast('/').substringBefore('?')
                        val mediaEntry = z.getEntry(
                            if (target.startsWith("/")) target.removePrefix("/") else "word/$target"
                        )
                        if (mediaEntry == null || imgCount >= DOCX_MAX_IMAGES) {
                            skipped.add(name)
                            continue
                        }
                        if (mediaDir != null) {
                            mediaDir.mkdirs()
                            val outImg = File(mediaDir, name)
                            z.getInputStream(mediaEntry).use { input ->
                                outImg.outputStream().use { input.copyTo(it) }
                            }
                            imgCount++
                            blocks.put(
                                JSONObject().put("type", "image")
                                    .put("path", "$mediaPrefix/$name")
                            )
                        } else {
                            skipped.add(name)
                        }
                    }

                    // 文本部分
                    if (isCodePara(block)) {
                        counters.clear()
                        val code = paraLines(block).joinToString("\n")
                        if (code.isNotBlank())
                            blocks.put(JSONObject().put("type", "code").put("text", code))
                    } else {
                        val text = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL)
                            .findAll(block)
                            .map { it.value.substringAfter('>').substringBeforeLast('<') }
                            .joinToString("")
                            .let { xmlUnescape(it) }
                            .trim()
                        if (text.isNotEmpty()) {
                            val pPr = Regex("<w:pPr>.*?</w:pPr>", RegexOption.DOT_MATCHES_ALL)
                                .find(block)?.value ?: ""
                            val style = Regex("w:pStyle w:val=\"([^\"]*)\"")
                                .find(pPr)?.groupValues?.get(1) ?: ""
                            when {
                                // 内置标题样式（和 docxToMarkdown 同一套三级判断）
                                style.matches(Regex("(Heading|标题)\\d?", RegexOption.IGNORE_CASE)) ||
                                    style.equals("Title", ignoreCase = true) -> {
                                    counters.clear()
                                    val lvl = style.filter { it.isDigit() }.toIntOrNull()
                                        ?.coerceIn(1, 3) ?: 1
                                    blocks.put(
                                        JSONObject().put("type", "h$lvl").put("text", text)
                                    )
                                }
                                // 居中的短行是封面的标题/副标题
                                pPr.contains("w:jc w:val=\"center\"") && text.length <= 40 -> {
                                    counters.clear()
                                    blocks.put(JSONObject().put("type", "h2").put("text", text))
                                }
                                // 列表段落：查 numbering.xml 区分有序/无序
                                pPr.contains("<w:numPr") -> {
                                    val numId = Regex("w:numId w:val=\"(\\d+)\"")
                                        .find(pPr)?.groupValues?.get(1) ?: ""
                                    val ilvl = Regex("w:ilvl w:val=\"(\\d+)\"")
                                        .find(pPr)?.groupValues?.get(1) ?: "0"
                                    val fmt = numFmt[numId]?.get(ilvl) ?: "bullet"
                                    if (fmt != "bullet" && fmt != "none") {
                                        val key = "$numId:$ilvl"
                                        val n = (counters[key] ?: 0) + 1
                                        counters[key] = n
                                        blocks.put(
                                            JSONObject().put("type", "number")
                                                .put("num", n).put("text", text)
                                        )
                                    } else {
                                        blocks.put(
                                            JSONObject().put("type", "bullet").put("text", text)
                                        )
                                    }
                                }
                                // 没有样式信息的旧文档：编号行当小标题
                                text.length <= 30 &&
                                    Regex("^[（(]?[一二三四五六七八九十0-9]+[）)、.:：]")
                                        .containsMatchIn(text) -> {
                                    counters.clear()
                                    blocks.put(JSONObject().put("type", "h2").put("text", text))
                                }
                                // 普通正文：带 run 级格式就给 runs（PdfDoc 用 SpannableString 渲染）
                                else -> {
                                    val runs = docRuns(block)
                                    if (runs.any { it.bold || it.italic }) {
                                        val ra = JSONArray()
                                        for (r in runs) ra.put(
                                            JSONObject().put("text", r.text)
                                                .put("bold", r.bold).put("italic", r.italic)
                                        )
                                        blocks.put(
                                            JSONObject().put("type", "p")
                                                .put("text", text).put("runs", ra)
                                        )
                                    } else {
                                        blocks.put(JSONObject().put("type", "p").put("text", text))
                                    }
                                }
                            }
                        }
                    }
                    i = pClose + "</w:p>".length
                }
            }
            if (blocks.length() == 0) return null
            DocxConversion(blocks, skipped)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * word/numbering.xml → numId → (ilvl → numFmt)。numFmt 是 decimal/lowerRoman/
     * chineseCounting 这类就是有序列表，bullet/none 是无序。解析不到的 numId 当无序
     * 处理（宁可退成圆点，也不给整段编错号）。
     */
    private fun numberingFormats(z: ZipFile): Map<String, Map<String, String>> {
        val e = z.getEntry("word/numbering.xml") ?: return emptyMap()
        val xml = z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
        val abstractFmt = HashMap<String, MutableMap<String, String>>()
        for (m in Regex("<w:abstractNum[ >].*?</w:abstractNum>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)) {
            val id = attr(m.value, "w:abstractNumId")
            if (id.isEmpty()) continue
            val lvls = HashMap<String, String>()
            for (lm in Regex("<w:lvl[ >].*?</w:lvl>", RegexOption.DOT_MATCHES_ALL)
                .findAll(m.value)) {
                val ilvl = attr(lm.value, "w:ilvl")
                val fmt = Regex("w:numFmt w:val=\"([^\"]*)\"")
                    .find(lm.value)?.groupValues?.get(1) ?: "bullet"
                if (ilvl.isNotEmpty()) lvls[ilvl] = fmt
            }
            abstractFmt[id] = lvls
        }
        val out = HashMap<String, Map<String, String>>()
        for (m in Regex("<w:num[ >].*?</w:num>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val numId = attr(m.value, "w:numId")
            val abs = Regex("w:abstractNumId w:val=\"([^\"]*)\"")
                .find(m.value)?.groupValues?.get(1) ?: continue
            val fmt = abstractFmt[abs] ?: continue
            if (numId.isNotEmpty()) out[numId] = fmt
        }
        return out
    }

    /** run 级格式解析：一个 w:p 块里的带字 run → 文本 + 加粗 + 斜体。 */
    private class RunV(val text: String, val bold: Boolean, val italic: Boolean)

    /** `<w:b/>` 算开、`<w:b w:val="0"/>` 算关；w:bCs（中文复杂文种加粗）也算加粗。 */
    private fun flagOn(rPr: String, tag: String): Boolean {
        val m = Regex("<$tag([ ][^>]*)?/>").find(rPr) ?: return false
        val v = attr("<x ${m.groupValues[1]} >", "w:val")
        return v.isEmpty() || v == "1" || v.equals("true", ignoreCase = true)
    }

    private fun docRuns(block: String): List<RunV> {
        val out = ArrayList<RunV>()
        for (m in Regex("<w:r[ >].*?</w:r>", RegexOption.DOT_MATCHES_ALL).findAll(block)) {
            val r = m.value
            val text = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL).findAll(r)
                .map { it.value.substringAfter('>').substringBeforeLast('<') }
                .joinToString("")
            if (text.isEmpty()) continue
            val rPr = Regex("<w:rPr>.*?</w:rPr>", RegexOption.DOT_MATCHES_ALL)
                .find(r)?.value ?: ""
            val bold = flagOn(rPr, "w:b") || flagOn(rPr, "w:bCs")
            val italic = flagOn(rPr, "w:i") || flagOn(rPr, "w:iCs")
            out.add(RunV(xmlUnescape(text), bold, italic))
        }
        return out
    }

    /** 一个 w:tbl 块 → 行×列网格（转换用，不吃 Markdown 竖线的亏）。 */
    private fun docxTableGrid(tbl: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        for (tr in Regex("<w:tr[ >].*?</w:tr>", RegexOption.DOT_MATCHES_ALL).findAll(tbl)) {
            val cells = ArrayList<String>()
            for (tc in Regex("<w:tc[ >].*?</w:tc>", RegexOption.DOT_MATCHES_ALL).findAll(tr.value)) {
                val text = Regex("<w:t[ >].*?</w:t>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(tc.value)
                    .map { it.value.substringAfter('>').substringBeforeLast('<') }
                    .joinToString("")
                    .let { xmlUnescape(it).replace("\n", " ").trim() }
                cells.add(text)
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return rows
    }

    // ══ XLSX ═══════════════════════════════════════════════

    /** 每个 sheet 预览的行数上限——给模型看的数据，不是全量导出。 */
    private const val XLSX_MAX_ROWS = 200

    /** 预览的列数上限；列名超宽的表撑爆 Markdown 行，先截再给。 */
    private const val XLSX_MAX_COLS = 20

    /**
     * xlsx 各 sheet → Markdown 表格。失败返回 null。
     *
     * 单元格三种来源都要接：`t="inlineStr"`（我们自己写的产物）、`t="s"`（共享字符串
     * 索引，Excel/WPS 存的常态）、无 t 的数值/公式缓存 `<v>`。正则解析和上面两个
     * 函数同一个理由：JVM 测试环境没有 Android 的 pull 解析器。
     */
    fun xlsxToMarkdown(f: File): String? = try {
        ZipFile(f).use { z ->
            val shared = sharedStrings(z)
            val wbEntry = z.getEntry("xl/workbook.xml") ?: return null
            val wb = z.getInputStream(wbEntry).readBytes().toString(Charsets.UTF_8)
            val rels = sheetTargets(z)

            // workbook 里 sheet 的出现顺序就是用户看到的标签页顺序，别用文件名排序。
            // sheet 标签是自闭合的（<sheet .../>），正则两种形态都要接。
            val sheetRe = Regex("<sheet\\s[^>]*?/?>", RegexOption.DOT_MATCHES_ALL)
            val sheets = sheetRe.findAll(wb).map { m ->
                Pair(attr(m.value, "name"), attr(m.value, "r:id"))
            }.toList()
            if (sheets.isEmpty()) return null

            val sb = StringBuilder("# ${f.name}\n\n")
            for ((name, rid) in sheets) {
                val target = rels[rid] ?: continue
                val path = if (target.startsWith("/")) target.removePrefix("/")
                else "xl/" + target.removePrefix("xl/")
                val entry = z.getEntry(path) ?: continue
                val xml = z.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
                val table = sheetTable(xml, shared)
                if (table.isEmpty()) continue
                sb.append("## ${name.ifBlank { "表格" }}\n\n")
                for (line in table) sb.append(line).append("\n")
                sb.append("\n")
            }
            val out = sb.toString().trimEnd()
            if (out.length <= f.name.length + 2) return null
            out + "\n"
        }
    } catch (e: Exception) {
        null
    }

    /** 共享字符串表 → 按索引取。没有这个部件（全 inlineStr 的文件）返回空表。 */
    private fun sharedStrings(z: ZipFile): List<String> {
        val e = z.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val xml = z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
        return Regex("<si[ >].*?</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { m ->
            // 一个 si 里可能有多个 t（富文本拆 run），全拼起来
            Regex("<t[ >].*?</t>", RegexOption.DOT_MATCHES_ALL).findAll(m.value)
                .map { it.value.substringAfter('>').substringBeforeLast('<') }
                .joinToString("")
        }.toList()
    }

    /** workbook 的 rId → sheet 文件路径。 */
    private fun sheetTargets(z: ZipFile): Map<String, String> {
        val e = z.getEntry("xl/_rels/workbook.xml.rels") ?: return emptyMap()
        val xml = z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
        val out = HashMap<String, String>()
        // rels 里的 Relationship 是自闭合标签，和 sheet 同一个坑
        for (m in Regex("<Relationship\\s[^>]*?/?>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val id = attr(m.value, "Id")
            val target = attr(m.value, "Target")
            if (id.isNotEmpty() && target.isNotEmpty()) out[id] = target
        }
        return out
    }

    /** 一个 sheet 的 XML → Markdown 表行（| a | b | 形式，带截断说明）。 */
    private fun sheetTable(xml: String, shared: List<String>): List<String> {
        val rows = ArrayList<List<String>>()
        val rowRe = Regex("<row[ >].*?</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRe = Regex("<c[ >].*?</c>|<c[^>]*/>", RegexOption.DOT_MATCHES_ALL)
        for (rm in rowRe.findAll(xml)) {
            if (rows.size >= XLSX_MAX_ROWS) break
            val cells = ArrayList<String>()
            for (cm in cellRe.findAll(rm.value)) {
                if (cells.size >= XLSX_MAX_COLS) break
                val tag = cm.value
                val type = attr(tag, "t")
                val text = when (type) {
                    "inlineStr" -> Regex("<t[ >].*?</t>", RegexOption.DOT_MATCHES_ALL)
                        .findAll(tag).map { it.value.substringAfter('>').substringBeforeLast('<') }
                        .joinToString("")
                    "s" -> tag.substringAfter("<v>").substringBefore("</v>")
                        .trim().toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                    "b" -> if (tag.substringAfter("<v>").substringBefore("</v>").trim() == "1") "TRUE" else "FALSE"
                    else -> tag.substringAfter("<v>").substringBefore("</v>").trim()
                }
                cells.add(xmlUnescape(text).replace("|", "\\|").replace("\n", " ").take(60))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        if (rows.isEmpty()) return emptyList()
        val width = rows.maxOf { it.size }
        val pad = { r: List<String> -> List(width) { r.getOrNull(it) ?: "" } }
        val out = ArrayList<String>()
        // Markdown 表头行 + 分隔行 + 数据行；截断要说明，模型拿着半张表不能当全量
        out.add("| " + pad(rows[0]).joinToString(" | ") + " |")
        out.add("|" + List(width) { " --- " }.joinToString("|") + "|")
        for (r in rows.drop(1)) out.add("| " + pad(r).joinToString(" | ") + " |")
        val rowTotal = Regex("<row[ >]").findAll(xml).count()
        if (rowTotal > XLSX_MAX_ROWS) {
            out.add("")
            out.add("（表格共 $rowTotal 行，只读了前 $XLSX_MAX_ROWS 行；要全量数据让用户导出 CSV）")
        }
        return out
    }

    /** 从一个开标签 XML 里抠属性值（name="..."），带实体不还原——先原样，调用方 unescape。 */
    private fun attr(tag: String, name: String): String {
        val m = Regex("$name=\"([^\"]*)\"").find(tag) ?: return ""
        return m.groupValues[1]
    }

    // ══ ZIP ════════════════════════════════════════════════

    /** 压缩包里有什么 → Markdown 清单。 */
    fun zipToMarkdown(f: File): String = try {
        ZipFile(f).use { z ->
            val sb = StringBuilder("# ${f.name}\n\n共 ${z.size()} 个条目：\n\n")
            val entries = z.entries().asSequence().filter { !it.isDirectory }.take(200).toList()
            for (e in entries) sb.append("- ${e.name}（${humanSize(e.size)}）\n")
            if (z.size() > entries.size) sb.append("\n…还有 ${z.size() - entries.size} 个条目没列出\n")
            sb.toString()
        }
    } catch (e: Exception) {
        "# ${f.name}\n\n打不开这个压缩包。"
    }

    // ══ 公用 ═══════════════════════════════════════════════

    /**
     * 从 OOXML 里抠段落文本：按整段切块（<a:p>…</a:p>），段内收集文本 run（<a:t>…</a:t>）。
     * 段落不嵌套，非贪婪匹配到各自的闭标签是安全的。
     * 开标签用 `<tag[ >]` 兼容带属性与无属性的写法；闭标签永远是纯 `</tag>`。
     * 用正则而不是 XmlPullParser 是刻意的——测试在 JVM 上跑，pull 解析器是 Android 的。
     * 注意：模式必须写 `<$tag[ >]` 而不是 `<$tag[^>]*>`——字符串模板里少一个字面
     * 「>」时贪婪的 [^>]* 会把正文连同闭标签一起吞掉，整段永远匹配不上。
     */
    private fun extractParagraphs(xml: String, paraTag: String, runTag: String): List<String> {
        val out = ArrayList<String>()
        val paraRe = Regex("<$paraTag[ >].*?</$paraTag>", RegexOption.DOT_MATCHES_ALL)
        val runRe = Regex("<$runTag[ >].*?</$runTag>", RegexOption.DOT_MATCHES_ALL)
        for (m in paraRe.findAll(xml)) {
            val runs = runRe.findAll(m.value)
                .map { it.value.substringAfter('>').substringBeforeLast('<') }
                .toList()
            val line = runs.joinToString("").trim()
            if (line.isNotEmpty()) out.add(xmlUnescape(line))
        }
        return out
    }

    private fun humanSize(n: Long): String = when {
        n >= 1_000_000 -> "%.1f MB".format(n / 1_000_000.0)
        n >= 1_000 -> "%.1f KB".format(n / 1_000.0)
        else -> "$n B"
    }
}
