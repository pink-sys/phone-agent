package cn.wbphone.agent

import org.json.JSONObject

/**
 * 服务器浏览器（relay 的 `browse` 任务）在手机侧的那笔账（纯 JVM）。
 *
 * 为什么单独抽出来：这部分全是「读一份别人写的 JSON，翻译成一张卡」的判定——
 * 服务器的字段可能变（`status` 的词、`last_shot` 是字符串还是对象），
 * 一旦写进 RelayWatch（要联网）就只能靠真机试错。抽成纯函数之后，
 * harness 拿几段假 JSON 就能把「运行中 / 已接管 / 已结束」三种词钉死。
 *
 * 三条口径：
 *
 * 1. **状态词宽松判**。服务器用什么词我们不完全知道（done / error / stopped / user…），
 *    按「包含」匹配而不是等值，新词进来也不会被当成「运行中」一直转下去。
 * 2. **task_id 三路找**。`/run` 的返回体里本该有 `task_id`（relay.py 已改为透传），
 *    但脚本也可能只把服务器原文塞进 `stdout`，所以再加一层正文正则兜底。
 * 3. **卡片模型复用前台的**。前台那张卡（[BrowserCard.Snapshot]）已经写好了状态词优先级、
 *    地址截断、缩略图逻辑，服务器任务没理由再画一套长得不一样的——只多一个 `kind`，
 *    让 UI 知道该给「看直播」还是「回到浏览器」。
 */
object RelayCard {

    /** 云端服务器地址（与 skills/relay/relay.py 的 BASE 一致，走 HTTPS）。 */
    const val BASE = "https://yuesu-relay.duckdns.org"

    /** token 在技能包里的位置；和 relay.py 读的是同一个文件，不另存一份。 */
    const val TOKEN_FILE = "skills/relay/token.txt"

    /** 快照上的来源标记，UI 据此换按钮文案（「看直播」而不是「回到浏览器」）。 */
    const val KIND = "relay"

    /** 卡片标题：这是服务器上的浏览器，不是手机这台。 */
    const val TITLE = "服务器浏览器"

    /** 状态文件名的模板：`browse-<task_id>.json`（服务器写在 ~/relay/files/ 下）。 */
    fun statusFile(taskId: String): String = "browse-" + taskId + ".json"

    /**
     * 直播地址。**含 token，只能交给 WebView 打开**：不进模型上下文、不进聊天消息。
     * 拼法和 relay.py 的 `view` 完全一致，免得一个走脚本、一个走直连时对不上。
     */
    fun viewerUrl(token: String): String = BASE + "/stream/view?token=" + token

    /** 状态文件里我们真正要用的几个字段。 */
    data class Status(
        val status: String = "",
        val step: Int = 0,
        val total: Int = 0,
        val url: String = "",
        /** 服务器上的截图文件名（不是本地路径）。 */
        val shot: String = "",
        val error: String = "",
    )

    /** 卡上只有三种词（和前台那张卡一字不差）：运行中 / 已接管 / 已结束。 */
    enum class Phase { RUNNING, TAKEN, ENDED }

    /** 结束类的词。含 `end` 就够覆盖 ended / ending / finish…，不必逐个列全。 */
    private val ENDED_WORDS = listOf("done", "error", "fail", "stop", "end", "finish", "cancel", "complete", "exit")

    /**
     * 被挡住的词：人在直播页点了一下，服务器就把 agent 的步骤拒了。
     * `wait` 也算——「等用户」和「用户正在操作」对卡片来说是同一件事：现在不归 agent。
     */
    private val TAKEN_WORDS = listOf("user", "take", "control", "pause", "wait", "handover", "human")

    /**
     * 状态词 → 卡片的三态。
     *
     * 空串按「运行中」处理：状态文件刚创建、字段还没写全时，说「已结束」会骗人
     * （用户以为任务完了，其实刚开始跑）。
     */
    fun phase(status: String): Phase {
        val s = status.trim().lowercase()
        if (s.isEmpty()) return Phase.RUNNING
        if (ENDED_WORDS.any { s.contains(it) }) return Phase.ENDED
        if (TAKEN_WORDS.any { s.contains(it) }) return Phase.TAKEN
        return Phase.RUNNING
    }

