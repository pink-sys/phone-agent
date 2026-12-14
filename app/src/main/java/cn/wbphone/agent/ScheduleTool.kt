package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 定时任务工具（schedule_task）：让模型自己把用户那句「每天 8 点帮我……」变成一条真的任务。
 *
 * 为什么要有它：在这之前定时任务只是设置页里的一个表单——用户得自己退出对话、
 * 进设置、填名称填原文填时间，模型在旁边看着帮不上忙。用户说「定个每天 08:00
 * 搜集 GitHub 热门的任务」，模型只能回一句「请去设置里添加」，等于把一件事拆成两半。
 *
 * 分工：本文件只做**解析与措辞**（纯 JVM，桌面 harness 能整段跑），
 * 落盘与挂闹钟由宿主 AgentHost 调 TaskScheduler 完成——工具层不该知道 Android 闹钟。
 *
 * 参数刻意做得能容错：模型会把「每天」写成 daily 也可能写「每天」，
 * 时间可能写 8:00 也可能 08:00，日期可能写「明天」也可能 2026-11-25。
 * 猜不出来的就报错让它改，绝不替它编一个时间——定时任务编错了是「半夜三点响」。
 */
object ScheduleTool {

    const val NAME = "schedule_task"

    /** 列表一次最多回多少条。任务再多也不该把上下文烧光。 */
    private const val MAX_LIST = 20

    // ------------------------------------------------------------------ 解析

    sealed class Plan {
        class Ok(val task: ScheduledTask, val note: String = "") : Plan()
        class Bad(val message: String) : Plan()
    }

    sealed class Found {
        class One(val task: ScheduledTask) : Found()
        class None(val message: String) : Found()
        class Many(val candidates: List<ScheduledTask>) : Found()
    }

    /**
     * 把工具参数变成一个待保存的任务。[now] 由调用方传入（不是 System.currentTimeMillis），
     * 这样「今天这个点过没过」「明天是几号」在测试里可以钉死。
     */
    fun plan(args: JSONObject, now: Long): Plan {
        val prompt = args.optString("prompt").trim()
        if (prompt.isEmpty()) {
            return Plan.Bad("prompt 不能为空：把到点要它做的那句话完整写进去（含产出要求）")
        }
        val kind = parseKind(args.optString("repeat"))
            ?: return Plan.Bad("repeat 只认 daily / weekdays / weekly / once")
        val timeRaw = args.optString("time").trim()
        val (h, m) = parseTime(timeRaw)
            ?: return Plan.Bad("time 要写成 HH:mm（24 小时制），比如 08:00")

        var days = emptySet<Int>()
        if (kind == ScheduleKind.WEEKLY) {
            val arr = args.optJSONArray("days")
            if (arr == null || arr.length() == 0) {
                return Plan.Bad("weekly 要带 days：[1,2,3] 这样，1=周一 … 7=周日")
            }
            days = (0 until arr.length()).map { arr.optInt(it) }.filter { it in 1..7 }.toSet()
            if (days.isEmpty()) return Plan.Bad("days 只能是 1~7（1=周一，7=周日）")
        }

        var onceAt = 0L
        var note = ""
        if (kind == ScheduleKind.ONCE) {
            val dateArg = args.optString("date").trim()
            val explicitToday = dateArg.isEmpty() ||
                dateArg.equals("today", true) || dateArg == "今天"
            val at = onceMillis(dateArg, h, m, now)
                ?: return Plan.Bad("date 只认 今天 / 明天 / MM-dd / yyyy-MM-dd；不填按今天算")
            if (at <= now) {
                if (explicitToday) {
                    // 「今天 8 点」在 9 点说，意思是明天 8 点——这个顺延是常识，不用问
                    onceAt = at + 24 * 3600_000L
                    note = "今天 ${fmtTime(h, m)} 已经过了，按明天排"
                } else {
                    return Plan.Bad(
                        "date 指的那天已经过了：${dateArg} ${fmtTime(h, m)} 早于现在" +
                            "（跨年请带年份写 yyyy-MM-dd）"
                    )
                }
            } else {
                onceAt = at
            }
        }

        val lock = parseLock(args.optString("lock_policy"))
            ?: return Plan.Bad("lock_policy 只认 wait / only_unlocked / background")
        val tier = parseTier(args.optString("tier"))
            ?: return Plan.Bad("tier 只认 readonly / pause / full")

        // 后台任务配「先停下」是个说不通的组合：锁屏时审批没人点，跑到一半才降级，
        // 不如在这里就提醒一句（不硬改，用户/模型可能就是要留到白天有人时再确认）
        if (lock == LockPolicy.RUN_LOCKED && tier == AuthTier.PAUSE_BEFORE_SIDE_EFFECT) {
            note = listOf(note, "锁屏时跑会按只读执行（没人能点确认）").filter { it.isNotEmpty() }.joinToString("；")
        }

        val name = args.optString("name").trim().ifEmpty { autoName(prompt) }
        val task = ScheduledTask(
            id = ScheduledTask.newId(),
            name = name,
            prompt = prompt,
            kind = kind,
            time = fmtTime(h, m),
            days = days,
            onceAt = onceAt,
            lockPolicy = lock,
            authTier = tier,
            enabled = true,
            createdAt = now,
        )
        return Plan.Ok(task, note)
    }

