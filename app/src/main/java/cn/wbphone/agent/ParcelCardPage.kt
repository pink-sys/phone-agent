package cn.wbphone.agent

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * 查包裹详情页（工具卡）：输入单号 → 识别快递公司 → 查物流 → 攒成在途列表。
 *
 * **额度是这张卡的现实约束**：uapis 物流查询对未登录访客是 2 次/月
 * （2026-11-26 实调，超了返 VISITOR_MONTHLY_LIMIT_EXCEEDED）。所以和设计文档
 * 「打开详情页刷新全部在途」不同，这里**进页面只读本地**，刷新一律手点——
 * 否则进两次就把一个月的额度花完了。额度用尽时明确说清楚，不假装是网络问题。
 */
class ParcelCardPage(
    private val act: Activity,
    private val book: ParcelBook,
    private val call: (String, String, JSONObject) -> String,
    private val onBack: () -> Unit,
    private val onSettings: () -> Unit,
    private val onChanged: () -> Unit,
) : CardPage {

    private val frame = CardFrame(act, "查包裹", onBack)
    override val root: View get() = frame.root

    private val dp = { v: Int -> Ui.dp(act, v) }
    private val listHolder = Ui.column(act)
    private val expanded = HashSet<String>()
    private val refreshBtn: Button
    private val note: TextView
    private var busy = false
    private lateinit var input: EditText

    init {
        buildInput()
        frame.body.addView(listHolder)
        refreshBtn = Ui.ghostButton(act, "刷新在途包裹", height = 46) { refreshAll() }
        frame.foot.addView(refreshBtn)
        note = Ui.text(act, "", 10.5f, Ui.INK4).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        }
        frame.foot.addView(note)
        renderList()
    }

    override fun dispose() {
        frame.dispose()
    }

    // ---------------------------------------------------------------- 输入区

    private fun buildInput() {
        val block = Ui.column(act)
        block.setPadding(dp(2), dp(4), dp(2), dp(2))

        val row = Ui.row(act)
        input = EditText(act).apply {
            hint = "运单号（如 YT1234567890123）"
            setSingleLine(true)
            textSize = 14f
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            background = Ui.solid(act, Ui.CARD, 12, Ui.LINE, 1)
            setPadding(dp(13), dp(11), dp(13), dp(11))
        }
        row.addView(input, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        val addBtn = Ui.text(act, "添加", 13.5f, 0xFFFFFFFF.toInt(), true).apply {
            gravity = Gravity.CENTER
            background = Ui.brand(act, 12)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener { add(input.text.toString()) }
        }
        row.addView(addBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        block.addView(row)

        block.addView(Ui.text(act,
            "物流查询访客每月只有 2 次，所以不会自动刷新，要更新点底部按钮。",
            10f, Ui.INK4).apply { setPadding(dp(4), dp(8), dp(4), 0) })
        frame.body.addView(block)
    }

    // ---------------------------------------------------------------- 列表

    private fun renderList() {
        listHolder.removeAllViews()
        val all = book.list()
        if (all.isEmpty()) {
            listHolder.addView(Ui.spacer(act, dp(34)))
            listHolder.addView(Ui.text(act, "还没有包裹", 14f, Ui.INK2, true).apply {
                gravity = Gravity.CENTER
            })
            listHolder.addView(Ui.text(act, "把运单号贴在上面，会自动识别是哪家快递", 11.5f, Ui.INK3).apply {
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(7), dp(20), 0)
            })
            syncNote()
            return
        }
        for ((i, p) in all.withIndex()) {
            listHolder.addView(buildParcelCard(p), Ui.margin(act, top = if (i == 0) dp(12) else dp(9)))
        }
        syncNote()
    }

    private fun buildParcelCard(p: Parcel): View {
        val card = Ui.column(act)
        card.background = Ui.solid(act, Ui.CARD, 16, Ui.LINE, 1)
        card.setPadding(dp(14), dp(12), dp(14), dp(12))

        val head = Ui.row(act, Gravity.TOP)
        val col = Ui.column(act)
        val titleRow = Ui.row(act)
        titleRow.addView(Ui.text(act, p.carrierName.ifEmpty { "待识别" }, 13.5f, Ui.INK, true))
        val st = statusChip(p)
        titleRow.addView(st, Ui.margin(act, left = 8).apply {
            width = ViewGroup.LayoutParams.WRAP_CONTENT
        })
        col.addView(titleRow)
        col.addView(Ui.text(act, p.no, 10.5f, Ui.INK4).apply { setPadding(0, dp(4), 0, 0) })
        if (p.lastText.isNotEmpty()) {
            col.addView(Ui.text(act, p.lastText, 11.5f, Ui.INK2).apply {
                setPadding(0, dp(7), 0, 0)
                maxLines = if (expanded.contains(p.no)) 6 else 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(dp(3).toFloat(), 1f)
            })
        }
        val meta = ArrayList<String>()
        if (p.lastTime.isNotEmpty()) meta.add(p.lastTime)
        if (p.note.isNotEmpty()) meta.add(p.note)
        if (meta.isNotEmpty()) {
            col.addView(Ui.text(act, meta.joinToString(" · "), 10f,
                if (p.note.isEmpty()) Ui.INK4 else Ui.WARN).apply {
                setPadding(0, dp(6), 0, 0)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        head.addView(col, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(act, if (expanded.contains(p.no)) "⌃" else "⌄", 13f, Ui.INK4).apply {
            setPadding(dp(8), dp(2), 0, 0)
        })
        card.addView(head)
        card.setOnClickListener {
            if (expanded.contains(p.no)) expanded.remove(p.no) else expanded.add(p.no)
            renderList()
        }

        if (!expanded.contains(p.no)) return card

        // 展开：完整时间线（服务端最新在前，照原序）+ 两个动作
        if (p.tracks.isNotEmpty()) {
            card.addView(View(act).apply { setBackgroundColor(Ui.LINE) },
                Ui.margin(act, top = 10).apply { height = dp(1) })
            for (t in p.tracks) {
                val line = Ui.column(act)
                line.setPadding(0, dp(9), 0, 0)
                line.addView(Ui.text(act, t.time, 10f, Ui.INK4))
                line.addView(Ui.text(act, t.context, 11.5f, Ui.INK2).apply {
                    setPadding(0, dp(3), 0, 0)
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
                card.addView(line)
            }
        } else {
            card.addView(Ui.text(act, "还没有轨迹。刚发出的件可能要等半天才有第一条。", 11f, Ui.INK3).apply {
                setPadding(0, dp(10), 0, 0)
            })
        }

        val actions = Ui.row(act)
        actions.setPadding(0, dp(10), 0, 0)
        actions.addView(Ui.textButton(act, if (p.delivered) "再查一次" else "刷新这个", Ui.BRAND, 12f) {
            queryOne(p.no, p.carrierCode, announce = true)
        })
        actions.addView(Ui.textButton(act, "删除", Ui.DANGER, 12f) { confirmRemove(p) })
        card.addView(actions)
        return card
    }

    private fun statusChip(p: Parcel): TextView {
        val (fg, bg) = when {
            p.statusText == "查询失败" -> Ui.WARN to Ui.WARN_BG
            p.delivered -> Ui.OK to Ui.OK_BG
            p.statusText == "异常" -> Ui.DANGER to Ui.WARN_BG
            p.statusText == "查询中" -> Ui.INK3 to Ui.SOFT
            else -> Ui.ON_BRAND_BG to Ui.BRAND_BG
        }
        return Ui.text(act, p.statusText, 10f, fg, true).apply {
            gravity = Gravity.CENTER
            background = Ui.solid(act, bg, 8)
            setPadding(dp(7), dp(3), dp(7), dp(3))
        }
    }

    // ---------------------------------------------------------------- 动作

    private fun add(raw: String) {
        val no = ParcelBook.normalize(raw)
        if (!ParcelBook.looksLikeTrackingNo(no)) {
            Toast.makeText(act, "单号看着不对：至少 8 位字母数字", Toast.LENGTH_SHORT).show()
            return
        }
        if (book.find(no) != null) {
            Toast.makeText(act, "这个单号已经在列表里了", Toast.LENGTH_SHORT).show()
            expanded.add(no)
            renderList()
            return
        }
        val now = System.currentTimeMillis()
        book.upsert(Parcel(no, "", "", "", "查询中", "", "", false,
            emptyList(), now, now, ""))
        expanded.add(no)
        input.setText("")
        renderList()
        queryOne(no, "", announce = false)
    }

    /** 查一个包裹：先识别公司（失败不阻塞，query 自己也能识别），再查物流。 */
    private fun queryOne(no: String, carrierCode: String, announce: Boolean) {
        if (busy) {
            Toast.makeText(act, "正在查上一个，稍等", Toast.LENGTH_SHORT).show()
            return
        }
        setBusy(true)
        Thread {
            var code = carrierCode
            if (code.isEmpty()) {
                val d = ExtCards.PARCEL_DETECT
                val raw = runCatching { call(d.server, d.tool, ExtCards.parcelDetectArgs(no)) }
                    .getOrElse { Mcp.errJson("MCP_FAIL", it.message ?: "识别失败") }
                code = runCatching {
                    CardTool.unwrap(raw, "识别快递公司").optString("carrier_code")
                }.getOrDefault("")
            }
            val q = ExtCards.PARCEL_QUERY
            val raw = runCatching { call(q.server, q.tool, ExtCards.parcelQueryArgs(no, code)) }
                .getOrElse { Mcp.errJson("MCP_FAIL", "调用异常：${it.message ?: it.javaClass.simpleName}") }
            act.runOnUiThread {
                if (!frame.alive) return@runOnUiThread
                setBusy(false)
                val base = book.find(no)
                if (base == null) return@runOnUiThread
                try {
                    val body = CardTool.unwrap(raw, "物流查询")
                    book.upsert(Parcel.merge(base.copy(carrierCode = code), body))
                    if (announce) Toast.makeText(act, "已更新", Toast.LENGTH_SHORT).show()
                } catch (e: CardToolError) {
                    book.upsert(base.copy(
                        carrierCode = code,
                        statusText = "查询失败",
                        note = humanError(e.code, e.message),
                        updatedAt = System.currentTimeMillis(),
                    ))
                    if (announce) Toast.makeText(act, humanError(e.code, e.message), Toast.LENGTH_LONG).show()
                }
                renderList()
                onChanged()
            }
        }.start()
    }

    /** 刷新全部在途。串行——额度就那么点，并发只会更快撞墙。 */
    private fun refreshAll() {
        val moving = book.list().filter { !it.delivered }
        if (moving.isEmpty()) {
            Toast.makeText(act, if (book.list().isEmpty()) "先添加一个运单号" else "没有在途的包裹",
                Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        setBusy(true)
        Thread {
            var okCount = 0
            var lastErr = ""
            var quotaHit = false
            for (p in moving) {
                if (quotaHit) break
                val q = ExtCards.PARCEL_QUERY
                val raw = runCatching { call(q.server, q.tool, ExtCards.parcelQueryArgs(p.no, p.carrierCode)) }
                    .getOrElse { Mcp.errJson("MCP_FAIL", it.message ?: "调用异常") }
                try {
                    val body = CardTool.unwrap(raw, "物流查询")
                    book.upsert(Parcel.merge(p, body))
                    okCount++
                } catch (e: CardToolError) {
                    lastErr = humanError(e.code, e.message)
                    if (isQuota(e.code)) quotaHit = true
                    book.upsert(p.copy(statusText = "查询失败", note = lastErr,
                        updatedAt = System.currentTimeMillis()))
                }
            }
            val quota = quotaHit
            val err = lastErr
            val ok = okCount
            act.runOnUiThread {
                if (!frame.alive) return@runOnUiThread
                setBusy(false)
                renderList()
                onChanged()
                val msg = when {
                    quota -> QUOTA_HINT
                    ok == moving.size -> "已刷新 $ok 个"
                    ok > 0 -> "更新了 $ok 个，其余没查到：$err"
                    else -> "没查到：$err"
                }
                Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun confirmRemove(p: Parcel) {
        Dlg.alert(act) {
            title = "删除这个包裹？"
            message = "${p.carrierName.ifEmpty { "这个单号" }} · ${p.no}\n只删本机记录，不影响快递本身。"
            positive = "删除"
            danger = true
            onPositive = {
                book.remove(p.no)
                expanded.remove(p.no)
                renderList()
                onChanged()
            }
            negative = "取消"
        }
    }

    // ---------------------------------------------------------------- 状态与文案

    private fun setBusy(v: Boolean) {
        busy = v
        refreshBtn.isEnabled = !v
        refreshBtn.text = if (v) "查询中…" else "刷新在途包裹"
        refreshBtn.alpha = if (v) 0.6f else 1f
    }

    private fun syncNote() {
        note.text = if (busy) "正在查…" else "物流查询访客额度 2 次/月 · 手动刷新"
    }

    private fun isQuota(code: String) = code == ParcelBook.CODE_QUOTA || code.contains("LIMIT_EXCEEDED")

    /** 把服务端的错误码翻成用户能懂、且知道下一步做什么的话。 */
    private fun humanError(code: String, message: String): String = when {
        isQuota(code) -> QUOTA_HINT
        code == "NO_TRACKING_DATA" -> "还没有物流轨迹（新单号可能尚未上传）"
        message.contains("手机尾号") -> "这家快递要手机尾号才能查，暂时查不了"
        message.length > 60 -> message.take(58) + "…"
        else -> message.ifEmpty { "查询失败" }
    }

    private companion object {
        const val QUOTA_HINT =
            "物流查询访客每月只有 2 次，本月已用完（下月 1 日恢复）。想常用：在 设置 · MCP 里给 uapis 加 API Key。"
    }
}
