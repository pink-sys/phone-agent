package cn.wbphone.agent

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP（Model Context Protocol）客户端：把外部的工具服务接进月溯的工具表。
 *
 * 定位（2026-11-25 方案讨论定下的边界）：
 *  - **只做 HTTP 传输**。MCP 官方还有 stdio 传输（本地拉起子进程），但 Android 没有
 *    那套进程生态，stdio 在手机上是死路——协议层照 Streamable HTTP 实现。
 *  - **客户端不做常驻连接**。每次请求都是独立的 HTTP POST（带上 initialize 拿到的
 *    会话头），服务端挂了下一次调用才知道，不重连不重试——工具调用本身有超时，
 *    模型看到 MCP_FAIL 能自己决定要不要再试。
 *  - **信任模型**：服务是用户在工作台 `mcp.json` 里配的、设置开关用户自己开的。
 *    客户端不审查服务返回什么——模型会看到内容，用户会看到模型用它干了什么。
 *
 * 配置（工作台根目录 `mcp.json`）：
 *
 *     {"servers": [
 *       {"name": "weather", "url": "https://host/mcp",
 *        "headers": {"Authorization": "Bearer xxx"}}
 *     ]}
 *
 * headers 里可能有凭证，所以日志里**永不打印请求头**。
 *
 * 纯 JVM（HttpURLConnection + org.json），桌面 harness 可以起一个假服务直接测。
 */
/**
 * mcp.json 里的一个服务。`tools` 是可选的**工具白名单**：非空时只注册列出的那些。
 * 为什么需要：聚合型服务一个 URL 就带几十上百个工具（uapis 有 115 个），不筛的话
 * 注册表会被「JSON 格式化、时间戳转换」这类占满，真正想要的天气/热榜连位置都没有。
 */
data class McpServer(
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val tools: List<String> = emptyList(),
)

