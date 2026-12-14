package cn.wbphone.agent

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private fun errJson(code: String, msg: String) = JSONObject()
    .put("ok", false).put("code", code).put("error", msg).toString()

/**
 * p 块的 runs（[{text, bold, italic}]）→ 带 StyleSpan 的富文本。
 * StyleSpan 的 style 参数就是 Typeface 的 BOLD(1)/ITALIC(2) 位或组合，
 * StaticLayout 画 CharSequence 时原生渲染 CharacterStyle，不用拆块。
 */
private fun spanRuns(runs: org.json.JSONArray): android.text.SpannableString {
    val sb = StringBuilder()
    val marks = ArrayList<Triple<Int, Int, Int>>()   // start, end, style
    for (i in 0 until runs.length()) {
        val r = runs.optJSONObject(i) ?: continue
        val t = r.optString("text")
        if (t.isEmpty()) continue
        val start = sb.length
        sb.append(t)
        var style = 0
        if (r.optBoolean("bold")) style = style or 1
        if (r.optBoolean("italic")) style = style or 2
        if (style != 0) marks.add(Triple(start, sb.length, style))
    }
    val ss = android.text.SpannableString(sb.toString())
    for ((s, e, st) in marks)
        ss.setSpan(android.text.style.StyleSpan(st), s, e,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return ss
}

/**
 * PDF 生成引擎（Android 原生 PdfDocument，无依赖）。
 *
 * 为什么不用 WebView 渲染 HTML 再打印：离屏分页要跟 WebView 的异步加载、滚动状态缠斗，
 * 在后台线程上跑还容易被系统杀。PdfDocument + StaticLayout 是同步的、确定的、可测的。
 *
 * 版式口径：A4，页边距 48pt；标题 20pt 黑、h2 15pt、正文 11pt、
 * 引用块灰字缩进、要点带圆点、code 等宽浅灰底。中英文都走系统默认字体，中文渲染零问题。
 *
 * 生成完把前 3 页渲染成一张竖排预览图（PDF 旁临时落一个 .preview.jpg），
 * PhoneToolbox 会把它编码进 ToolResult.imageDataUrl 回传——模型能亲眼看到排出来的样子。
 * 这一步是血的教训（2026-11-20 ACM 押题）：模型以前只能用 pypdf 抽文本来「验证」，
 * 而 Android PdfDocument 的 CJK 文本层抽取常见假乱码（NUL、错标点），模型一看就认定
 * 引擎坏了，弃用内置工具走上 pip 装 reportlab + 下载 73MB 字体包的路，
 * 12 分钟烧出一份第 3 页全是缺字豆腐块的 PDF。看得见，才不会瞎猜。
 *
 * 模型给的 blocks：[{type:"h1|h2|h3|p|bullet|quote|code|spacer|pagebreak", text:"..."}]
 * 加 image（path 指工作台图片、text 当图注）和 table（head+rows+caption，三线表）
 * ——和 docx_write 的块口径对齐。之前只有文本块，模型从 docx 的记忆里带过来
 * image/table 时走兜底分支、text 为空就静默消失，模型以为是引擎坏了。
 * 刻意不接受任意 HTML——那是把排版难题原样丢回来；结构化块分页才算得准。
 */
object PdfDoc {

    /** 挂到 Workbench.DocEngine 上：Workbench 是纯 JVM，Android 实现在这里注入。 */
    object Engine : Workbench.DocEngine {
        override fun writePdf(out: File, title: String, blocks: JSONArray, baseDir: File): String =
            write(out, title, blocks, baseDir)

        /** 转换（docx_to_pdf）走宽容模式：坏图单张跳过，不整份失败。 */
        override fun writePdfLenient(out: File, title: String, blocks: JSONArray, baseDir: File): String =
            write(out, title, blocks, baseDir, lenient = true)
    }

    private const val W = 595      // A4 宽，pt（1/72 英寸）
    private const val H = 842
    private const val ML = 48f
    private const val MR = 48f
    private const val MT = 56f
    private const val MB = 56f
    private const val CONTENT_W = (W - ML - MR).toInt()

    private const val INK = 0xFF1F2933.toInt()
    private const val BRAND = 0xFF1F2933.toInt()   // 文档正文不玩色：真机反馈彩色标题突兀
    private const val GRAY = 0xFF6B7280.toInt()

    fun write(out: File, title: String, blocks: JSONArray, baseDir: File): String =
        write(out, title, blocks, baseDir, lenient = false)

    /**
     * [lenient] 转换模式（docx_to_pdf 用）：
     *  - 预检不再一票否决——坏图/越不出的图单张记入 skipped_images 并从块里摘掉，其余照出。
     *    一份 30 页的 Word 因为一张坏图整份失败太狠；路径越界的检查保留，那是安全底线。
     *  - 画图阶段 decode 失败（预检过了但解码又翻车）静默跳过，同口径。
     * 写给模型自己用的（pdf_write）仍走严格模式：那是模型亲手给的图，给错了该让它知道。
     */
    fun write(out: File, title: String, blocks: JSONArray, baseDir: File, lenient: Boolean): String {
        // 预检 image 块：严格模式任何一张图越界/读不出/解不开，整份报错（和 docx_write 同口径）。
        // 不预检的后果是画到一半才发现——前几页已经画进 PdfDocument，退不回去，留半成品。
        // 宽容模式把坏图摘出来继续，最后在结果里列出跳过了哪几张。
        val skippedImages = ArrayList<String>()
        val effective = if (lenient) JSONArray() else blocks
        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            if (b.optString("type").lowercase() != "image") {
                if (lenient) effective.put(b)
                continue
            }
            val p = b.optString("path").trim()
            if (p.isEmpty()) {
                if (lenient) { skippedImages.add("(空路径)"); continue }
                return errJson("BAD_ARGS", "image 块必须给 path（工作台里的图片相对路径）")
            }
            val f = runCatching { File(baseDir, p).canonicalFile }.getOrNull()
            val rootP = baseDir.canonicalFile.path
            if (f == null || (f.path != rootP && !f.path.startsWith(rootP + File.separator))) {
                // 越界是安全底线，宽容模式也不放行——摘掉这张，不让整份失败，但单独记一笔
                if (lenient) { skippedImages.add(p); continue }
                return errJson("IMG_OUTSIDE", "图片路径越界：$p。只能引用工作台目录内的图片")
            }
            if (!f.isFile) {
                if (lenient) { skippedImages.add(p); continue }
                return errJson("IMG_MISSING", "图片不存在：$p")
            }
            val bytes = runCatching { f.readBytes() }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                if (lenient) { skippedImages.add(p); continue }
                return errJson("IMG_MISSING", "图片读不出来：$p")
            }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp == null) {
                if (lenient) { skippedImages.add(p); continue }
                return errJson("IMG_FORMAT", "认不出图片格式（只支持 PNG / JPEG）：$p")
            }
            bmp.recycle()
            if (lenient) effective.put(b)
        }

        val doc = PdfDocument()
        var pageNo = 0
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var y = 0f

        fun newPage() {
            page?.let { doc.finishPage(it) }
            pageNo += 1
            val p = doc.startPage(PdfDocument.PageInfo.Builder(W, H, pageNo).create())
            page = p
            canvas = p.canvas
            y = MT
            // 页脚页码
            val foot = TextPaint().apply {
                textSize = 8f; color = GRAY; isAntiAlias = true; textAlign = Paint.Align.CENTER
            }
            p.canvas.drawText("$pageNo", W / 2f, H - 28f, foot)
        }

        fun ensure(h: Float) {
            if (page == null || y + h > H - MB) newPage()
        }

        fun draw(text: CharSequence, size: Float, bold: Boolean, color: Int, indent: Float = 0f, extraTop: Float = 0f) {
            val paint = TextPaint().apply {
                textSize = size; this.color = color; isAntiAlias = true
                if (bold) typeface = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
            }
            val width = (CONTENT_W - indent).toInt()
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.25f)
                .build()
            val h = layout.height.toFloat()
            // 单块比整页还高：新开一页画（画不下的部分舍弃并继续）——正文按段落给，这几乎不会发生
            if (h > H - MT - MB) newPage()
            else ensure(h + extraTop)
            canvas!!.save()
            canvas!!.translate(ML + indent, y)
            layout.draw(canvas)
            canvas!!.restore()
            y += h + extraTop + 4f
        }

        /**
         * 代码块：等宽、浅灰底、保留缩进换行。逐行画——一段代码往往比一页高，
         * 整块画会在页尾被截断，按行流式排能自然跨页（底色随行分块补）。
         */
        fun drawCode(text: String) {
            val paint = TextPaint().apply {
                textSize = 8.5f; color = 0xFF3D4455.toInt(); isAntiAlias = true
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val bg = Paint().apply { color = 0xFFF2F4F8.toInt() }
            ensure(24f)
            var i = 0
            val lines = text.split('\n')
            while (i < lines.size) {
                if (y + 20f > H - MB) newPage()
                // 尽量把装得下的行凑成一页里的一个色块
                val chunk = ArrayList<StaticLayout>()
                var h = 0f
                while (i < lines.size) {
                    val l = lines[i]
                    val layout = StaticLayout.Builder
                        .obtain(l.ifEmpty { " " }, 0, maxOf(l.length, 1), paint, CONTENT_W - 16)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .build()
                    if (chunk.isNotEmpty() && y + h + layout.height + 8f > H - MB) break
                    chunk.add(layout); h += layout.height; i++
                }
                canvas!!.drawRect(ML, y - 4f, W - MR, y + h + 6f, bg)
                canvas!!.save()
                canvas!!.translate(ML + 8f, y)
                for (l in chunk) {
                    l.draw(canvas)
                    canvas!!.translate(0f, l.height.toFloat())
                }
                canvas!!.restore()
                y += h + 10f
            }
        }

        /**
         * image 块：等比缩进内容区（contain），最大占满一页；text 当图注居中画在图下。
         * 路径在预检里已经验证过，这里直接读。
         */
        fun drawImage(path: String, caption: String) {
            val bytes = File(baseDir, path).readBytes()
            val src = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            val capH = if (caption.isNotEmpty()) 16f else 0f
            val maxW = CONTENT_W.toFloat()
            val maxH = H - MT - MB - capH - 6f
            val scale = minOf(maxW / src.width, maxH / src.height, 1f)
            val dw = src.width * scale
            val dh = src.height * scale
            ensure(dh + capH + 8f)
            canvas!!.drawBitmap(
                src, null,
                android.graphics.RectF(ML, y, ML + dw, y + dh),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            )
            y += dh + 4f
            if (caption.isNotEmpty()) {
                // 图注居中：单独一支 paint 走 ALIGN_CENTER，别动 draw() 的全局口径
                val capPaint = TextPaint().apply {
                    textSize = 9f; color = GRAY; isAntiAlias = true
                }
                val cap = StaticLayout.Builder
                    .obtain(caption, 0, caption.length, capPaint, CONTENT_W)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build()
                canvas!!.save(); canvas!!.translate(ML, y); cap.draw(canvas); canvas!!.restore()
                y += cap.height.toFloat()
            }
            src.recycle()
        }

        /**
         * table 块：三线表（表头顶线粗、表头下线细、表尾底线粗），caption/text 当表题
         * 居中画在表上方。等宽列；单元格文字按列宽排，行高取该行最大格高；
         * 跨页时在新页顶画一条细线示意表在延续，不重复表头——列多要续表的场景
         * 让模型拆成几个表。
         */
        fun drawTable(head: JSONArray, rows: JSONArray, caption: String) {
            val cols = head.length()
            if (cols == 0) return
            val colW = CONTENT_W / cols.toFloat()
            fun cell(text: String, bold: Boolean): StaticLayout {
                val paint = TextPaint().apply {
                    textSize = 9.5f; color = INK; isAntiAlias = true
                    if (bold) typeface = android.graphics.Typeface.create(
                        android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
                }
                return StaticLayout.Builder
                    .obtain(text.ifEmpty { " " }, 0, maxOf(text.length, 1), paint, (colW - 10).toInt().coerceAtLeast(20))
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .build()
            }
            fun centered(text: String, size: Float, color: Int) {
                val paint = TextPaint().apply { textSize = size; this.color = color; isAntiAlias = true }
                val l = StaticLayout.Builder
                    .obtain(text, 0, text.length, paint, CONTENT_W)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build()
                ensure(l.height + 6f)
                canvas!!.save(); canvas!!.translate(ML, y); l.draw(canvas); canvas!!.restore()
                y += l.height + 4f
            }
            val line = Paint().apply { color = INK }
            fun hline(thick: Float) { canvas!!.drawRect(ML, y, W - MR, y + thick, line) }

            if (caption.isNotEmpty()) centered(caption, 9f, GRAY)
            // 表头
            val headCells = (0 until cols).map { cell(head.optString(it), true) }
            ensure(headCells.maxOf { it.height } + 14f)
            hline(1.6f); y += 4f
            canvas!!.save(); canvas!!.translate(ML + 5f, y)
            for (l in headCells) { l.draw(canvas); canvas!!.translate(colW, 0f) }
            canvas!!.restore()
            y += headCells.maxOf { it.height } + 6f
            hline(0.8f); y += 4f
            // 数据行
            for (r in 0 until rows.length()) {
                val row = rows.optJSONArray(r) ?: continue
                val cells = (0 until cols).map { c -> cell(row.optString(c), false) }
                val h = cells.maxOf { it.height } + 8f
                if (y + h > H - MB) {
                    newPage()
                    hline(0.8f); y += 4f   // 续表线
                }
                canvas!!.save(); canvas!!.translate(ML + 5f, y)
                for (l in cells) { l.draw(canvas); canvas!!.translate(colW, 0f) }
                canvas!!.restore()
                y += h
            }
            hline(1.6f)
            y += 16f
        }

        try {
            if (title.isNotBlank()) {
                draw(title, 22f, true, BRAND, extraTop = 6f)
                // 标题下一条浅灰分隔线
                ensure(10f)
                canvas!!.drawRect(ML, y, W - MR, y + 2.5f, Paint().apply { color = 0xFFBFBFBF.toInt() })
                y += 18f
            }

            for (i in 0 until effective.length()) {
                val b = effective.optJSONObject(i) ?: continue
                val type = b.optString("type", "p").lowercase()
                val text = b.optString("text").trim()
                when (type) {
                    "pagebreak" -> newPage()
                    "spacer" -> y += 12f
                    "h1" -> if (text.isNotEmpty()) draw(text, 18f, true, BRAND, extraTop = 8f)
                    "h2" -> if (text.isNotEmpty()) draw(text, 14.5f, true, BRAND, extraTop = 6f)
                    "h3" -> if (text.isNotEmpty()) draw(text, 12f, true, INK, extraTop = 5f)
                    "bullet" -> if (text.isNotEmpty()) {
                        draw("•  $text", 10.5f, false, INK, indent = 14f)
                    }
                    // 有序列表（docx_to_pdf 转换出的 number 块，num 是续好的编号）
                    "number" -> if (text.isNotEmpty()) {
                        draw("${b.optInt("num", 1)}.  $text", 10.5f, false, INK, indent = 14f)
                    }
                    // 带 run 级格式的正文（docx_to_pdf 转换出的 p+runs）：
                    // StaticLayout 原生吃 CharacterStyle，粗斜体用 StyleSpan 画进同一段排版
                    "p", "paragraph" -> {
                        val runs = b.optJSONArray("runs")
                        if (runs != null && runs.length() > 0) {
                            val rich = spanRuns(runs)
                            if (rich.isNotEmpty()) draw(rich, 11f, false, INK)
                        } else if (text.isNotEmpty()) draw(text, 11f, false, INK)
                    }
                    "quote" -> if (text.isNotEmpty()) draw(text, 10.5f, false, GRAY, indent = 14f)
                    "code", "pre", "codeblock" -> if (text.isNotEmpty()) drawCode(text)
                    // image/table 之前是静默跳过：走到 else、text 为空，什么都不画——
                    // 表题在、表格主体消失，模型还以为引擎坏了（2026-11-25 真机实录）
                    "image" -> drawImage(b.optString("path").trim(), text)
                    "table" -> drawTable(
                        b.optJSONArray("head") ?: JSONArray(),
                        b.optJSONArray("rows") ?: JSONArray(),
                        b.optString("caption", "").trim().ifEmpty { text }
                    )
                    else -> if (text.isNotEmpty()) draw(text, 11f, false, INK)
                }
            }
            page?.let { doc.finishPage(it) }

            out.parentFile?.mkdirs()
            out.outputStream().use { doc.writeTo(it) }
        } catch (e: Exception) {
            return JSONObject()
                .put("ok", false).put("code", "PDF_FAILED").put("error", e.message ?: "生成失败")
                .toString()
        } finally {
            doc.close()
        }

        // 预览图：前 3 页竖排一张 JPEG，落在 PDF 旁边（.preview.jpg 后缀），
        // PhoneToolbox 编码回传后立刻删掉——不会出现在工作台列表里
        val previewPath = runCatching { renderPreview(out) }.getOrNull()

        return JSONObject()
            .put("ok", true)
            .put("path", out.name)
            .put("pages", pageNo)
            .put("bytes", out.length())
            .apply {
                if (skippedImages.isNotEmpty()) {
                    put("skipped_images", JSONArray(skippedImages))
                    put("note", "有 ${skippedImages.size} 张图片取不出来已跳过，其余内容完整")
                }
                if (previewPath != null) put("preview_path", previewPath)
            }
            .toString()
    }

    /**
     * 用系统 PdfRenderer 把前 3 页渲染成一张竖排预览图。
     * 独立 runCatching 包裹：预览失败不影响 PDF 本身（它是给模型看的，不是交付物）。
     */
    private fun renderPreview(pdf: File): String? {
        val pfd = android.os.ParcelFileDescriptor.open(
            pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = android.graphics.pdf.PdfRenderer(pfd)
        try {
            val count = minOf(renderer.pageCount, 3)
            val pages = (0 until count).map { idx ->
                renderer.openPage(idx).use { page ->
                    val scale = 640f / page.width
                    val bmp = android.graphics.Bitmap.createBitmap(
                        640, (page.height * scale).toInt().coerceAtLeast(1),
                        android.graphics.Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(0xFFFFFFFF.toInt())
                    page.render(bmp, null, android.graphics.Matrix().apply { setScale(scale, scale) },
                        android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
            val totalH = pages.sumOf { it.height } + (pages.size - 1) * 8
            val combined = android.graphics.Bitmap.createBitmap(640, totalH, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(combined)
            c.drawColor(0xFFE8EAF0.toInt())
            var ty = 0f
            for ((i, bmp) in pages.withIndex()) {
                if (i > 0) ty += 8f
                c.drawBitmap(bmp, 0f, ty, null)
                ty += bmp.height
            }
            val f = File(pdf.parentFile, pdf.name + ".preview.jpg")
            f.outputStream().use { combined.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, it) }
            return f.absolutePath
        } finally {
            renderer.close()
            pfd.close()
        }
    }
}