    /**
     * 解析状态文件。没有 `status` 字段就当读不懂——返回 null 让调用方继续等，
     * 而不是画一张「运行中、没有地址」的空卡。
     */
    fun parse(json: String): Status? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!o.has("status")) return null
        return Status(
            status = o.optString("status"),
            step = o.optInt("step", 0),
            total = o.optInt("total", 0),
            url = o.optString("url"),
            shot = shotName(o.opt("last_shot")),
            error = o.optString("error").ifEmpty { o.optString("message") },
        )
    }

    /** `last_shot` 可能是文件名、相对路径，也可能是个带 name 的对象。统一取文件名。 */
    private fun shotName(v: Any?): String {
        val raw = when (v) {
            null, JSONObject.NULL -> ""
            is String -> v
            is JSONObject -> v.optString("name").ifEmpty { v.optString("path") }
            else -> ""
        }
        val s = raw.trim()
        if (s.isEmpty()) return ""
        return s.substringAfterLast('/').substringAfterLast('\\')
    }

    /**
     * 从 `relay` 工具的返回里抠 task_id。找不到就返回 null（那就是「这次不是 browse」，
     * 不是错误——relay 还干 health / jobs / get / put 的活）。
     */
    fun taskIdFrom(toolResult: String): String? {
        val o = runCatching { JSONObject(toolResult) }.getOrNull()
        if (o == null) return regexId(toolResult)
        for (k in listOf("task_id", "taskId", "task")) {
            val v = o.optString(k).trim()
            if (looksLikeId(v)) return v
        }
        // 明确是别的任务：不猜，免得把 hello 的输出当成 browse 去轮询
        val job = o.optString("job").trim()
        if (job.isNotEmpty() && job != "browse" && o.optString("action") != "get") return null
        for (k in listOf("stdout", "output", "result")) {
            val v = o.optString(k)
            if (v.isNotEmpty()) regexId(v)?.let { return it }
        }
        return regexId(toolResult)
    }

    /** 正文里的 `task_id`：兼容 JSON、K=V、`task_id: xxx` 三种写法。 */
    private fun regexId(text: String): String? {
        val m = ID_RE.find(text) ?: return null
        val v = m.groupValues[1]
        return if (looksLikeId(v)) v else null
    }

    private val ID_RE = Regex("""task_id["']?\s*[:=]\s*["']?([A-Za-z0-9_\-]{4,})""")

    private fun looksLikeId(v: String): Boolean =
        v.length >= 4 && v.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    /** 「3/7」这种步数条。没有总数就不显示——「0/0」比不显示更让人困惑。 */
    fun stepsText(step: Int, total: Int): String = if (total > 0) "$step/$total" else ""

    /**
     * 当前这一个服务器任务（可变状态机，对应前台的 [BrowserCard.Task]）。
     *
     * 为什么也要一个 id：卡片靠 id 对不上就知道「这是上一个任务的灰卡」。
     * 服务器换个 task_id 就是新卡，同一个 task_id 反复轮询只更新同一张。
     */
    class Task {
        var id: Long = 0L
            private set
        var session: String = ""
            private set
        var phase: Phase = Phase.RUNNING
            private set
        var url: String = ""
            private set
        var step: Int = 0
            private set
        var total: Int = 0
            private set
        /** 本地相对路径（工作台里的截图），给卡片解码用。 */
        var shot: String = ""
            private set
        /** 服务器上的截图文件名：名字没变就不重复下载。 */
        var shotName: String = ""
            private set
        var error: String = ""
            private set

        val ended: Boolean get() = phase == Phase.ENDED

        fun start(session: String) {
            id += 1
            this.session = session
            phase = Phase.RUNNING
            url = ""
            step = 0
            total = 0
            shot = ""
            shotName = ""
            error = ""
        }

        /**
         * 吃一次轮询结果。返回 true 表示这次真变了（地址 / 步数 / 状态 / 截图）——
         * 只有变化才刷界面，每 2.5 秒无条件重建一遍卡片会闪。
         */
        fun apply(s: Status, localShot: String = ""): Boolean {
            val before = listOf(phase.name, url, step.toString(), total.toString(), shot, error)
            phase = RelayCard.phase(s.status)
            if (s.url.isNotEmpty()) url = s.url
            if (s.total > 0) total = s.total
            if (s.step > 0) step = s.step
            if (s.shot.isNotEmpty()) {
                shotName = s.shot
                if (localShot.isNotEmpty()) shot = localShot
            }
            error = s.error
            val after = listOf(phase.name, url, step.toString(), total.toString(), shot, error)
            return before != after
        }

        fun snapshot(): BrowserCard.Snapshot = BrowserCard.Snapshot(
            taskId = id,
            session = session,
            url = url,
            title = TITLE,
            control = if (phase == Phase.TAKEN) "user" else "agent",
            paused = false,
            ended = ended,
            why = error,
            thumb = shot,
            kind = KIND,
            steps = RelayCard.stepsText(step, total),
        )
    }
}
