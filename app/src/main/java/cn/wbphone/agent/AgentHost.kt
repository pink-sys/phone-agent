package cn.wbphone.agent

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * App 级宿主：持有登录态、一个对话会话、以及唯一的后台工作线程。
 *
 * 与之前 AgentCore 的位置相同，但职责变了——不再维护到电脑的长连接，
 * 而是管理"手机自己当引擎"所需的那几样东西：令牌、模型客户端、工具、循环。
 */
object AgentHost {

    enum class State { LOGGED_OUT, LOGGING_IN, READY, RUNNING, ERROR }

    interface Listener {
        fun onStateChanged(state: State, detail: String)
        fun onLogAppended(line: String)
    }

    private const val MAX_LOG_LINES = 400

    /**
     * 日志文件的上限。
     *
     * 内存里只留 400 行，落盘多留一些——出问题时要看的是「崩之前那几分钟」，
     * 而崩溃恰恰会把内存里的日志一起带走，所以磁盘这份才是唯一能事后看的。
     */
    private const val MAX_LOG_BYTES = 256 * 1024

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val logLines = ArrayDeque<String>()
    private val logLock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** 每个会话一个运行时：自己的 AgentLoop（历史、取消标志、token 计数）+ 忙标志。 */
    class Runtime internal constructor(val id: String, val loop: AgentLoop) {
        @Volatile internal var busy = false
    }

    private val runtimeLock = Any()
    private val runtimes = LinkedHashMap<String, Runtime>()

    // 缓存池而不是单线程：不同会话的任务互不阻塞，才能「同时进行多对话」。
    private val worker = Executors.newCachedThreadPool { r ->
        Thread(r, "agent-loop").apply { isDaemon = true }
    }

