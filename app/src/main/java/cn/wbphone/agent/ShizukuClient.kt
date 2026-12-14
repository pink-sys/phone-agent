package cn.wbphone.agent

import android.content.Context
import android.content.pm.PackageManager
import moe.shizuku.server.IShizukuService
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Shizuku 提权通道：不打扰模式的「手」。
 *
 * 不打扰模式里 App 身份做不了的两件事都靠它（虚拟屏验证结论，2026-11-22）：
 *  - 在副屏上启动别的应用（`am start --display`，shell 持有 MANAGE_ACTIVITY_TASKS）
 *  - 往副屏注入触摸/按键（`input -d`，shell 持有 input 组）
 * 建屏不需要它——带 OWN_CONTENT_ONLY 标志 App 自己就能建。
 *
 * 走官方 AAR（dev.rikka.shizuku:api/aidl/provider 13.1.5，手工构建拆 classes.jar）。
 * v13 的 API 没有 Shizuku.newProcess 了：拿 binder 包一层 [ShizukuBinderWrapper]，
 * 再 asInterface 成 [IShizukuService] 调 [IShizukuService.newProcess]，这层自己封。
 *
 * 三态检测照 DSH Go 的设置页：已安装 / 运行中 / 已授权，如实分开显示——
 * 「装了但没开」「开了但没授权」是两种完全不同的用户动作，混成一句「不可用」没法排查。
 */
object ShizukuClient {

    /** Shizuku 管理器的包名。装没装它，决定用户下一步该去装还是去授权。 */
    const val MANAGER_PKG = "moe.shizuku.privileged.api"

    /** 超时与截断照 [Workbench.shell] 的口径：默认 20 秒、上限 60 秒、输出 30K。 */
    private const val TIMEOUT_DEFAULT = 20
    private const val TIMEOUT_MAX = 60
    private const val OUTPUT_CAP = 30_000

    // ------------------------------------------------------------ 三态

