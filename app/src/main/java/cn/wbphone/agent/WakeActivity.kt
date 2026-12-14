package cn.wbphone.agent

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * 全屏意图拉起的透明 Activity，只干一件事：把屏幕点亮、能解的锁顺手解开。
 *
 * - setTurnScreenOn/setShowWhenLocked：熄屏时从通知点进来，屏幕直接亮在锁屏页；
 * - requestDismissKeyguard：无密码/滑动锁立刻解掉（解开后定时任务就能 dispatch 手势）；
 *   密码锁解不了，屏幕亮着停在锁屏页等人，5 分钟没解由 SchedulerService 判跳过。
 *
 * 背景启动 Activity 依赖「显示在应用上层」授权（SYSTEM_ALERT_WINDOW 豁免），
 * 月溯本来就引导用户开这个（悬浮状态窗用），不新增权限负担。
 */
class WakeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setTurnScreenOn(true)
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    or android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            )
        }
        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        // 非安全锁（滑动锁）立刻解；安全锁系统自己弹确认框，解不开就停在锁屏页
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching {
                km?.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {})
            }
        }
        // 留 1.5 秒再退：requestDismissKeyguard 是异步的，走太快等于没来过
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1500)
    }
}
