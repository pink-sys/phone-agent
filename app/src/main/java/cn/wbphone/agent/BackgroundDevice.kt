package cn.wbphone.agent

import android.content.Context
import android.os.PowerManager
import org.json.JSONObject

/**
 * 后台虚拟屏上的「手和眼」：[DeviceApi] 的不打扰模式实现。
 *
 * 与前台（[PhoneAccessibilityService]）的分界：
 *  - 读屏 / 截屏：同一个无障碍服务，换 displayId（[PhoneAccessibilityService.dumpDisplay] /
 *    [PhoneAccessibilityService.probeShotDisplay]），给模型看的格式完全一致；
 *  - 启动 / 点按 / 滑动 / 按键：shell 身份经 [ShizukuClient]——App 身份起 Activity 到副屏
 *    被 Permission Denial，`input` 要 INJECT_EVENTS，这些都是实测钉死的；
 *  - 输入：无障碍 ACTION_SET_TEXT（中文唯一可靠的路），ASCII 才退到 `input text`；
 *  - startIntent：**不支持**。设闹钟那类 Intent 会把系统应用拉到用户正在用的物理屏上，
 *    和「不打扰」背道而驰，宁可让模型改道。
 *
 * 支付类硬拦截：用户看不见后台在干什么，付款动作一律禁止（DSH Go 同款策略，
 * 2026-11-22 George 已确认）。
 */
class BackgroundDevice(private val context: Context) : DeviceApi {

    private fun svc(): PhoneAccessibilityService? =
        PhoneAccessibilityService.instance

    /**
     * 虚拟屏上最后一次读到的包名：路由判断的锚——0 窗口时它若在主屏上，
     * 就是被系统拖走了（vivo 的 singleTask 路由），不是应用没起上来。
     */
    private var lastSeenPkg = ""

    /**
     * 跳屏自愈：界面被系统路由到主屏后，带显示参数重新拉起目标应用。
     *
     * 机制（真机 2026-11-23 对照实验钉死）：am start 命中已存在的 task 时，
     * 系统把**整个 task** 拉到 `--display` 指的那块屏上——d3 的 task 被一条
     * `--display 0` 的 intent 整体拖去 d0，反过来同理。所以重新拉起不是重启：
     * task 回来了，页面状态也回来了（跳屏前停在搜索页，拉回来还在搜索页）。
     *
     * 成功返回重读的屏幕 payload（note 说明发生了什么）；失败返回 null，
     * 调用方继续走 ROUTED_TO_MAIN_SCREEN 报错。
     */
    private fun recoverRouted(): JSONObject? {
        val pkg = lastSeenPkg
        if (!ShizukuClient.ready()) return null
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        val component = intent.component?.flattenToString() ?: return null
        val r = ShizukuClient.run(
            listOf("am", "start", "--display", BackgroundDisplay.displayId.toString(), "-n", component)
        )
        if (!r.optBoolean("ok")) return null
        // 冷启动可能要好几秒：读早了 0 窗口会误判「拉不回来」，重试几轮再下结论
        val s = svc() ?: return null
        var payload: JSONObject? = null
        var attempt = 0
        while (payload == null && attempt < 4) {
            Thread.sleep(1200)
            val cur = s.dumpDisplay(BackgroundDisplay.displayId)
            if (cur.optBoolean("ok") && cur.optInt("windows", 0) > 0) payload = cur
            attempt++
        }
        payload ?: return null
        val top = payload.optJSONObject("screen")?.optString("package") ?: ""
        if (top.isNotEmpty()) lastSeenPkg = top
        AgentHost.log("跳屏自愈：$pkg 曾被路由到主屏，重新拉起已回到后台屏（top=$top）")
        return payload.put(
            "note",
            "检测到 $pkg 的界面刚被系统路由到主屏（虚拟屏黑屏），已自动重新拉起，" +
                "页面状态保留——跳屏前在哪个页面，现在还在那个页面，继续原任务即可。" +
                "注意：搜索页/深链路由页这类页面的下一步导航可能再次触发路由，" +
                "再遇到黑屏会再次自愈，不必停下来报告",
        )
    }