    private fun parseKind(s: String): ScheduleKind? = when (s.trim().lowercase()) {
        "", "daily", "每天", "每日" -> ScheduleKind.DAILY
        "weekdays", "工作日" -> ScheduleKind.WEEKDAYS
        "weekly", "每周", "每周几" -> ScheduleKind.WEEKLY
        "once", "一次", "只跑一次", "only" -> ScheduleKind.ONCE
        else -> null
    }

    private fun parseLock(s: String): LockPolicy? = when (s.trim().lowercase()) {
        "", "wait", "wait_unlock", "等解锁" -> LockPolicy.WAIT_UNLOCK
        "only_unlocked", "unlocked", "未锁才跑" -> LockPolicy.ONLY_UNLOCKED
        "background", "locked", "锁屏也跑", "后台" -> LockPolicy.RUN_LOCKED
        else -> null
    }

    private fun parseTier(s: String): AuthTier? = when (s.trim().lowercase()) {
        "", "pause", "pause_before_side_effect", "先停下" -> AuthTier.PAUSE_BEFORE_SIDE_EFFECT
        "readonly", "read_only", "只读" -> AuthTier.READ_ONLY
        "full", "full_delegate", "全权" -> AuthTier.FULL_DELEGATE
        else -> null
    }

    private fun parseTime(s: String): Pair<Int, Int>? {
        val m = Regex("^(\\d{1,2})[:：](\\d{2})$").find(s.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val mi = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || mi !in 0..59) return null
        return h to mi
    }