class McpClient(
    /** 服务名（配置里的 name），注册工具时用作前缀。 */
    val serverName: String,
    /** MCP 端点 URL（Streamable HTTP 单端点）。 */
    private val url: String,
    /** 额外请求头（鉴权等）。永不写日志。 */
    private val extraHeaders: Map<String, String> = emptyMap(),
    /** 握手/列表的超时。调用类请求用 [callTimeoutMs]。 */
    private val handshakeTimeoutMs: Int = 8_000,
    private val callTimeoutMs: Int = 60_000,
) {

    /** 服务器声明的一个工具（tools/list 的条目）。 */
    data class McpToolDef(
        val name: String,
        val desc: String,
        /** inputSchema 原样 JSON 字符串（JSON Schema 对象）。 */
        val schemaJson: String,
    )

    /** 握手结果。失败时 [error] 说人话，[tools] 为空。 */
    data class ConnectResult(
        val ok: Boolean,
        val error: String = "",
        val serverInfo: String = "",
        val tools: List<McpToolDef> = emptyList(),
    )

    /** initialize 拿到的会话头，后续请求原样带回。 */
    private var sessionId: String? = null
    private var nextId = 1

    /**
     * 握手 + 工具发现：initialize → notifications/initialized → tools/list（带分页）。
     * 任何一步失败都整包失败并说清是哪步——模型或用户看到才知道该查网络还是查配置。
     */
    fun connect(): ConnectResult {
        val init = rpc(
            "initialize",
            JSONObject()
                .put("protocolVersion", PROTOCOL_VERSION)
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "yuesu").put("version", "1.7")),
            handshakeTimeoutMs,
        )
        if (init == null) return ConnectResult(false, "服务没响应 initialize（地址不对、服务没起、或超时 ${handshakeTimeoutMs / 1000} 秒）")
        val err = init.optJSONObject("error")
        if (err != null) return ConnectResult(false, "initialize 被拒：" + err.optString("message").ifEmpty { err.toString() })
        val result = init.optJSONObject("result") ?: return ConnectResult(false, "initialize 返回里没有 result")
        val info = result.optJSONObject("serverInfo")
        val serverInfo = listOfNotNull(
            info?.optString("title")?.takeIf { it.isNotEmpty() } ?: info?.optString("name")?.takeIf { it.isNotEmpty() },
            info?.optString("version")?.takeIf { it.isNotEmpty() },
        ).joinToString(" ")

        // notifications/initialized：无 id、无响应体。失败不致命——不少服务不校验这步。
        runCatching { notify("notifications/initialized") }

        // tools/list 带分页（cursor）：服务可能一次只吐一页，跟完为止。总量在上层闸。
        val tools = ArrayList<McpToolDef>()
        var cursor = ""
        for (page in 0 until 20) {
            val params = JSONObject()
            if (cursor.isNotEmpty()) params.put("cursor", cursor)
            val resp = rpc("tools/list", params, handshakeTimeoutMs)
                ?: return ConnectResult(false, "tools/list 没响应", serverInfo)
            val e = resp.optJSONObject("error")
            if (e != null) return ConnectResult(false, "tools/list 被拒：" + e.optString("message").ifEmpty { e.toString() }, serverInfo)
            val r = resp.optJSONObject("result") ?: break
            val toolsArr = r.optJSONArray("tools")
            for (i in 0 until (toolsArr?.length() ?: 0)) {
                val t = toolsArr?.optJSONObject(i) ?: continue
                val schema = t.optJSONObject("inputSchema")
                tools.add(
                    McpToolDef(
                        name = t.optString("name"),
                        desc = t.optString("description", "").take(200),
                        schemaJson = schema?.toString() ?: JSONObject().put("type", "object").toString(),
                    )
                )
            }
            cursor = r.optString("nextCursor", "")
            if (cursor.isEmpty()) break
        }
        return ConnectResult(true, serverInfo = serverInfo, tools = tools)
    }

    /**
     * 调一个工具（tools/call）。返回给模型看的 JSON 文本：
     * 文本块拼成 text，isError 原样透传成 ok:false（模型要能看出「调用通了但工具报错」）。
     */
    fun callTool(toolName: String, argumentsJson: String): String {
        val args = runCatching { JSONObject(argumentsJson) }.getOrElse { JSONObject() }
        val resp = rpc(
            "tools/call",
            JSONObject().put("name", toolName).put("arguments", args),
            callTimeoutMs,
        ) ?: return Mcp.errJson("MCP_FAIL", "服务没响应 tools/call（超时 ${callTimeoutMs / 1000} 秒或连接断了）")
        val e = resp.optJSONObject("error")
        if (e != null) {
            return Mcp.errJson("MCP_ERROR", "服务返回错误：" + e.optString("message").ifEmpty { e.toString() })
        }
        val result = resp.optJSONObject("result")
            ?: return Mcp.errJson("MCP_ERROR", "tools/call 返回里没有 result")
        val out = JSONObject()
        val content = result.optJSONArray("content")
        val texts = ArrayList<String>()
        if (content != null) {
            for (i in 0 until content.length()) {
                val c = content.optJSONObject(i) ?: continue
                if (c.optString("type") == "text") texts.add(c.optString("text"))
            }
        }
        out.put("ok", !result.optBoolean("isError", false))
        out.put("text", if (texts.isEmpty()) result.optJSONObject("structuredContent")?.toString() ?: "" else texts.joinToString("\n"))
        if (result.optBoolean("isError", false)) out.put("note", "调用通了，但工具自己报了错（见 text）")
        return out.toString()
    }

    /**
     * 发一条 JSON-RPC 请求并收响应。返回 null = 传输层失败（连不上/超时/非 JSON）。
     * SSE 形式的响应（data: 行）也解析——Streamable HTTP 允许服务端用流式回。
     */
    private fun rpc(method: String, params: JSONObject, timeoutMs: Int): JSONObject? {
        return runCatching {
            val body = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", nextId++)
                .put("method", method)
                .put("params", params)
            val resp = post(body.toString(), timeoutMs, expectBody = true) ?: return null
            parseRpcResponse(resp)
        }.getOrNull()
    }

    /** 通知（无 id，无响应）。失败静默——通知本来就不保证回执。 */
    private fun notify(method: String) {
        val body = JSONObject().put("jsonrpc", "2.0").put("method", method)
        runCatching { post(body.toString(), handshakeTimeoutMs, expectBody = false) }
    }

    private fun post(body: String, timeoutMs: Int, expectBody: Boolean): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = handshakeTimeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            // 规范要求客户端两个都接受：服务端可以选 JSON 或 SSE 回
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            conn.setRequestProperty("MCP-Protocol-Version", PROTOCOL_VERSION)
            sessionId?.takeIf { it.isNotEmpty() }?.let { conn.setRequestProperty(SESSION_HEADER, it) }
            for ((k, v) in extraHeaders) conn.setRequestProperty(k, v)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            // 会话头只在响应头里，跟状态码无关，先收下
            val sid = conn.getHeaderField(SESSION_HEADER)
            if (!sid.isNullOrEmpty()) sessionId = sid
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                // 404/400 常见原因：端点写错（指向了 /sse 而不是 POST 端点）
                return null
            }
            if (!expectBody) return ""
            val stream = runCatching { conn.inputStream }.getOrNull() ?: return ""
            return stream.readBytes().toString(Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    /** 响应可能是纯 JSON，也可能是 SSE（event:/data: 行）——两种都接。 */
    private fun parseRpcResponse(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) return runCatching { JSONObject(trimmed) }.getOrNull()
        if (trimmed.startsWith("event:") || trimmed.startsWith("data:")) {
            // 取最后一条带 result/error 的 data 行（中间可能是别的通知）
            var found: JSONObject? = null
            for (line in trimmed.split('\n')) {
                val s = line.trim()
                if (!s.startsWith("data:")) continue
                val data = s.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val o = runCatching { JSONObject(data) }.getOrNull() ?: continue
                if (o.has("result") || o.has("error")) found = o
            }
            return found
        }
        return null
    }

    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val SESSION_HEADER = "MCP-Session-Id"

        /** 从工作台根目录读配置。没有/解析不了都返回空表——配置是可选能力。 */
        fun loadConfig(root: File): List<McpServer> {
            val f = File(root, "mcp.json")
            if (!f.isFile) return emptyList()
            val parsed = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return emptyList()
            val arr = parsed.optJSONArray("servers") ?: return emptyList()
            val out = ArrayList<McpServer>()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val name = s.optString("name").trim()
                val u = s.optString("url").trim()
                if (name.isEmpty() || !u.startsWith("http")) continue
                val headers = HashMap<String, String>()
                val h = s.optJSONObject("headers")
                if (h != null) for (k in h.keys()) headers[k] = h.optString(k)
                val tools = ArrayList<String>()
                val ta = s.optJSONArray("tools")
                if (ta != null) {
                    for (j in 0 until ta.length()) {
                        val n = ta.optString(j).trim()
                        if (n.isNotEmpty()) tools.add(n)
                    }
                }
                out.add(McpServer(name, u, headers, tools))
            }
            return out
        }
    }
}

