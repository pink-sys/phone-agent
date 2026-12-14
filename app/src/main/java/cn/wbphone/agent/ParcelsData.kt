package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** 一条物流轨迹（服务端 tracks 的一项）。context 已剥掉 HTML 标签。 */
data class ParcelTrack(val time: String, val context: String)

/**
 * 一个包裹。字段全部来自 uapis `get_misc_tracking_query`，加两个本地时间戳。
 *
 * `note` 是本地记的「上次刷新没成功」的原因——没有它，用户看到三天前的状态
 * 会以为是实时信息。
 */
data class Parcel(
    val no: String,
    val carrierCode: String,
    val carrierName: String,
    val statusCode: String,
    val statusText: String,
    val lastText: String,
    val lastTime: String,
    val delivered: Boolean,
    val tracks: List<ParcelTrack>,
    val addedAt: Long,
    val updatedAt: Long,
    val note: String = "",
) {

    fun toJson(): JSONObject {
        val arr = JSONArray()
        for (t in tracks) arr.put(JSONObject().put("time", t.time).put("context", t.context))
        return JSONObject()
            .put("no", no)
            .put("carrierCode", carrierCode)
            .put("carrierName", carrierName)
            .put("statusCode", statusCode)
            .put("statusText", statusText)
            .put("lastText", lastText)
            .put("lastTime", lastTime)
            .put("delivered", delivered)
            .put("tracks", arr)
            .put("addedAt", addedAt)
            .put("updatedAt", updatedAt)
            .put("note", note)
    }

    /** 一行摘要给列表用：「圆通速递 · 派件中」。 */
    fun headline(): String = listOf(carrierName.ifEmpty { "快递" }, statusText)
        .filter { it.isNotEmpty() }.joinToString(" · ")

    companion object {

        fun fromJson(o: JSONObject?): Parcel? {
            val src = o ?: return null
            val no = src.optString("no")
            if (no.isEmpty()) return null
            val arr = src.optJSONArray("tracks")
            val tracks = ArrayList<ParcelTrack>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    tracks.add(ParcelTrack(t.optString("time"), t.optString("context")))
                }
            }
            return Parcel(
                no = no,
                carrierCode = src.optString("carrierCode"),
                carrierName = src.optString("carrierName"),
                statusCode = src.optString("statusCode"),
                statusText = src.optString("statusText"),
                lastText = src.optString("lastText"),
                lastTime = src.optString("lastTime"),
                delivered = src.optBoolean("delivered"),
                tracks = tracks,
                addedAt = src.optLong("addedAt"),
                updatedAt = src.optLong("updatedAt"),
                note = src.optString("note"),
            )
        }

        /**
         * 把 `get_misc_tracking_query` 的 body 合并到已有记录上。
         *
         * 轨迹 `tracks` 是**最新在前**（2026-11-26 实调核对），界面直接照原序画。
         * 服务端不给轨迹时（只有 status）也要能落地：lastText 退回 status 文本。
         */
        fun merge(base: Parcel, body: JSONObject): Parcel {
            val code = body.optString("carrier_code").ifEmpty { base.carrierCode }
            val name = body.optString("carrier_name").ifEmpty { base.carrierName }
            val statusCode = body.optString("status_code")
            val statusRaw = body.optString("status")
            val arr = body.optJSONArray("tracks")
            val tracks = ArrayList<ParcelTrack>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val ctx = ParcelBook.stripHtml(t.optString("context"))
                    if (ctx.isEmpty()) continue
                    tracks.add(ParcelTrack(t.optString("time"), ctx))
                }
            }
            val statusText = ParcelBook.statusZh(statusCode, statusRaw)
            val delivered = body.optBoolean("is_completed", false) ||
                statusCode == "delivered" || statusText.contains("签收")
            return base.copy(
                carrierCode = code,
                carrierName = name,
                statusCode = statusCode,
                statusText = statusText,
                lastText = tracks.firstOrNull()?.context ?: ParcelBook.stripHtml(statusRaw),
                lastTime = tracks.firstOrNull()?.time ?: body.optString("completed_at"),
                delivered = delivered,
                tracks = tracks,
                updatedAt = System.currentTimeMillis(),
                note = "",
            )
        }
    }
}

/**
 * 包裹本：`extensions/parcels/parcels.json`。
 *
 * 纯 JVM（org.json + java.io），桌面可测——单号校验、去重、HTML 剥除、状态归一、
 * 「在途/已签收」统计这些规则不该等真机试。
 *
 * 额度提醒（2026-11-26 实调）：uapis 的物流查询对未登录访客是 **2 次/月**，
 * 用超了返回 VISITOR_MONTHLY_LIMIT_EXCEEDED。所以界面不做「进页面自动刷全部」
 * ——两次就把额度烧光。刷新必须由用户点。
 */
