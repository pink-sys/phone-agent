package cn.wbphone.agent

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 前台浏览器：一个真的 WebView，Agent 能开页、读 DOM、按编号点按填表，人能随时接管。
 *
 * 为什么是「前台」：这个 WebView 就挂在界面上，用户看得见它，也随时能把手指放上去。
 * 后台跑真浏览器是另一件事（渲染、保活、Cookie 归属全不一样），不在这一版。
 *
 * ## 三条不能松的线
 *
 * 1. **不调 addJavascriptInterface**。那等于给页面里的任意 JS 开一个回调 App 的洞，
 *    打开一个恶意网页就能读你手机上的一切。这里只用 evaluateJavascript 单向驱动：
 *    App 调页面，页面调不到 App。
 * 2. **同一时间只有一方能动**。agent 在点时用户也点，两边都在改同一个页面，
 *    结果谁也说不清。所以控制权是互斥状态机，见 [setControl]。
 * 3. **切后台才停，切页面不停**。App 真退到后台（onStop）/ 锁屏 / 用户点暂停才停。
 *    切回聊天只是「去看一眼对话」，不是「不看了」——这里原来跟着 onPause 停，
 *    把这两件事混成了一件，于是用户想说下一句话，浏览器先被自己人停了。
 *
 * ## 线程模型（这里最容易出事）
 *
 * 工具在 agent-loop 的 worker 线程上跑，WebView 只能在主线程碰。中间的桥是
 * [awaitMain]：把活 post 到主线程，worker 拿 CountDownLatch 等结果，**带超时**。
 * 不带超时的版本会在一张卡死的页面上把整条 agent 线程挂死——那比报错糟得多。
 */
object BrowserPage : Workbench.BrowserBridge {

    const val CONTROL_AGENT = "agent"
    const val CONTROL_USER = "user"

    private const val T_OPEN = 20_000L     // 打开网页：网络 + 渲染，给足
    private const val T_JS = 8_000L        // 读 DOM / 执行动作
    private const val T_SHOT = 10_000L     // 截图：draw 整屏
    /** 动作之后等页面反应的时间。点击常触发导航或重渲染，立刻读会读到底子。 */
    private const val SETTLE_MS = 700L

    /**
     * 缩略图的两拍。
     *
     * 第一次不等就截，拿到的是**上一帧**——卡片上永远慢一步，用户要等下一个动作
     * 才看见这一步的画面（2026-12-09 真机反馈）。所以先等 [THUMB_SOON_MS] 让渲染
     * 管线把这一帧提交上来，再在 [THUMB_LATE_MS] 补一张兜住首屏/慢站点。
     * 后一张覆盖前一张，卡片自己会换成对的图。
     */
    private const val THUMB_SOON_MS = 320L
    private const val THUMB_LATE_MS = 1_500L

    /** 「你在操作」的状态色。品牌蓝是 agent 的，用户这边换个暖色，扫一眼就能分开。 */
    private val USER_TINT = 0xFFB4693F.toInt()

    private val main = Handler(Looper.getMainLooper())

    /** 当前是谁在操作。主线程写、worker 读，够用。 */
    @Volatile
    private var control = CONTROL_AGENT

    /** 用户接管期间去过哪些页面。交还时一次性交给模型——否则它只能凭空猜人干了什么。 */
    private val journal = ArrayList<String>()

    /** 已交接、还没被模型读走的那段记录。 */
    @Volatile
    private var pendingHandover: String? = null

    /** 当前在前台的 Activity；null = App 在后台，浏览器工具一律拒绝。 */
    @Volatile
    private var host: Activity? = null

    private var web: WebView? = null
    private var loadWaiter: ((Boolean) -> Unit)? = null

    /** 让宿主的聊天界面显示浏览器页。MainActivity 在 onResume 里挂，onPause 摘。 */
    @Volatile
    var onOpenPage: (() -> Unit)? = null

    /**
     * 宿主提供的「停放位」：一个**看得见但挪到屏幕外**的整屏容器。
     *
     * 为什么必须有它：页面默认不上屏（用户要的是「聊天里一张卡自己跑，点进去才看」），
     * 可缩略图靠 `draw()` 出来，而不在视图树上的 WebView 宽高是 0，画出来是空白。
     * 停在屏幕外既看不见、又保留整屏尺寸和正常渲染——这是「卡片有画面但不抢界面」
     * 唯一能同时成立的位置。
     *
     * **注意别用 INVISIBLE**：不可见的 View 会被系统当成「不用画了」，页面上再多的
     * 变化也合成不上去，`draw()` 拿到的永远是旧帧，卡片跟着一直慢一步。
     */
    @Volatile
    var dockHost: ViewGroup? = null

    /**
     * 这一轮缩略图的票号。新动作一来旧的作废，迟到的拍子不会盖掉新画面。
     *
     * 用 AtomicLong 而不是 `@Volatile var`：拍子排期的三个入口分别在 worker
     * （open / act）和主线程（onPageFinished），`++` 在两边撞上会拿到同一个号，
     * 两张图的票就都算「当前」——后拍的那张可能盖掉先拍的更准的一张。
     */
    private val thumbTicket = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * 上一次 `browser_state` 用的范围（selector）。空 = 整页。
     *
     * 为什么 act 要跟着它：带 selector 读的是「某一块里的第 3 个」，act 若不限定范围，
     * 第 3 个就成了整页的第 3 个——编号看着还像个编号，点下去却是别的元素，错在很远才暴露。
     * 页面一导航（onPageFinished）就清掉：新页面没有「上一次那块」。
     */
    @Volatile
    private var stateRoot = ""

