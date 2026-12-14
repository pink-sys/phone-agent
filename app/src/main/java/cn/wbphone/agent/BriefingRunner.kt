package cn.wbphone.agent

import android.content.Context

/**
 * 每早简报的 Android 侧：读数据、发通知、把开关同步成一张真的定时任务卡。
 *
 * 为什么不做常驻服务：vivo 冻后台是实测过的教训。这里复用现有闹钟，
 * 任务卡就在「定时任务」列表里，用户能看、能改时间、能删——不做藏在设置里的暗开关。
 */
object BriefingRunner {

    /** 热榜缓存最多认一天：拿昨天的榜单当「今天的热点」，那是在编。 */
    private const val HOT_MAX_AGE_MS = 24 * 60 * 60 * 1000L

    /**
     * 跑一次：读记忆 + 热榜缓存，攒出来就推。
     *
     * 热榜读不到不算失败——很多人根本不开热榜卡，待办提醒照样该到。
     */
    fun run(context: Context): Briefing.Plan {
        val dir = AgentHost.workDir()
        val entries = Memory.activeEntries(dir)
        val hot = runCatching {
            val store = ExtensionStore(dir)
            store.cachedHotboard(store.hotboardPlatform(), HOT_MAX_AGE_MS)
                ?.items?.map { it.title }.orEmpty()
        }.getOrDefault(emptyList())
        return Briefing.compose(
            entries, hot, Memory.stamp(System.currentTimeMillis()), Memory.aliases(dir),
        )
    }

    fun push(context: Context, plan: Briefing.Plan) {
        KeepAliveService.notifyEvent(
            context, plan.title, plan.lines.joinToString("\n"), Briefing.NOTIFY_ID,
        )
    }

    /**
     * 设置开关与任务卡同步：开就建/启用，关就停用（[TaskScheduler.save] 内部会撤闹钟）。
     *
     * 已有任务保留用户改过的时间——开关只是开关，不该顺手把时间重置回 08:00。
     */
    fun sync(context: Context, on: Boolean, time: String = Briefing.DEFAULT_TIME) {
        val store = TaskScheduler.store(context)
        val cur = store.get(Briefing.TASK_ID)
        val keep = cur?.time?.takeIf { it.isNotBlank() } ?: time
        val task = (cur ?: ScheduledTask(
            id = Briefing.TASK_ID,
            name = Briefing.TASK_NAME,
            prompt = Briefing.PROMPT,
            kind = ScheduleKind.DAILY,
            time = keep,
            // 纯代码分支，锁屏/授权这些一次性字段只影响任务卡上的显示
            lockPolicy = LockPolicy.RUN_LOCKED,
            authTier = AuthTier.READ_ONLY,
            createdAt = System.currentTimeMillis(),
        )).copy(time = keep, enabled = on)
        TaskScheduler.save(context, task)
    }
}