/** MCP 工具层的公共小件（错误 JSON、名字消毒、上限）。 */
object Mcp {
    /** 最多**同时启用**几个服务（mcp.json 库存里可以存更多，没启用不占这个数）。 */
    const val MAX_SERVERS = 4

    /** 单个服务最多注册几个工具。再多是服务的自由，不是月溯工具表的。 */
    const val MAX_TOOLS_PER_SERVER = 10

    /** 所有 MCP 服务加起来最多占工具表几个位置（每轮都发，得有闸）。 */
    const val MAX_TOOLS = 12

    fun errJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()

    /**
     * 工具注册名：`mcp_<服务>_<工具>`，全部消毒成 [a-z0-9_]。
     * 为什么加前缀：服务的工具名是不可信输入，可能撞内置（fs_read）或技能工具——
     * 前缀 + 消毒让 MCP 永远抢不走已有工具的名字。
     *
     * 截断口径（工具名取前 12 + `_` + 后 5）：实锤 bug——uapis 的
     * get_misc_tracking_query / detect / carriers 前 18 字符全是 `get_misc_tracking_`，
     * 一刀截 18 后注册名完全相同，去重逻辑把后两个当已存在静默丢掉（查包裹卡
     * 两个工具只能注册上一个）。改取「头 + 尾」后三者变成 …_query / …_etect / …_riers，
     * 互不相同；模型看到的名字变了没有影响，mcp.json 白名单存的是服务端原始名，
     * 也不受影响。服务名没有已知的同前缀场景，维持截 18。
     */
    fun registeredName(server: String, tool: String): String {
        fun clean(s: String) = s.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_')
        val srv = clean(server).take(18).ifEmpty { "srv" }
        val t = clean(tool)
        val tShort = if (t.length <= 18) t else t.take(12) + "_" + t.takeLast(5)
        return ("mcp_" + srv + "_" + tShort).take(48)
    }
}