    /**
     * 一次性结果说明（目前只有「下载到工作台」）。
     *
     * 控制权变化**不走这里**：接管/交还/暂停/继续已经写在状态卡的状态词上，
     * 再往聊天流插一行灰字既是重复，也把气泡之间撑得零碎。这里只留给
     * 「有东西落地了」这种状态词说不出来、但用户必须知道的事件。
     */
    @Volatile
    var onNote: ((String) -> Unit)? = null

    /** 当前显示着的浏览器页的刷新钩子（build 时装、detachView 时卸）。 */
    private var refreshHook: (() -> Unit)? = null

    /** WebView 是否停在「停放位」里（宿主收起浏览器页时挪过去的）。 */
    @Volatile
    private var docked = false

    /**
     * 这个 WebView 现在装的是**服务器直播页**（relay 的 /stream/view），不是 agent 的页面。
     *
     * 为什么要这个标记：直播地址里带 token。页面一加载，onPageFinished 就会把
     * `view.url` 记进 [currentUrl]，而 [currentUrl] 会原样进 `browser_state` 的返回值——
     * token 就这么漂进模型上下文、再进聊天记录。所以直播模式下**一律不记地址**，
     * 也不写任务账：那张卡是服务器任务的，本地的 URL / 缩略图 / 接管记录都跟它无关。
     */
    @Volatile
    private var viewer = false

    /**
     * 控制权变了要通知两处：页面上自己的顶栏（按钮文字、「你在操作」那行），
     * 和聊天里的状态卡（状态词）。
     *
     * **不往聊天流里插提示行**：状态词已经说了同一件事，再插一行居中灰字既是重复，
     * 也把气泡之间撑得零碎（2026-12-08 真机反馈）。接管/交还的一次性说明走
     * [BrowserCard.Snapshot.state]，暂停原因走卡上那行小字。
     *
     * 收在一处是因为以前两边各挂各的：后挂的把先挂的覆盖掉，顶栏就再也不刷了。
     */
    private fun notifyControl() {
        main.post {
            runCatching { refreshHook?.invoke() }
            runCatching { onStateChanged?.invoke() }
        }
    }

    /** 当前页面地址（模型和界面都会问）。 */
    @Volatile
    var currentUrl: String = ""
        private set

    /** 当前页面标题。probe 时顺手记：状态卡的标题行用它，不必为一行字再读一次页面。 */
    @Volatile
    var currentTitle: String = ""
        private set

    /**
     * 这次浏览器任务的状态账（纯 JVM 的 [BrowserCard.Task]，harness 能直接驱动）。
     *
     * 所有状态词都从这一份出：页内顶栏、聊天里的状态卡、工具的拒绝理由。
     * 各存一份的话，「卡片说运行中、工具说已暂停」这种自相矛盾迟早出现。
     */
    val task = BrowserCard.Task()

    /** 状态变了要刷聊天里的状态卡。宿主在 onResume 挂、onStop 摘。 */
    @Volatile
    var onStateChanged: (() -> Unit)? = null

    val paused: Boolean get() = task.paused

    /** 给 UI 的快照。只读内存里的账，不碰 WebView，主线程随便调。 */
    fun snapshot(): BrowserCard.Snapshot = task.snapshot()

    private fun announce() {
        main.post { runCatching { onStateChanged?.invoke() } }
    }

    fun isOpen(): Boolean = web != null

    fun controlOf(): String = control

    /** 现在屏幕上是服务器直播页吗（宿主的返回键 / 底栏据此不再当成 agent 的浏览器）。 */
    fun isViewer(): Boolean = viewer

    /**
     * 打开服务器直播页：给用户看，**不当成 agent 的浏览器任务**。
     *
     * 不走 [open]：那条路要 task.start / 控制权 / URL 记账，而直播页三者都不该有——
     * 任务在服务器上，卡在聊天里，这里只是一个播放器。关掉它也不会停服务器任务
     * （本方法不碰 /stream/stop，正常路径也没有任何地方会去调它）。
     *
     * 返回 false 表示 App 不在前台，开不了。
     */
    fun openViewer(url: String): Boolean {
        val a = host ?: return false
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return false
        viewer = true
        val w = ensureWeb(a)
        // 用户点了卡片就是要看，抢一次界面是应该的（和 open 的「只有新开才抢」不同）
        ensureVisible()
        w.loadUrl(url)
        main.post { runCatching { refreshHook?.invoke() } }
        return true
    }

    // ------------------------------------------------------------------ 生命周期

    fun attach(a: Activity) {
        host = a
    }

    fun detach(a: Activity) {
        if (host === a) host = null
    }

    /** 页面被宿主摘下来了：只移除视图，WebView 留着，回来还能接着用。 */
    fun detachView() {
        refreshHook = null
        val w = web ?: return
        (w.parent as? ViewGroup)?.removeView(w)
    }

