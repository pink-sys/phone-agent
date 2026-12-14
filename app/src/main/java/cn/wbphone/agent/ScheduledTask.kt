package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * 定时任务的数据模型与调度计算。刻意不碰 Android API——
 * 落盘、到点时间怎么算这些核心逻辑在 JVM 上就能完整测试（照 SessionStore 的路子）。
 *
 * 重复类型只做四种，不上 cron：时间选择器 + 星期多选就够，
 * cron 是给自己找麻烦（2026-11-21 定时任务设计 · 落地版）。
 */
enum class ScheduleKind { DAILY, WEEKDAYS, WEEKLY, ONCE }

/** 到点时屏幕锁着怎么办。 */
enum class LockPolicy {
    /** 亮屏等解锁（默认）：5 分钟内解了就跑，等不到跳过并通知。 */
    WAIT_UNLOCK,
    /** 仅亮屏未锁时才跑，锁着直接跳过（起床后才跑的任务）。 */
    ONLY_UNLOCKED,
    /**
     * 锁屏也跑（只做后台）：跑脚本、联网搜索、整理文件这类不需要碰屏幕的活。
     *
     * 锁着的时候：不点屏幕、不点亮屏幕（持 PARTIAL_WAKE_LOCK），屏幕类工具一律拒绝，
     * 模型只用后台工具把能做的做完、最后如实说明哪几步要解锁才能做。
     * 到点时如果屏幕本来就亮着且没锁，就按普通任务跑（屏幕工具照常可用）。
     */
    RUN_LOCKED,
}

/** [SchedulePolicy.lockDecision] 的三种去向。 */
enum class LockDecision { RUN, WAIT_UNLOCK, SKIP }

/** 无人值守授权档。 */
enum class AuthTier {
    /** 只读：不拦但直接拒绝一切对外动作，模型自己改道汇总收尾。 */
    READ_ONLY,
    /** 做到副作用前停下（默认）：审批卡弹出来等你，等上限 2 小时 10 分（与调度侧对齐）。 */
    PAUSE_BEFORE_SIDE_EFFECT,
    /** 白名单（二期实现，先占位不可选）。 */
    ALLOWLIST,
    /** 全权委托：一切审批自动放行。单独勾选确认，不能默认。 */
    FULL_DELEGATE,
}

/** 最近一次运行的状态。跳过和失败是两回事，记录里必须分得开。 */
enum class RunStatus { OK, SKIPPED, FAILED }

