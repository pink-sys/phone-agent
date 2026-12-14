package cn.wbphone.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File

/**
 * 闹钟的编排：算下一次到点、写回 Store、挂精确闹钟。
 *
 * 权限选型（落地版修正）：targetSdk 34 下用 USE_EXACT_ALARM——普通级、声明即授予、
 * 用户撤不掉；SCHEDULE_EXACT_ALARM 在 Android 14 对新装应用默认拒绝，还要引导去设置，
 * 对侧载 APK 是自找麻烦。所以这里直接 setExactAndAllowWhileIdle，不做降级判断。
 */
object TaskScheduler {

    const val EXTRA_TASK_ID = "task_id"

    /**
     * 任务库有变（跑完/跳过/删除/保存）时的 UI 刷新钩子，列表页挂着、编辑页摘掉
     * （编辑页重画会把没保存的输入冲掉）。afterRun 在服务线程跑，这里统一 post 回主线程。
     */
    var onChanged: (() -> Unit)? = null

    private fun notifyChanged() {
        val cb = onChanged ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { cb() }
        }
    }

    fun store(context: Context): ScheduledTaskStore =
        ScheduledTaskStore(File(context.filesDir, "scheduled-tasks.json"))

    private fun pi(context: Context, id: String): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).putExtra(EXTRA_TASK_ID, id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, id.hashCode(), intent, flags)
    }

    private fun alarm(context: Context): AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /**
     * 给一个任务排下一次闹钟并写回 nextRunAt。没有下一次（ONCE 已过/停用）返回 null
     * 并取消已有闹钟。
     */
    fun scheduleNext(context: Context, task: ScheduledTask): Long? {
        if (!task.enabled) {
            cancel(context, task.id)
            return null
        }
        val next = task.nextRun(System.currentTimeMillis())
        if (next == null || next <= 0) {
            // 没有下一次就把 nextRunAt 清零并取消闹钟（代码实际是清掉）：
            // ONCE 过期后留着旧时间，列表会显示一个过去的「下次 …」（N7）。
            // 重开走 save→scheduleNext。
            store(context).setNext(task.id, 0)
            cancel(context, task.id)
            return null
        }
        store(context).setNext(task.id, next)
        alarm(context).setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, next, pi(context, task.id)
        )
        return next
    }

    /**
     * 重排全部已启用任务的闹钟（开机 / 升级安装后用——精确闹钟重启就丢，得重建）。
     * 过期的任务**故意不碰**：它们是补跑的现场，重排会把过期态改写成未来，
     * 队列那边的「补跑前复核仍是过期态」就会把刚排进去的补跑全数取消
     * （v1.7.36-38 的 B2，外审抓的）。补跑跑完 afterRun 自然把下一轮排出来。
     */
    fun scheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        for (t in store(context).all()) {
            if (!t.enabled || MissedRun.overdue(t, now)) continue
            runCatching { scheduleNext(context, t) }
        }
    }

    /** 错过的、该补跑的任务（补跑兜底用）。store 出错时当没有，别让设置页崩。 */
    fun overdueTasks(context: Context, now: Long = System.currentTimeMillis()): List<ScheduledTask> =
        runCatching { store(context).all().filter { MissedRun.overdue(it, now) } }
            .getOrDefault(emptyList())

    /**
     * 补跑兜底入口：开 app、开机、闹钟触发三个点各调一次（见 [MissedRun]）。
     * 把错过的任务排进 SchedulerService 的串行队列，走完整检查清单。
     * 返回排了几个——只做排队，跑不跑、记什么，队列那边按当口状态重新判定。
     */
    fun catchUpMissed(context: Context): Int {
        val missed = overdueTasks(context)
        for (t in missed) SchedulerService.runCatchUp(context, t.id)
        return missed.size
    }

    fun cancel(context: Context, id: String) {
        alarm(context).cancel(pi(context, id))
    }

    /** 任务跑完（或跳过）后的收尾。ONCE 跑成功就整体删除——一次性的活干完了，
     *  留一张「已完成」的死卡只会占地方，结果摘要已经通过任务完成通知发给用户了。
     *  跳过/失败不删：用户得看见为什么没跑成，任务停用留着。 */
    fun afterRun(context: Context, task: ScheduledTask, status: RunStatus, note: String) {
        val store = store(context)
        if (task.kind == ScheduleKind.ONCE && status == RunStatus.OK) {
            cancel(context, task.id)
            store.delete(task.id)
            notifyChanged()
            return
        }
        store.appendHistory(task.id, status, note)
        // takeIf 防 -1 循环：WEEKLY 空 days 时 nextRun 返回 -1，直接挂闹钟会立刻
        // 触发 → 跑完又排 -1 → 无限重跑（UI 建不出这种任务，守卫仍要补上）
        val next = if (task.kind == ScheduleKind.ONCE) null
        else task.nextRun(System.currentTimeMillis())?.takeIf { it > 0 }
        store.markRun(task.id, status, note, next ?: 0L, enabled = SchedulePolicy.enabledAfter(task, status, next))
        if (next != null) {
            alarm(context).setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, next, pi(context, task.id)
            )
        } else {
            cancel(context, task.id)
        }
        notifyChanged()
    }

    /** 新建/编辑保存后调用：写库 + 排下一轮。 */
    fun save(context: Context, task: ScheduledTask) {
        store(context).upsert(task)
        scheduleNext(context, task)
        notifyChanged()
    }

    fun delete(context: Context, id: String) {
        cancel(context, id)
        store(context).delete(id)
        notifyChanged()
    }

    /** SDK 版本检查（wake 通知用）：setFullScreenIntent 从 29 起。 */
    fun supportsExactAlarm(): Boolean = Build.VERSION.SDK_INT >= 26
}
