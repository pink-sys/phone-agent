package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 会话结束复盘：让模型把对话里值得跨会话记的偏好、决定、兴趣、待办、事实挑出来。
 *
 * 为什么不在每一轮做：每轮多一次模型调用，成本直接翻倍。复盘放在会话边界
 * （切会话 / 开新会话 / App 退到后台）跑一次，配合条数与时间间隔两道闸。
 *
 * 为什么不让模型直接写 memory.md：写入口只留 [Memory.append] 一处，
 * 去重、长度、400 行上限、过时标记全在那边；这里只负责「挑」，不碰文件格式。
 *
 * 纯 JVM：不引 Android API，harness 里能直接测提示词、解析和门槛。
 */
object MemoryReview {

    /** 一次复盘最多写几条。3–5 条是目标，宁少勿滥。 */
    const val MAX_ENTRIES = 5

    /** 复盘调用的输出上限。条目短，900 够写 5 条还能留余量。 */
    const val MAX_TOKENS = 900

    /** 喂给模型的对话上限。只取最近若干条，避免把整份历史再烧一遍。 */
    const val MAX_DIALOGUE_CHARS = 10_000

    /** 至少攒够这么多条新消息才值得复盘（约两轮问答）。 */
    const val MIN_NEW_MESSAGES = 4

    /** 同一会话两次复盘的最小间隔，防止来回切会话反复调模型。 */
    const val MIN_GAP_MS = 30 * 60 * 1000L

    data class State(val count: Int, val at: Long)

    /**
     * 该不该复盘。count 是上次复盘时的历史条数；只看「新增了多少」，
     * 不按时间硬切——短会话说完就散，长会话隔一阵也会自然攒够。
     */
    fun shouldReview(prev: State?, historyLen: Int, now: Long): Boolean {
        if (historyLen < 6) return false
        val base = (prev?.count ?: 0).coerceAtMost(historyLen)
        if (historyLen - base < MIN_NEW_MESSAGES) return false
        if (prev != null && now - prev.at < MIN_GAP_MS) return false
        return true
    }

