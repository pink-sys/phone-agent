package cn.wbphone.agent

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 分享中转页：别的 App 分享进来，先落这里，立刻转给 [MainActivity]，自己退场。
 *
 * 为什么不把 SEND 挂在 MainActivity 上：vivo 这类 ROM 的分享面板会把「桌面启动器
 * Activity」滤掉或路由不正常（2026-11-25 真机实录：解析表里明明有月溯，面板里就是
 * 不出现；点了也停在原 App）。DSH Go 用独立 ShareActivity 就没这个问题。
 * 另外 filter 里必须带 CATEGORY_DEFAULT：startActivity 派发隐式 intent 时会自动
 * 补上 DEFAULT 类别再匹配，缺了它=面板查询能查到月溯、点击解析失败静默吞掉
 * （真机实录：微信面板有月溯但点了不跳，am start 报 unable to resolve）。
 * 注册细节对齐 DSH Go 开源实现（github.com/ccch1mneyyy/dsh-go 的 Manifest）：
 * taskAffinity=""、Theme.NoDisplay。转发逻辑不变（MainActivity.maybeHandleShare）。
 *
 * URI 读权限是授给应用包的，不跟 Activity 走——转发后 MainActivity 照样读得到。
 */
class ShareProxyActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent
        val fwd = Intent(this, MainActivity::class.java)
            .setAction(src.action)
            .setDataAndType(src.data, src.type)
            .putExtras(src)
        // 多图分享的 URI 读权限挂在 clipData 上，转发要带上
        fwd.clipData = src.clipData
        // NEW_TASK：切到月溯自己的任务栈（正开着就送到现有实例的 onNewIntent）；
        // CLEAR_TOP + SINGLE_TOP：实例在顶时直接 onNewIntent，不重建
        fwd.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
            or Intent.FLAG_ACTIVITY_CLEAR_TOP
            or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        startActivity(fwd)
        finish()
    }
}
