package cn.wbphone.agent

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.view.Display
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * 后台虚拟屏：不打扰模式的「另一块屏」。
 *
 * 可行性验证（2026-11-22，Android 16 实测）定下的三条铁律，这里逐条落实：
 *  1. 标志必须 PUBLIC | OWN_CONTENT_ONLY——Android 14+ 起 App 身份裸建 PUBLIC 屏被拒
 *     （要 ADD_MIRROR_DISPLAY / MediaProjection token），系统报错里指名的出路就是
 *     OWN_CONTENT_ONLY；实测它拦的是「镜像主屏」，别的应用照样能起上来。
 *  2. 必须挂 surface（ImageReader）——没有 surface 系统把屏标成 OFF，
 *     起上去的 Activity 只会 pending，读屏永远是 0 个窗口。
 *  3. ImageReader 必须常驻排空——只有两帧缓冲，没人取帧生产者就阻塞，
 *     整块屏冻在第一帧，表现是「点了没反应」。
 *
 * 帧被排空线程丢掉，所以截屏不走这里，走无障碍 takeScreenshot(displayId)
 * （系统 screencap 对 App 自建屏报 not valid，已实测）。
 *
 * 生命周期：进程内静态持有；进程被杀屏就没了，下次用时 ensure() 重建。
 * 重启手机后 Shizuku 服务也不在了，故意不自动重建（照 DSH Go：通知叫人重新启用）。
 */
object BackgroundDisplay {

    const val NAME = "yuesu-background"
    const val WIDTH = 720
    const val HEIGHT = 1600

    private const val FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
    private const val FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

    private val vd = AtomicReference<VirtualDisplay?>(null)
    @Volatile private var reader: ImageReader? = null

    /**
     * 建屏互斥：ensure() 里「判活—建屏—挂句柄」必须原子。两线程同时进 ensure()，
     * 都看到屏不在、都建一块，后建的 vd.set(d) 覆盖先建的，先建的那块屏与
     * ImageReader 永远没人释放。create() 只被 ensure() 调（private），
     * 锁住 ensure() 一处就够；synchronized 可重入，create() 里再加一层也不死锁。
     */
    private val createLock = Any()

    /** 当前 displayId；屏不存在返回 -1。 */
    val displayId: Int get() = vd.get()?.display?.displayId ?: -1

    /** 屏在且是活的（display 没被系统回收）。 */
    fun isAlive(): Boolean = vd.get()?.display?.isValid == true

    /**
     * 可用 = 屏在且点亮（STATE_ON）。排空线程死了、SurfaceFlinger 停喂帧
     * 都会把屏拉回 OFF——调用方把不可用当「后台分支失败」回退前台并记原因。
     */
    fun usable(): Boolean {
        val d = vd.get() ?: return false
        if (!d.display.isValid) return false
        return d.display.state == Display.STATE_ON
    }

    /** 屏在就用（含暗态）。返回 ok=true 时 displayId 一定有效。 */
    fun ensure(context: Context): JSONObject = synchronized(createLock) {
        // 暗态（熄屏时系统把屏标成 OFF）也复用：窗口树还在，操作不依赖电源状态。
        // 之前的「不亮就销毁重建」是错的方向——熄屏时重建出来照样是 OFF（真机实测
        // 2026-11-23 推帧也点不亮），白白丢掉 displayId 还让设置页跳「未启动」。
        if (isAlive()) {
            val d = vd.get()!!
            return@synchronized ok("displayId" to d.display.displayId, "reused" to true, "state" to d.display.state)
        }
        return@synchronized create(context)
    }