    /** 复盘状态落盘。放应用私有目录，不污染工作台。 */
    fun load(file: File): MutableMap<String, State> {
        if (!file.isFile) return mutableMapOf()
        return runCatching {
            val sessions = JSONObject(file.readText()).optJSONObject("sessions")
                ?: return mutableMapOf()
            val out = mutableMapOf<String, State>()
            val keys = sessions.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = sessions.optJSONObject(id) ?: continue
                out[id] = State(o.optInt("count"), o.optLong("at"))
            }
            out
        }.getOrDefault(mutableMapOf())
    }

    fun save(file: File, states: Map<String, State>) {
        runCatching {
            file.parentFile?.mkdirs()
            val sessions = JSONObject()
            // 只留最近 50 个会话的状态，别让一个索引文件无限长。
            for ((id, s) in states.entries.sortedByDescending { it.value.at }.take(50)) {
                sessions.put(id, JSONObject().put("count", s.count).put("at", s.at))
            }
            val text = JSONObject().put("sessions", sessions).toString()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    /**
     * 取最近一段对话渲成纯文本。只要 user / assistant 的文字：
     * 工具结果和截图对「偏好、决定」没有帮助，反而把输入撑大。
     */
    fun render(history: JSONArray, maxChars: Int = MAX_DIALOGUE_CHARS): String {
        val picked = ArrayList<String>()
        var used = 0
        for (i in history.length() - 1 downTo 0) {
            if (used >= maxChars) break
            val m = history.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val raw = when (role) {
                "user" -> AgentLoop.briefUserText(m)
                "assistant" -> m.optString("content")
                else -> ""
            }.trim()
            if (raw.isEmpty() || raw == "null") continue
            val isSummary = m.optBoolean("compact") || raw.startsWith(AgentLoop.SUMMARY_PREFIX)
            val line = when {
                isSummary -> "早前摘要：" + raw.replace('\n', ' ')
                role == "user" -> "用户：" + raw.replace('\n', ' ')
                else -> "助手：" + raw.replace('\n', ' ')
            }
            val room = maxChars - used
            if (room <= 0) break
            val cut = line.take(minOf(1_200, room))
            picked.add(cut)
            used += cut.length
        }
        return picked.asReversed().joinToString("\n")
    }

    fun prompt(dialogue: String, existing: List<String>, today: String): String = buildString {
        append("你是「月溯」的长期记忆整理器。下面是一段刚刚结束的对话。")
        append("只挑 1–5 条值得跨会话记住的内容，供以后的对话直接当已知条件。\n\n")
        append("规则：\n")
        append("1. 每条一行，必须带类型前缀：[偏好] / [决定] / [兴趣] / [待办 日期] / [事实]。\n")
        append("2. 只记用户明确说过的：喜好与厌恶、长期决定、长期关注的话题、以后要做的事、")
        append("稳定的个人事实（称呼、设备、账号类型）。\n")
        append("3. 不记：一次性的任务步骤、屏幕内容、查到的资料、临时数字、客套话、助手说过的话。\n")
        append("4. 一条不超过 60 字，用用户的原话关键词；不确定就不写，绝不编造。\n")
        append("5. 同一件事只写一条；已有记忆里有的不要重复，除非用户这次明确纠正。\n")
        append("6. [待办] 尽量带日期，格式 [待办 2026-12-08]；不知道日期就写 [待办]。\n")
        append("7. 没有值得记的就只输出「无」。\n\n")
        append("今天：").append(today).append("\n\n")
        append("已有记忆（不要重复）：\n")
        append(if (existing.isEmpty()) "（空）" else existing.joinToString("\n"))
        append("\n\n对话：\n").append(dialogue)
        append("\n\n只输出条目：")
    }

    /**
     * 解析模型输出。带标签的规范化；没标签但像一条事实的按 [事实] 收——
     * 老记忆本来就没有标签，这里丢一条就少一条。
     */
    fun parse(text: String): List<String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lines()) {
            var line = raw.trim()
            if (line.isEmpty()) continue
            line = line.removePrefix("- ").removePrefix("* ").trim()
            line = NUM_PREFIX.replace(line, "").trim()
            if (line.isEmpty()) continue
            val head = line.substringBefore("：").substringBefore(":")
            if (line == "无" || line.length <= 3 && line.startsWith("无")) continue
            if (head in setOf("用户", "助手", "对话", "输出", "说明", "条目")) continue
            val m = TAG.find(line)
            val entry = if (m != null) {
                val tag = m.groupValues[1]
                val extra = m.groupValues[2].trim()
                val body = m.groupValues[3].trim()
                    .trim('。', '！', '!', '？', '?', '"', '“', '”')
                    .trim()
                if (body.isEmpty()) continue
                val suffix = if (tag == "待办" && extra.isNotEmpty()) " $extra" else ""
                "[$tag$suffix] ${body.take(180)}"
            } else {
                if (line.length < 4) continue
                "[事实] ${line.take(180)}"
            }
            // 同一批里正文相同只留第一条（模型偶尔会换标签重复写）
            val key = entry.substringAfter("] ").lowercase()
            out.putIfAbsent(key, entry)
            if (out.size >= MAX_ENTRIES) break
        }
        return out.values.toList()
    }

    /** 跑一次复盘：失败/截断/白卷一律跳过，绝不阻塞会话。返回真正写进记忆的行。 */
    fun review(
        client: CloudClient,
        dir: File,
        history: JSONArray,
        now: Long = System.currentTimeMillis(),
        log: (String) -> Unit = {},
    ): List<String> {
        val dialogue = render(history)
        if (dialogue.length < 120) return emptyList()
        val existing = Memory.activeEntries(dir).takeLast(12).map { it.substringAfter(" · ", it) }
        val one = JSONArray().put(
            JSONObject().put("role", "user").put("content", prompt(dialogue, existing, Memory.stamp(now)))
        )
        return try {
            val turn = client.stream(one, null, maxTokens = MAX_TOKENS)
            if (turn.finishReason == "length" || turn.cut || turn.unmarked || turn.toolCalls.isNotEmpty()) {
                log("记忆复盘失败：输出被截断，跳过")
                return emptyList()
            }
            val entries = parse(turn.content)
            val saved = ArrayList<String>()
            for (e in entries) Memory.append(dir, e, now)?.let { saved.add(it) }
            log("记忆复盘：模型给 ${entries.size} 条，新写入 ${saved.size} 条")
            saved
        } catch (e: Exception) {
            log("记忆复盘失败，跳过：${e.message}")
            emptyList()
        }
    }

    private val NUM_PREFIX = Regex("^\\d+[.、)]\\s*")

    private val TAG = Regex("^[\\[【]\\s*(偏好|决定|兴趣|待办|事实)\\s*([^\\]】]*)[\\]】]\\s*(.*)$")
}