    // 记忆复盘单独一条低优先级线程：它不挡下一轮对话，也不跟任务抢 CPU。
    private val reviewWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "memory-review").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val reviewing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private lateinit var appContext: Context
    private var settings: AgentSettings? = null
    private var toolbox: PhoneToolbox? = null
    private var client: CloudClient? = null
    private lateinit var bench: Workbench

    // ---- 不打扰模式（后台虚拟屏）的执行上下文 ----
    // 前台工具箱是全局单例不动；后台任务另起一个工具箱：设备层换成虚拟屏、
    // 租约走后台槽、审批闸门独立一份。序号表/坐标系/审批授权各自隔离，
    // 前台任务永远不被后台任务清表，反过来也是。
    private var bgToolbox: PhoneToolbox? = null

    // ---- 前台会话的虚拟屏开关（phone_virtual_screen 的记账端） ----
    // 用户明确点名「虚拟屏/不打扰模式」时，模型调工具进来，会话 id 记在这；
    // 之后这个会话的所有 phone_* 都打在后台屏上（设备层与租约槽按它分路）。
    // 只存内存：进程重启或 Shizuku 断了环境本来就复位了，重启后重新点名即可。
    private val virtualSessions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private const val VIRTUAL_ON_NOTE =
        "你已切到后台虚拟屏（720×1600），用户的物理屏幕不再受影响。" +
        "用户多半看不到这块屏：进度和结果要通过回复告诉用户，别假设他能看见。" +
        "此后所有 phone_* 都作用在虚拟屏上，读屏/截图按虚拟屏的尺寸与序号来；" +
        "phone_intent（闹钟/拨号等系统直连）在虚拟屏不可用，报 UNSUPPORTED 就改用读屏点按；" +
        "纯金融类应用会被硬性拒绝（微信/QQ 除外，里面的付款动作由审批闸门拦）。操作照常遵循标准循环。" +
        "任务做完、或用户让你退出时，调 phone_virtual_screen(action=\"off\") 回到物理屏。"

    private const val VIRTUAL_OFF_NOTE =
        "已退回物理屏。之后的 phone_* 恢复作用于用户手里的真实屏幕；" +
        "虚拟屏上的序号和截图全部作废，操作前先重新读屏。"

    private fun virtualFail(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()

    /**
     * 虚拟屏开关的实现端（PhoneToolbox.virtualCtl 转进来）。
     * enable=true 走环境三道闸（Shizuku 连接、授权、无障碍），每闸一句人话——
     * 模型要拿这句话原样转告用户怎么修，报错误码等于让它瞎猜。
     */
    private fun virtualCtl(owner: String, enable: Boolean): String {
        if (!enable) {
            val was = virtualSessions.remove(owner)
            if (was) PhoneLease.releaseBackground(owner)
            // 屏留着不拆：拆了设置页就跳「未启动」（用户以为坏了），下次进来还得重建。
            // 暗态是正常现象（熄屏时系统把屏标 OFF），操作不依赖电源状态。
            log(if (was) "会话退出虚拟屏，回到物理屏（屏保留）" else "退出虚拟屏：该会话本来就不在虚拟屏上")
            return JSONObject()
                .put("ok", true)
                .put("mode", "physical")
                .put("note", if (was) VIRTUAL_OFF_NOTE else "你本来就不在虚拟屏上，无需退出。")
                .toString()
        }
        if (!ShizukuClient.running()) {
            return virtualFail(
                "SHIZUKU_NOT_RUNNING",
                "Shizuku 服务没连上月溯（服务在跑也要重启月溯才能收到 binder）。" +
                    "请用户确认 Shizuku 在运行，然后杀掉月溯重新打开，再试一次",
            )
        }
        if (!ShizukuClient.ready()) {
            return virtualFail(
                "SHIZUKU_NOT_AUTHORIZED",
                "Shizuku 还没授权给月溯。请用户打开月溯的设置页，点「不打扰模式」完成授权",
            )
        }
        if (PhoneAccessibilityService.instance == null) {
            return virtualFail(
                "NO_ACCESSIBILITY",
                "无障碍服务没开启，虚拟屏的读屏用不了。请用户先在系统设置里开启月溯的无障碍服务",
            )
        }
        val created = BackgroundDisplay.ensure(appContext)
        if (!created.optBoolean("ok")) {
            return virtualFail(
                created.optString("code", "CREATE_FAILED"),
                "虚拟屏建不起来：${created.optString("error")}",
            )
        }
        virtualSessions.add(owner)
        log("会话进入虚拟屏：displayId=${BackgroundDisplay.displayId}")
        return JSONObject()
            .put("ok", true)
            .put("mode", "virtual")
            .put("displayId", BackgroundDisplay.displayId)
            .put("note", VIRTUAL_ON_NOTE)
            .toString()
    }

    /** 后台会话 id 前缀：runtime 按它选工具箱（见 [runtime]）。SchedulerService 组会话 id 用。 */
    val BG_PREFIX = "background:"

    /** 派子代理的公共接缝：前台与后台工具箱共用（子代理只读小循环，与显示无关）。 */
    private fun subAgentDelegate(): ((goal: String, focus: String, onProgress: (String) -> Unit, isCancelled: () -> Boolean) -> ToolResult) =
        { goal, focus, onProgress, isCancelled ->
            val c = client
            if (c == null) {
                ToolResult(
                    "{\"ok\":false,\"code\":\"NO_CLIENT\",\"error\":\"模型客户端还没就绪，这次没有派出去\"}"
                )
            } else {
                SubAgent.run(
                    client = c,
                    bench = bench,
                    goal = goal,
                    focus = focus,
                    onProgress = onProgress,
                    parentCancelled = isCancelled,
                )
            }
        }

    /** 后台设备单例（懒建）。BackgroundDevice 本身无状态（displayId 挂在 BackgroundDisplay 上），一份就够。 */
    private var bgDevice: BackgroundDevice? = null

    private fun bgDeviceSingleton(): BackgroundDevice = synchronized(runtimeLock) {
        bgDevice ?: BackgroundDevice(appContext).also { bgDevice = it }
    }

    /** 后台工具箱（懒建）。设备层是 [BackgroundDevice]，租约走后台槽。 */
    private fun backgroundToolbox(): PhoneToolbox = synchronized(runtimeLock) {
        bgToolbox ?: PhoneToolbox(
            deviceProvider = { _ -> bgDeviceSingleton() },
            resolvePackage = ::resolvePackage,
            approval = ApprovalGate(ApprovalUi, ApprovalPolicy(), { log(it) }),
            workbench = bench,
            delegate = subAgentDelegate(),
            backgroundLease = true,
        ).also { bgToolbox = it }
    }

    @Volatile private var state: State = State.LOGGED_OUT
    @Volatile private var detail: String = ""
    @Volatile var accountName: String = ""
        private set

    /** 对话页是否在前台。任务结束后要不要把人拉回来，靠这个判断。 */
    @Volatile private var chatInForeground = false

    private val mainHandler = Handler(Looper.getMainLooper())

    val currentState: State get() = state
    val currentDetail: String get() = detail
    val isRunning: Boolean get() = state == State.RUNNING

    // ------------------------------------------------------------ 生命周期

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        settings = AgentSettings(appContext)
        Auth.init(appContext)

        // 先把上次运行的日志捞回来：崩溃之后那几分钟的记录，只有磁盘上有。
        restoreLog()

        // 首次启动把内置技能种到工作台的 skills/ 里。只种一次，用户删掉的不再长回来。
        val seeded = runCatching { Skill.install(workDir()) }.getOrDefault(0)
        if (seeded > 0) log("已安装 $seeded 个内置技能包（工作台 skills/）")

        // 工作台目录用应用专属外部目录：不需要任何存储权限，
        // 用户用文件管理器也能看到 agent 写了什么，卸载时一起清掉。
        val bench = Workbench(
            workDir(),
            // 用 lambda 而不是取值：设置里开关一拨，下一次请求就生效，不用重启服务。
            // 走成员方法而不是直接读 settings——lateinit var 在 lambda 里拿不到 smart cast。
            shellEnabled = { isShellOn() },
            // PDF 引擎（PdfDocument 是 Android API，只能在真机注入；桌面测试为 null 时 pdf_write 自动摘除）
            docEngine = PdfDoc.Engine,
            // 文本截图引擎（Bitmap/Canvas 同理只能真机注入；null 时 text_shot 自动摘除）
            shotEngine = TextShot,
            // 图表引擎（布局在纯 JVM 的 ChartText，这里只画像素；null 时 chart_write 摘除）
            chartEngine = ChartShot,
            // Python 引擎：proot + Alpine rootfs（so 在 jniLibs，rootfs 首次使用时下载）。
            // 引擎常驻注入（isPyOn 挡住开关），status/下载由引擎自己管。
            pyEngine = PyRuntime(appContext, workDir()),
            pyEnabled = { isPyOn() },
            // MCP 外部工具服务：总开关默认关（配置模型能写、开关只有用户能拨），
            // 每服务启用名单也在设置存储里——模型往 mcp.json 加新服务只是存着，连不上。
            mcpEnabled = { settings?.mcpOn == true },
            mcpAllowed = { name -> settings?.mcpAllowed?.contains(name) == true },
            // 搜索降级链路写进运行日志（「为什么这次全是必应」只能靠这一行回答）
            logger = { log(it) },
            // 两家搜索的 key：用户填的（Vault），填完立刻生效。传 lambda 而不是取值，
            // 否则 Workbench 构造那一刻就定死了——它在 App 生命周期里只建一次。
            tavilyKey = { SearchKeys.get(appContext, SearchKeys.TAVILY) },
            keenableKey = { SearchKeys.get(appContext, SearchKeys.KEENABLE) },
            // 被引用图片扫描：images_clean 删图前先查「还有没有历史/索引指着它」。
            // 会话历史在工作台沙箱外（filesDir/sessions），只有宿主读得到——注入进来。
            imageRefScan = {
                val hits = HashSet<String>()
                fun scan(f: java.io.File) {
                    if (!f.isFile) return
                    runCatching { f.readText() }.getOrNull()?.let { text ->
                        // 「images/img-xxx.jpg」整段路径，或文件名本身（md 里的相对写法）
                        Regex("images/img-[\\w.-]+").findAll(text).forEach { hits.add(it.value) }
                        Regex("img-[\\w.-]+\\.(?:jpg|jpeg|png|webp)").findAll(text)
                            .forEach { hits.add(it.value) }
                    }
                }
                val sessDir = java.io.File(appContext.filesDir, "sessions")
                sessDir.listFiles()?.filter { it.isFile }?.forEach { scan(it) }
                val imgDir = java.io.File(workDir(), "images")
                imgDir.listFiles()?.filter { it.isFile && it.extension == "md" }?.forEach { scan(it) }
                hits
            },
            // 前台浏览器（WebView）。它只在界面上活着：Agent 开页、按编号点填，
            // 用户能随时接管；App 在后台时这些工具一律拒绝，不会偷偷跑。
            browser = BrowserPage,
        )
        this.bench = bench
        // MCP 后台预热：连接放在 app 启动而不是第一条消息，首发不再干等握手
        bench.warmUpMcp()

        toolbox = PhoneToolbox(
            // 设备层按会话分路：进了虚拟屏的会话给后台屏，其余给物理屏。
            deviceProvider = { owner ->
                if (owner in virtualSessions) bgDeviceSingleton()
                else PhoneAccessibilityService.instance
            },
            resolvePackage = ::resolvePackage,
            // 提示词管住大方向，闸门管住那几条不能出错的线。
            // 判定 → 问人 → 记授权，都在 ApprovalGate 里，与 UI 无关。
            approval = ApprovalGate(ApprovalUi, ApprovalPolicy(), { log(it) }),
            workbench = bench,
            // 派子代理：用同一个模型客户端，但走一套全新的、只有只读工具的小循环。
            // 中间过程留在那个循环里，主线只拿到结论——这就是「隔离」的全部含义。
            delegate = subAgentDelegate(),
            // 虚拟屏：用户明确点名才进（规则写在工具描述与提示词里，闸门管不住这个）。
            virtualOwner = { it in virtualSessions },
            virtualCtl = ::virtualCtl,
            // 定时任务：模型自己把「每天 8 点帮我……」变成一条真任务并开启。
            scheduleCtl = ::scheduleCtl,
        )

        this.client = buildClient(selection())

        // 单会话时代的历史迁移成第一个会话，只做一次。
        val legacy = ChatStore.load(appContext)
        if (legacy != null) {
            if (legacy.length() > 0) {
                sessions.save(LEGACY_SESSION, legacy, SessionStore.titleOf(legacy))
                setCurrentSession(LEGACY_SESSION)
            }
            ChatStore.clear(appContext)
        }

        // 每个会话的历史在自己的 Runtime 里，切到谁谁加载——init 不再预装。
        watchForeground()
        setState(if (Auth.isLoggedIn()) State.READY else State.LOGGED_OUT, "")
        if (Auth.isLoggedIn()) worker.execute { loadAccount() }
    }

    /** 追踪对话页是否在前台——只需要这一个事实。 */
    private fun watchForeground() {
        (appContext as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (activity is MainActivity) chatInForeground = true
                }

                override fun onActivityStopped(activity: Activity) {
                    if (activity is MainActivity) chatInForeground = false
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        )
    }

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
        l.onStateChanged(state, detail)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun snapshotLog(): String = synchronized(logLock) { logLines.joinToString("\n") }

    fun clearLog() {
        synchronized(logLock) { logLines.clear() }
    }

    // ------------------------------------------------------------ 登录

    /**
     * 走完整的登录流程。必须在后台线程调用。
     * @param openUrl 由 UI 提供：把 authUrl 打开（WebView 或系统浏览器）
     */
    fun login(openUrl: (String) -> Unit, onDone: (Boolean, String) -> Unit) {
        setState(State.LOGGING_IN, "申请登录会话…")
        log("申请登录会话")
        try {
            val data = Auth.requestAuthState()
            val authUrl = data.optString("authUrl")
            val stateToken = data.optString("state")
            if (authUrl.isEmpty() || stateToken.isEmpty()) {
                throw IllegalStateException("登录会话缺少 authUrl 或 state")
            }
            log("登录链接已生成，等待授权")
            openUrl(authUrl)

            setState(State.LOGGING_IN, "等待你在页面上完成登录…")
            val creds = Auth.pollToken(stateToken) { tick ->
                if (tick % 5 == 0) setState(State.LOGGING_IN, "等待授权（已等 ${tick}秒）")
            }
            Auth.save(creds)
            log("登录成功，令牌 ${creds.accessToken.length} 字符")
            loadAccount()
            setState(State.READY, "已登录")
            onDone(true, "登录成功")
        } catch (e: Exception) {
            log("登录失败：${e.message}")
            setState(if (Auth.isLoggedIn()) State.READY else State.LOGGED_OUT, e.message ?: "登录失败")
            onDone(false, e.message ?: "登录失败")
        }
    }

    fun logout() {
        Auth.clear()
        synchronized(runtimeLock) { runtimes.clear() }
        ChatStore.clear(appContext)
        accountName = ""
        setState(State.LOGGED_OUT, "已退出登录")
        log("已退出登录，令牌已删除")
    }

    private fun loadAccount() {
        val token = Auth.accessToken() ?: return
        val account = Auth.account(token) ?: return
        val name = account.optString("nickName")
            .ifEmpty { account.optString("nickname") }
            .ifEmpty { account.optString("name") }
        if (name.isNotEmpty()) {
            accountName = name
            for (l in listeners) l.onStateChanged(state, detail)
        }
    }

    // ------------------------------------------------------------ 对话

    /** 取（或建）一个会话的运行时。建的时候把落盘的历史装回去。 */
    private fun runtime(id: String): Runtime = synchronized(runtimeLock) {
        runtimes[id]?.let { return it }
        // 后台会话（不打扰模式）用后台工具箱：虚拟屏设备层 + 后台租约槽，
        // 前台 toolbox 一根手指都不碰——两边才可能真的并行。
        val box = if (id.startsWith(BG_PREFIX)) backgroundToolbox() else toolbox!!
        val l = AgentLoop(client!!, box, Config.MAX_TURNS, memory = { topic ->
            // 每次请求现取：这一轮记下的偏好，下一轮就能用上。开关一关立即失效。
            // topic 是本轮用户说的最近几句话，记忆按它挑相关性，不再无脑取最近 20 条。
            if (settings?.memoryOn == true) Memory.digest(workDir(), topic) else ""
        }, skills = {
            // 只注入清单。正文由模型自己 skill_load，按需付费。
            if (settings?.skillsOn == true) {
                Skill.index(workDir(), settings?.disabledSkills ?: emptySet())
            } else ""
        }, tone = {
            // 人情味开关：开着就带语气段，关了整段不出现（不是留个「语气：正常」占位）。
            // 每次请求现取——设置里一拨，下一条消息就生效，不用重建会话。
            if (settings?.emotionOn == true) PhonePrompt.WARM_TONE else ""
        }, owner = id, saveNote = { name, text ->
            // 图说全文落盘：消息里只挂前几百字，压缩后靠这个路径 fs_read 拿回细节。
            // 写失败不抛——落不了盘只是少一份备份，图说本身还挂在消息里。
            runCatching {
                val dir = java.io.File(workDir(), "images").apply { mkdirs() }
                java.io.File(dir, name).writeText(text)
                "images/" + name
            }.getOrNull()
        }, saveBinary = { name, bytes ->
            // 原图落盘（2026-11-24 改版）：用户发的图 base64 当场解出来写进工作台
            // images/。以前只落描述文字不落原图，模型要改图时手里没有原图——
            // 原图是资产，存文件就行，零模型成本。
            runCatching {
                val dir = java.io.File(workDir(), "images").apply { mkdirs() }
                // webp 进门就转 jpg：三处消费端（image_view、pptx_write、docx_write）
                // 全只认 PNG/JPEG，webp 存得进来用不出去。
                // （纠正：pptx/docx 的 imageSize 按字节头认，RIFF 直接 IMG_FORMAT 拒掉，
                // 不会误判成 png——消费端是干净拒绝，问题只是「用不出去」。）
                // Android 自带 webp 解码：动态 webp 能解出第一帧（转出来是静态图，
                // 可接受）；带透明通道的先垫白底再压——JPEG 没有透明，直接压会把
                // 透明区域变黑底，logo/贴纸类图很难看。解不出（损坏文件）才原样存。
                var stored: String? = null
                if (name.endsWith(".webp")) {
                    val decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) {
                        val jpgName = name.removeSuffix(".webp") + ".jpg"
                        val bmp = if (decoded.hasAlpha()) {
                            val flat = android.graphics.Bitmap.createBitmap(
                                decoded.width, decoded.height, android.graphics.Bitmap.Config.ARGB_8888)
                            flat.eraseColor(0xFFFFFFFF.toInt())
                            val cv = android.graphics.Canvas(flat)
                            cv.drawBitmap(decoded, 0f, 0f, null)
                            decoded.recycle()
                            flat
                        } else decoded
                        java.io.File(dir, jpgName).outputStream().use { out ->
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        bmp.recycle()
                        stored = "images/" + jpgName
                    }
                }
                if (stored == null) {
                    java.io.File(dir, name).writeBytes(bytes)
                    stored = "images/" + name
                }
                stored
            }.getOrNull()
        }, debugLog = { log(it) }, remember = { entry ->
            // 「记住…」的确定性写入：模型漏调 memory_save 时也不丢（append 自己去重）。
            if (settings?.memoryOn == true) runCatching { Memory.append(workDir(), entry) }
        })
        runCatching { sessions.load(id) }?.getOrNull()?.let { saved ->
            if (saved.length() > 0) l.restoreHistory(saved)
        }
        val rt = Runtime(id, l)
        runtimes[id] = rt
        rt
    }

    private fun currentRuntime(): Runtime = runtime(ensureSessionId())

    /** 某个会话是否有任务在跑。 */
    fun isBusy(id: String?): Boolean =
        id != null && synchronized(runtimeLock) { runtimes[id]?.busy == true }

    /** 正在跑任务的会话 id 集合（抽屉里标「● 任务进行中」用）。 */
    fun runningSessionIds(): Set<String> = synchronized(runtimeLock) {
        runtimes.filterValues { it.busy }.keys.toSet()
    }

    /**
     * 跑一个任务。阻塞，内部自己切线程；不同会话可以同时各跑各的。
     *
     * [displayText] 是界面上那条用户气泡的原文；带文件附件时 [text] 是含文件正文的
     * payload（给模型的），流水账里记 payload 会把整份文件画成用户的话——
     * 恢复会话、导出流水账都按 displayText 来。
     * [photoFiles] 是这次附带照片落盘后的文件名（filesDir/photos/ 下），流水账按名回显。
     */
    fun ask(
        text: String,
        listener: AgentLoop.Listener,
        images: List<String>? = null,
        displayText: String? = null,
        photoFiles: List<String> = emptyList(),
    ) {
        val rt = currentRuntime()
        if (rt.busy) {
            listener.onError("这个会话还有任务在跑，先等它结束、点停止，或者开个新会话并行")
            return
        }
        if (!Auth.isLoggedIn()) {
            listener.onError("还没登录，先点「登录 WorkBuddy」")
            return
        }
        rt.busy = true
        // 悬浮状态窗：切到别的应用也能看到它在干什么（没授权/关了开关就空转）
        FloatStatus.taskStart(appContext, rt.id)
        setState(State.RUNNING, "执行中")
        // 流水账先记下用户说了什么：模型上下文怎么压缩、截断，这里都是完整原文
        Transcript.append(appContext, rt.id, TranscriptText.user(displayText ?: text, !images.isNullOrEmpty(), photoFiles))
        // 任务临开始前再看一眼：上一句话之后可能刚被系统摘掉开关。
        A11yKeeper.check(appContext, force = true)
        worker.execute {
            try {
                rt.loop.run(text, inner(rt, listener), images)
            } catch (e: Exception) {
                listener.onError(e.message ?: "运行失败")
            } finally {
                rt.busy = false
                // 交还手机：不管跑完、出错还是被停，都得放——否则别的会话再也碰不了屏幕，
                // 而用户看到的只是「另一个会话在操作手机」，永远等不到。
                PhoneLease.release(rt.id)
                FloatStatus.taskEnd(appContext, rt.id)
                // 不管是跑完、出错还是中途停了，历史都落一次盘。
                // 注意落的是**这个会话**的盘——跑的时候用户可能已经切去别的会话了。
                try {
                    saveSession(rt.id)
                } catch (e: Exception) {
                    log("保存会话失败：${e.message}")
                }
                synchronized(runtimeLock) {
                    if (runtimes.values.none { it.busy }) {
                        setState(if (Auth.isLoggedIn()) State.READY else State.LOGGED_OUT, "")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 定时任务

    /**
     * 跑一个定时任务：固定会话 id（scheduled:<taskId>），不绑「当前会话」。
     *
     * 与 [ask] 的区别：没有 UI 回调（结果写进会话落盘 + 通知）；
     * 无人值守的审批档由 SchedulerService 在调用前换好（见 [applyScheduledPolicy]）。
     * [done] 在任务线程上回调一次，带最终状态与一句话摘要。
     *
     * [lockedMode]：锁屏后台模式。开跑那一刻屏幕不能用，整个任务按「只做后台」走——
     * 工具层拒绝一切 phone_*（见 [PhoneToolbox.setLockedMode]）、提示词里说明情况、
     * 模型只拿脚本/联网/文件把能做的做完。判定口径在
     * [SchedulePolicy.backgroundMode]，与调度侧的 WakeLock 用同一份。
     */
    fun askScheduled(
        sessionId: String,
        text: String,
        lockedMode: Boolean = false,
        done: (ok: Boolean, summary: String) -> Unit,
    ) {
        if (!Auth.isLoggedIn()) {
            // 提前 return 时 worker 线程根本不会启动，它的 finally 也就放不了租约；
            // 调用方（SchedulerService）已经把 handedOff 置 true、跳过自己的清理，
            // 这行不放就是一把卡到进程重启的死租约（PhoneLease 没有超时）。
            PhoneLease.release(sessionId)
            done(false, "还没登录，定时任务没法跑")
            return
        }
        val rt = runtime(sessionId)
        if (rt.busy) {
            PhoneLease.release(sessionId)
            done(false, "上一轮定时任务还没跑完，这次跳过")
            return
        }
        rt.busy = true
        FloatStatus.taskStart(appContext, rt.id)
        setState(State.RUNNING, "定时任务执行中")
        Transcript.append(appContext, rt.id, TranscriptText.user(text, false, emptyList()))
        A11yKeeper.check(appContext, force = true)
        // 按会话登记：工具箱是全局单例，同一时刻可能还有别的会话在跑（用户在聊天）。
        // 用会话 id 而不是全局开关，才不会把别人会话的屏幕工具一起锁死。
        toolbox?.setLockedMode(rt.id, lockedMode)
        worker.execute {
            var ok = false
            var summary = ""
            try {
                rt.loop.run(text, inner(rt, object : AgentLoop.Listener {
                    // 定时任务没有界面：抽象成员全空实现，结果只经 inner 落流水账/会话/通知
                    override fun onText(delta: String) {}
                    override fun onToolStart(name: String, args: JSONObject) {}
                    override fun onToolEnd(name: String, args: JSONObject, result: String, ok: Boolean) {}
                    override fun onTurnEnd(turn: Int) {}

                    override fun onFinished(finalText: String, turns: Int, toolCalls: Int) {
                        ok = true
                        summary = finalText
                    }

                    override fun onError(message: String) {
                        summary = message
                    }
                }, alwaysNotify = true), null, lockedMode = lockedMode)
            } catch (e: Exception) {
                summary = e.message ?: "运行失败"
            } finally {
                rt.busy = false
                // 先撤锁屏闸：会话可能马上被用户打开接着聊，那时屏幕工具必须立刻可用
                toolbox?.setLockedMode(rt.id, false)
                FloatStatus.taskEnd(appContext, rt.id)
                try {
                    saveSession(rt.id)
                } catch (e: Exception) {
                    log("保存定时任务会话失败：${e.message}")
                }
                // 顺序有讲究（外部复盘修正）：先还策略、后放租约。倒过来会在
                // 「租约已空、闸门还是无人值守档」的窗口里放进下一个任务换档，
                // 前一个的 restore 会把后一个的档位打回去。
                // done 回调里跑的是落记录+通知——它抛错不能连锁跳过放租约（N3）：
                // try/finally 兜底，租约和状态无条件收尾
                try {
                    done(ok, summary)
                } catch (e: Exception) {
                    log("定时任务收尾回调出错：${e.message}")
                } finally {
                    PhoneLease.release(rt.id)
                    synchronized(runtimeLock) {
                        if (runtimes.values.none { it.busy }) {
                            setState(if (Auth.isLoggedIn()) State.READY else State.LOGGED_OUT, "")
                        }
                    }
                }
            }
        }
    }

    /**
     * 定时任务工具的实现端（schedule_task）：真正读写任务库、挂/撤闹钟的地方。
     *
     * 分工：解析与措辞在 [ScheduleTool]（纯 JVM，能被桌面 harness 整段验），
     * 这里只做三件需要 Context 的事——读库、写库、让 TaskScheduler 重排下一次。
     *
     * 一个刻意的拒绝：**定时任务自己在跑的时候不能再建任务**。每天 8 点的任务每次
     * 跑都新建一个，一周就七个，而每一个都会继续复制——比失控的脚本更糟，因为它不会停。
     * 要改周期就让用户说，或者去设置页改。
     */
    private fun scheduleCtl(owner: String, args: JSONObject): String {
        val action = args.optString("action").trim().lowercase()
        val now = System.currentTimeMillis()
        return try {
            val store = TaskScheduler.store(appContext)
            when (action) {
                "create" -> {
                    if (owner.startsWith(SCHEDULED_ID_PREFIX)) {
                        return ScheduleTool.err(
                            "SCHEDULE_IN_TASK",
                            "现在是在跑定时任务，不能再建新任务（会成倍复制）。" +
                                "要改周期就告诉用户你希望的时间，让他在设置里改"
                        )
                    }
                    when (val p = ScheduleTool.plan(args, now)) {
                        is ScheduleTool.Plan.Bad -> ScheduleTool.err("BAD_ARGS", p.message)
                        is ScheduleTool.Plan.Ok -> {
                            // 全权委托不能从对话里建。一条「以后不用问我」的任务一旦建成，
                            // 之后每次到点都是免检执行；而被注入的网页只要能让模型说这句话，
                            // 就等于拿到了一张长期通行证。这一步的确认必须由用户自己在设置页点。
                            if (p.task.authTier == AuthTier.FULL_DELEGATE) {
                                return ScheduleTool.err(
                                    "NEED_USER_CONFIRM",
                                    "全权委托档只能由用户在设置页里勾选，对话里建不了。" +
                                        "先用 tier=pause 建好，再让用户进去把授权档改成全权——" +
                                        "那个确认得他本人点，你不能替他点"
                                )
                            }
                            // 同文同时辰已经有了就别再建一个：模型重试一次就多一条，
                            // 一周下来列表里七条一模一样的任务，到点七次并发跑。
                            val same = ScheduleTool.duplicateOf(store.all(), p.task)
                            if (same != null) {
                                return ScheduleTool.err(
                                    "DUPLICATE",
                                    "已经有同样的任务了：「${same.name}」（${same.scheduleLabel()}，" +
                                        "id ${same.id}）。不用重复建——要改内容就 cancel 掉这条再建新的，" +
                                        "改时间可以用 enable/disable"
                                )
                            }
                            TaskScheduler.save(appContext, p.task)
                            log("定时任务已建：${p.task.name}（${p.task.scheduleLabel()}）")
                            ScheduleTool.created(p.task, now, p.note)
                        }
                    }
                }

                "list" -> {
                    // 按下次运行时间排：模型和用户关心的都是「最近哪个先跑」
                    val ordered = store.all().sortedBy {
                        if (it.nextRunAt > 0) it.nextRunAt else Long.MAX_VALUE
                    }
                    ScheduleTool.listText(ordered, now)
                }

                "cancel", "delete", "remove" -> when (val f = ScheduleTool.resolve(store.all(), target(args))) {
                    is ScheduleTool.Found.None -> ScheduleTool.err("NOT_FOUND", f.message)
                    is ScheduleTool.Found.Many -> ScheduleTool.ambiguous(f.candidates)
                    is ScheduleTool.Found.One -> {
                        TaskScheduler.delete(appContext, f.task.id)
                        log("定时任务已删：${f.task.name}")
                        ScheduleTool.deleted(f.task)
                    }
                }

                "enable", "disable" -> when (val f = ScheduleTool.resolve(store.all(), target(args))) {
                    is ScheduleTool.Found.None -> ScheduleTool.err("NOT_FOUND", f.message)
                    is ScheduleTool.Found.Many -> ScheduleTool.ambiguous(f.candidates)
                    is ScheduleTool.Found.One -> {
                        val on = action == "enable"
                        val updated = f.task.copy(enabled = on)
                        // 走 save 而不是 upsert：开关一拨就得重排闹钟，否则「启用了但不跑」
                        TaskScheduler.save(appContext, updated)
                        ScheduleTool.changed(updated, now, on)
                    }
                }

                else -> ScheduleTool.err(
                    "BAD_ARGS",
                    "action 只认 create / list / cancel / enable / disable"
                )
            }
        } catch (e: Exception) {
            log("定时任务工具出错：${e.message}")
            ScheduleTool.err("SCHEDULE_FAILED", "定时任务没操作成：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 找任务用的键：优先 id，退而用名字（模型有时只记得名字）。 */
    private fun target(args: JSONObject): String =
        args.optString("id").trim().ifEmpty { args.optString("name").trim() }

    /**
     * 定时任务跑之前把闸门换成无人值守档，跑完调 [restoreApprovalPolicy] 换回来。
     * 闸门是全局一份，一次只应有一个定时任务在改它——SchedulerService 排队且
     * 等收尾（latch），执行窗口不重叠，换档不会互相打回。
     */
    fun applyScheduledPolicy(tier: AuthTier, onAwait: ((ApprovalRequest) -> Unit)?) {
        val gate = toolbox?.approvalGate() ?: return
        gate.policy = when (tier) {
            AuthTier.READ_ONLY -> ApprovalPolicy(autoDenyBlocked = true)
            AuthTier.FULL_DELEGATE -> ApprovalPolicy(autoApproveBlocked = true)
            // 2 小时：半夜挂起的审批卡等人解锁后照样能点。曾定 12 小时——挂起期间
            // 租约一直占着，你自己的交互任务会被 PHONE_BUSY 挡一宿（外部复盘修正）
            AuthTier.ALLOWLIST, AuthTier.PAUSE_BEFORE_SIDE_EFFECT ->
                ApprovalPolicy(timeoutSeconds = 2 * 3600)
        }
        gate.onAwait = onAwait
    }

    fun restoreApprovalPolicy() {
        toolbox?.approvalGate()?.let {
            it.policy = ApprovalPolicy()
            it.onAwait = null
        }
    }

    /** 包一层，把 onFinished/onError 也同步到宿主状态上；带会话身份（token 用量是按会话算的）。
     *  [alwaysNotify]：定时任务专用——界面拉不起人也不在手机旁，结果一律走通知。 */
    private fun inner(rt: Runtime, t: AgentLoop.Listener, alwaysNotify: Boolean = false) = object : AgentLoop.Listener {

        override fun onText(delta: String) {
            // 模型在吐字 = 在回答。悬浮窗只认状态不认内容，同一句话不会重复刷。
            FloatStatus.status(appContext, "正在回复…")
            t.onText(delta)
        }

        // 思考增量也必须转发。接口里它是带默认空实现的——漏了这一行不会编译报错，
        // 只会安静地把思考流吞掉，界面表现就是「怎么一直看不到思考」。
        override fun onThinking(delta: String) {
            FloatStatus.status(appContext, "正在思考…")
            t.onThinking(delta)
        }
        override fun onToolStart(name: String, args: JSONObject) {
            log("→ $name ${args.toString().take(120)}")
            FloatStatus.status(appContext, FloatStatus.toolStatus(name))
            t.onToolStart(name, args)
        }

        /**
         * 子代理的进度也要进悬浮窗：那是最可能被用户看见的地方（他多半已经切走了）。
         * 不转发的话，悬浮窗在十几轮里一直挂着「正在派子代理查…」，看着像死了。
         */
        override fun onSubProgress(note: String) {
            FloatStatus.status(appContext, note)
            t.onSubProgress(note)
        }

        override fun onToolEnd(name: String, args: JSONObject, result: String, ok: Boolean) {
            log("← $name ${if (ok) "完成" else "失败"} ${result.length}字")
            // 流水账：压缩和截断动不到这里，事后想查「它当时点了哪儿、结果如何」全靠这份。
            // args 随调用带来——并行执行时 start/end 会交错，不能靠「最后一次 start」猜归属。
            Transcript.append(
                appContext, rt.id,
                TranscriptText.tool(name, args.toString(), ok, result)
            )
            t.onToolEnd(name, args, result, ok)
        }

        override fun onImage(dataUrl: String) {
            // 截图图片直接进对话流，不经过悬浮窗
            t.onImage(dataUrl)
        }

        /** 网络层退避重发。流水账记一笔，事后能对上「这段时间为什么是空白的」。 */
        override fun onRetry(why: String) {
            log("网络重试：$why")
            Transcript.append(appContext, rt.id, TranscriptText.retry(why))
            t.onRetry(why)
        }

        /** 这一轮作废重来：已显示的半截要撤掉。 */
        override fun onRestart() {
            log("回复中断，已撤掉半截内容重发")
            t.onRestart()
        }

        override fun onExtras(chars: Int, preview: String) {
            // 背景资料（记忆/技能索引）变了：记一笔原文摘要。
            // 「问主题四却答主题三」这种问题，只有这条能证明当时到底被喂了什么。
            if (chars == 0) {
                log("背景资料已清空（记忆/技能都不再注入）")
            } else {
                log("随请求附带背景资料 $chars 字：${preview.take(120)}")
            }
            Transcript.append(appContext, rt.id, TranscriptText.extras(chars, preview))
            t.onExtras(chars, preview)
        }

        override fun onArtifact(path: String) {
            // 产物卡（fs_write / pdf_write / pptx_write 的产出）。
            // 这层包装的每个回调都必须转发——接口里带默认空实现的尤其危险：
            // 忘了转发不报错，只是 UI 上永远收不到（产物卡不弹就是吃过这个亏）。
            t.onArtifact(path)
        }

        override fun onOpenHtml(path: String) {
            // html_preview 的全屏渲染：同样必须转发，默认空实现漏了不报错
            t.onOpenHtml(path)
        }

        override fun onTurnTiming(turn: CloudClient.Turn) {
            // 耗时拆解进流水账，同时在诊断日志里留一行——用户说「感觉没变快」时，
            // 这里能直接看出是网络、预填充还是模型在思考。
            val u = turn.usage
            Transcript.append(
                appContext,
                rt.id,
                TranscriptText.turn(
                    headerMs = turn.headerMs,
                    firstTokenMs = turn.firstTokenMs,
                    totalMs = turn.totalMs,
                    inChars = turn.inputChars,
                    inTokens = u?.optInt("prompt_tokens", 0) ?: 0,
                    outTokens = u?.optInt("completion_tokens", 0) ?: 0,
                    toolCalls = turn.toolCalls.size,
                    model = turn.model,
                    reasoningChars = turn.reasoningChars,
                    reasoningFirstMs = turn.reasoningFirstMs,
                    connectMs = turn.connectMs,
                    cacheHit = turn.cacheHitTokens,
                    cacheMiss = turn.cacheMissTokens,
                    effort = turn.reasoningEffort ?: "",
                    usageRaw = u?.toString() ?: "",
                )
            )
            log(
                "本轮 %.1fs（连接 %.1fs，首包 %.1fs，首字 %.1fs，输入 %d / 输出 %d tokens%s%s%s）".format(
                    turn.totalMs / 1000.0,
                    turn.connectMs / 1000.0,
                    turn.headerMs / 1000.0,
                    turn.firstTokenMs / 1000.0,
                    u?.optInt("prompt_tokens", 0) ?: 0,
                    u?.optInt("completion_tokens", 0) ?: 0,
                    // 缓存命中是「输入里有多少不用重新算」。没报就写「未知」，
                    // 别写成 0%——那会把「上游没说」误读成「一点没命中」。
                    when {
                        turn.cacheHitTokens < 0 -> "，缓存未知"
                        else -> "，缓存 %d/%d（%d%%）".format(
                            turn.cacheHitTokens,
                            turn.cacheHitTokens + turn.cacheMissTokens.coerceAtLeast(0),
                            if (turn.cacheHitTokens + turn.cacheMissTokens > 0)
                                turn.cacheHitTokens * 100 / (turn.cacheHitTokens + turn.cacheMissTokens) else 0,
                        )
                    },
                    if (turn.reasoningChars > 0) "，思考 ${turn.reasoningChars} 字" else "",
                    if (turn.reasoningEffort != null) "，深度 ${Think.labelOfEffort(turn.reasoningEffort)}" else "",
                )
            )
        }

        override fun onTurnEnd(turn: Int) {
            // 一轮做完，下一轮又是模型在想——别让悬浮窗停在「正在点按…」
            FloatStatus.status(appContext, "正在思考…")
            t.onTurnEnd(turn)
        }

        override fun onCompact(removed: Int, kept: Int) {
            log("上下文已压缩：折叠 $removed 条旧消息，保留最近 $kept 条")
            // 压缩也记一笔流水账：模型忘了的不代表查不到。
            Transcript.append(appContext, rt.id, TranscriptText.compact(removed, kept, ""))
            t.onCompact(removed, kept)
        }

        override fun onFinished(finalText: String, turns: Int, toolCalls: Int) {
            val used = "，token 输入 ${rt.loop.promptTokens} / 输出 ${rt.loop.completionTokens}"
            log("任务结束：$turns 轮、$toolCalls 次工具调用$used")
            Transcript.append(appContext, rt.id, TranscriptText.assistant(finalText))
            t.onFinished(finalText, turns, toolCalls)
            if (alwaysNotify) {
                KeepAliveService.taskDone(appContext, finalText.ifEmpty { "定时任务跑完了，回来看看结果" })
            } else {
                returnToUi(finalText)
            }
        }

        override fun onError(message: String) {
            log("出错：$message")
            Transcript.append(appContext, rt.id, TranscriptText.error(message))
            t.onError(message)
            if (alwaysNotify) {
                KeepAliveService.taskDone(appContext, "定时任务出错了：$message")
            } else {
                returnToUi("任务出错了，回来看看")
            }
        }
    }

    /**
     * 任务结束后把对话页拉回前台。你从微信里交代的事，做完应该叫你回来看，而不是等你想起。
     *
     * Android 10+ 限制后台启动界面：尝试启动不保证成功（vivo 需要在应用信息里
     * 允许「后台弹出界面」）。失败不会抛异常，所以 1.2 秒后还在后台就补一条通知，
     * 点通知也能回来——两条路，至少通一条。
     */
    private fun returnToUi(summary: String) {
        if (settings?.autoReturn != true) return
        if (chatInForeground) return
        mainHandler.post {
            runCatching {
                appContext.startActivity(
                    Intent(appContext, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
            mainHandler.postDelayed({
                if (!chatInForeground) {
                    KeepAliveService.taskDone(appContext, summary.ifEmpty { "任务完成了" })
                }
            }, 1200)
        }
    }

    fun stop() {
        currentRuntime().loop.cancel()
        // 光置 cancel 标志不够：后台线程此刻可能正阻塞在「等你确认」上，
        // 不把那个等待叫醒，停止按钮要等到超时才生效。
        ApprovalUi.cancelPending()
    }

    // ------------------------------------------------------------ 会话

    private const val KEY_CURRENT_SESSION = "current_session"

    /** 单会话时代迁移过来的那份历史，固定 id，顶在最前面。 */
    private const val LEGACY_SESSION = "legacy"

    /** 定时任务会话 id 的前缀（[SchedulerService] 拼 `scheduled:<taskId>`）。 */
    private const val SCHEDULED_ID_PREFIX = "scheduled:"

    /** 任务里真正落盘用。null（还没初始化）时静默跳过。 */
    private val sessions by lazy {
        SessionStore(File(appContext.filesDir, "sessions")).also { it.logger = { msg -> log(msg) } }
    }

    /** 当前会话 id；null 表示还没有任何会话（比如刚清空）。 */
    fun currentSessionId(): String? =
        appContext.getSharedPreferences("agent", Context.MODE_PRIVATE)
            .getString(KEY_CURRENT_SESSION, null)

    private fun setCurrentSession(id: String?) {
        appContext.getSharedPreferences("agent", Context.MODE_PRIVATE)
            .edit().putString(KEY_CURRENT_SESSION, id).apply()
    }

    /**
     * 保证发请求时一定有会话 id。
     * 删掉当前会话后直接发消息（不点新会话）就是这种状态——没有它，这一轮会被静默丢弃。
     */
    fun ensureSessionId(): String {
        currentSessionId()?.let { return it }
        val id = "s" + System.currentTimeMillis().toString(36)
        setCurrentSession(id)
        return id
    }

    /**
     * 把当前会话的历史落盘。这是「会话边界」（切会话 / 开新会话 / App 进后台），
     * 顺便尝试一次记忆复盘——只在这里做，避免每轮对话都多一次模型调用。
     */
    fun saveCurrentSession() {
        val id = currentSessionId() ?: return
        saveSession(id)
        maybeReviewMemory(id)
    }

    /** 把指定会话的运行时历史落盘。会话没跑过（无运行时）就跳过——盘上已有落好的。 */
    fun saveSession(id: String) {
        val rt = synchronized(runtimeLock) { runtimes[id] } ?: return
        runCatching { sessions.save(id, rt.loop.exportHistory()) }
            .onFailure { log("保存会话失败：${it.message}") }
        // 用户已经切走的后台会话跑完了：这时复盘不会打扰他，也不会跟当前对话抢模型。
        if (id != currentSessionId()) maybeReviewMemory(id)
    }

    /**
     * 会话结束复盘：模型读最近对话，挑 1–5 条带标签的记忆写进 memory.md。
     *
     * 三道闸：会话不在跑、新增消息够 4 条、距上次复盘 ≥30 分钟。失败静默跳过，
     * 状态照样记时间——否则每次落盘都会重试一遍失败请求。
     */
    private fun maybeReviewMemory(id: String) {
        if (!::appContext.isInitialized) return
        if (settings?.memoryOn != true) return
        val c = client ?: return
        if (id.startsWith(BG_PREFIX) || id.startsWith("scheduled:")) return
        val rt = synchronized(runtimeLock) { runtimes[id] } ?: return
        if (rt.busy) return
        val history = rt.loop.exportHistory()
        val file = File(appContext.filesDir, "memory-review.json")
        val states = MemoryReview.load(file)
        val now = System.currentTimeMillis()
        if (!MemoryReview.shouldReview(states[id], history.length(), now)) return
        if (!reviewing.add(id)) return
        val prev = states[id]
        reviewWorker.execute {
            var done = false
            try {
                MemoryReview.review(c, workDir(), history, now) { log(it) }
                done = true
                if (Memory.needsReview(workDir())) {
                    log("长期记忆已有 ${Memory.REVIEW_AT}+ 条，建议在设置页的长期记忆里过一遍")
                }
            } catch (e: Exception) {
                log("记忆复盘异常，跳过：${e.message}")
            } finally {
                val latest = MemoryReview.load(file)
                latest[id] = MemoryReview.State(
                    if (done) history.length() else (prev?.count ?: 0),
                    System.currentTimeMillis(),
                )
                MemoryReview.save(file, latest)
                reviewing.remove(id)
            }
        }
    }

    /**
     * 开新会话：当前会话先落盘，然后换一个空 id。
     * 返回新 id，调用方负责清空界面。
     *
     * 当前会话就算在跑也允许开新——任务在自己的 Runtime 里继续，
     * 这正是「同时进行多对话」：旧的跑完落盘，新的直接开聊。
     */
    fun newSession(): String {
        saveCurrentSession()
        val id = "s" + System.currentTimeMillis().toString(36)
        setCurrentSession(id)
        log("已开启新会话")
        return id
    }

    /**
     * 切换会话：保存当前，返回目标会话落盘的历史（调用方拿去重建界面）。
     * 目标读不出来就当空会话，不崩。目标在跑也没关系——它的 Runtime 还在，
     * 切回去后事件会继续流到界面上。
     */
    fun switchSession(id: String): JSONArray? {
        if (id != currentSessionId()) saveCurrentSession()
        setCurrentSession(id)
        return sessions.load(id)
    }

    /**
     * 某个会话的流水账，渲染成人能读的文本。
     *
     * 这份东西是「模型上下文被压缩掉了、但事情确实发生过」的唯一证据：
     * 用户原话、每次工具调用的参数与结果、每轮耗时拆解、压缩与重试。
     * 之前只有 adb pull 能看，等于没有——现在从会话列表长按就能取。
     */
    fun transcriptText(id: String): String =
        runCatching { TranscriptText.render(Transcript.read(appContext, id)) }.getOrDefault("")

    /**
     * 把流水账导出成工作台里的 Markdown，返回文件名；失败返回 null。
     *
     * 为什么不直接复制到剪贴板就够了：一段几十 KB 的记录粘到微信里根本没法读，
     * 存成文件才能整份发出来（也是排查问题时最有用的东西）。
     */
    fun exportTranscript(id: String): String? {
        val text = transcriptText(id)
        if (text.isBlank()) return null
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA)
            .format(java.util.Date())
        val name = "流水账-$stamp.md"
        return runCatching {
            val f = java.io.File(workDir(), name)
            f.writeText(text, Charsets.UTF_8)
            name
        }.getOrNull()
    }

    /** 删会话。正在跑任务的会话不能删（任务还在往里写），删了返回 false。 */
    fun deleteSession(id: String): Boolean {
        if (isBusy(id)) {
            log("会话 $id 有任务在跑，不能删")
            return false
        }
        sessions.delete(id)
        Transcript.delete(appContext, id)
        // 随会话落盘的照片一起清（文件名以会话 id 开头，见 MainActivity.savePhotoFiles）
        runCatching {
            val photos = File(appContext.filesDir, "photos")
            photos.listFiles()?.forEach { f ->
                if (f.name.startsWith("$id-")) f.delete()
            }
        }
        synchronized(runtimeLock) { runtimes.remove(id) }
        if (id == currentSessionId()) setCurrentSession(null)
        log("已删除会话 $id")
        return true
    }

    /**
     * 从某条回答分叉：把历史 [0..index] 复制进一个新会话，原会话一字不动。
     *
     * index 是界面记下的「这条回答是历史的第几条」。界面重建过、或历史被压缩过，
     * 下标可能对不上——这时按正文内容从尾部找同一条回答（同一段话重复出现的
     * 概率低到可以接受）。找不到就不分叉，绝不乱切一刀。
     */
    fun forkFrom(index: Int, answer: String? = null, title: String? = null): String? {
        val hist = currentHistory() ?: return null
        var at = index
        val ok = at in 0 until hist.length() &&
            hist.optJSONObject(at)?.optString("role") == "assistant" &&
            (answer.isNullOrBlank() ||
                hist.optJSONObject(at)?.optString("content")?.trim() == answer.trim())
        if (!ok) at = if (answer.isNullOrBlank()) -1 else findAnswer(hist, answer)
        if (at < 0) return null

        // 前缀可能停在某个工具调用之后，但一定停在一条完整的 assistant 消息上：
        // tool 消息永远紧跟它的 assistant，不会出现半截配对。
        val prefix = SessionStore.prefixUpTo(hist, at) ?: return null
        if (prefix.length() == 0) return null

        saveCurrentSession()
        val id = "s" + System.currentTimeMillis().toString(36)
        val base = title?.takeIf { it.isNotBlank() && it != "新对话" } ?: SessionStore.titleOf(prefix)
        sessions.save(id, prefix, "$base · 分叉")
        setCurrentSession(id)
        log("已从第 ${at + 1} 条消息分叉出新会话")
        return id
    }

    /** 当前会话最后一条「有正文的 assistant 消息」的下标（轮末分叉锚点）。 */
    fun lastAnswerIndex(): Int {
        val hist = currentHistory() ?: return -1
        for (i in hist.length() - 1 downTo 0) {
            val m = hist.optJSONObject(i) ?: continue
            if (m.optString("role") != "assistant") continue
            if (m.opt("content") is String && m.optString("content").isNotBlank()) return i
        }
        return -1
    }

    private fun findAnswer(hist: JSONArray, answer: String): Int {
        val want = answer.trim()
        for (i in hist.length() - 1 downTo 0) {
            val m = hist.optJSONObject(i) ?: continue
            if (m.optString("role") != "assistant") continue
            if (m.opt("content") !is String) continue
            if (m.optString("content").trim() == want) return i
        }
        return -1
    }

    fun listSessions(): List<SessionStore.Meta> = sessions.list()

    /**
     * 当前会话的完整历史（界面重建用）。
     * 优先取运行时里的活历史（可能比盘上新一轮），取不到再读盘。
     */
    fun currentHistory(): JSONArray? {
        val id = currentSessionId() ?: return null
        synchronized(runtimeLock) { runtimes[id] }?.let { rt ->
            return runCatching { rt.loop.exportHistory() }.getOrNull() ?: sessions.load(id)
        }
        return sessions.load(id)
    }

    /** 兼容旧调用：现在「清空上下文」等于开新会话。 */
    fun resetConversation() {
        newSession()
    }

    fun historySize(): Int = synchronized(runtimeLock) {
        currentSessionId()?.let { runtimes[it]?.loop?.historySize() } ?: 0
    }

    // ------------------------------------------------------------ 技能包

    /** 工作台根目录。取不到外部目录时退回内部存储（卸载时一样会清掉）。 */
    /** 工作台根目录（= Workbench.root）。UI 侧要往里放附件（zip 落 uploads/），开成公开。 */
    fun workDir(): File = appContext.getExternalFilesDir(null) ?: appContext.filesDir

    /**
     * 这个工作台路径是不是登记过的成品。恢复历史时补产物卡用同一份判定——
     * 实时路径（AgentLoop）只给登记过的成品出卡，中间脚本靠回答点名兜底；
     * 恢复路径不过滤的话，重进一次就堆回一屏中间产物卡（2026-11-24 实录）。
     * bench 未初始化（恢复早于 init，理论上不该发生）按 false 走，兜底逻辑还在。
     */
    fun isDeliveredArtifact(path: String): Boolean =
        runCatching { bench.isDelivered(path) }.getOrDefault(false)

    /** 当前有哪些技能（设置页列清单用）。读失败就当没有，不要让设置页崩。 */
    fun skillItems(): List<Skill.Item> = runCatching { Skill.scan(workDir()) }.getOrDefault(emptyList())

    fun skillsOn(): Boolean = settings?.skillsOn == true

    fun setSkillsOn(on: Boolean) {
        settings?.skillsOn = on
    }

    fun disabledSkills(): Set<String> = settings?.disabledSkills ?: emptySet()

    /** 单独开关一个技能。停用的只是「注入索引」，文件还留着，随时能再打开。 */
    fun toggleSkill(name: String): Boolean {
        val s = settings ?: return false
        val off = s.disabledSkills.toMutableSet()
        val nowOn = if (name in off) {
            off.remove(name)
            true
        } else {
            off.add(name)
            false
        }
        s.disabledSkills = off
        return nowOn
    }

    // ------------------------------------------------------------ MCP 服务（设置页用）

    /** mcp.json 里的服务库存：name、url、headers、工具白名单。UI 只管列清单，不碰文件。 */
    fun mcpServers(): List<McpServer> =
        runCatching { McpClient.loadConfig(workDir()) }.getOrDefault(emptyList())

    fun mcpOn(): Boolean = settings?.mcpOn == true

    fun setMcpOn(on: Boolean) {
        settings?.mcpOn = on
        bench.onMcpSelectionChanged()
    }

    /** 设置页改过工具白名单后调：清注册表，下一次对话按新名单重连。 */
    fun refreshMcpRegistration() {
        bench.onMcpSelectionChanged()
    }

    /**
     * 拓展页卡片调 MCP 工具的口子（转发 [Workbench.callMcpForCard]）。
     * 卡片在 UI 层，不该拿到整个 Workbench——这里开一个窄口子，只放行「服务 + 工具 + 参数」。
     * 同步阻塞（最长 60 秒），调用方自己放后台线程。
     */
    fun callCardTool(server: String, tool: String, args: JSONObject): String =
        runCatching { bench.callMcpForCard(server, tool, args) }
            .getOrElse { Mcp.errJson("MCP_FAIL", "工作台还没准备好：${it.message ?: it.javaClass.simpleName}") }

    /** 这个服务被用户启用了吗（没出现在启用名单 = 没启用）。 */
    fun mcpServerOn(name: String): Boolean = settings?.mcpAllowed?.contains(name) == true
    /** 单独开关一个 MCP 服务。启用的只是「允许连接」，库存文件不动。 */
    fun toggleMcpServer(name: String): Boolean {
        val s = settings ?: return false
        val allowed = s.mcpAllowed.toMutableSet()
        val nowOn = if (name in allowed) {
            allowed.remove(name)
            false
        } else {
            allowed.add(name)
            true
        }
        s.mcpAllowed = allowed
        bench.onMcpSelectionChanged()
        return nowOn
    }

    // ------------------------------------------------------------ 长期记忆（管理页用）

    /**
     * 记忆管理页的四个动作。UI 不碰路径、不碰文件格式——
     * 它只需要「给我列出来」「删这条」「记一条」「全清掉」。
     */
    fun memoryEntries(): List<String> = runCatching { Memory.entries(workDir()) }.getOrDefault(emptyList())

    fun memoryOn(): Boolean = settings?.memoryOn == true

    fun setMemoryOn(on: Boolean) {
        settings?.memoryOn = on
    }

    /** 删一条。返回 false 表示这条已经不在了（页面拿到了旧列表），不是失败。 */
    fun forgetMemory(entry: String): Boolean =
        runCatching { Memory.remove(workDir(), entry) }.getOrDefault(false)

    /** 手动记一条。返回 null 表示没记（空白或跟最近那条重复）。 */
    fun rememberManually(text: String): String? =
        runCatching { Memory.append(workDir(), text) }.getOrNull()

    fun clearMemory(): Boolean = runCatching { Memory.clear(workDir()) }.getOrDefault(false)

    // ------------------------------------------------------------ 模型

    /** 用户自己加的通道。取数统一走这里，UI 一加上来就生效。 */
    private fun customProviders(): List<Provider> = ProviderStore.list(settings)

    /**
     * 当前选择：通道 + 模型。
     *
     * 所有读模型的地方都必须走这里，不能直接读 `settings.model`：
     * 存储值可能是裸 id（老版本）、`providerId/modelId`，或者指向一个已经被删掉的通道。
     * 解析时统一落回默认，绝不会把野字符串发出去。
     */
    fun selection(): ResolvedModel = Providers.resolve(settings?.model, customProviders())

    /** 当前模型 id（发给上游的那个）。 */
    fun modelId(): String = selection().modelId

    fun modelLabel(): String = selection().label

    /** 顶栏胶囊的文字。默认通道不加前缀——加了会截断（宽度只有屏宽 42%）。 */
    fun modelPill(): String = selection().pill()

    // ---- 通道管理（界面只调这几个，读写细节都收在 ProviderStore 里）

    /** 通道清单，内置排第一。设置页和选择器的页签都从这里取。 */
    fun providers(): List<Provider> = Providers.all(customProviders())

    /**
     * 这条通道现在能不能直接发请求。
     *
     * 内置看「登录了没」，自定义看「配了 key 没」（[ProviderAuth.None] 的本机服务不需要 key）。
     * 只在界面上标个状态点用——没配好也允许选中，报错文案会告诉用户缺什么，
     * 比在界面上把选项灰掉、用户还不知道为什么点不动要好。
     */
    fun providerReady(p: Provider): Boolean = when {
        p.builtin -> Auth.accessToken() != null
        p.auth is ProviderAuth.None -> true
        else -> ProviderStore.hasKey(appContext, p.id)
    }

    /** 某条通道下能选的模型。 */
    fun optionsOf(providerId: String): List<ResolvedModel> =
        Providers.options(providerId, customProviders())

    /**
     * 存一条自定义通道（新建或改）。key 传 null = 不动原来的，空串 = 删掉。
     *
     * 存完立刻重建客户端：用户改完 key 却发现「下一句还是旧的那把」是最容易让人放弃的一步。
     */
    fun saveProvider(p: Provider, key: String? = null) {
        val list = customProviders().toMutableList()
        val i = list.indexOfFirst { it.id == p.id }
        if (i >= 0) list[i] = p else list.add(p)
        ProviderStore.save(settings, list)
        if (key != null) ProviderStore.setKey(appContext, p.id, key)
        reloadClient()
    }

    /**
     * 删一条自定义通道：清单、key、以及「它不认思考深度」那条记录一起清。
     *
     * 漏掉 key 等于用户以为删了、密钥还躺在加密抽屉里；漏掉记录会让下一次
     * 同名通道一上手就不带 reasoning_effort，看起来像「这个模型怪怪的」。
     */
    fun deleteProvider(providerId: String) {
        val list = customProviders().filterNot { it.id == providerId }
        ProviderStore.save(settings, list)
        ProviderStore.forget(appContext, providerId)
        val s = settings
        if (s != null && s.effortRejectedFor.startsWith("$providerId/")) s.effortRejectedFor = ""
        reloadClient()
    }

    /** 这条通道下的模型清单里第一个（新建通道后默认选它）。 */
    fun firstModelOf(providerId: String): ResolvedModel? = optionsOf(providerId).firstOrNull()

    /**
     * 试发一条最小请求，验证某条通道能不能用。
     *
     * 和 [probeModel] 的区别：那条验的是「当前选择」，这条验的是「表单里正在填的这条」——
     * 用户填完地址和 key，得在**保存之前**知道对不对。所以它临时造一个客户端，
     * 不碰当前选择、不写设置、不进会话历史，失败也不影响任何东西。
     */
    fun testProvider(p: Provider, key: String?, onResult: (String) -> Unit) {
        val model = p.models.firstOrNull()
        if (model == null) {
            onResult("先填一个模型 id（一行一个），再测连接")
            return
        }
        if (!p.addressLooksValid()) {
            onResult("地址要以 http:// 或 https:// 开头，比如 https://api.deepseek.com")
            return
        }
        val k = key?.trim()?.takeIf { it.isNotEmpty() } ?: ProviderStore.key(appContext, p.id)
        if (p.auth !is ProviderAuth.None && k.isNullOrEmpty()) {
            onResult("这条通道要填 API Key，先填上再测")
            return
        }
        val probe = CloudClient(
            baseUrl = p.baseUrl,
            model = model.id,
            tokens = object : TokenSource {
                override fun accessToken(): String? = k
                override fun refresh(): Boolean = false
            },
            log = { line -> log("通道自检[${p.label}]：$line") },
            contextTokens = model.contextTokens,
            vision = model.vision,
            path = p.path,
            auth = p.auth,
            providerLabel = p.label,
            builtin = false,
        )
        worker.execute {
            val report = try {
                val msgs = JSONArray().put(
                    JSONObject().put("role", "user").put("content", "只回复两个字：收到")
                )
                val turn = probe.stream(msgs, null)
                val served = turn.model
                buildString {
                    append("连上了 ✓ ").append(p.label).append(" · ").append(model.display()).append('\n')
                    append("服务端回传：").append(served ?: "（流里没带 model 字段）")
                    turn.usage?.let {
                        append('\n').append("本次用量：").append(it.optInt("total_tokens", 0)).append(" tokens")
                    }
                    if (served != null && served != model.id) {
                        append('\n').append("注意：请求 ").append(model.id)
                            .append("，实际 ").append(served).append("——对方把模型换掉了")
                    }
                }
            } catch (e: Exception) {
                "连不上：${e.message ?: e.javaClass.simpleName}"
            }
            log(report.replace('\n', ' '))
            mainHandler.post { onResult(report) }
        }
    }

    /**
     * 拉某条通道的模型清单（`GET {base}{modelsPath}`）。
     *
     * 和 [testProvider] 一样是「保存之前的验证」：用表单里正在填的地址和 key，临时发一次请求，
     * 不碰当前选择、不写设置、不进会话历史。
     *
     * key 只活在这一个函数里：不入任何字段、不进日志（日志出口还会再过一遍 [Vault.scrub]，
     * 因为上游 401 时常常把请求头原样回显在响应体里）。
     */
    fun fetchProviderModels(p: Provider, key: String?, onResult: (ModelCatalog.Result) -> Unit) {
        if (!p.addressLooksValid()) {
            onResult(ModelCatalog.Result.Fail("地址要以 http:// 或 https:// 开头，比如 https://api.deepseek.com"))
            return
        }
        val url = p.modelsUrl()
        if (url == null) {
            onResult(
                ModelCatalog.Result.Fail(
                    "按现在填的路径（${p.path}）推不出模型清单地址。路径填成 /v1/chat/completions 就能拉，" +
                        "或者直接手填模型名。"
                )
            )
            return
        }
        val k = key?.trim()?.takeIf { it.isNotEmpty() } ?: ProviderStore.key(appContext, p.id)
        if (p.auth !is ProviderAuth.None && k.isNullOrEmpty()) {
            onResult(ModelCatalog.Result.Fail("这条通道要填 API Key，先填上再拉。"))
            return
        }
        worker.execute {
            val res = try {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    // 和「测试连接」同一档：连不上 15 秒就该放弃，别让人盯着转圈干等
                    connectTimeout = 15_000
                    readTimeout = 120_000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "application/json")
                    when (val a = p.auth) {
                        ProviderAuth.None -> Unit
                        ProviderAuth.Bearer -> setRequestProperty("Authorization", "Bearer $k")
                        is ProviderAuth.Header -> setRequestProperty(a.name, k ?: "")
                    }
                }
                val code = conn.responseCode
                // 4xx/5xx 的正文在 errorStream 上；inputStream 此时会直接抛。
                // 不读它就只能报「HTTP 401」，而对方的正文里常常写清是 key 错了还是余额没了。
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.use { readCapped(it) } ?: ""
                conn.disconnect()
                ModelCatalog.parse(code, body)
            } catch (e: Exception) {
                ModelCatalog.Result.Fail("连不上 ${p.label}：${e.message ?: e.javaClass.simpleName}")
            }
            val line = when (res) {
                is ModelCatalog.Result.Ok -> "拉取模型[${p.label}]：${res.models.size} 个"
                is ModelCatalog.Result.Fail -> "拉取模型[${p.label}]失败：${res.message}"
            }
            log(line.replace('\n', ' '))
            mainHandler.post { onResult(res) }
        }
    }

    /** 读响应体，超过 [cap] 就截断——防一份被代理塞了整站目录的响应把内存吃掉。 */
    private fun readCapped(input: java.io.InputStream, cap: Int = 512 * 1024): String {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (buf.size() < cap) {
            val n = input.read(chunk)
            if (n < 0) break
            buf.write(chunk, 0, minOf(n, cap - buf.size()))
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    /**
     * 按「通道 + 模型」造客户端。
     *
     * 换通道必须**重建**而不是只改 `model` 字段：地址、路径、凭证放哪个头、窗口大小，
     * 全是构造时定死的。只改 model 会出现最糟的一种错——B 通道的 key 被发到 A 通道的地址上，
     * 而且请求往往还成功（对方照收钱），从界面上看毫无异常。
     */
    private fun buildClient(m: ResolvedModel): CloudClient = CloudClient(
        baseUrl = m.baseUrl,
        model = m.modelId,
        tokens = tokenSourceFor(m),
        log = { line -> log(line) },
        // 每轮现取：设置里改了档位，下一句话就该按新档发。
        effort = { effortParam() },
        onEffortRejected = { body ->
            // 把「哪个模型不认」记下来，同一个模型之后就别再白打一次注定失败的请求。
            // 服务端原话原样进日志——换模型要不要再试，全靠这句话判断。
            log("思考深度参数被拒：$body")
            // 记录用「通道/模型」的完整串：只记裸模型名的话，两个通道的同名模型会互相污染
            settings?.effortRejectedFor = Providers.encode(m.providerId, m.modelId)
            // 流水账也记一笔：这条能解释「低档那一轮为什么反而更慢」——
            // 它其实是标准档，外加一次白跑的往返。
            runCatching {
                Transcript.append(appContext, ensureSessionId(), TranscriptText.effortReject(body))
            }
        },
        contextTokens = m.contextTokens,
        vision = m.vision,
        path = m.path,
        auth = m.auth,
        providerLabel = m.providerLabel,
        builtin = m.builtin,
    )

    /**
     * 把「通道 + 模型」落到客户端上。
     *
     * 只在第一次（还没有客户端）建实例，之后全是 [CloudClient.configure] 原地改——
     * 原因写在那个函数的注释里：老会话握着同一个引用，换实例会把它们留在旧通道上。
     */
    private fun applySelection(m: ResolvedModel) {
        val c = client
        if (c == null) this.client = buildClient(m) else c.configure(m, tokenSourceFor(m))
    }

    /** 凭证来源：内置通道用登录令牌（能刷新），自定义通道用加密抽屉里的静态 key。 */
    private fun tokenSourceFor(m: ResolvedModel): TokenSource = object : TokenSource {
        override fun accessToken(): String? =
            if (m.builtin) Auth.accessToken() else ProviderStore.key(appContext, m.providerId)

        override fun refresh(): Boolean {
            // 自定义通道的 key 是静态密钥，没有「刷新」这回事：错了只能让用户改。
            if (!m.builtin) return false
            return try {
                val creds = Auth.credentials() ?: return false
                if (creds.refreshToken.isEmpty()) return false
                Auth.refresh(creds.refreshToken)
                log("令牌已刷新")
                true
            } catch (e: Exception) {
                log("刷新令牌失败：${e.message}")
                false
            }
        }
    }

    /**
     * 切换模型 / 通道。
     *
     * 同一个通道内换模型只改字段（历史和工具定义都不用重发，跑到一半改也没关系）；
     * 换通道要重建客户端，且**任务在跑时不允许**——正在跑的循环手里还握着旧客户端的引用，
     * 中途换掉等于一半请求发到 A、一半发到 B，两边的账都对不上。
     */
    fun setModel(selection: String) {
        val m = Providers.resolve(selection, customProviders())
        val now = this.selection()
        val sameProvider = now.providerId == m.providerId
        if (!sameProvider && state == State.RUNNING) {
            log("任务在跑，先别换通道（${m.providerLabel}）——等它结束再换")
            return
        }
        settings?.model = m.key()
        // 一律**原地改**这个客户端，绝不换实例：每个会话的 AgentLoop 都在构造时拿到了
        // 这个对象的引用，换实例等于「界面切了、老会话还在往旧通道发」。
        // 同通道换模型和换通道走同一条路——只改 model 字段的话，地址和 key 还是旧的。
        applySelection(m)
        log(
            "模型已切换：${m.summary()}（${CompactionPolicy.describe(m.contextTokens, AgentLoop.COMPACT_AT_CHARS)}）"
        )
    }

    /**
     * 通道配置改了（key、地址、模型清单）：照当前选择重建客户端。
     *
     * 设置页保存后调一次。不重建的话，改完 key 下一次请求用的还是旧的那把——
     * 用户会以为「改了不起作用」，然后在两个页面之间反复试。
     */
    fun reloadClient() {
        val m = selection()
        // 解析可能落回默认（当前通道被删了）：把存储值也纠正过来，别留一个指向空处的选择。
        settings?.model = m.key()
        applySelection(m)
        log("通道已重载：${m.summary()}")
    }

    /** 上一轮服务端回传的模型名（不是我们请求的那个）。null 表示流里没带。 */
    fun lastServerModel(): String? = synchronized(runtimeLock) {
        currentSessionId()?.let { runtimes[it]?.loop?.lastModel }
    }

    // ------------------------------------------------------------ 思考深度

    fun thinkLevel(): Int = settings?.thinkLevel ?: Config.THINK_LEVEL

    /**
     * 换档位。顺手清掉「这个模型不认」的记录——拒绝的是参数名，但换了档位值得再试一次，
     * 而且下一次失败只花一次往返，换来的是又能省几秒。真要还是不行，客户端会再记一次。
     */
    fun setThinkLevel(level: Int) {
        val s = settings ?: return
        s.thinkLevel = level
        s.effortRejectedFor = ""
        log("思考深度已切到「${Think.label(level)}」")
    }

    /** 当前模型是不是已经明确拒绝过思考深度参数（拒绝过就不再发，免得每轮白跑一次）。 */
    fun effortUnsupported(): Boolean {
        val s = settings ?: return false
        // 比较走 Providers：记录里可能是裸模型名（老版本）也可能是「通道/模型」，
        // 直接字符串相等会把同一个模型判成不同，于是每轮白打一次注定失败的请求。
        return s.effortRejectedFor.isNotEmpty() &&
            Providers.sameSelection(s.effortRejectedFor, s.model, customProviders())
    }

    /**
     * 这次请求该带的 reasoning_effort。null = 不带。
     *
     * 三重闸门：标准档本来就不带；已知该模型拒绝过就不带；其余按档位映射。
     */
    private fun effortParam(): String? {
        val s = settings ?: return null
        // 比的是「这条记录指向的还是不是当前这个模型」——记录里可能是裸名、可能是通道/模型，
        // 也可能是另一个通道里的同名模型，字符串相等在这里一定会判错。
        if (s.effortRejectedFor.isNotEmpty() &&
            Providers.sameSelection(s.effortRejectedFor, s.model, customProviders())
        ) return null
        return Think.effort(s.thinkLevel)
    }

    /** 本次任务的用量，给界面底部那行小字用。 */
    fun usageText(): String {
        val l = synchronized(runtimeLock) { currentSessionId()?.let { runtimes[it]?.loop } }
            ?: return ""
        return "输入 ${l.promptTokens} / 输出 ${l.completionTokens} tokens"
    }

    /**
     * 模型自检：用当前配置发一条最小请求，把「我们请求的」和「服务端回传的」摆在一起。
     *
     * 存在的理由很具体：「我换了模型，怎么感觉没变」这句话用代码是回答不了的，
     * 只能让服务端自己说它用了谁。这条请求不带历史、不带工具，不会污染会话。
     * 结果回到主线程，异常也当成结果返回——检查失败本身也是信息。
     */
    fun probeModel(onResult: (String) -> Unit) {
        val c = client
        if (c == null) {
            onResult("宿主还没初始化，稍后再试")
            return
        }
        if (state == State.RUNNING) {
            onResult("当前有任务在跑，等它结束再检查——否则排队也是这一条")
            return
        }
        val requested = c.model
        worker.execute {
            val report = try {
                val msgs = JSONArray().put(
                    JSONObject().put("role", "user").put("content", "只回复两个字：收到")
                )
                val turn = c.stream(msgs, null)
                val served = turn.model
                val credit = turn.usage?.optDouble("credit", 0.0) ?: 0.0
                buildString {
                    append("请求发出：").append(requested).append('\n')
                    append("服务端回传：").append(served ?: "（流里没带 model 字段）").append('\n')
                    turn.usage?.let {
                        append("本次用量：").append(it.optInt("total_tokens", 0))
                            .append(" tokens，扣费 ").append(credit).append('\n')
                    }
                    append('\n')
                    append(
                        when {
                            served == null -> "服务端没说是谁答的，只能以后台账单为准。"
                            served == requested -> "一致。切换确实生效了，这一条就是它答的。"
                            else -> "不一致：请求 $requested，实际 $served。请求被网关换成了别的模型。"
                        }
                    )
                }
            } catch (e: Exception) {
                "检查失败：${e.message ?: e.javaClass.simpleName}"
            }
            log(report.replace('\n', ' '))
            mainHandler.post { onResult(report) }
        }
    }

    /**
     * 经本地网关发一条最小请求。
     *
     * 为什么不复用 probeModel：那条走的是直连，验证的是「令牌还能不能用」；
     * 这条要验证的是「手机上的网关能不能把请求中转出去」——两者失败的处置完全不同。
     */
    fun probeGateway(onResult: (String) -> Unit) {
        if (!LocalGateway.running) {
            onResult("本地网关没在跑。先回设置页，点那张状态卡启动它。")
            return
        }
        val port = LocalGateway.port
        val modelId = modelId()
        worker.execute {
            val started = System.currentTimeMillis()
            val report = try {
                // 网关那条路当前只代理 WorkBuddy 通道（见 LocalGateway 的说明），
                // 所以这里固定用登录令牌 + 内置路径；模型名取当前选择的裸 id。
                val gatewayClient = CloudClient(
                    baseUrl = "http://127.0.0.1:$port",
                    model = modelId,
                    tokens = object : TokenSource {
                        override fun accessToken(): String? = Auth.accessToken()
                        override fun refresh(): Boolean = false
                    },
                    log = { log("网关自检：$it") },
                )
                val msgs = JSONArray().put(
                    JSONObject().put("role", "user").put("content", "只回复两个字：收到")
                )
                val turn = gatewayClient.stream(msgs, null)
                buildString {
                    append("经过：本地网关 127.0.0.1:").append(port).append('\n')
                    append("耗时：").append(System.currentTimeMillis() - started).append(" ms\n")
                    append("模型：").append(modelId).append('\n')
                    append("回复：").append(turn.content.take(40).ifBlank { "（空）" }).append('\n')
                    append("服务端回传：").append(turn.model ?: "（没回传）").append("\n\n")
                    append(
                        if (turn.content.isNotBlank()) "通了。dsh-Go 里照「接入 dsh-Go」那页填就行。"
                        else "网关通了但上游没给内容，看设置页状态卡里的上次转发结论。"
                    )
                }
            } catch (e: Exception) {
                "走网关失败：" + (e.message ?: e.javaClass.simpleName) + "\n\n" +
                    LocalGateway.lastResult + "\n" + LocalGateway.lastDetail
            }
            log(report.replace('\n', ' '))
            mainHandler.post { onResult(report) }
        }
    }

    // ------------------------------------------------------------ 应用名 → 包名

    private val labelCache = HashMap<String, String>()

    /**
     * shell 开关的实时读取。
     *
     * 单独抽成方法是为了给 lambda 用：`settings` 是可空的可变属性，在闭包里直接写
     * `settings.shellOn` 会报「smart cast 不可能」——可变属性在 lambda 里无法保证非空。
     */
    private fun isShellOn(): Boolean = settings?.shellOn == true

    /** 同 [isShellOn]：lambda 里拿不到 settings 的 smart cast，包一层。 */
    private fun isPyOn(): Boolean = settings?.pyOn == true

    /**
     * 模型给的是「微信」这种中文名，系统要的是包名。
     * 先精确匹配应用名，再退化到包含匹配，最后原样返回让系统自己判断。
     */
    private fun resolvePackage(target: String): String? {
        if (target.contains('.') && !target.contains(' ')) return target // 已经是包名
        synchronized(labelCache) {
            labelCache[target]?.let { return it }
            if (labelCache.isEmpty()) fillLabelCache()
            labelCache[target]?.let { return it }
            val t = target.lowercase()
            val fuzzy = labelCache.entries.firstOrNull {
                val k = it.key.lowercase()
                k.contains(t) || t.contains(k)
            }
            return fuzzy?.value
        }
    }

    private fun fillLabelCache() {
        val pm = appContext.packageManager
        val intents = pm.queryIntentActivities(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            0
        )
        for (info in intents) {
            val pkg = info.activityInfo.packageName
            val label = try {
                info.loadLabel(pm).toString()
            } catch (e: Exception) {
                continue
            }
            if (label.isNotEmpty()) labelCache[label] = pkg
        }
        log("已索引 ${labelCache.size} 个可启动应用")
    }

    // ------------------------------------------------------------ 状态与日志

    private fun setState(next: State, why: String) {
        state = next
        detail = why
        for (l in listeners) l.onStateChanged(next, why)
    }

    fun log(message: String) {
        // 统一出口脱敏。key 泄漏最常见的路径不是存储，是**上游 400 时把请求头回显在
        // 错误体里**，然后被原样打进日志——日志会落盘、会被用户复制出来发给人看。
        // 放在这里而不是各个调用点，是因为调用点太多，漏一个就等于没有。
        val line = "${timeFormat.format(Date())}  ${Vault.scrub(message)}"
        synchronized(logLock) {
            logLines.addLast(line)
            while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        }
        // 落盘放在锁外：写文件比加锁慢得多，别让 UI 线程的 log 卡在别人的 IO 后面
        appendLogFile(line)
        for (l in listeners) l.onLogAppended(line)
    }

    private val logFile: File
        get() = File(appContext.filesDir, "logs/agent.log")

    /**
     * 追加一行到日志文件。
     *
     * 满了就把前面截掉，只留后半——日志要回答的是「最近发生了什么」，
     * 不是归档。无上限的话，一个跑了几天的 App 会攒出几十 MB 没人看的东西。
     */
    private fun appendLogFile(line: String) {
        if (!::appContext.isInitialized) return
        runCatching {
            val f = logFile
            f.parentFile?.mkdirs()
            if (f.length() > MAX_LOG_BYTES) {
                val kept = f.readLines().takeLast(MAX_LOG_LINES * 2)
                f.writeText(kept.joinToString("\n") + "\n")
            }
            f.appendText(line + "\n")
        }
    }

    /**
     * 上次运行留下的日志读到内存里。
     *
     * 直接原因：崩溃最需要日志，而崩溃正好把内存那 400 行一起带走。
     * 落盘之后重开还能看到上一次的最后几步，用户反馈问题时也能一键复制整份发过来。
     */
    private fun restoreLog() {
        runCatching {
            val f = logFile
            if (!f.exists()) return
            val kept = f.readLines().takeLast(MAX_LOG_LINES / 2).filter { it.isNotBlank() }
            if (kept.isEmpty()) return
            synchronized(logLock) { logLines.addAll(kept) }
            log("—— 以上是上次运行的记录 ——")
        }
    }
}
