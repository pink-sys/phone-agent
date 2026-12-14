package cn.wbphone.agent

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * 定时任务的执行体。前台服务：Doze 的放行窗口只够把服务叫起来，跑任务的全过程
 * 靠前台身份 + WakeLock 顶着。
 *
 * 执行前检查清单（2026-11-21 定时任务设计 · 落地版）：任一项不过就跳过本次、
 * 记原因、发通知——绝不静默丢掉。「锁屏没解跳过」和「跑了但失败」是两回事。
 *
 * 串行化（外部复盘修正）：审批档是全进程唯一一份 ApprovalGate，两个任务重叠着
 * 换档会把彼此的档位打回去。到点触发和「立即跑」统一排进队列、单线程顺序执行，
 * 一次只跑一个；意外异常绝不静默吞——finally 里还策略、还租约、放 WakeLock，
 * 异常落一条 FAILED 记录 + 通知，绝不留「租约被占、闸门停在无人值守档」的僵尸态。
 */
class SchedulerService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = runningNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(RUN_NOTIFY_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(RUN_NOTIFY_ID, notification)
        }
        val taskId = intent?.getStringExtra(TaskScheduler.EXTRA_TASK_ID)
        if (taskId == null) {
            // 空 intent 别乱停：队列里还有任务、或正在跑，停掉服务会丢前台身份。
            // startId 和「判空」放在同一把锁里，见 drain() 里的收摊注释。
            val stopId = synchronized(QUEUE_LOCK) {
                lastStartId = startId
                if (runQueue.isEmpty() && !draining) startId else 0
            }
            if (stopId > 0) runCatching { stopSelfResult(stopId) }
            return START_NOT_STICKY
        }
        val req = RunReq(
            taskId = taskId,
            mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_MANUAL,
        )
        synchronized(QUEUE_LOCK) {
            // startId 必须和入队同锁更新：收摊那边要在锁内读它才拿得到一致快照
            lastStartId = startId
            runQueue.addLast(req)
        }
        drain()
        return START_NOT_STICKY
    }

    /** 队列空了才收摊。新请求和收摊在同一把锁下排队，谁后到谁看到对方的最新状态。 */
    private fun drain() {
        synchronized(QUEUE_LOCK) {
            if (draining) return
            draining = true
        }
        Thread {
            try {
                while (true) {
                    // 判空和取 startId 必须是同一次锁内的快照：分两次读会拿到
                    // 「队列空了但 startId 已经变成新请求」的组合，一停就把新任务的前台身份停了
                    val picked = synchronized(QUEUE_LOCK) {
                        if (runQueue.isEmpty()) {
                            draining = false
                            null to lastStartId
                        } else {
                            runQueue.removeFirst() to 0
                        }
                    }
                    val req = picked.first
                    if (req == null) {
                        // 收摊只停「最新那次启动」。不能把 startId 冻在 drain 开始时：
                        // 任务 A 在跑时 B 也到点是很常见的，冻住的旧 id 会让
                        // stopSelfResult 恒 false，前台服务永远停不下来、通知常驻。
                        // 读最新值则：有新请求 → 返回 false 不停，由它那轮 drain 收尾。
                        val stopId = picked.second
                        if (stopId > 0) runCatching { stopSelfResult(stopId) }
                        break
                    }
                    try {
                        if (req != null) executeSafely(req)
                    } catch (e: Throwable) {
                        // drain 线程的死穴：这里抛出去 draining 就永远 true，
                        // 之后所有到点任务只进队不执行、还没有日志（外部复盘 N2）。
                        // 每个任务独立兜底，调度线程活到队列空为止。
                        runCatching {
                            AgentHost.log("定时任务调度兜底（${req?.taskId}）：${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                }
            } finally {
                // 兜底：drain 线程万一死了，draining 必须复位，
                // 否则之后所有到点任务只进队不执行
                synchronized(QUEUE_LOCK) { draining = false }
            }
        }.start()
    }

    /** [skip] 用：带原因跳出执行流，跳过原因已经留痕（记录 + 通知）。 */
    private class Skip(val reason: String) : Exception(reason)

    /**
     * 每早简报的收尾。
     *
     * 没有值得说的就只落一条空记录、不推通知——每天早弹一条「今天没事」比不推更烦，
     * 用户会直接把通知权限关掉，之后真正要紧的提醒也一起没了。
     * 失败同样不推：早上第一条是报错信息最伤信任，日志里留痕足够。
     */
    private fun runBriefing(task: ScheduledTask) {
        val plan = try {
            BriefingRunner.run(this)
        } catch (e: Exception) {
            AgentHost.log("每早简报生成失败：${e.message}")
            TaskScheduler.afterRun(this, task, RunStatus.FAILED, "生成失败：${e.message}")
            return
        }
        val note = if (plan.isEmpty) {
            "今天没什么要说的"
        } else {
            runCatching { BriefingRunner.push(this, plan) }
                .onFailure { AgentHost.log("简报通知没发出去：${it.message}") }
            plan.lines.joinToString("；").take(120)
        }
        AgentHost.log("每早简报：$note")
        TaskScheduler.afterRun(this, task, RunStatus.OK, note)
    }

    /** 队列里的一条运行请求：任务 id + 来源（manual / alarm / catchup）。 */
    private data class RunReq(val taskId: String, val mode: String)

    private fun executeSafely(req: RunReq) {
        // store().get 不能放 try 外：一次 store 异常就顺着抛进 drain 线程，
        // 任务记录和通知全都没有（外部复盘 N2 的另一半）
        val task = try {
            TaskScheduler.store(this).get(req.taskId)
        } catch (e: Exception) {
            null
        }
        if (task == null) {
            AgentHost.log("定时任务 ${req.taskId} 读不到（可能任务文件损坏），本次放弃")
            KeepAliveService.taskDone(this, "定时任务 ${req.taskId} 没跑成：任务数据读不到")
            return
        }
        // ---- 按来源复核到点时刻（都在排队后、执行前重判，防同一次到点双跑）----
        // 补跑：nextRunAt 必须仍是过期态——排进队列后到执行前，另一条路
        // （迟到的闹钟 / 手动跑）可能已经把它处理掉，nextRunAt 已翻到下轮。
        if (req.mode == MODE_CATCHUP && !MissedRun.overdue(task, System.currentTimeMillis())) {
            AgentHost.log("定时任务「${task.name}」已被处理过，补跑取消")
            return
        }
        // 闹钟：nextRunAt 应仍是「这一次」的点。被重新排过后（已跑/已改期）的
        // 迟到闹钟不跑——否则补跑刚完，迟到的闹钟又把同一活跑一遍。
        if (req.mode == MODE_ALARM && task.nextRunAt > System.currentTimeMillis() + 60_000L) {
            AgentHost.log("定时任务「${task.name}」的闹钟迟到了，但任务已被重新安排过，跳过")
            return
        }
        // 禁用的任务不自动跑（manual 是用户亲手点的，不受此限）。
        if (!task.enabled && req.mode != MODE_MANUAL) return

        // ---- 每早简报：纯代码分支 ----
        // 放在租约/锁屏/授权/登录之前：它不碰屏幕、不调模型、不需要无障碍，
        // 半夜锁着屏也该照常算出来。跳过这条分支的语义和普通任务一致（补跑、迟到闹钟都已复核过）。
        if (task.id == Briefing.TASK_ID) {
            runBriefing(task)
            return
        }

        val leaseId = "scheduled:" + task.id
        var leaseHeld = false
        var wl: PowerManager.WakeLock? = null
        // 交接成功（askScheduled 正常返回）后，收尾分工是：worker 的 finally 还策略、
        // 放租约；done 回调落记录、放 WakeLock。这里再动会把刚换上的档提前还原
        var handedOff = false

        fun skip(reason: String): Nothing {
            TaskScheduler.afterRun(this, task, RunStatus.SKIPPED, reason)
            KeepAliveService.taskDone(this, "定时任务「${task.name}」没跑：$reason")
            throw Skip(reason)
        }

        try {
            if (!A11yKeeper.granted(this)) skip("无障碍开关没开")
            if (!Auth.isLoggedIn()) skip("还没登录 WorkBuddy")
            // 预抢租约：拿不到说明有别的会话在操作屏幕——定时任务永远不抢正在跑的。
            if (!PhoneLease.tryAcquire(leaseId)) skip("你正在用手机，它没有打扰")
            leaseHeld = true

            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager

            fun unlocked(): Boolean = km?.isKeyguardLocked == false
            fun awake(): Boolean = pm?.isInteractive == true

            // ---- 锁屏策略 ----
            // 判定本身在 SchedulePolicy 里（纯函数、JVM 可测）：这一段只负责按结论行事。
            // 「锁屏也跑」不看屏幕状态，所以它那条分支连 wakeScreen 都不会碰——
            // 半夜被自己点亮的屏幕比跳过更让人恼火。
            when (SchedulePolicy.lockDecision(task.lockPolicy, unlocked(), awake())) {
                LockDecision.RUN -> Unit
                LockDecision.SKIP ->
                    skip("屏幕锁着或没亮（这个任务只在亮屏未锁时跑）")

                LockDecision.WAIT_UNLOCK -> {
                    wakeScreen(task.name)
                    if (!waitUsable(5 * 60 * 1000L)) {
                        skip("屏幕锁着，等了 5 分钟没解锁，跳过本次")
                    }
                }
            }

            // 锁屏后台模式：口径与工具层、提示词共用同一个函数，不允许各自判断。
            // 注意这里要重新取一次状态——WAIT_UNLOCK 刚才是「等到解锁」才走到这儿的。
            val background = SchedulePolicy.backgroundMode(task.lockPolicy, unlocked(), awake())

            // ---- 无人值守授权档 ----
            // 锁屏后台模式下「先停下」是个死档：审批卡没人看得见，要挂满 2 小时超时，
            // 整个串行队列跟着一起堵死（后面每个到点任务都进不来）。这种时候按只读跑——
            // 对外动作直接拒绝，能查的照查，模型自己会把这些写进结论。
            val tier = if (background && task.authTier == AuthTier.PAUSE_BEFORE_SIDE_EFFECT) {
                AgentHost.log(
                    "定时任务「${task.name}」锁屏后台运行：授权档「先停下」按只读执行（没人能点确认）"
                )
                AuthTier.READ_ONLY
            } else {
                task.authTier
            }
            AgentHost.applyScheduledPolicy(tier) {
                // 审批卡挂起：人多半不在手机旁，全屏意图通知把人叫回来点确认。
                // 后台模式下正常走不到这儿（「先停下」已降级为只读）；万一走到了也不
                // 点亮屏幕——那一档的定义就是「不打扰」，点亮等于自己毁约。
                if (!background) wakeScreen(task.name, "需要你确认一个操作")
            }

            // 跑任务的全程保持唤醒。分型很关键：
            //  · 前台操作类要的是「屏幕亮着的手」，所以 SCREEN_BRIGHT + 唤醒；
            //  · 锁屏后台类要的只是「CPU 别睡」，用 PARTIAL——拿错类型等于半夜主动亮屏，
            //    而 ACQUIRE_CAUSES_WAKEUP 更是直接把屏幕从灭点亮成锁屏页。
            @Suppress("DEPRECATION")
            wl = if (background) {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yuesu:scheduled-bg")
            } else {
                pm?.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "yuesu:scheduled",
                )
            }
            wl?.acquire((EXEC_WAIT_SECONDS + 60) * 1000L)

            // 落记录只落一次：正常收尾和等待超时两条路都会想写，用 CAS 去重
            val handled = java.util.concurrent.atomic.AtomicBoolean(false)
            val latch = java.util.concurrent.CountDownLatch(1)

            AgentHost.askScheduled(leaseId, task.prompt, lockedMode = background) { ok, summary ->
                try {
                    if (handled.compareAndSet(false, true)) {
                        TaskScheduler.afterRun(
                            this, task,
                            if (ok) RunStatus.OK else RunStatus.FAILED,
                            // 前缀让用户一眼看出这次是补跑/降级：「迟跑（原定 04:10）」
                            // 「锁屏后台·只读」——不然看见「对外动作被拒」会以为模型犯懒
                            (if (req.mode == MODE_CATCHUP) "迟跑（原定 " + MissedRun.missedAtLabel(task) + "）：" else "") +
                                (if (tier != task.authTier) "锁屏后台·只读：" else "") + summary.take(120),
                        )
                        // 默认不往长期记忆灌任务流水（每天跑的任务会把它写成日志）；
                        // 失败必记，成功只有命中用户「兴趣/待办」才记——判据见 Memory.taskMemory。
                        if (AgentHost.memoryOn()) runCatching {
                            Memory.taskMemory(AgentHost.workDir(), task.name, task.prompt, summary, ok)
                                ?.let { Memory.append(AgentHost.workDir(), it) }
                        }
                    }
                } catch (e: Exception) {
                    // 落记录失败绝不能连锁跳过还策略/放 WakeLock（外部复盘 N3）
                    AgentHost.log("定时任务「${task.name}」落运行记录失败：${e.message}")
                } finally {
                    // 档位还原在这里：先还策略、后放租约（见外层 finally 的注释）
                    AgentHost.restoreApprovalPolicy()
                    runCatching { wl?.release() }
                    latch.countDown()
                }
            }
            handedOff = true

            // drain 线程在这里等收尾（外部复盘 N1/N4）：前台身份撑满全程、执行窗口
            // 真串行——上一个没收尾，下一个绝不开始换档。上限 = 审批 2h 超时 + 缓冲，
            // 万一 worker 挂了也不至于永远占住调度线程
            val finished = latch.await(EXEC_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished && handled.compareAndSet(false, true)) {
                AgentHost.log("定时任务「${task.name}」收尾超时，按失败处理")
                TaskScheduler.afterRun(this, task, RunStatus.FAILED, "等待收尾超时（2 小时）")
                AgentHost.restoreApprovalPolicy()
                if (leaseHeld) PhoneLease.release(leaseId)
                runCatching { wl?.release() }
            }
        } catch (e: Skip) {
            // 跳过路径：原因已在 skip() 里落记录 + 发通知，没有额外清理
        } catch (e: Exception) {
            // 意外异常绝不静默吞：租约/策略/前台身份全泄漏，下次触发还把跳过原因
            // 错写成「你正在用手机」
            val msg = (e.message ?: e.javaClass.simpleName).take(80)
            AgentHost.log("定时任务「${task.name}」执行出错：$msg")
            TaskScheduler.afterRun(this, task, RunStatus.FAILED, "执行出错：$msg")
            KeepAliveService.taskDone(this, "定时任务「${task.name}」出错了：$msg")
        } finally {
            if (!handedOff) {
                // 没交接出去（跳过/同步抛错）：现场全清。交接成功的路径里，
                // worker 的 finally（先还档后放租约）+ done 回调（落记录、放 WakeLock）负责收尾
                AgentHost.restoreApprovalPolicy()
                if (leaseHeld) PhoneLease.release(leaseId)
                runCatching { wl?.release() }
            }
        }
    }

    /** 锁屏/灭屏状态下等解锁，最多 [timeoutMs]。每 5 秒看一眼。 */
    private fun waitUsable(timeoutMs: Long): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (km?.isKeyguardLocked == false && pm?.isInteractive == true) return true
            Thread.sleep(5000)
        }
        return false
    }

    /** 亮屏：全屏意图通知（权限被收就退化为横幅）+ 直接拉透明 Activity（双保险）。 */
    private fun wakeScreen(taskName: String, why: String = "到点啦，解锁手机让它开始跑") {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(WAKE_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(WAKE_CHANNEL_ID, "定时任务叫醒", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "定时任务到点或需要确认时把屏幕点亮"
                        setShowBadge(true)
                    }
                )
            }
            val launch = Intent(this, WakeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getActivity(this, taskName.hashCode(), launch, flags)
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, WAKE_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val n = builder
                .setSmallIcon(R.drawable.ic_agent)
                .setContentTitle("定时任务「$taskName」")
                .setContentText(why)
                .setContentIntent(pi)
                .setAutoCancel(true)
            if (Build.VERSION.SDK_INT >= 29) {
                // 全屏意图：权限在就点亮屏幕；被系统收了自动退化成横幅通知
                n.setFullScreenIntent(pi, true)
            }
            if (Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == 0
            ) {
                nm.notify(WAKE_NOTIFY_ID, n.build())
            }
        } catch (e: Exception) {
            AgentHost.log("定时任务叫醒通知没发出去：${e.message}")
        }
        // 双保险：有「显示在应用上层」授权时，后台拉 Activity 也放行
        runCatching {
            startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun runningNotification(): Notification {
        val channel = "scheduled-run"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm?.getNotificationChannel(channel) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(channel, "定时任务运行中", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(this, 2, open, flags)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_agent)
            .setContentTitle("定时任务执行中")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val RUN_NOTIFY_ID = 4001
        private const val WAKE_NOTIFY_ID = 4002
        private const val WAKE_CHANNEL_ID = "scheduled-wake"

        /** 运行来源：执行前按来源复核到点时刻（见 [executeSafely] 开头）。 */
        const val EXTRA_MODE = "run_mode"

        /** 手动「立即执行」：不校验到点时刻，用户点了就跑。 */
        const val MODE_MANUAL = "manual"

        /** 闹钟到点：nextRunAt 应仍是这一次的点（被重新排过的迟到闹钟不跑）。 */
        const val MODE_ALARM = "alarm"

        /** 错过补跑：nextRunAt 必须仍是过期态（防重复补跑）。 */
        const val MODE_CATCHUP = "catchup"

        /** 单个任务从开跑到收尾的最大等待（审批挂起也在内）。WakeLock 租期跟它对齐
         *  再加一分钟缓冲——锁先过期 CPU 睡了，任务就卡死在半路（v1.7.38 的 B4）。 */
        private const val EXEC_WAIT_SECONDS = 2 * 3600L + 600L

        /** 串行队列：闸门全进程一份，重叠换档会互相打回——排队顺序跑。 */
        private val QUEUE_LOCK = Any()
        private val runQueue = ArrayDeque<RunReq>()
        private var draining = false

        /**
         * 最近一次 onStartCommand 的 startId（只在这把锁内读写）。
         * 收摊时用它停服务：只停「最新那次启动」——期间有新请求进来，
         * stopSelfResult 会返回 false，前台身份留给那个请求的 drain 收尾。
         */
        private var lastStartId = 0

        /** 列表页「立即执行」从这走：走完整检查清单，跑完照常排下一轮。 */
        fun runNow(context: Context, taskId: String) {
            start(context, taskId, MODE_MANUAL)
        }

        /** 错过补跑（[TaskScheduler.catchUpMissed] 调）：同一条队列，来源标 catchup。 */
        fun runCatchUp(context: Context, taskId: String) {
            start(context, taskId, MODE_CATCHUP)
        }

        private fun start(context: Context, taskId: String, mode: String) {
            val svc = Intent(context, SchedulerService::class.java)
                .putExtra(TaskScheduler.EXTRA_TASK_ID, taskId)
                .putExtra(EXTRA_MODE, mode)
            runCatching { context.startForegroundService(svc) }
        }
    }
}