    /**
     * 把 WebView 挪进宿主的「停放位」（一个不可见、但按整屏尺寸排布过的容器）。
     *
     * 为什么不是干脆 detachView：切回聊天之后 agent 还在动页面，卡片上的缩略图要跟着变。
     * 从视图树上摘下来的 WebView 宽高是 0，`draw()` 出来是空白；停在看不见的位置上，
     * 尺寸、JS 计时器、页面状态全都还在。**注意这里不调 onPause**——切页不是切后台。
     */
    fun dock(into: ViewGroup) {
        refreshHook = null
        docked = true
        // 明写一笔：收起页面不改任务状态（hide 里是空的，见 BrowserCard.Task）
        task.hide()
        val w = web ?: return
        if (w.parent === into) return
        (w.parent as? ViewGroup)?.removeView(w)
        into.removeAllViews()
        into.addView(
            w, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    /** Activity 真的销毁了：WebView 必须销毁，否则持着旧 Activity 泄漏。 */
    fun release() {
        detachView()
        runCatching { web?.destroy() }
        web = null
        loadWaiter = null
    }

    /**
     * 停：只有三种情况该走到这里——App 真退到后台、锁屏、用户点了暂停。
     *
     * 切到聊天**不算**。这条界线是整个补丁的核心：以前 onPause 里停，
     * 而「切到别的页面 / 弹个对话框」也会触发 onPause，于是用户回聊天说句话，
     * 浏览器就被自己人停了。
     */
    fun pause(reason: String): Boolean {
        if (!task.pause(reason)) return false
        runCatching { web?.onPause() }
        announce()
        return true
    }

    /** 继续。返回 true 表示这次真的从暂停里起来了（宿主据此决定要不要通知 agent 重读）。 */
    fun resume(): Boolean {
        if (!task.resume()) return false
        runCatching { web?.onResume() }
        announce()
        return true
    }

    /**
     * 用户点了「结束」：任务收尾并**彻底释放**。
     *
     * 只把卡片转灰是不够的——页面、登录态、表单、滚动位置全留着的话，下一次
     * `browser_open` 会「接着上一张卡」，用户看到的是「说新开，结果回到旧页面」。
     * 所以这里销毁 WebView、清掉会话和交接记录、控制权交回 agent；卡片只剩一条
     * 「已结束」的记录（URL / 缩略图留着当痕迹，按钮全部失效）。
     *
     * 返回 false 表示这个任务早就结束了（重复点）。
     */
    fun endTask(): Boolean {
        if (!task.end()) return false
        releaseView()
        announce()
        return true
    }

    /**
     * 销毁页面、清会话：结束任务和「新开一个」都走这里。
     *
     * 不清 task 的那份账（URL / 缩略图 / ended）——卡片还要靠它把自己画成灰记录；
     * 清的是**活的**那半：WebView、地址、标题、接管足迹、待交还说明、控制权。
     */
    private fun releaseView() {
        refreshHook = null
        docked = false
        viewer = false
        loadWaiter = null
        val w = web
        web = null
        if (w != null) {
            (w.parent as? ViewGroup)?.removeView(w)
            runCatching { w.destroy() }
        }
        currentUrl = ""
        currentTitle = ""
        stateRoot = ""
        control = CONTROL_AGENT
        task.takeControl(CONTROL_AGENT)
        synchronized(journal) { journal.clear() }
        pendingHandover = null
    }

    /** 暂停时工具的拒绝话术。给模型一句能照做的话，而不是让它反复重试。 */
    private fun pausedError(): String = BrowserKit.errJson(
        "BROWSER_PAUSED",
        "浏览器已暂停（" + task.why.ifEmpty { "刚才退到后台了" } + "）。页面和登录态都还在：" +
            "让用户点状态卡上的「继续」，或调 browser_state 看页面还在不在，别硬点。",
    )

    /**
     * 给状态卡排一次缩略图。失败静默——缩略图不是任务本身。
     *
     * **这里只排期、不立刻截**。WebView 的 DOM 变了不等于画面变了：`draw()` 拿的是
     * 上一次合成的结果，动作一结束就截，截到的是上一步的画面。用户看到的就是
     * 「这步完了卡上还是旧图，下一步才把上一步的画面显示出来」——慢一帧。
     * 所以排两拍，见 [THUMB_SOON_MS] / [THUMB_LATE_MS]。
     */
    private fun thumbRefresh() {
        val ticket = thumbTicket.incrementAndGet()
        main.postDelayed({ shootThumb(ticket) }, THUMB_SOON_MS)
        main.postDelayed({ shootThumb(ticket) }, THUMB_LATE_MS)
    }

    /** 一拍。票号过期（中间又来了新动作）就直接作废，别拿旧画面盖新画面。 */
    private fun shootThumb(ticket: Long) {
        if (ticket != thumbTicket.get()) return
        val w = web ?: return
        // 直播页不截（画面里带访问凭证），暂停/结束也不截：冻住的页面截出来就是旧帧
        if (viewer || task.ended || task.paused) return
        if (w.width <= 0 || w.height <= 0) return
        val rel = runCatching {
            val bmp = Bitmap.createBitmap(w.width, w.height, Bitmap.Config.ARGB_8888)
            w.draw(Canvas(bmp))
            val dir = File(AgentHost.workDir(), "images").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val f = File(dir, "img-$stamp-web.jpg")
            java.io.FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 62, it) }
            bmp.recycle()
            "images/" + f.name
        }.getOrNull() ?: return
        task.shot(rel)
        announce()
    }

    // ------------------------------------------------------------------ 页面

    /**
     * 建整页视图：顶栏（地址栏只读 + 接管/交还 + 关闭）+ WebView 吃满剩余空间。
     *
     * WebView 是复用的：关掉页面再打开还是同一个实例，页面状态、登录态、滚动位置
     * 都还在。每次新建的话，agent 开一半的页面用户一看就没了。
     */
    fun build(a: Activity, onClose: () -> Unit): View {
        docked = false
        val page = Ui.column(a)
        page.background = Ui.screen(a)

        val head = Ui.row(a)
        head.setPadding(Ui.dp(a, 12), Ui.dp(a, 10), Ui.dp(a, 12), Ui.dp(a, 6))

        val closeBtn = Ui.text(a, "✕", 15f, Ui.INK).apply {
            gravity = android.view.Gravity.CENTER
            contentDescription = "关闭浏览器"
            background = Ui.solid(a, Ui.GLASS, 20)
            setOnClickListener {
                detachView()
                onClose()
            }
        }
        head.addView(closeBtn, LinearLayout.LayoutParams(Ui.dp(a, 40), Ui.dp(a, 40)).apply {
            rightMargin = Ui.dp(a, 8)
        })

        // 地址栏只读：可编辑的话用户会以为在改地址，而模型下一步就把页面换掉了，
        // 那份输入等于白打。
        val addr = Ui.text(a, if (currentUrl.isEmpty()) "还没打开网页" else currentUrl, 12f, Ui.INK2).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(Ui.dp(a, 12), Ui.dp(a, 8), Ui.dp(a, 12), Ui.dp(a, 8))
            background = Ui.solid(a, Ui.GLASS_SOFT, 14)
        }
        head.addView(addr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val switchBtn = Ui.text(a, "", 12.5f, Ui.INK, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(Ui.dp(a, 14), Ui.dp(a, 8), Ui.dp(a, 14), Ui.dp(a, 8))
            setOnClickListener {
                if (control == CONTROL_AGENT) {
                    setControl(CONTROL_USER)
                } else {
                    handBack()
                }
            }
        }
        head.addView(switchBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = Ui.dp(a, 8)
        })
        page.addView(head)

