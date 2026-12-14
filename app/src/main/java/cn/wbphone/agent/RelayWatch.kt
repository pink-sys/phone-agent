package cn.wbphone.agent

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 服务器浏览器的轮询器：任务一跑起来，卡片就自己出来。
 *
 * 为什么是**直连**而不是让模型去 `relay get`：
 *  - 让模型轮询，每 2.5 秒一次就是一次工具调用 + 一段 JSON 进上下文，几轮就把上下文吃满，
 *    而且任务停下来时模型得一直陪着；
 *  - 直连只读两个东西（状态文件、截图），不需要模型在场，也不需要 Python 环境
 *    （每个 get 起一次 proot python 要一两秒，比一次 HTTPS 贵两个量级）。
 *
 * 与 relay.py 共用同一份协议，不共进程：地址 [RelayCard.BASE]、token 文件
 * [RelayCard.TOKEN_FILE]、文件名 `browse-<task_id>.json`，全部来自 [RelayCard]。
 *
 * 三条自保：
 *  1. **只在自己还是当前线程时继续跑**（`thread === currentThread`）。用户开了新任务，
 *     旧线程下一圈自己退出，不需要持锁去杀。
 *  2. **连续读不到就停**（`MISS_LIMIT`）。网络断了或服务器把文件删了，不能每 2.5 秒
 *     重试到手机没电；停了也不撒谎说「已结束」，卡片维持最后一次的真实状态。
 *  3. **截图只下新的**。`last_shot` 名字没变就不重复下载——`shot` 是每步一张，
 *     同一张反复下等于把流量乘上轮询次数。
 */
object RelayWatch {

    /** 轮询间隔。服务器每步之后才写状态文件，2.5 秒足够跟上，又不至于空转太凶。 */
    private const val INTERVAL_MS = 2500L

    private const val CONNECT_MS = 6000
    private const val READ_MS = 9000

    /** 连续这么多次读不到状态文件就收手（约 50 秒）。刚启动时文件可能还没落盘，给足。 */
    private const val MISS_LIMIT = 20

    /** 状态文件最大 256KB、截图最大 6MB：超出就是不正常，别把内存吃穿。 */
    private const val MAX_STATUS_BYTES = 256 * 1024
    private const val MAX_SHOT_BYTES = 6 * 1024 * 1024

    /** 状态变了要刷聊天里的卡。宿主在 onResume 挂、onStop 摘（和 BrowserPage 一个口径）。 */
    @Volatile
    var onChanged: (() -> Unit)? = null

    private val task = RelayCard.Task()

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var taskId: String = ""

    /** 给 UI 的快照。还没开过任务就返回 null（调用方据此决定这张卡画不画）。 */
    fun snapshot(): BrowserCard.Snapshot? = if (taskId.isEmpty()) null else task.snapshot()

    /**
     * `relay` 工具刚跑完一次：是 browse 就开播。
     *
     * 这里是唯一的入口——模型的工具调用会经过 UI 回调，宿主把返回原样递进来，
     * `task_id` 由 [RelayCard.taskIdFrom] 三路找。找不到（health / jobs / put…）
     * 就安静返回，不产生任何卡片。
     */
    fun offer(toolResult: String) {
        val id = RelayCard.taskIdFrom(toolResult) ?: return
        start(id, AgentHost.currentSessionId().orEmpty())
    }

    /** 开始盯一个任务。同一个 task_id 还在跑就不重复起线程。 */
    fun start(id: String, session: String) {
        if (id.isEmpty()) return
        if (id == taskId && !task.ended) return
        taskId = id
        task.start(session)
        val t = Thread({ loop(id) }, "relay-watch")
        t.isDaemon = true
        thread = t
        t.start()
        publish()
    }

    /** 直播地址。token 没有就返回 null——让调用方提示「先配 token」，不猜。 */
    fun viewerUrl(): String? = token()?.let { RelayCard.viewerUrl(it) }

    /** 卡片上的「已结束」不该再被轮询拉回「运行中」，所以这里只认第一次结束。 */
    fun isWatching(): Boolean = thread != null && !task.ended

    // ------------------------------------------------------------------ 轮询

    private fun loop(id: String) {
        var miss = 0
        while (thread === Thread.currentThread()) {
            if (id != taskId) return
            val st = fetchStatus(id)
            if (st == null) {
                miss += 1
                if (miss >= MISS_LIMIT) return
                sleep()
                continue
            }
            miss = 0
            var local = ""
            if (st.shot.isNotEmpty()) {
                local = if (st.shot == task.shotName) task.shot else fetchShot(id, st.shot)
            }
            if (task.apply(st, local)) publish()
            if (task.ended) return
            sleep()
        }
    }

    private fun sleep() {
        runCatching { Thread.sleep(INTERVAL_MS) }
    }

    /** 名字不能叫 notify：那是 Object 的方法，Kotlin 会当成「意外覆写」直接编不过。 */
    private fun publish() {
        // 轮询在后台线程里，回调却要改 View：一律转主线程，别让 ChatUi 在 worker 上碰控件。
        main.post { runCatching { onChanged?.invoke() } }
    }

    private fun fetchStatus(id: String): RelayCard.Status? {
        val t = token() ?: return null
        val body = get(RelayCard.statusFile(id), t, MAX_STATUS_BYTES) ?: return null
        return RelayCard.parse(body)
    }

    /** 取一张截图落进工作台，返回相对路径。失败返回空串（卡片就继续显示上一张）。 */
    private fun fetchShot(id: String, name: String): String {
        val t = token() ?: return ""
        val bytes = getBytes(name, t, MAX_SHOT_BYTES) ?: return ""
        return runCatching {
            val dir = File(AgentHost.workDir(), "images").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyMMdd-HHmmss-SSS", Locale.US).format(Date())
            // 前缀必须是 img-：images_clean 只按这个前缀认「有用过的图」，
            // 换个前缀会被当成垃圾，30 天后连同正在用的卡片一起删掉
            val f = File(dir, "img-relay-$stamp-web.jpg")
            FileOutputStream(f).use { it.write(bytes) }
            "images/" + f.name
        }.getOrDefault("")
    }

    // ------------------------------------------------------------------ HTTP

    private fun token(): String? = runCatching {
        val f = File(AgentHost.workDir(), RelayCard.TOKEN_FILE)
        if (!f.isFile) return null
        f.readText(Charsets.UTF_8).trim().ifEmpty { null }
    }.getOrNull()

    private fun get(name: String, token: String, limit: Int): String? =
        getBytes(name, token, limit)?.toString(Charsets.UTF_8)

    private fun getBytes(name: String, token: String, limit: Int): ByteArray? {
        var c: HttpURLConnection? = null
        return try {
            val u = URL(RelayCard.BASE + "/files/" + name)
            c = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                // 和 relay.py 同一个头：服务器只认 token，不认别的身份
                setRequestProperty("X-Relay-Token", token)
            }
            if (c.responseCode != 200) return null
            val input = c.inputStream
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                total += n
                if (total > limit) return null
                buf.write(chunk, 0, n)
            }
            buf.toByteArray()
        } catch (e: Exception) {
            null
        } finally {
            runCatching { c?.disconnect() }
        }
    }
}