data class ScheduledTask(
    val id: String,
    val name: String,
    /** 任务原文——平时跟它说话的那句话，到点原样发给模型。 */
    val prompt: String,
    val kind: ScheduleKind,
    /** "HH:mm"，24 小时制。ONCE 不用它（见 [onceAt]）。 */
    val time: String,
    /** WEEKLY 用：1=周一 … 7=周日。 */
    val days: Set<Int> = emptySet(),
    /** ONCE 用：一次性任务的到点时刻（epoch 毫秒）。 */
    val onceAt: Long = 0L,
    val lockPolicy: LockPolicy = LockPolicy.WAIT_UNLOCK,
    val authTier: AuthTier = AuthTier.PAUSE_BEFORE_SIDE_EFFECT,
    val enabled: Boolean = true,
    /** 下次该跑的时刻。由 [nextRun] 算出后随任务落盘，重启重建闹钟全靠它。 */
    val nextRunAt: Long = 0L,
    val lastRunAt: Long = 0L,
    val lastStatus: RunStatus? = null,
    /** 跳过/失败的原因，或者成功时的一句话摘要。 */
    val lastNote: String = "",
    val runCount: Int = 0,
    val createdAt: Long = 0L,
) {

    /** 从 now 之后算下一次该跑的时刻；没有下一次（ONCE 已过）返回 null。 */
    fun nextRun(now: Long): Long? = when (kind) {
        ScheduleKind.ONCE -> if (onceAt > now) onceAt else null
        ScheduleKind.DAILY -> nextTimeMatching(now) { true }
        ScheduleKind.WEEKDAYS -> nextTimeMatching(now) { it in 1..5 }
        ScheduleKind.WEEKLY -> nextTimeMatching(now) { days.contains(it) }
    }

    /**
     * 从 now 往后找第一个满足 [dayOk] 的 [time]。
     * 当天的时刻已过就从明天找起——「每天 8 点」在 8:01 设置时应落到明天 8 点。
     */
    private fun nextTimeMatching(now: Long, dayOk: (Int) -> Boolean): Long {
        val (h, m) = parseTime(time)
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        for (i in 0 until 8) { // 一周内必有解，8 天兜底防脏数据死循环
            if (i > 0 || cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE) >= h * 60 + m) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            cal.set(Calendar.HOUR_OF_DAY, h)
            cal.set(Calendar.MINUTE, m)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            // 周几的口径：Calendar.SUNDAY=1…SATURDAY=7；任务里 1=周一…7=周日
            val dow = ((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1
            if (dayOk(dow)) return cal.timeInMillis
        }
        return -1L
    }

    /** 一行 schedule 描述（列表页直接显示）。 */
    fun scheduleLabel(): String = when (kind) {
        ScheduleKind.DAILY -> "每天 " + time
        ScheduleKind.WEEKDAYS -> "工作日 " + time
        ScheduleKind.WEEKLY ->
            "每周 " + days.sorted().joinToString("、") { WEEK_LABEL[it] ?: "?" } + " " + time
        ScheduleKind.ONCE -> {
            val cal = Calendar.getInstance()
            cal.timeInMillis = onceAt
            String.format(Locale.US, "%02d-%02d %02d:%02d 一次",
                cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("prompt", prompt)
        .put("kind", kind.name)
        .put("time", time)
        .put("days", JSONArray(days.sorted()))
        .put("onceAt", onceAt)
        .put("lockPolicy", lockPolicy.name)
        .put("authTier", authTier.name)
        .put("enabled", enabled)
        .put("nextRunAt", nextRunAt)
        .put("lastRunAt", lastRunAt)
        .put("lastStatus", lastStatus?.name ?: "")
        .put("lastNote", lastNote)
        .put("runCount", runCount)
        .put("createdAt", createdAt)

    companion object {
        val WEEK_LABEL = mapOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日")

        /** 毫秒时间戳 + 随机后缀，照会话 id 的做法。 */
        fun newId(): String = System.currentTimeMillis().toString() + "-" + (0..9999).random()

        fun parseTime(t: String): Pair<Int, Int> {
            val parts = t.trim().split(":")
            val h = parts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(0, 23) ?: 8
            val m = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(0, 59) ?: 0
            return h to m
        }

        fun fromJson(o: JSONObject): ScheduledTask {
            val days = HashSet<Int>()
            val arr = o.optJSONArray("days")
            if (arr != null) for (i in 0 until arr.length()) days.add(arr.optInt(i))
            return ScheduledTask(
                id = o.optString("id"),
                name = o.optString("name"),
                prompt = o.optString("prompt"),
                kind = runCatching { ScheduleKind.valueOf(o.optString("kind")) }.getOrDefault(ScheduleKind.DAILY),
                time = o.optString("time", "08:00"),
                days = days,
                onceAt = o.optLong("onceAt"),
                lockPolicy = runCatching { LockPolicy.valueOf(o.optString("lockPolicy")) }
                    .getOrDefault(LockPolicy.WAIT_UNLOCK),
                authTier = runCatching { AuthTier.valueOf(o.optString("authTier")) }
                    .getOrDefault(AuthTier.PAUSE_BEFORE_SIDE_EFFECT),
                enabled = o.optBoolean("enabled", true),
                nextRunAt = o.optLong("nextRunAt"),
                lastRunAt = o.optLong("lastRunAt"),
                lastStatus = o.optString("lastStatus").takeIf { it.isNotEmpty() }
                    ?.let { runCatching { RunStatus.valueOf(it) }.getOrNull() },
                lastNote = o.optString("lastNote"),
                runCount = o.optInt("runCount"),
                createdAt = o.optLong("createdAt"),
            )
        }
    }
}

/**
 * 收尾策略里能在 JVM 上验的那部分。
 *
 * 为什么单独拎出来：真正执行收尾的 [TaskScheduler.afterRun] 要 Android Context
 * （闹钟、文件目录），桌面测试进不去；而「该不该停用」恰恰是最容易写错的一步判断，
 * 不能只靠真机点一遍。纯函数放这儿，harness 里四种组合都能断言。
 */
object SchedulePolicy {

    /**
     * 收尾后是否还该保留启用态。
     *
     * 跳过的 ONCE 不能当成「跑完了」停用：锁屏 5 分钟没解就跳过，用户第二天只看到
     * 一张「已停用」的卡，会以为是自己关的。留着启用态 + nextRunAt=0（列表显示
     * 「不重复」、没有闹钟），用户点「立即跑」或改时间就能再跑。
     */
    fun enabledAfter(task: ScheduledTask, status: RunStatus, next: Long?): Boolean =
        next != null || (task.kind == ScheduleKind.ONCE && status == RunStatus.SKIPPED)

    /**
     * 到点了该怎么处理屏幕状态。纯函数，四种档位组合都在 harness 里断过。
     *
     * 为什么单拎出来：这段判断以前埋在 SchedulerService 里、夹在抢租约和 WakeLock 之间，
     * 桌面测试进不去；而「RUN_LOCKED 不该看屏幕状态」这种一行之差，恰恰是最容易
     * 被后面的重构顺手改坏的地方（改坏了半夜要么不跑、要么把屏幕点亮）。
     *
     * [unlocked] 与 [awake] 是 KeyguardManager.isKeyguardLocked==false 和
     * PowerManager.isInteractive，两个都得成立才算「屏幕能用」——灭着屏却已解锁
     * 的状态是存在的（刚按下电源键），那时点屏幕没有意义。
     */
    fun lockDecision(policy: LockPolicy, unlocked: Boolean, awake: Boolean): LockDecision {
        val usable = unlocked && awake
        return when (policy) {
            // 不看屏幕状态：锁不锁都跑，只是跑法不同（见 LockPolicy 注释）
            LockPolicy.RUN_LOCKED -> LockDecision.RUN
            LockPolicy.ONLY_UNLOCKED -> if (usable) LockDecision.RUN else LockDecision.SKIP
            LockPolicy.WAIT_UNLOCK -> if (usable) LockDecision.RUN else LockDecision.WAIT_UNLOCK
        }
    }

    /**
     * 本次运行是否按「锁屏后台模式」跑：只有 RUN_LOCKED 且屏幕当下真的不能用。
     *
     * 单独成函数是因为它不止决定 WakeLock 类型，还要一路传到工具层
     * （拦屏幕工具）和提示词里（告诉模型别碰屏幕）——三处必须同一个口径。
     */
    fun backgroundMode(policy: LockPolicy, unlocked: Boolean, awake: Boolean): Boolean =
        policy == LockPolicy.RUN_LOCKED && !(unlocked && awake)
}

/**
 * 错过补跑（catch-up）的判定。
 *
 * 为什么要兜底：vivo 这类厂商会在夜里把后台进程整个冻结（dumpsys alarm 历史里
 * Reason=frozen），连 RTC_WAKEUP 精确闹钟都不投递——「后台高耗电」「自启动」
 * 白名单拦不住这一层。结果就是任务到点没跑、也没人补。判定做成纯函数放这儿
 * （JVM 可测），宿主在开 app、开机、闹钟触发三个点上调 [TaskScheduler.catchUpMissed]
 * 把活补上——夜里被吞多少次，早上拿起手机它自动补。
 */
object MissedRun {

    /**
     * 宽限期：刚过点几分钟的不算「错过」——那是闹钟正常路径的地盘。
     * 没有这条线，正常到点和补跑会在同一分钟里各跑一遍。
     */
    const val GRACE_MS = 3 * 60 * 1000L

    /** nextRunAt 已过期超过宽限期 = 闹钟丢了，该补。禁用/未排程（0 或 -1）不算。 */
    fun overdue(task: ScheduledTask, now: Long): Boolean =
        task.enabled && task.nextRunAt > 0 && now - task.nextRunAt > GRACE_MS

    /** 补跑记录前缀里「原定 04:10」那个时刻。 */
    fun missedAtLabel(task: ScheduledTask): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = task.nextRunAt
        return String.format(Locale.US, "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }
}