    private fun displayReady(): JSONObject? {
        // 只判「屏在不在」，不判电源状态：熄屏时系统把 App 自建虚拟屏标成 OFF
        // （真机实测 2026-11-23：推帧也点不亮），但窗口树还在——读屏走无障碍、
        // 注入走 Shizuku，都不依赖合成。把「没点亮」当失败会让夜间任务全灭。
        if (!BackgroundDisplay.isAlive()) {
            return fail(
                "后台虚拟屏不存在（可能刚重启或被系统回收）。本次任务请回退前台执行，" +
                    "或让用户在月溯设置里重跑一次不打扰模式自检",
                "NO_BACKGROUND_DISPLAY",
            )
        }
        return null
    }

    /** 暗态提示：让模型知道 0 窗口多半是应用还没起上来，别当成页面空了。 */
    private fun darkNote(): String =
        "后台屏处于暗态（手机熄屏中属正常现象）。若 0 个窗口，先 phone_launch_app " +
            "把目标应用启动到后台屏再读；不要因此判定任务失败"

    private fun shizukuReady(): JSONObject? {
        if (!ShizukuClient.ready()) {
            return fail(
                if (!ShizukuClient.running()) "Shizuku 服务没在运行，后台操作做不了"
                else "Shizuku 还没授权给月溯",
                if (!ShizukuClient.running()) "SHIZUKU_NOT_RUNNING" else "SHIZUKU_NOT_AUTHORIZED",
            )
        }
        return null
    }

    // ------------------------------------------------------------ 眼

    override fun readScreen(): JSONObject {
        displayReady()?.let { return it }
        val s = svc() ?: return fail("无障碍服务没开", "NO_ACCESSIBILITY")
        val r = s.dumpDisplay(BackgroundDisplay.displayId)
        if (r.optBoolean("ok")) {
            val windows = r.optInt("windows", -1)
            val nodes = r.optInt("nodes", -1)
            val pkg = r.optJSONObject("screen")?.optString("package") ?: ""
            if (windows > 0 && pkg.isNotEmpty()) lastSeenPkg = pkg
            // 「路由走」的真实签名是 nodes==0（无障碍树空），**不是 windows==0**——
            // 真机 2026-11-23 00:34 实锤：task 被拖回主屏后，虚拟屏上还残留
            // 系统/输入法窗口（windows>0 但 0 节点），v1.7.8 的 windows==0
            // 闸门整轮漏判，模型对着黑屏连读三次没等来自愈。
            // 0 节点偶尔也可能是切页过渡态，但为此多拉一次前台无害：task 还在
            // 虚拟屏时 am start 只是把 task 提上来，页面状态不丢。
            // 门条件也不要求屏还亮着——内容被拖走后系统会随手把空屏熄掉
            // （16:16 实锤 usable()=false 漏判），屏灭时改看物理屏是否交互；
            // 纯夜间熄屏 + 应用没起（lastSeenPkg 为空）仍走 darkNote，不误拉。
            if (nodes == 0 && lastSeenPkg.isNotEmpty() &&
                (BackgroundDisplay.usable() ||
                    context.getSystemService(PowerManager::class.java)?.isInteractive == true)
            ) {
                AgentHost.log(
                    "后台屏 0 节点，疑似路由走（windows=$windows lastSeen=$lastSeenPkg " +
                        "usable=${BackgroundDisplay.usable()}）→ 尝试自愈",
                )
                // 自愈（用户方案，真机 2026-11-23 验证有效）：带显示参数重新拉起，
                // 系统把整个 task 连同页面状态一起拉回后台屏——跳屏前停在搜索页，
                // 拉回来还在搜索页，不用重新导航。拉不回来才报错。
                recoverRouted()?.let { return it }
                if (BackgroundDisplay.usable() && s.packageOnDisplay(lastSeenPkg, 0)) {
                    return fail(
                        "界面被系统路由到主屏：「$lastSeenPkg」的页面被 vivo 系统拉回主屏，" +
                            "自动拉回也没有成功。不要再点按/上滑/重进，也不要反复 read_screen；" +
                            "如实告诉用户，这个页面在虚拟屏上用不了，建议回前台操作",
                        "ROUTED_TO_MAIN_SCREEN",
                    )
                }
            }
            if (!BackgroundDisplay.usable()) {
                r.put("note", darkNote())
            }
        }
        return r
    }