class ParcelBook(private val root: File) {

    companion object {
        private val LOCK = Any()

        /** 单号最短长度：低于这个基本是误输入（真实单号 10~20 位）。 */
        const val MIN_NO_LEN = 8

        /** 额度用尽的错误码（uapis 访客限制）。 */
        const val CODE_QUOTA = "VISITOR_MONTHLY_LIMIT_EXCEEDED"

        fun normalize(no: String): String = no.trim().replace(" ", "").uppercase(Locale.US)

        /** 粗校验：够长、只含字母数字。识别接口对 "abc" 也会给个百世快递，不能全信它。 */
        fun looksLikeTrackingNo(no: String): Boolean {
            val n = normalize(no)
            if (n.length < MIN_NO_LEN || n.length > 32) return false
            return n.all { it.isDigit() || (it in 'A'..'Z') }
        }

        /**
         * 剥 HTML 标签 + 解常见实体。
         *
         * 为什么必须剥：uapis 的轨迹 context 里塞着
         * `<a href="tel:18521118956">18521118956</a>`（还会嵌套坏标签），
         * 直接摆到界面上就是一屏标签。
         */
        fun stripHtml(s: String): String {
            var t = s
            repeat(2) {
                t = t.replace(Regex("<[^>]*>"), "")
                t = t.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&#39;", "'")
                    .replace("&apos;", "'").replace("&nbsp;", " ")
                    .replace("&amp;", "&")
            }
            return t.replace(Regex("\\s+"), " ").trim()
        }

        /** status_code → 人话。认不出的用服务端 status 原文，再不行就当在途。 */
        fun statusZh(code: String, fallback: String = ""): String = when (code) {
            "delivered" -> "已签收"
            "transit", "in_transit", "transporting" -> "运输中"
            "delivering", "out_for_delivery" -> "派件中"
            "collected", "picked_up" -> "已揽收"
            "pending", "created", "info_received" -> "已下单"
            "returned", "returning" -> "退回中"
            "exception" -> "异常"
            else -> fallback.ifEmpty { "在途" }
        }
    }

    private val file: File get() = File(root, "extensions/parcels/parcels.json")

    private fun read(): JSONArray {
        if (!file.isFile) return JSONArray()
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("parcels") }
            .getOrNull() ?: JSONArray()
    }

    private fun write(arr: JSONArray) {
        file.parentFile?.mkdirs()
        val body = JSONObject().put("parcels", arr).toString()
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching { tmp.writeText(body, Charsets.UTF_8) }
        if (!tmp.renameTo(file)) {
            runCatching { file.writeText(body, Charsets.UTF_8) }
            tmp.delete()
        }
    }

    fun list(): List<Parcel> = synchronized(LOCK) {
        val arr = read()
        val out = ArrayList<Parcel>(arr.length())
        for (i in 0 until arr.length()) {
            Parcel.fromJson(arr.optJSONObject(i))?.let { out.add(it) }
        }
        // 在途在前，同组按最近更新排——签收的沉底，用户主要看在途的
        out.sortedWith(compareBy<Parcel> { it.delivered }.thenByDescending { it.updatedAt })
    }

    fun find(no: String): Parcel? = list().firstOrNull { it.no == normalize(no) }

    /** 新增或更新一条。返回 true = 这是一张新单号。 */
    fun upsert(p: Parcel): Boolean = synchronized(LOCK) {
        val arr = read()
        var found = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("no") == p.no) {
                arr.put(i, p.toJson())
                found = true
                break
            }
        }
        if (!found) arr.put(p.toJson())
        write(arr)
        !found
    }

    fun remove(no: String): Boolean = synchronized(LOCK) {
        val n = normalize(no)
        val arr = read()
        val out = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("no") == n) {
                removed = true
            } else {
                out.put(o)
            }
        }
        if (removed) write(out)
        removed
    }

    /** 卡片封面：「2 个在途 · 1 个已签收」。一个包裹都没有时返回 null。 */
    fun headline(): String? = synchronized(LOCK) {
        val all = list()
        if (all.isEmpty()) return null
        val moving = all.count { !it.delivered }
        val done = all.count { it.delivered }
        when {
            moving == 0 && done == 0 -> null
            done == 0 -> "$moving 个在途"
            moving == 0 -> "$done 个已签收"
            else -> "$moving 个在途 · $done 个已签收"
        }
    }

    /** 封面第二行：「圆通速递 · 派件中」。 */
    fun latestLine(): String? = synchronized(LOCK) {
        list().firstOrNull { !it.delivered }?.headline() ?: list().firstOrNull()?.headline()
    }
}