    /** 一次性任务的到点毫秒。日期认不出来返回 null（绝不猜）。 */
    private fun onceMillis(dateArg: String, h: Int, m: Int, now: Long): Long? {
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        val d = dateArg.trim().lowercase()
        when {
            d.isEmpty() || d == "today" || d == "今天" -> Unit
            d == "tomorrow" || d == "明天" -> cal.add(Calendar.DAY_OF_YEAR, 1)
            Regex("^\\d{4}-\\d{1,2}-\\d{1,2}$").matches(d) -> {
                val p = d.split("-")
                cal.set(Calendar.YEAR, p[0].toInt())
                cal.set(Calendar.MONTH, p[1].toInt() - 1)
                cal.set(Calendar.DAY_OF_MONTH, p[2].toInt())
            }
            Regex("^\\d{1,2}-\\d{1,2}$").matches(d) -> {
                // MM-dd：p[0]=月 p[1]=日（写成 p[2] 就是越界——harness 抓到过一次）。
                // 只写月日、且那天已经过去 → 报错，不自动滚到明年：昨天说「11-22」多半是
                // 话没说清或记错了日子，滚成一年后比报错更难发现（跨年要带年份）。
                val p = d.split("-")
                cal.set(Calendar.MONTH, p[0].toInt() - 1)
                cal.set(Calendar.DAY_OF_MONTH, p[1].toInt())
            }
            else -> return null
        }
        cal.set(Calendar.HOUR_OF_DAY, h)
        cal.set(Calendar.MINUTE, m)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** 没给名字就用任务原文的前半句当名字，列表里不至于一列「未命名」。 */
    private fun autoName(prompt: String): String {
        val flat = prompt.replace(Regex("\\s+"), " ").trim()
        val head = flat.takeWhile { it !in "，。,.!?；;：:\n" }
        val picked = if (head.length in 2..14) head else flat.take(14)
        return picked.ifEmpty { "定时任务" }
    }

    // ------------------------------------------------------------------ 找一条

    /**
     * 新建前查重：同原文 + 同排期且启用中的，算同一条任务。
     *
     * 为什么要在建之前查：模型在「建好了吗」上不确定时会重发一次，一次重发就是一条
     * 新任务；每天跑的任务最坏情况下会滚成一堆同时辰的副本，到点一起醒、一起抢租约。
     * 名字不参与比较——名字是给人看的，重名但内容不同的任务很常见。
     */
    fun duplicateOf(tasks: List<ScheduledTask>, fresh: ScheduledTask): ScheduledTask? =
        tasks.firstOrNull {
            it.enabled && it.prompt.trim() == fresh.prompt.trim() &&
                it.scheduleLabel() == fresh.scheduleLabel()
        }

    /**
     * 按 id 或名字找任务。id 精确命中优先；名字先精确、再包含。
     * 多条命中不替用户挑——返回候选让模型去问，删错任务的代价比多问一句大得多。
     */
    fun resolve(tasks: List<ScheduledTask>, key: String): Found {
        val k = key.trim()
        if (k.isEmpty()) return Found.None("要给 id 或任务名（schedule_task(action=list) 能看到）")
        tasks.firstOrNull { it.id == k }?.let { return Found.One(it) }
        val exact = tasks.filter { it.name == k }
        if (exact.size == 1) return Found.One(exact[0])
        val loose = if (exact.isEmpty()) tasks.filter { it.name.contains(k) } else exact
        return when (loose.size) {
            1 -> Found.One(loose[0])
            0 -> Found.None("没有叫「$k」的任务（schedule_task(action=list) 看看现有任务）")
            else -> Found.Many(loose)
        }
    }

    // ------------------------------------------------------------------ 措辞

    fun err(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()

    /** 建好之后回给模型的话。say 是可以直接转述给用户的那一句。 */
    fun created(task: ScheduledTask, now: Long, note: String = ""): String {
        val next = task.nextRun(now) ?: 0L
        val say = buildString {
            append("已定：").append(task.scheduleLabel())
            append("，").append(task.name)
            if (next > 0) append("（下次 ").append(fmt(next)).append("）")
        }
        return JSONObject()
            .put("ok", true)
            .put("id", task.id)
            .put("name", task.name)
            .put("schedule", task.scheduleLabel())
            .put("next", if (next > 0) fmt(next) else "")
            .put("lock", lockLabel(task.lockPolicy))
            .put("tier", tierLabel(task.authTier))
            .put("say", say)
            .put(
                "note",
                listOf(
                    note,
                    "到点会自动跑；跳过或失败会发通知说明原因",
                    "要改时间/内容或删掉：action=list 拿 id，再 cancel / disable",
                ).filter { it.isNotEmpty() }.joinToString("；")
            )
            .toString()
    }

    fun listText(tasks: List<ScheduledTask>, now: Long): String {
        if (tasks.isEmpty()) {
            return JSONObject().put("ok", true).put("count", 0)
                .put("say", "现在还没有定时任务").toString()
        }
        val arr = JSONArray()
        for (t in tasks.take(MAX_LIST)) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("schedule", t.scheduleLabel())
                    .put("enabled", t.enabled)
                    .put("next", t.nextRunAt.takeIf { it > 0 }?.let { fmt(it) } ?: "")
                    .put("last", lastLabel(t))
            )
        }
        return JSONObject().put("ok", true).put("count", tasks.size).put("tasks", arr)
            .put("say", "共 ${tasks.size} 个定时任务").toString()
    }

    fun changed(task: ScheduledTask, now: Long, enabled: Boolean): String {
        val next = if (enabled) task.nextRun(now) ?: 0L else 0L
        val say = if (enabled) {
            "已启用「${task.name}」" + if (next > 0) "（下次 ${fmt(next)}）" else "（没有下一次了，改个时间）"
        } else {
            "已停用「${task.name}」"
        }
        return JSONObject().put("ok", true).put("id", task.id).put("name", task.name)
            .put("enabled", enabled).put("say", say).toString()
    }

    fun deleted(task: ScheduledTask): String =
        JSONObject().put("ok", true).put("id", task.id).put("name", task.name)
            .put("say", "已删除「${task.name}」").toString()

    fun ambiguous(candidates: List<ScheduledTask>): String {
        val names = candidates.joinToString("、") { "「${it.name}」(${it.id})" }
        return err("AMBIGUOUS", "有 ${candidates.size} 个匹配：$names。用 id 再来一次，或者问用户是哪个")
    }