        // 状态行：谁在操作必须一眼看得出。按钮文字不够——用户会忘了自己点过。
        // 这一行同时兼作「暂停 / 继续」的开关：页面被系统停过之后（退后台、锁屏），
        // 用户回到这里点一下就接着跑，不必跑去聊天里找卡片。
        val stateLine = Ui.text(a, "", 11.5f, Ui.INK3).apply {
            setPadding(Ui.dp(a, 16), Ui.dp(a, 2), Ui.dp(a, 16), Ui.dp(a, 6))
            setOnClickListener {
                if (viewer) return@setOnClickListener
                if (task.paused) resume() else pause("你点了暂停")
            }
        }
        page.addView(stateLine)

        val w = ensureWeb(a)
        page.addView(
            w, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
        )

        // 顶栏跟着状态走。抽成函数是因为三个地方都要刷：建页、切状态、宿主回调。
        fun refresh() {
            // 直播模式：地址栏里那个 URL 带 token，绝不能画到屏幕上（截图、投屏、旁人一眼）。
            // 接管按钮也收起来——直播页自己有「交还给 Agent」。
            if (viewer) {
                addr.text = "服务器浏览器 · 直播"
                switchBtn.visibility = View.GONE
                stateLine.text = "● 正在看服务器上的直播（关闭本页不会停任务）"
                stateLine.setTextColor(Ui.BRAND)
                return
            }
            switchBtn.visibility = View.VISIBLE
            addr.text = currentUrl.ifEmpty { "还没打开网页" }
            if (task.paused) {
                // 暂停优先于「谁在操作」：这时两边都动不了，先告诉用户怎么恢复
                switchBtn.text = if (control == CONTROL_AGENT) "接管" else "交还"
                switchBtn.setTextColor(Ui.INK)
                switchBtn.background = Ui.solid(a, Ui.GLASS, 14)
                stateLine.text = "● 已暂停（" + task.why.ifEmpty { "你点了暂停" } + "）· 点这里继续"
                stateLine.setTextColor(Ui.INK3)
                return
            }
            if (control == CONTROL_AGENT) {
                switchBtn.text = "接管"
                switchBtn.setTextColor(Ui.INK)
                switchBtn.background = Ui.solid(a, Ui.GLASS, 14)
                stateLine.text = "● 月溯在操作，点「接管」自己来"
                stateLine.setTextColor(Ui.BRAND)
            } else {
                switchBtn.text = "交还"
                switchBtn.setTextColor(android.graphics.Color.WHITE)
                switchBtn.background = Ui.solid(a, USER_TINT, 14)
                stateLine.text = "● 你在操作，月溯已暂停。弄完点「交还」让它继续"
                stateLine.setTextColor(USER_TINT)
            }
        }
        refresh()
        // 别处（工具调用、用户手指）改了状态时，这个页面也得跟着变
        refreshHook = { refresh() }
        return page
    }

    /** 取（必要时建）唯一的那个 WebView。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWeb(a: Activity): WebView {
        val old = web
        if (old != null) {
            (old.parent as? ViewGroup)?.removeView(old)
            if (old.context === a) return old
            // Activity 换代了：旧的必须销毁，否则持着已经死掉的 Activity 泄漏
            runCatching { old.destroy() }
            web = null
        }
        val w = WebView(a)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true            // 登录态、表单草稿常存在 localStorage
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            // 混合内容：登录后跳 https 的页面仍会引 http 的图片/脚本，拦了页面就半残
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // 不把本机文件暴露给页面：那不是网页该拿到的东西
            allowFileAccess = false
            allowContentAccess = false
        }
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                // 直播页的地址带 token：不记、不刷缩略图、不写接管足迹，直接放行加载等待
                if (viewer) {
                    val v = loadWaiter
                    loadWaiter = null
                    v?.invoke(true)
                    return
                }
                currentUrl = url ?: view.url ?: currentUrl
                // 新页面没有「上一次读的那一块」，范围作废——否则后面的 act 会拿旧选择器去数
                stateRoot = ""
                // 用户接管期间去过哪，得记下来：交还时模型唯一的线索
                if (control == CONTROL_USER) noteJournal()
                // 首图：页面一加载完就排一张给状态卡。放在这里而不是只靠 open()/act() 的返回值，
                // 是因为卡片往往在页面还没画完时就建出来了——那时候缩略图位置只能挂「加载中」，
                // 用户要等模型下一次动手才见到图。只在**还没有首图**时补，不跟操作后的刷新重复排；
                // thumbRefresh 自己看宽高、两拍兜底、失败静默，不会挡加载。
                if (!task.ended && task.thumb.isEmpty()) thumbRefresh()
                val waiter = loadWaiter
                loadWaiter = null
                waiter?.invoke(true)
            }

            @Suppress("OverridingDeprecatedMember", "DEPRECATION")
            override fun onReceivedError(
                view: WebView?, errorCode: Int, description: String?, failingUrl: String?
            ) {
                // 只有主框架失败才算「打不开」：adblock、统计脚本挂掉不该报错
                if (failingUrl == null || failingUrl == currentUrl || currentUrl.isEmpty()) {
                    val waiter = loadWaiter
                    loadWaiter = null
                    waiter?.invoke(false)
                }
            }
        }
        // 下载接住落工作台，不自动打开。放给 WebView 自己处理会静默失败——
        // 用户点了「下载」什么都没发生，比报错更让人困惑。
        w.setDownloadListener { url, _, _, mime, _ ->
            Thread({ downloadToWorkbench(url, mime) }, "browser-download").apply { isDaemon = true }.start()
        }
        // 手指落到页面上就算接管。返回 false 不消费事件——页面该怎么滚还怎么滚。
        w.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && control == CONTROL_AGENT) {
                setControl(CONTROL_USER)
            }
            false
        }
        if (currentUrl.isNotEmpty()) w.loadUrl(currentUrl)
        // 登录态走系统 CookieManager（WebView 之间天然共享），这里只放行第三方 cookie：
        // OAuth 跳转、内嵌登录框常是第三方域，拦了会「一直登不进去」且没有任何报错
        runCatching {
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        }
        web = w
        return w
    }

    // ------------------------------------------------------------------ 控制权

    private fun setControl(to: String) {
        if (control == to) return
        control = to
        task.takeControl(to)
        if (to == CONTROL_USER) {
            // 进 user 状态时记下起点，交还时才知道人从哪开始动的手
            synchronized(journal) {
                journal.clear()
                if (currentUrl.isNotEmpty()) journal.add("起点 " + currentUrl)
            }
        }
        notifyControl()
    }

    /** 用户在浏览器页点了「交还」。 */
    fun handBack() {
        val note = buildHandover()
        pendingHandover = note.ifEmpty { "用户交还了浏览器，期间没换页面。" }
        setControl(CONTROL_AGENT)
    }

    /** user 状态下每次页面变化记一行。 */
    private fun noteJournal() {
        val u = currentUrl
        if (u.isEmpty()) return
        synchronized(journal) {
            if (journal.lastOrNull() == u) return
            if (journal.size >= 12) journal.removeAt(1)   // 留住第一行「起点」
            journal.add(u)
        }
    }

    /** 把接管期间的足迹合成一句人话。模型看得懂「人去哪了」就够，不必给全量日志。 */
    private fun buildHandover(): String {
        val items = synchronized(journal) { journal.toList() }
        if (items.isEmpty()) return ""
        val start = items.firstOrNull { it.startsWith("起点 ") }?.removePrefix("起点 ")
        val seen = items.filter { !it.startsWith("起点 ") }
        val sb = StringBuilder("用户接管过浏览器")
        if (start != null) sb.append("，起点：").append(start)
        if (seen.isNotEmpty()) sb.append("；期间到过：").append(seen.takeLast(4).joinToString(" → "))
        sb.append("。页面可能已经不是原来的样子——先 browser_state 重读一遍再动手。")
        return sb.toString()
    }

    // ------------------------------------------------------------------ 工具实现

    /** 打开网址。返回 `{"ok","url","title","fresh"}`。 */
    override fun open(rawUrl: String, fresh: Boolean): String {
        val url = BrowserKit.normalizeUrl(rawUrl) ?: return BrowserKit.errJson(
            "BAD_URL",
            "只打开 http/https 网址。file:// 和 javascript: 一律拒绝（那是读本机文件、执行脚本的口子）。收到「$rawUrl」",
        )
        if (host == null) return BrowserKit.errJson(
            "BROWSER_BG", "浏览器只在前台工作：先把月溯切回前台，再打开网页。",
        )
        // 开页**不受暂停限制**：用户说「打开 xxx」就是要看到那个页面，让他先去点「继续」
        // 是在跟人较劲；模型说「结束那个、新开一个」时也不该被暂停挡回来。
        // 真从暂停里开，顺手 resume，免得页面在冻结状态下被导航。
        // agent 一开页，WebView 就回到「它的页面」，直播标记作废（否则 state/shot 还在拒）。
        viewer = false
        val sid = AgentHost.currentSessionId().orEmpty()
        val mode = BrowserCard.openMode(
            fresh = fresh,
            ended = task.ended,
            pageAlive = web != null,
            sameSession = task.session == sid,
        )
        if (mode == BrowserCard.OpenMode.NEW) {
            // 旧任务直接结束释放：用户说「新开一个」时不该先来一句「结束那个」。
            // endTask 里会销毁 WebView，所以下一个页面是全新的一页（不带旧登录态/表单）。
            if (!task.ended) endTask()
            task.start(sid)
        } else if (control == CONTROL_USER) {
            // 用户正在这个页面上操作，模型却在当前页导航——等于把人手里的页面抢走。
            // 只有「新开一个」能把控制权拿回来（那是另一页、另一件事）。
            return BrowserKit.errJson(
                "USER_CONTROL",
                "现在由用户操作浏览器，你不能在当前页导航。等用户点「交还」，或者先告诉用户你要打开哪个网址。",
            )
        }
        if (task.paused) resume()
        val newTask = mode == BrowserCard.OpenMode.NEW
        val r = awaitMain(T_OPEN) { done ->
            val a = host
            if (a == null) {
                done(BrowserKit.errJson("BROWSER_BG", "App 已经退到后台了，浏览器开不了。"))
                return@awaitMain
            }
            val w = ensureWeb(a)
            // **默认不上屏**：用户要的是「聊天里一张卡自己跑，点卡片才进浏览器」。
            // 以前新开任务时会把页面推上来，界面上直接被浏览器顶掉。
            // 挪进停放位就够了——整屏尺寸、照常渲染，卡片的缩略图有内容，
            // 但用户眼前的还是聊天。（想站着看页面就点卡上的「回到浏览器」。）
            ensureMounted()
            loadWaiter = { ok -> done(if (ok) "OK" else "FAIL") }
            w.loadUrl(url)
        }
        if (r == null) return BrowserKit.errJson(
            "TIMEOUT",
            "打开超时：${T_OPEN / 1000} 秒没加载完。网络慢或站点拒绝 WebView，可以先用 web_fetch 拿内容。",
        )
        if (r != "OK") return BrowserKit.errJson(
            "BROWSER_LOAD", "页面加载失败：$url。检查地址，或这个站点拦 WebView。",
        )
        val o = probe()
        currentUrl = o?.optString("url").orEmpty().ifEmpty { url }
        currentTitle = o?.optString("title").orEmpty()
        task.landed(currentUrl, currentTitle)
        thumbRefresh()
        announce()
        return JSONObject()
            .put("ok", true)
            .put("url", currentUrl)
            .put("title", o?.optString("title").orEmpty())
            .put("fresh", newTask)
            .toString()
    }

    /**
     * 读页面：URL、标题、控制权、DOM 摘要。
     *
     * `args.selector` 非空 = 只读这一块（定向细读）：长页面先定位到哪一段，再单独读它，
     * 比反复拉整页省得多。返回里必须写明「编号只在这一块里有效」——不写的话模型会拿
     * 块内的 1 号去点整页的 1 号。
     */
    override fun state(args: JSONObject): String {
        if (host == null) return BrowserKit.errJson("BROWSER_BG", "浏览器只在前台工作，先把月溯切回前台。")
        if (viewer) return BrowserKit.errJson(
            "BROWSER_LIVE",
            "现在屏幕上显示的是服务器浏览器直播页，那是给用户看画面用的，不是你操作的页面" +
                "（地址里带访问凭证，不提供）。你要操作手机上的浏览器就先 browser_open 打开要看的网址。",
        )
        if (web == null) return BrowserKit.errJson(
            "BROWSER_OFF", "浏览器还没打开过页面。先用 browser_open 打开一个网址。",
        )
        val sel = args.optString("selector", "").trim()
        if (sel.length > BrowserKit.SELECTOR_MAX) return BrowserKit.errJson(
            "BAD_ARGS",
            "selector 最多 ${BrowserKit.SELECTOR_MAX} 字，收到 ${sel.length}。给一个 CSS 选择器" +
                "（#main、article、.content）就够，别把整段 JS 塞进来。",
        )
        val o = probe(sel, sel.isEmpty()) ?: return BrowserKit.errJson(
            "BROWSER_READ", "读不到页面（WebView 没响应或页面正在跳转）。稍等再试一次。",
        )
        // 选择器的问题要**单独报**：返回空摘要的话，模型会以为「这一块本来就没内容」，
        // 然后跑去截图猜——明明换个选择器或读整页就能解决
        if (!o.optBoolean("ok", true)) {
            return when (o.optString("code")) {
                "BAD_SELECTOR" -> BrowserKit.errJson(
                    "BAD_SELECTOR",
                    "「$sel」不是合法的 CSS 选择器。用 #id、.class、article、main 这种写法，" +
                        "或者不带 selector 重读整页再定位。",
                )
                else -> BrowserKit.errJson(
                    "NO_SUCH_ELEMENT",
                    "页面上没有匹配「$sel」的元素（可能还没渲染完、藏在 iframe 里，或者选择器猜错了）。" +
                        "换个选择器，或不带 selector 重读整页看清楚结构再细读。",
                )
            }
        }
        val rows = ArrayList<String>()
        val arr = o.optJSONArray("rows")
        if (arr != null) for (i in 0 until arr.length()) rows.add(arr.optString(i))
        currentUrl = o.optString("url").ifEmpty { currentUrl }
        currentTitle = o.optString("title")
        task.landed(currentUrl, currentTitle)
        // 读到哪儿了要记住：下一次 act 的编号必须和这次同一套
        stateRoot = sel
        val out = JSONObject()
            .put("ok", true)
            .put("url", currentUrl)
            .put("title", currentTitle)
            .put("control", control)
            .put(
                "elements", BrowserKit.renderState(
                    currentUrl, o.optString("title"), rows,
                    o.optInt("total", rows.size), o.optInt("iframes", 0), sel,
                )
            )
        if (sel.isNotEmpty()) {
            out.put("scope", sel)
            out.put("note", "上面只是「$sel」这一块里的编号。要读别处就带着新的 selector 再读一次，" +
                "要整页看不带 selector；动作仍按这一块的编号点。")
        }
        // 交接记录只给一次：模型读到就知道人去哪了，重复给只会占上下文
        synchronized(journal) {
            val h = pendingHandover
            if (h != null) {
                out.put("handover", h)
                pendingHandover = null
            }
        }
        if (control == CONTROL_USER) {
            out.put("note", "用户正在操作浏览器，你的动作会被拒绝。停手等用户点「交还」，或先用 browser_takeover 把界面交给用户。")
        }
        // 暂停状态要如实告诉模型：不然它只会看到「页面还在，那我接着点」，
        // 然后被 BROWSER_PAUSED 挡回来，白跑一轮
        if (task.paused) {
            out.put("paused", true)
            out.put("pause_note", "浏览器已暂停（" + task.why + "）。页面还在但不接受动作：让用户点状态卡上的「继续」，别调 browser_act。")
        }
        return out.toString()
    }

    /** 执行一个动作：点 / 填 / 滚。 */
    override fun act(args: JSONObject): String {
        if (host == null) return BrowserKit.errJson("BROWSER_BG", "浏览器只在前台工作，先把月溯切回前台。")
        if (viewer) return BrowserKit.errJson(
            "BROWSER_LIVE",
            "屏幕上现在是服务器直播页。要操作服务器上的浏览器，走 relay（写步骤文件 + run browse）；" +
                "要操作手机上的浏览器，先 browser_open。直播页里点按是用户在接管，不该由你代点。",
        )
        if (task.paused) return pausedError()
        if (control == CONTROL_USER) {
            return BrowserKit.errJson(
                "USER_CONTROL",
                "现在由用户操作浏览器，你不能动。等用户点「交还」，或者先告诉用户你要干什么。",
            )
        }
        if (web == null) return BrowserKit.errJson(
            "BROWSER_OFF", "浏览器还没打开过页面。先 browser_open。",
        )
        val parsed = BrowserKit.parseAct(args)
        if (parsed is String) return parsed
        val action = parsed as BrowserKit.Act
        // 编号必须和上一次 state 同一套：那次带了 selector，这次就还在那一块里数。
        // 不带的话「第 3 个」从块内第 3 个变成整页第 3 个，点下去是另一个元素。
        val scope = stateRoot
        val inView = scope.isEmpty()
        val script = when (action) {
            is BrowserKit.Act.Click -> BrowserKit.clickJs(action.index, scope, inView)
            is BrowserKit.Act.Type -> BrowserKit.typeJs(action.index, action.text, scope, inView)
            is BrowserKit.Act.Scroll -> BrowserKit.scrollJs(action.dir)
        }
        val raw = awaitMain(T_JS) { done -> evalJs(script) { v -> done(jsValue(v)) } }
        if (raw == null) return BrowserKit.errJson(
            "TIMEOUT", "动作没有响应（${T_JS / 1000} 秒）。页面可能卡住了，先 browser_state 看看。",
        )
        val res = runCatching { JSONObject(raw) }.getOrNull()
            ?: return BrowserKit.errJson("BROWSER_ACT", "页面返回了看不懂的东西。先 browser_state 重读。")
        if (!res.optBoolean("ok", false)) {
            if (res.optString("code") == "NO_ELEMENT") {
                return BrowserKit.errJson(
                    "NO_ELEMENT",
                    "第 ${indexOf(action)} 号元素不在了（当前只有 ${res.optInt("total")} 个）。" +
                        "页面可能重排过或已经跳转——编号只对当次有效，先 browser_state 重读再点。",
                )
            }
            return BrowserKit.errJson("BROWSER_ACT", "动作没执行成功：$raw")
        }
        // 给它一点时间反应，再读一次页面做对照——「点了没变」必须如实告诉模型，
        // 否则它会以为点成功了继续往下走，错在更远处才暴露
        Thread.sleep(SETTLE_MS)
        val before = currentUrl
        val o = probe()
        val changed = when {
            o == null -> "页面没有响应，可能还在跳转"
            o.optString("url") != before -> "URL 变为 " + o.optString("url")
            else -> {
                val n = o.optJSONArray("rows")?.length() ?: 0
                val t = o.optString("title")
                if (t.isNotEmpty()) "页面已刷新，标题「$t」，当前 $n 个可交互元素"
                else "页面已刷新，当前 $n 个可交互元素"
            }
        }
        val out = JSONObject()
            .put("ok", true)
            .put("changed", changed)
            .put("url", o?.optString("url").orEmpty().ifEmpty { currentUrl })
        when (action) {
            is BrowserKit.Act.Click ->
                res.optString("text").takeIf { it.isNotEmpty() }?.let { out.put("clicked", it) }
            is BrowserKit.Act.Type ->
                res.optString("value").takeIf { it.isNotEmpty() }?.let { out.put("value", it) }
            is BrowserKit.Act.Scroll -> out.put("moved", res.optBoolean("moved", true))
        }
        // 状态卡跟着走：每步动作之后刷新一次缩略图（连续操作合并——这里一步一张，
        // 不做逐帧截图），URL 和标题也顺手带上，卡片不用再问一次引擎
        currentTitle = o?.optString("title").orEmpty().ifEmpty { currentTitle }
        task.landed(out.optString("url").ifEmpty { currentUrl }, currentTitle)
        thumbRefresh()
        announce()
        return out.toString()
    }

    private fun indexOf(a: BrowserKit.Act): Int = when (a) {
        is BrowserKit.Act.Click -> a.index
        is BrowserKit.Act.Type -> a.index
        is BrowserKit.Act.Scroll -> 0
    }

    /** 截一张图存进工作台 images/，让模型用 image_view 看。 */
    override fun shot(): String {
        if (host == null) return BrowserKit.errJson("BROWSER_BG", "浏览器只在前台工作，先把月溯切回前台。")
        if (viewer) return BrowserKit.errJson(
            "BROWSER_LIVE",
            "屏幕上现在是服务器直播页，截它没有意义（服务器任务自己每步 shot，卡片上就是那张）。" +
                "要看手机上的页面先 browser_open。",
        )
        if (web == null) return BrowserKit.errJson("BROWSER_OFF", "浏览器还没打开过页面，没得截。先 browser_open。")
        val rel = awaitMain(T_SHOT) { done ->
            val w = web
            if (w == null || w.width <= 0 || w.height <= 0) {
                done(
                    BrowserKit.errJson(
                        "BROWSER_NOT_VISIBLE",
                        "浏览器页没显示在屏幕上（宽或高是 0），截出来是空白。先让浏览器页显示出来再截。",
                    )
                )
                return@awaitMain
            }
            val path = runCatching {
                val bmp = Bitmap.createBitmap(w.width, w.height, Bitmap.Config.ARGB_8888)
                w.draw(Canvas(bmp))
                val dir = File(AgentHost.workDir(), "images").apply { mkdirs() }
                // 名字必须带 img- 前缀：images_clean 的引用扫描按这个前缀认图，
                // 换个前缀会被当成「没人引用的垃圾」30 天后删掉
                val stamp = SimpleDateFormat("yyMMdd-HHmmss", Locale.US).format(Date())
                val f = File(dir, "img-$stamp-web.jpg")
                java.io.FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                bmp.recycle()
                "images/" + f.name
            }.getOrElse { e ->
                done(BrowserKit.errJson("SHOT_FAIL", "截图失败：${e.message ?: e.javaClass.simpleName}"))
                return@awaitMain
            }
            done(path)
        } ?: return BrowserKit.errJson("TIMEOUT", "截图超时。页面可能卡住了。")
        // 上面拼好的错误 JSON（以 { 开头）直接透传
        if (rel.startsWith("{")) return rel
        task.shot(rel)
        announce()
        return JSONObject()
            .put("ok", true)
            .put("path", rel)
            .put("note", "截图在 $rel。用 image_view 打开看布局/验证码；截图比 DOM 贵，能凭 DOM 判断就别截。")
            .toString()
    }

    /** 把界面交给用户（需要登录、验证码、人工判断时）。 */
    override fun takeover(reason: String): String {
        if (host == null) return BrowserKit.errJson("BROWSER_BG", "浏览器只在前台工作。")
        val why = reason.trim().ifEmpty { "需要你人工操作一下" }
        setControl(CONTROL_USER)
        return JSONObject()
            .put("ok", true)
            .put("control", CONTROL_USER)
            .put("note", "已经交给用户：$why。等收到交还（下一次 browser_state 会带 handover 字段）再继续；期间不要调 browser_act。")
            .toString()
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 真的把浏览器页推到界面上。**只有用户明确要看时才算数**：点卡片上的
     * 「回到浏览器」、点「看直播」。
     *
     * 开页那条路不走这里（走 [ensureMounted]）：agent 一开页就抢界面，等于用户
     * 每说一句「打开 xxx」就被踢出聊天。
     *
     * 两种「没显示」都算：停在停放位（用户收起过），以及**刚建出来还没挂到任何容器**——
     * 后者原来漏了（早返回写的是 `!docked`），于是本次进程第一次开页时页面其实没上屏：
     * 宽高是 0、截不出图，用户点开卡片才看见「原来它一直在动」。
     */
    private fun ensureVisible() {
        val w = web ?: return
        if (w.parent != null && !docked) return
        onOpenPage?.invoke()
    }

    /**
     * 给 WebView 一个整屏尺寸，但**不抢界面**。
     *
     * 和 [ensureVisible] 的区别就是这次补丁的全部：开页时用户要的是「聊天里一张卡
     * 自己跑」，不是界面被浏览器顶掉。所以只有用户点「回到浏览器」才上屏
     * （[build] 里 addView），其余时候一律停在停放位。
     *
     * 三种情况分明：
     * - 已经在停放位：什么都不用做（页面照跑）；
     * - 已经在页面上（`parent != null && !docked`）：用户正看着，别把他拽走；
     * - 还没有家（刚建出来 / 被摘下来了）：塞进停放位。
     *
     * 宿主没给停放位（理论上不会）才退回老行为——把页面推上屏，总比截不出图好。
     */
    private fun ensureMounted() {
        val w = web ?: return
        val d = dockHost
        if (d == null) {
            ensureVisible()
            return
        }
        if (w.parent === d) return
        if (w.parent != null && !docked) return
        dock(d)
    }

    /** 主线程取一次页面状态。读不到返回 null（页面没加载完、WebView 没响应）。 */
    private fun probe(root: String = "", inView: Boolean = true): JSONObject? {
        val r = awaitMain(T_JS) { done ->
            evalJs(BrowserKit.stateJs(root, inView)) { v -> done(jsValue(v)) }
        } ?: return null
        return runCatching { JSONObject(r) }.getOrNull()
    }

    private fun evalJs(script: String, done: (String?) -> Unit) {
        val w = web
        if (w == null) {
            done(null)
            return
        }
        runCatching { w.evaluateJavascript(script, done) }.onFailure { done(null) }
    }

    /**
     * evaluateJavascript 的回调值是「JS 返回值的 JSON 序列化」。
     * 脚本返回的是 JSON.stringify(...) 字符串，所以回调给的是**再包一层引号**的字符串，
     * 要先解开这层才拿到真正的 JSON。null / undefined 一律回调成 "null"。
     */
    private fun jsValue(raw: String?): String? {
        if (raw == null || raw == "null" || raw.isEmpty()) return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    /**
     * 把 [block] 丢到主线程跑，自己带超时等结果。
     *
     * block 拿到 done 回调，可以同步也可以异步（loadUrl 就属于后者）。
     * 超时后必须把 loadWaiter 清掉，否则下一次调用会被上一次的迟到回调抢先应答——
     * 表现是「某次超时之后，每次 open 都立刻返回上一页的结果」。
     */
    private fun awaitMain(timeoutMs: Long, block: ((String?) -> Unit) -> Unit): String? {
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<String>(1)
        val posted = main.post {
            try {
                block { v ->
                    out[0] = v
                    latch.countDown()
                }
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        if (!posted) return null
        val got = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!got) {
            main.post { loadWaiter = null }
            return null
        }
        return out[0]
    }

    /** 下载落工作台，不自动打开。 */
    private fun downloadToWorkbench(url: String, mime: String?) {
        if (!url.startsWith("http")) return
        val dir = File(AgentHost.workDir(), "downloads").apply { mkdirs() }
        val safe = url.substringAfterLast('/').substringBefore('?')
            .replace(Regex("[^\\w.\\-]"), "_").ifEmpty { "download" }
        val f = File(dir, safe)
        runCatching {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", Workbench.UA_DESKTOP)
            c.inputStream.use { input -> java.io.FileOutputStream(f).use { input.copyTo(it) } }
        }.onFailure { return }
        // 下载是个结果事件（文件真落地了），状态词说不出来，说一句比让用户自己翻工作台好
        main.post { runCatching { onNote?.invoke("已下载到工作台 downloads/${f.name}") } }
    }
}