    override fun screenshot(x: Int, y: Int, w: Int, h: Int): JSONObject {
        displayReady()?.let { return it }
        val s = svc() ?: return fail("无障碍服务没开", "NO_ACCESSIBILITY")
        val r = s.probeShotDisplay(BackgroundDisplay.displayId)
        // 暗态下截图可能全黑（合成停了）：提醒模型改用读屏大纲，别对着黑图反复重截
        if (r.optBoolean("ok") && !BackgroundDisplay.usable()) {
            r.put("note", "后台屏暗态（熄屏中），截图可能全黑——定位元素优先用读屏大纲的序号")
        }
        return r
    }

    override fun displaySize(): IntArray = intArrayOf(BackgroundDisplay.WIDTH, BackgroundDisplay.HEIGHT)

    override fun deviceLabel(): String = "后台虚拟屏 ${BackgroundDisplay.WIDTH}×${BackgroundDisplay.HEIGHT}"

    // ------------------------------------------------------------ 手

    private fun inject(vararg args: String, timeoutSec: Int = 20): JSONObject {
        displayReady()?.let { return it }
        shizukuReady()?.let { return it }
        val id = BackgroundDisplay.displayId
        val r = ShizukuClient.run(listOf("input", "-d", id.toString()) + args, timeoutSec)
        // input 命令几乎不输出，退出码是唯一信号；0 之后就给界面一点反应时间
        if (r.optBoolean("ok")) Thread.sleep(260)
        return r
    }

    override fun tap(x: Int, y: Int): JSONObject {
        if (x < 0 || y < 0 || x > BackgroundDisplay.WIDTH || y > BackgroundDisplay.HEIGHT) {
            return fail(
                "坐标 ($x, $y) 超出后台屏 ${BackgroundDisplay.WIDTH}×${BackgroundDisplay.HEIGHT}。" +
                    "后台屏的截图和读屏都按它自己的尺寸来，不要拿物理屏的坐标",
                "OUT_OF_BOUNDS",
            )
        }
        // 前台 tap() 的两条保护（小窗、点自己）在后台屏上不存在：没有小窗，
        // 也没有「前台是月溯对话页」这回事——直接注入。
        return inject("tap", x.toString(), y.toString())
    }

    override fun longPress(x: Int, y: Int, durationMs: Int): JSONObject {
        val d = durationMs.coerceIn(400, 3000)
        // input 没有长按子命令，同点滑动 + 时长就是长按
        return inject("swipe", x.toString(), y.toString(), x.toString(), y.toString(), d.toString())
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): JSONObject {
        // 与 tap() 同一套越界校验：起点或终点落在屏外都是模型的坐标错了，
        // 拦下来比把一条斜线注进别的屏强。tap 有、swipe 没有是漏网。
        for ((x, y) in listOf(x1 to y1, x2 to y2)) {
            if (x < 0 || y < 0 || x > BackgroundDisplay.WIDTH || y > BackgroundDisplay.HEIGHT) {
                return fail(
                    "坐标 ($x, $y) 超出后台屏 ${BackgroundDisplay.WIDTH}×${BackgroundDisplay.HEIGHT}。" +
                        "后台屏的截图和读屏都按它自己的尺寸来，不要拿物理屏的坐标",
                    "OUT_OF_BOUNDS",
                )
            }
        }
        val d = durationMs.coerceIn(80, 3000)
        return inject(
            "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), d.toString()
        )
    }