    fun lockLabel(l: LockPolicy): String = when (l) {
        LockPolicy.WAIT_UNLOCK -> "锁屏时亮屏等解锁（5 分钟）"
        LockPolicy.ONLY_UNLOCKED -> "只在亮屏未锁时跑"
        LockPolicy.RUN_LOCKED -> "锁屏也跑（只做后台）"
    }

    fun tierLabel(t: AuthTier): String = when (t) {
        AuthTier.READ_ONLY -> "只读"
        AuthTier.PAUSE_BEFORE_SIDE_EFFECT -> "先停下等确认"
        AuthTier.ALLOWLIST -> "白名单"
        AuthTier.FULL_DELEGATE -> "全权委托"
    }

    private fun lastLabel(t: ScheduledTask): String = when (t.lastStatus) {
        RunStatus.OK -> "上次成功：" + t.lastNote.take(30)
        RunStatus.SKIPPED -> "上次跳过：" + t.lastNote.take(30)
        RunStatus.FAILED -> "上次失败：" + t.lastNote.take(30)
        null -> "还没跑过"
    }

    private fun fmtTime(h: Int, m: Int): String = String.format(Locale.US, "%02d:%02d", h, m)

    private fun fmt(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))

    // ------------------------------------------------------------------ 定义

    /**
     * 工具定义。描述是模型唯一能看见的「我会这个」的入口，所以把判据写成了祈使句：
     * 什么话该建、什么话不该建、参数怎么填。漏了这几句，模型会继续答「请去设置里添加」。
     */
    val SCHEMA = JSONObject(
        """
        {
          "type": "function",
          "function": {
            "name": "schedule_task",
            "description": "创建和管理定时任务：到点自动执行一句话的那种活（每天 / 工作日 / 每周几 / 一次性）。**用户说「每天 8 点」「工作日早上」「每周一」「明天下午三点」「到时候帮我」这类以后按时自动做的事，直接用它建好并开启**，不要让用户自己去设置页加。action=create 需要 prompt（到点原样发给你的那句话，要能独立看懂，含产出要求，比如「整理成 md 文档存进工作台」）；repeat 默认 daily；weekly 要带 days（1=周一…7=周日）；once 要带 time，date 可选（今天/明天/MM-dd/yyyy-MM-dd，不填按今天，过了点自动顺延到明天）。lock_policy：跑脚本、联网查资料、整理文件这类不用看屏幕的活填 background（手机锁着也照跑）；要打开 App 点屏幕的填 wait。tier：只查只整理填 readonly；要发消息、下单、付款的填 pause（到点会等用户点确认）。行动前先想清楚时间与频率，缺了就问用户一句，不要自己编一个。action=list 看现有任务（含 id），cancel 按 id 或名字删，enable/disable 开关。定时任务自己在跑的时候不能创建新任务（防止无限复制），但可以 list。",
            "parameters": {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["create", "list", "cancel", "enable", "disable"], "description": "要做什么"},
                "prompt": {"type": "string", "description": "create 必填：到点原样发给你的任务原文。写成完整一句话，别用「上面那个」这类指代；要产出文件就把要求写进来"},
                "name": {"type": "string", "description": "任务名（列表里显示）。不填就取任务原文开头几个字"},
                "repeat": {"type": "string", "enum": ["daily", "weekdays", "weekly", "once"], "description": "重复方式，默认 daily"},
                "time": {"type": "string", "description": "几点跑，HH:mm 24 小时制，如 08:00"},
                "days": {"type": "array", "items": {"type": "integer"}, "description": "repeat=weekly 时必填：1=周一 … 7=周日，可多选"},
                "date": {"type": "string", "description": "repeat=once 时用：今天 / 明天 / MM-dd / yyyy-MM-dd，不填按今天"},
                "lock_policy": {"type": "string", "enum": ["wait", "only_unlocked", "background"], "description": "到点屏幕锁着怎么办。background=锁屏也跑（只做后台，不碰屏幕）；wait=亮屏等人解锁，5 分钟没解跳过；only_unlocked=锁着直接跳过"},
                "tier": {"type": "string", "enum": ["readonly", "pause"], "description": "无人值守授权档。readonly=对外动作直接拒绝（最稳，适合查资料/整理）；pause=做到副作用前发通知等用户确认。全权档不能在对话里建（那是用户本人在设置页点的确认）"},
                "id": {"type": "string", "description": "cancel / enable / disable 用：任务 id（来自 list 或 create 的返回）；直接给任务名也行，重名时会让你确认"}
              },
              "required": ["action"]
            }
          }
        }
        """.trimIndent()
    )
}
