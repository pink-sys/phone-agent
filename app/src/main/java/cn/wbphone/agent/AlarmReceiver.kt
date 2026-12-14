package cn.wbphone.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 到点叫醒服务。广播里只做轻活：宿主初始化、顺手补跑别的错过任务、
 * 把任务 id 交给前台服务。真正的检查清单、亮屏、跑任务都在 SchedulerService。
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        try {
            AgentHost.init(app)
        } catch (e: Exception) {
            // 初始化失败服务自己还会再试，这里不挡路
        }
        // 只补跑，绝不在这里重排（scheduleAll）。这个广播本身就是「有个闹钟活着」的证据，
        // 不存在「闹钟丢了要自愈」——而重排会把本该这次跑的任务的 nextRunAt 推到明天，
        // 服务执行口的「闹钟迟到但已被重新安排」复核随即把它静默跳过（v1.7.36-38 的 B1：
        // 重复任务一次都跑不了，只留一行内部日志）。到点没跑成的，补跑会接住；
        // 跑完 afterRun 自然把下一轮排出来。重排只归 BootReceiver（那边有 overdue 守卫）。
        runCatching { TaskScheduler.catchUpMissed(app) }
        val id = intent.getStringExtra(TaskScheduler.EXTRA_TASK_ID) ?: return
        val svc = Intent(app, SchedulerService::class.java)
            .putExtra(TaskScheduler.EXTRA_TASK_ID, id)
            .putExtra(SchedulerService.EXTRA_MODE, SchedulerService.MODE_ALARM)
        runCatching { context.startForegroundService(svc) }
    }
}