    /** 装了 Shizuku 管理器吗？没装的话一切免谈。 */
    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(MANAGER_PKG, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Shizuku 服务在跑吗（adb 启动或 root 启动过）。binder 还没送到时它就是 false。 */
    fun running(): Boolean = try {
        Shizuku.pingBinder()
    } catch (e: Throwable) {
        false
    }

    /** 服务在跑且已经授权给本应用。 */
    fun authorized(): Boolean = try {
        running() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) {
        false
    }

    /** 全部就绪：可以跑命令了。 */
    fun ready(): Boolean = authorized()

    /** 申请授权。结果经 [addPermissionListener] 回来（Shizuku 的透明页弹确认框）。 */
    fun requestPermission(requestCode: Int) {
        runCatching { Shizuku.requestPermission(requestCode) }
    }

    /** 授权结果回调。grantResult = PackageManager.PERMISSION_GRANTED 即通过。 */
    fun addPermissionListener(listener: (requestCode: Int, grantResult: Int) -> Unit) {
        runCatching {
            Shizuku.addRequestPermissionResultListener { code, result ->
                listener(code, result)
            }
        }
    }

    /**
     * 等 Shizuku 的 binder 送到。月溯进程比 Shizuku 服务先启动时，
     * pingBinder 一直是 false（设置页显示「未运行」，其实是「没连上」）——
     * 注册 sticky 监听后，binder 一到（含已经到过的）立即回调，状态自动翻正。
     * 在 App 启动入口调一次即可。
     */
    fun listenForBinder(onReceived: () -> Unit) {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                runCatching { onReceived() }
            }
        }
    }

    /**
     * Shizuku 的 binder 死了（服务被停、授权被撤、手机重启后还没拉起来）。
     * binder 一死，注入与 `am start --display` 全断，虚拟屏只剩一具空壳——
     * 直接拆屏，设置页下次进来重新自检重建。调用方（MainActivity.onCreate）
     * 在这里挂一次即可。API 与 listenForBinder 同款（addBinderDeadListener，
     * api.aar 的 classes.jar 里已用 javap 验证存在）。
     */
    fun listenForBinderDead(onDead: () -> Unit) {
        runCatching {
            Shizuku.addBinderDeadListener {
                runCatching { onDead() }
            }
        }
    }

    /** 三态一览，设置页直接显示。 */
    fun status(context: Context): JSONObject {
        val installed = installed(context)
        val running = running()
        val authorized = authorized()
        val o = JSONObject()
            .put("installed", installed)
            .put("running", running)
            .put("authorized", authorized)
            .put("ready", installed && authorized)
        if (authorized) {
            runCatching {
                o.put("uid", Shizuku.getUid()).put("version", Shizuku.getVersion())
            }
        }
        return o
    }

    // ------------------------------------------------------------ 执行

    /**
     * 以 shell 身份跑一条命令。argv 直接传（不经 shell 拼接），超时杀进程。
     *
     * 返回 ok=false 时 error 说清是哪一环断了：服务没跑 / 没授权 / 超时 / 进程异常——
     * 模型或用户要靠这句话决定下一步，不能笼统报「失败」。
     */
    fun run(cmd: List<String>, timeoutSec: Int = TIMEOUT_DEFAULT): JSONObject {
        if (!running()) {
            return fail(
                "Shizuku 服务没在运行（重启手机后会停，去 Shizuku 应用里重新启动）",
                "SHIZUKU_NOT_RUNNING",
            )
        }
        if (!authorized()) {
            return fail("Shizuku 还没授权给月溯", "SHIZUKU_NOT_AUTHORIZED")
        }
        val t = timeoutSec.coerceIn(3, TIMEOUT_MAX)
        return try {
            val service = IShizukuService.Stub.asInterface(
                ShizukuBinderWrapper(Shizuku.getBinder()!!)
            )
            val proc = service.newProcess(cmd.toTypedArray(), null, null)

            // 两条流各开一条线程读：waitForTimeout 阻塞在 binder 上，
            // 缓冲区满了不读的话子进程会被自己的 stdout 堵死
            val out = StringBuilder()
            val err = StringBuilder()
            // IRemoteProcess 的流是 ParcelFileDescriptor，包成 InputStream 才好按块读
            val tout = drain(android.os.ParcelFileDescriptor.AutoCloseInputStream(proc.inputStream), out)
            val terr = drain(android.os.ParcelFileDescriptor.AutoCloseInputStream(proc.errorStream), err)
            tout.start()
            terr.start()

            // AIDL 版的 waitForTimeout 用字符串单位（"SECONDS"），不是 TimeUnit 枚举
            val finished = proc.waitForTimeout(t.toLong(), TimeUnit.SECONDS.name)
            if (!finished) {
                runCatching { proc.destroy() }
                return fail("命令 ${t} 秒没跑完，已终止", "SHIZUKU_TIMEOUT")
            }
            tout.join(2_000)
            terr.join(2_000)
            val exit = proc.exitValue()
            val outS = cap(out.toString())
            val errS = cap(err.toString())
            if (exit != 0) {
                fail(
                    "命令退出码 $exit${if (errS.isNotBlank()) "：${errS.take(300)}" else ""}",
                    "SHIZUKU_NONZERO",
                ).put("out", outS)
            } else {
                ok("exit" to exit, "out" to outS, "err" to errS)
            }
        } catch (e: Throwable) {
            fail("Shizuku 命令执行失败：${e.message ?: e.javaClass.simpleName}", "SHIZUKU_FAILED")
        }
    }

    /** 便捷版：拼好的 argv 一次发出去。 */
    fun run(vararg cmd: String, timeoutSec: Int = TIMEOUT_DEFAULT): JSONObject =
        run(cmd.toList(), timeoutSec)

    // ------------------------------------------------------------ 内部

    private fun drain(input: InputStream, sink: StringBuilder): Thread = Thread {
        try {
            val buf = ByteArray(4 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (sink.length < OUTPUT_CAP * 2) sink.append(String(buf, 0, n, Charsets.UTF_8))
            }
        } catch (e: Throwable) {
            // 流随进程销毁断开是常态，读不动就收
        }
    }.apply { isDaemon = true }

    private fun cap(s: String): String =
        if (s.length <= OUTPUT_CAP) s else s.take(OUTPUT_CAP) + "…(输出超 30K 已截断)"
}