    private fun create(context: Context): JSONObject {
        val dm = context.getSystemService(DisplayManager::class.java)
            ?: return fail("拿不到 DisplayManager", "NO_DISPLAY_MANAGER")
        val density = context.resources.displayMetrics.densityDpi

        // 重建前先放掉旧屏：ensure() 只在 !isAlive() 时才进 create()，但 vd 里
        // 可能还挂着一个已失效的旧屏（display.isValid == false）——不放就泄漏。
        // reader 也一起关：排空线程按 vd.get() === d 判断，旧屏被顶掉后它自己
        // 会退出，但 reader 不关就是文件描述符泄漏。
        vd.getAndSet(null)?.let { old -> runCatching { old.release() } }
        runCatching { reader?.close() }
        reader = null

        var flags = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY
        if (Build.VERSION.SDK_INT >= 33) {
            // 触屏支持与系统装饰（状态栏）这两条 33+ 才有；注入实测不依赖 SUPPORTS_TOUCH，
            // 但带着无害，有些 ROM 上 SYSTEM_DECOR 决定 App 能不能画出完整的窗口装饰。
            flags = flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
        }

        // 挂一块真正会被消费的绘制目标。排空线程是防冻死的，不是可选优化（见类注释 3）。
        val r = try {
            ImageReader.newInstance(WIDTH, HEIGHT, android.graphics.PixelFormat.RGBA_8888, 2)
        } catch (e: Throwable) {
            return fail("建 ImageReader 失败：${e.message ?: e.javaClass.simpleName}", "READER_FAILED")
        }
        val d = try {
            dm.createVirtualDisplay(NAME, WIDTH, HEIGHT, density, r.surface!!, flags)
        } catch (e: Throwable) {
            runCatching { r.close() }
            return fail(
                "建虚拟屏失败：${e.message ?: e.javaClass.simpleName}",
                "CREATE_FAILED",
            )
        }
        if (d == null || !d.display.isValid) {
            runCatching { r.close() }
            // d 非空但无效：只关 reader 不够，屏本身也要 release，否则泄漏
            if (d != null) runCatching { d.release() }
            return fail("建虚拟屏失败：系统返回了空屏", "CREATE_FAILED")
        }

        reader = r
        vd.set(d)
        Thread {
            while (vd.get() === d) {
                try {
                    val img = r.acquireLatestImage()
                    if (img != null) img.close() else Thread.sleep(16)
                } catch (e: Throwable) {
                    break
                }
            }
        }.apply { isDaemon = true; name = "background-drain" }.start()

        // 刚建完的屏多半是 OFF：**要有内容渲染系统才给它上电**（真机实录 state=1，
        // 2026-11-23——不点亮则所有操作被 usable() 拦住，而能点亮它的启动动作也被拦，死锁）。
        // 先自己推一帧黑图把电源状态顶起来，再等一小会儿确认。
        postFrame()
        var st = d.display.state
        for (i in 0 until 12) {
            if (st == Display.STATE_ON) break
            Thread.sleep(100)
            st = d.display.state
        }
        AgentHost.log("不打扰模式：虚拟屏已建 displayId=${d.display.displayId} state=$st flags=0x${Integer.toHexString(flags)}")
        if (st != Display.STATE_ON) {
            // 还没亮也不判死：wake() 在用时兜底（读屏/启动前都会再走一次）
            AgentHost.log("不打扰模式：虚拟屏尚未点亮（state=$st），首次任务会先推帧唤醒")
        }
        return ok("displayId" to d.display.displayId, "state" to st, "reused" to false)
    }

    /**
     * 往屏上推一帧黑图。ImageReader 的 surface 是我们自己挂的绘制目标，
     * 从生产侧画一笔，SurfaceFlinger 就有东西可合成——屏的电源状态才会走到 ON。
     */
    private fun postFrame(): Boolean {
        val s = reader?.surface ?: return false
        return runCatching {
            val c = s.lockHardwareCanvas()
            c.drawColor(android.graphics.Color.BLACK)
            s.unlockCanvasAndPost(c)
            true
        }.getOrDefault(false)
    }

    /**
     * 唤醒（尽力而为）：只在亮屏状态下有用——往屏上推一帧，SF 有东西合成就把电源
     * 状态顶到 ON，截图才不是黑的。**熄屏时推帧点不亮是系统行为，不是故障**
     * （真机实测 2026-11-23）：暗态下读屏照常走无障碍窗口树，不依赖这里成功。
     */
    fun wake(): JSONObject {
        val d = vd.get()
        if (d == null || !d.display.isValid) {
            return fail("后台虚拟屏不存在", "NO_BACKGROUND_DISPLAY")
        }
        if (d.display.state == Display.STATE_ON) {
            return ok("displayId" to d.display.displayId, "state" to d.display.state)
        }
        if (!postFrame()) {
            return fail("推帧失败（surface 已断，屏已失效）", "WAKE_FAILED")
        }
        for (i in 0 until 8) {
            Thread.sleep(100)
            if (d.display.state == Display.STATE_ON) break
        }
        val st = d.display.state
        AgentHost.log("不打扰模式：wake 推帧后 state=$st")
        return if (st == Display.STATE_ON) ok("displayId" to d.display.displayId, "state" to st)
        else fail("推帧后仍未点亮（state=$st）", "STILL_DARK")
    }

    fun destroy() {
        val d = vd.getAndSet(null) ?: return
        runCatching { reader?.close() }
        reader = null
        runCatching { d.release() }
        AgentHost.log("不打扰模式：虚拟屏已销毁")
    }

    /** 设置页自检：Shizuku 两道闸 → 建屏 → 读屏（允许 0 窗口，报错才算失败）。 */
    fun selfCheck(context: Context): JSONObject {
        // 先过 Shizuku：虚拟屏和无障碍都通、但注入/启动做不了的状态，绝不能报「就绪」
        //（2026-11-23 真机抓到过：授权没做也报「就绪 displayId=4」）
        if (!ShizukuClient.running()) {
            return fail(
                "Shizuku 服务没连上月溯（服务在跑也要重启月溯才能收到 binder）",
                "SHIZUKU_NOT_RUNNING",
            )
        }
        if (!ShizukuClient.ready()) {
            return fail("Shizuku 还没授权给月溯，点设置里的「不打扰模式」去授权", "SHIZUKU_NOT_AUTHORIZED")
        }
        val created = ensure(context)
        if (!created.optBoolean("ok")) return created
        val svc = PhoneAccessibilityService.instance
            ?: return fail("无障碍服务没开，后台读屏用不了", "NO_ACCESSIBILITY")
        val read = svc.dumpDisplay(displayId)
        if (!read.optBoolean("ok")) return fail("后台读屏自检失败：${read.optString("error")}", "SELF_CHECK_FAILED")
        return ok(
            "displayId" to displayId,
            "windows" to read.optInt("windows"),
            "nodes" to read.optInt("nodes"),
        )
    }
}