    override fun pressKey(key: String): JSONObject {
        val code = when (key.lowercase()) {
            "back" -> 4
            "home" -> 3
            "enter" -> 66
            else -> -1
        }
        if (code < 0) {
            return fail("不认识的按键 $key（后台支持 back / home / enter）", "BAD_KEY")
        }
        return inject("keyevent", code.toString())
    }

    override fun inputText(text: String, submit: Boolean): JSONObject {
        displayReady()?.let { return it }
        val s = svc() ?: return fail("无障碍服务没开", "NO_ACCESSIBILITY")
        val r = s.setTextOnDisplay(BackgroundDisplay.displayId, text)
        if (r.optBoolean("ok")) return r
        // 中文走不了 input text（按键事件丢字），ASCII 才值得试
        val ascii = text.all { it.code in 32..126 }
        if (ascii) {
            val fallback = inject("text", text, timeoutSec = 30)
            if (fallback.optBoolean("ok")) {
                return fallback.put("note", "ACTION_SET_TEXT 失败，已退到 input text（仅 ASCII）")
            }
        }
        return r
    }

    // ------------------------------------------------------------ 启动

    override fun launchApp(pkg: String): JSONObject {
        if (pkg.isBlank()) return fail("缺少包名", "BAD_REQUEST")
        // 后台屏禁纯金融类：用户看不见后台在干什么（设计 §七，George 2026-11-22 确认）。
        // 微信/QQ 这类聊天+钱包的应用不在此列——夜间看红点是不打扰模式的主场景，
        // 里面的付款动作由审批闸门按屏幕内容拦（后台档自动拒绝，无需人点头）。
        if (RiskRules.isFinanceOnlyApp(pkg)) {
            return fail(
                "$pkg 是金融类应用，不打扰模式禁止在后台打开。" +
                    "这类操作请让用户在前台亲自完成",
                "PAYMENT_APP_BLOCKED",
            )
        }
        displayReady()?.let { return it }
        shizukuReady()?.let { return it }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return fail("找不到包 $pkg，可能没安装或被禁用", "NO_SUCH_PACKAGE")
        val component = intent.component?.flattenToString()
            ?: return fail("包 $pkg 没有默认入口 Activity", "NO_LAUNCH_ACTIVITY")
        val r = ShizukuClient.run(
            listOf("am", "start", "--display", BackgroundDisplay.displayId.toString(), "-n", component)
        )
        if (!r.optBoolean("ok")) {
            // am start 自己的报错里有真实原因（权限/类名/多显示不支持），透传给模型
            return fail(
                "在后台屏启动 $pkg 失败：${r.optString("error")}",
                if (r.optString("code") == "SHIZUKU_NONZERO") "LAUNCH_FAILED" else r.optString("code"),
            )
        }
        Thread.sleep(900)
        // 有没有真起上去，读一眼才知道——am start 的退出码 0 只代表命令被接受
        val s = svc()
        val seen = s?.dumpDisplay(BackgroundDisplay.displayId)
        val topPkg = seen?.optJSONObject("screen")?.optString("package") ?: ""
        if (topPkg.isNotEmpty()) lastSeenPkg = topPkg
        return ok(
            "package" to pkg,
            "displayId" to BackgroundDisplay.displayId,
            "navigatedTo" to topPkg,
            "note" to if (topPkg == pkg || topPkg.startsWith(pkg)) ""
            else "读屏没看到 $pkg 在前台（读到「$topPkg」），可能还在启动，先 read_screen 确认再操作",
        )
    }

    override fun startIntent(action: String, args: JSONObject): JSONObject {
        return fail(
            "不打扰模式不支持系统 Intent（设闹钟、拨号盘这类会把系统应用拉到" +
                "你正在用的屏幕上）。后台任务请改用读屏与点按完成目标",
            "UNSUPPORTED",
        )
    }
}
