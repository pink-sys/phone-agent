package cn.wbphone.agent

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * 一个入口，两个状态：没设置完走引导，设置完直接进对话。
 *
 * 引导只在第一次出现，之后每次打开都是对话页——不再有"四张卡片堆一屏"。
 */
class MainActivity : Activity(), AgentHost.Listener {

    private lateinit var settings: AgentSettings
    private lateinit var container: FrameLayout

    /**
     * 浏览器停放位：收起浏览器页时 WebView 挪到这里。
     *
     * 不可见（INVISIBLE，不画、不吃手势），但**照样测量、照样排布**——
     * 从视图树里摘下去的 WebView 宽高是 0，截出来一片空白，状态卡的缩略图就没得看；
     * 停在这儿尺寸还在，agent 在聊天里点的每一步都能截到图。
     */
    private lateinit var browserDock: FrameLayout

    /**
     * 底部 tab 栏：聊天 / 工作台 / 拓展。放在页面容器**外面**——容器换页
     * removeAllViews 清不到它，覆盖页（设置/定时任务/阅读页）打开时整条隐藏，
     * 盖在当前 tab 上，「从哪打开回哪去」的套路不变。
     */
    private lateinit var bottomBar: LinearLayout

    /** 当前 tab：0 聊天 / 1 工作台 / 2 拓展。覆盖页关闭时按它回到原 tab。 */
    private var currentTab = 0

    /** 键盘是否弹出（IME insets）：弹出时底栏让位隐藏，收起时恢复。 */
    private var imeShowing = false

    /** 拓展页（建一次缓存，同聊天页口径）。refresh 口用来重算卡片封面摘要。 */
    private var extPage: ExtensionsPage.Page? = null

    /** 正在看的卡片详情页（非空 = 一张覆盖页盖在拓展 tab 上，底栏让位）。 */
    private var extCardPage: CardPage? = null

    /** 卡片管理页（拓展页右上进入）：开关 + 排序，覆盖在拓展 tab 上。 */
    private var extManageShowing = false
    /** 生词本页（从每日单词 / 查词卡底部进入，覆盖在卡页上）。 */
    private var vocabShowing = false

    /** 管理页里动过开关/排序：拓展列表要整体重建（行序变了，refresh 只算摘要）。 */
    private var extDirty = false

    private var onboarding: OnboardingUi? = null
    private var chat: ChatUi? = null

    private var accessibilityOn = false
    private var running = false


    private val stream = StringBuilder()

    /**
     * 上一轮结束时 [stream] 的长度，也就是「这一轮开始前」的位置。
     *
     * 网络断了要作废重来时必须回退到这儿：只撤这一轮吐出来的半截，
     * 前面几轮已经答完的内容是完整的，跟着删就等于把对话吃掉一截。
     */
    private var streamMark = 0

    private var approvalSheet: ApprovalSheet? = null
    private var approvalShownFor = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 越早越好：任何初始化都可能崩，handler 必须在前面就位
        installCrashLog()
        settings = AgentSettings(this)
        AgentHost.init(this)
        ApprovalUi.init(this)

        // Shizuku 的 binder 是 Shizuku 服务启动后送来的：月溯进程比它先启动时
        // pingBinder 一直是 false（设置页会误显示「未运行」）。sticky 监听一来就刷新。
        ShizukuClient.listenForBinder {
            runOnUiThread { if (settingsShowing) refreshSettings() }
        }
        // binder 死了 = 注入与后台启动全断，虚拟屏只剩空壳：直接拆屏，
        // 设置页下次进来重新自检重建。不拆的话设置页还显示「就绪」骗人。
        // 注意：这里拆的是 binder 死亡时的屏，不是「退出虚拟屏」——
        // virtualCtl 的 off 路径仍不拆屏（拆了设置页跳「未启动」）。
        ShizukuClient.listenForBinderDead {
            BackgroundDisplay.destroy()
            runOnUiThread { if (settingsShowing) refreshSettings() }
        }
        ShizukuClient.addPermissionListener { _, _ ->
            runOnUiThread { if (settingsShowing) refreshSettings() }
        }

        // 状态栏取页面渐变的顶端色，和下面那条渐变接得住，不会切成「灰条 + 浅蓝页」
        window.statusBarColor = Ui.BG_TOP
        window.navigationBarColor = Ui.BG_BOTTOM
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        container = FrameLayout(this).apply { background = Ui.screen(this@MainActivity) }
        browserDock = FrameLayout(this).apply {
            // 停放位**必须保持 VISIBLE，只是挪到屏幕外**。
            // 用 INVISIBLE 会踩一个很隐蔽的坑：不可见的 View 会被 WebView 的渲染器
            // 当成「不用画了」直接停掉合成，之后 `draw()` 拿到的永远是上一次的位图——
            // 卡片上的缩略图就永远慢一帧（2026-12-09 真机反馈）。挪出屏幕既看不见，
            // 又让 Chromium 照常出帧。别改成 alpha=0：ViewGroup 遇到透明子视图会跳过绘制。
            translationX = -20_000f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // 页面容器和停放位叠在同一个 FrameLayout 里。停放位先加（压在最底下），
        // 加上整层挪出屏幕，两道保险——用户永远不会瞥见那半屏浏览器。
        // 它只负责「让 WebView 有个尺寸、有画面」。底栏继续留在外面。
        val stage = FrameLayout(this)
        stage.addView(browserDock, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(container, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 根布局两层：页面容器（weight=1 吃满剩余高度）+ 底栏常驻。
        // 换页只动容器，底栏永不被 removeAllViews 清掉；输入框打一半的字、
        // 消息流滚动位置随缓存的 ChatUi 实例一起保住（tab 切换不再重建）。
        val rootCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rootCol.addView(stage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        bottomBar = buildBottomBar()
        rootCol.addView(bottomBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // 键盘弹出时把底栏让给键盘（照 muse：输入时看不见那几个 tab）。
        // 不走 IME insets：decorFitsSystemWindows 默认开启时系统把窗口先缩了，
        // insets 报 0，判不出来。经典做法是量窗口高度——ADJUST_RESIZE 下
        // 键盘一弹根布局就明显变矮，掉到屏幕八成以下即视为键盘在场。
        val screenH = resources.displayMetrics.heightPixels
        rootCol.viewTreeObserver.addOnGlobalLayoutListener {
            val ime = rootCol.height < screenH * 0.8
            if (ime != imeShowing) {
                imeShowing = ime
                updateBottomBar()
            }
        }
        setContentView(rootCol)
        // 停放位交给引擎：开页默认停这儿——有整屏尺寸、有画面、用户看不见。
        // 想在界面上看页面，走卡片上的「回到浏览器」（那才是 build + addView 上屏）。
        BrowserPage.dockHost = browserDock
        // 上次启动如果崩过，这里把异常抖出来：手机常年不接数据线，
        // 用户口述「闪退了」等于没有信息，一行异常名就够定位了。
        showLastCrash()

        // 常驻服务先起来：它是无障碍自愈的执行者，开关被关掉时正需要它活着。
        KeepAliveService.ensureRunning(this)
        // 服务可能早就活着而网关被手动关过，这里补一次；不起也没关系，设置页能手动开。
        if (settings.gatewayOn) runCatching { LocalGateway.start(this) }

        // 错过补跑：夜里进程被厂商冻结（连精确闹钟都不投递）时，任务到点没跑。
        // 用户打开 app 的这一刻就是补跑的时机——后台读任务库、把过期的排进队列，
        // 跑完结果照常走通知。执行前队列会复核，不会跟迟到的闹钟撞车双跑。
        catchUpMissedAsync()

        route()
        requestNotificationPermission()

        // 从「无障碍被关掉了」那条通知点进来：直接落到开关页，少一步找。
        if (intent?.getBooleanExtra(EXTRA_OPEN_A11Y, false) == true) {
            intent.removeExtra(EXTRA_OPEN_A11Y)
            container.post { openAccessibilityDetails() }
        }

        // 分享面板冷启动时 intent 走 onCreate；分流必须等 chat 建好（route 里建），post 一步
        maybeHandleShare(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_OPEN_A11Y, false) == true) {
            intent.removeExtra(EXTRA_OPEN_A11Y)
            container.post { openAccessibilityDetails() }
        }
        // 月溯正开着时分享进来走这里——少这一处，前台分享就是静默丢失
        maybeHandleShare(intent)
        // 热启动（singleTop 复用实例）onCreate 不再跑——补跑不能只赌冷启动，
        // 否则 app 一直挂在后台时错过任务永远等不到触发点
        catchUpMissedAsync()
    }

    /** 错过补跑的统一触发点（冷启动 + 热启动各一次）。队列的 MODE 复核天然挡重复入队。 */
    private fun catchUpMissedAsync() {
        Thread { runCatching { TaskScheduler.catchUpMissed(this@MainActivity) } }.start()
    }

    /**
     * 闪退留个尸检报告。
     *
     * 手机常年不接数据线，「一点历史会话就闪退」这种反馈只给得出「闪退了」三个字。
     * 把未捕获异常的栈写到 files/crash.log，下次启动把最后一行异常弹出来——
     * 看一眼异常名就能定位，比来回猜十轮强。
     */
    private fun installCrashLog() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val f = java.io.File(filesDir, "crash.log")
                if (f.length() > 200_000) f.delete()
                val when_ = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                f.appendText(
                    "=== $when_ ${t.name} ===\n" + android.util.Log.getStackTraceString(e) + "\n"
                )
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** 上次启动崩过就把最后的异常行抖出来，然后归档避免每次启动都弹。 */
    private fun showLastCrash() {
        val f = java.io.File(filesDir, "crash.log")
        if (!f.exists() || f.length() == 0L) return
        val last = runCatching {
            f.readLines().lastOrNull {
                it.isNotBlank() && !it.startsWith("===") && !it.startsWith("\tat ")
            }
        }.getOrNull()
        runCatching { f.renameTo(java.io.File(filesDir, "crash.prev.log")) }
        if (!last.isNullOrBlank()) {
            container.post {
                toast("上次闪退：${last.trim().take(140)}")
            }
        }
    }

    private val keeperRestored = { runOnUiThread { refreshAccessibility() } }

    override fun onResume() {
        super.onResume()
        AgentHost.addListener(this)
        ApprovalUi.attach(this)
        A11yKeeper.addListener(keeperRestored)
        // 浏览器只在前台工作：attach 之后工具才能调，退到后台（onStop）一摘就拒绝。
        //
        // 这里**不自动 resume**：从后台回来时页面仍是暂停的，状态卡上给「继续」，
        // 用户点了才动（P0 §3.6 的「回来问一句要不要继续」搬到了卡片上，不再弹窗、不插消息）。
        BrowserPage.attach(this)
        BrowserPage.onOpenPage = { showBrowser() }
        // 控制权变化（接管 / 交还 / 暂停 / 继续）**只写进状态卡的状态词**，不往聊天流里插小字：
        // 状态词已经说了同一件事，再插一行居中灰字是重复的，还夹在气泡中间显得碎。
        BrowserPage.onStateChanged = { refreshBrowserCard() }
        // 仍然值得单独说一句的只剩「下载落地」这种状态词表达不了的结果事件。
        BrowserPage.onNote = { note -> chat?.addNote(note) }
        // 服务器浏览器的状态卡：轮询在后台线程里跑，只在有变化时回调到这里刷一次卡。
        // 和浏览器同一个挂/摘口径——界面不在了就不该往一个死掉的 chat 里写字。
        RelayWatch.onChanged = { refreshBrowserCard() }
        refreshBrowserCard()
        refreshAccessibility()
        // 从系统设置页回来时，服务往往晚几百毫秒才绑定，补一次。
        container.postDelayed({ refreshAccessibility() }, 600)
    }

    override fun onPause() {
        AgentHost.removeListener(this)
        ApprovalUi.detach(this)
        A11yKeeper.removeListener(keeperRestored)
        // 注意这里**不停浏览器**：切到别的页面、弹个对话框也会走 onPause，
        // 而用户只是去聊天里说句话，不是不看了。真正的「后台」在 onStop。
        super.onPause()
    }

    override fun onStop() {
        // 真退到后台 / 锁屏：这才该停。摘掉前台身份（browser_* 一律拒绝）并停渲染，
        // 状态和登录态都留着，回来点「继续」就接着用。
        BrowserPage.onOpenPage = null
        BrowserPage.onStateChanged = null
        BrowserPage.onNote = null
        // 只摘回调，**不掐轮询**：服务器任务在云上跑，手机锁屏了也还在跑。
        // 回来时把卡片画成最新的那一步，比回来才发现「停在半小时前」强。
        RelayWatch.onChanged = null
        BrowserPage.detach(this)
        BrowserPage.pause("App 退到后台了")
        // 进后台是「这次会话结束」最可靠的信号：顺手落盘并尝试一次记忆复盘。
        // 复盘在低优先级线程里跑，失败静默跳过，不挡界面退出。
        runCatching { AgentHost.saveCurrentSession() }
        super.onStop()
    }

    override fun onDestroy() {
        dismissApproval()
        chat?.hideAttach()   // 弹出的附件菜单还挂着的话先收，Dialog 窗口不收会 leak
        voice?.shutdown()
        voice = null
        mic?.destroy()
        mic = null
        BrowserPage.release()
        // 停放位是这一代 Activity 的 View：跟着一起撤，不然引擎会攥着一个死容器
        BrowserPage.dockHost = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 导航

    private fun route() {
        // 「配好了」有两个来源：登录了 WorkBuddy，或者自己配了一条能用的通道。
        // 原来只看登录，等于把「用自己的 API」这条路锁在门外——引导页上摆着这把钥匙，
        // 却因为门锁认的不是它而进不去。
        if (!settings.onboardingDone || !hasUsableChannel()) showOnboarding() else showChat()
    }

    /** 有没有一条现在就能发请求的通道（内置=已登录，自定义=填了 key 且有模型）。 */
    private fun hasUsableChannel(): Boolean =
        Auth.isLoggedIn() || AgentHost.providers().any {
            !it.builtin && it.models.isNotEmpty() && AgentHost.providerReady(it)
        }

    private fun showOnboarding() {
        chat = null
        val view = OnboardingUi(
            act = this,
            onLogin = {
                board()?.let { step ->
                    when {
                        step.isLoginDone() -> {
                            step.showStep(2)
                            step.setPermission(ServiceHealth.enabled(this))
                        }
                        step.isLoginBusy() -> toast("正在等你在浏览器里确认…")
                        else -> startLogin()
                    }
                }
            },
            onOpenAccessibility = { openAccessibilitySettings() },
            onUseOwnApi = {
                // 从引导页直接进「添加通道」，存完就算配置完成，跳到聊天页——
                // 不要求他先去登录一次再回来，那条路本来就不需要账号。
                showProviderEditor(null) {
                    settings.onboardingDone = true
                    showChat()
                }
            },
            onOpenAppInfo = { openAppInfo() },
            onAllowBackground = { openBatterySettings() },
            onAutoRestore = { showKeeperGuide() },
            onFinish = {
                settings.onboardingDone = true
                showChat()
            },
        )
        onboarding = view
        container.removeAllViews()
        container.addView(view.root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 登录态还在（比如刚才是想重开权限），直接跳到第二步。
        if (Auth.isLoggedIn()) {
            view.showStep(2)
            view.setPermission(ServiceHealth.enabled(this))
        }
        updateBottomBar()
    }

    private fun board(): OnboardingUi? = onboarding

    /**
     * 聊天 tab：实例只建一次（[buildChatPage]），切走再切回来只做装回——
     * 输入框打了一半的字、消息流滚动位置都在 view 实例里，重建就全丢了。
     * forkHere、onboarding 完成这些老调用点不用改：它们要的本来就是「回到聊天」。
     */
    private fun showChat() {
        onboarding = null
        // 切走之前先把工作台的滚动位置记下来：container 一换内容，
        // 那个 ScrollView 就没了，等到下回进工作台再量只会量到聊天页（≈0）
        stashWorkspaceScroll()
        workspaceShowing = false
        extManageShowing = false
        currentTab = 0
        if (chat == null) buildChatPage()
        container.removeAllViews()
        chat?.root?.let {
            container.addView(it, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        updateBottomBar()
        refreshAccessibility()
    }

    /** 建聊天页并恢复当前会话历史（只在 chat == null 时走一次）。 */
    private fun buildChatPage() {        val view = ChatUi(
            act = this,
            onSend = { text, images, payload -> send(text, images, payload) },
            onStop = { AgentHost.stop() },
            onNewChat = { newChat() },
            onSettings = { showSettings() },
            onReconnect = { openAccessibilityDetails() },
            onPickModel = { showModelPicker() },
            onOpenArtifact = { showArtifactPreview(it) },
            onSessions = { showSessions() },
            onWorkspace = { showWorkspace() },
            onCamera = { pickPhoto(true) },
            onGallery = { pickPhoto(false) },
            onFile = { pickFile() },
            onBrowser = { showBrowser() },
            onBrowserAction = { act -> onBrowserCardAction(act) },
            onVoice = { toggleVoice() },
            onSpeak = { text -> speakAnswer(text) },
            onStopSpeak = { voiceOut().stop() },
            onFork = { index, answer -> forkHere(index, answer) },
        )
        chat = view
        val saved = AgentHost.currentHistory()
        if (saved != null && saved.length() > 0) {
            restoreTranscript(view, saved)
        } else {
            view.welcome()
        }
        view.setSessionTitle(currentSessionTitle())
        // 浏览器任务跨会话常驻：恢复历史之后要把状态卡挂回来，
        // 否则切出去再切回来，卡片就凭空消失了（任务其实还在跑）
        refreshBrowserCard()
    }

    /** 拓展 tab：卡片列表页，实例只建一次（同聊天页口径）。 */
    private fun showExt() {
        onboarding = null
        stashWorkspaceScroll()
        currentTab = 2
        workspaceShowing = false
        extManageShowing = false
        // 从详情页回来时缓存可能变了（学了新词），摘要在装回前重算一次
        if (extPage == null) extPage = ExtensionsPage.build(
            act = this,
            onOpen = { id -> openExtCard(id) },
            onManage = { showExtManage() },
            settings = settings,
        )
        extPage?.refresh()
        val root = extPage?.root ?: return
        container.removeAllViews()
        container.addView(root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    /**
     * 打开一张卡片：整页覆盖在当前 tab 上（同设置页套路），底栏让位。
     * 活卡各有自己的详情模板，这里按 id 分发；注册表 [ExtCards] 里没活的 id 直接不进。
     */
    private fun openExtCard(id: String) {
        if (ExtCards.byId(id)?.live != true) return
        val store = ExtensionStore(AgentHost.workDir())
        val call = { server: String, tool: String, args: org.json.JSONObject ->
            AgentHost.callCardTool(server, tool, args)
        }
        val page: CardPage = when (id) {
            "word" -> ExtCardPage(
                act = this,
                store = store,
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
                onVocab = { showVocab() },
            )
            "weather" -> WeatherCardPage(
                act = this,
                store = store,
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
            )
            "hotboard" -> HotboardCardPage(
                act = this,
                store = store,
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
            )
            "parcel" -> ParcelCardPage(
                act = this,
                book = ParcelBook(AgentHost.workDir()),
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
            )
            "dict" -> DictionaryCardPage(
                act = this,
                store = store,
                book = DictBook(AgentHost.workDir()),
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
                onVocab = { showVocab() },
            )
            "recipe" -> RecipeCardPage(
                act = this,
                book = RecipeBook(AgentHost.workDir()),
                call = call,
                onBack = { closeExtCard() },
                onSettings = {
                    closeExtCard()
                    showSettings()
                },
                onChanged = { extPage?.refresh() },
            )
            else -> return
        }
        extCardPage?.dispose()
        extCardPage = page
        container.removeAllViews()
        container.addView(page.root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    private fun closeExtCard() {
        extCardPage?.dispose()
        extCardPage = null
        reattachChat()
    }

    /**
     * 生词本页：从卡页底部「生词本 N 个词」进入，覆盖在卡页上。
     * 关闭按原路回卡页（root 还在，直接重挂，卡页状态不丢）。
     */
    private fun showVocab() {
        vocabShowing = true
        val page = VocabPage(
            act = this,
            store = ExtensionStore(AgentHost.workDir()),
            onBack = { closeVocab() },
            onChanged = { extPage?.refresh() },
        )
        container.removeAllViews()
        container.addView(page.root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    private fun closeVocab() {
        vocabShowing = false
        val card = extCardPage
        if (card != null) {
            card.refresh()   // 生词本里可能标了掌握/移出，底部计数跟着刷新
            container.removeAllViews()
            container.addView(card.root, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        } else {
            reattachChat()
        }
        updateBottomBar()
    }

    /**
     * 卡片管理页：开关 + 排序，覆盖在拓展 tab 上（同设置页套路）。
     * 开关/排序变更后原地重建整页——六行的页面没有局部刷新的价值。
     */
    private fun showExtManage() {
        extManageShowing = true
        val page = CardManagePage(
            act = this,
            settings = settings,
            onBack = { closeExtManage() },
            onChange = {
                extDirty = true
                if (extManageShowing) showExtManage()
            },
            onSettings = {
                closeExtManage()
                showSettings()
            },
        )
        container.removeAllViews()
        container.addView(page.root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    private fun closeExtManage() {
        extManageShowing = false
        if (extDirty) {
            // 行序/显隐变了，缓存的列表实例作废，showExt 按新设置重建
            extPage = null
            extDirty = false
        }
        // 管理页只从拓展 tab 进入，关闭按原路回拓展列表
        if (currentTab == 2) showExt() else reattachChat()
    }

    /**
     * 底栏：聊天 / 工作台 / 拓展 三个 tab。竖排 wrapper 顶上一条发丝线把 tab 区
     * 和消息流划开；选中项图标+文字（不靠猜），未选中只留图标。
     */
    private fun buildBottomBar(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(View(this).apply {
            setBackgroundColor(0x140B111F)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Ui.CARD)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }
        val items = listOf(
            Triple(0, "聊天", 0),
            Triple(1, "工作台", 1),
            Triple(2, "拓展", 2),
        )
        for ((tab, label, shape) in items) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                // 涟漪按压反馈：点了看得见，不再「像没反应」
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x2E0B111F), null, null)
            }
            val icon = TabIconView(this, shape)
            val tv = Ui.text(this, label, 10f, Ui.BRAND, true).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(0, dp(2), 0, 0)
            }
            col.addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)))
            col.addView(tv)
            col.setOnClickListener {
                when (tab) {
                    0 -> showChat()
                    1 -> showWorkspace("tab")
                    else -> showExt()
                }
            }
            // 固定 48dp 高的整格点击区：文字显隐不改变格子大小，手指点歪一点也在区内
            bar.addView(col, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        wrap.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return wrap
    }

    /** 底栏显隐与选中态：覆盖页（设置/定时任务/阅读页/onboarding）或键盘弹出时整条让位。 */
    private fun updateBottomBar() {
        if (!::bottomBar.isInitialized) return
        val covered = onboarding != null || settingsShowing ||
            scheduledShowing || artifactShowing || browserShowing || extCardPage != null ||
            extManageShowing || vocabShowing || imeShowing
        bottomBar.visibility = if (covered) View.GONE else View.VISIBLE
        val bar = bottomBar.getChildAt(1) as? LinearLayout ?: return
        for (i in 0 until bar.childCount) {
            val col = bar.getChildAt(i) as? LinearLayout ?: continue
            val icon = col.getChildAt(0) as? TabIconView ?: continue
            val tv = col.getChildAt(1) as? TextView ?: continue
            val selected = i == currentTab
            icon.tint = if (selected) Ui.BRAND else Ui.INK3
            icon.alpha = if (selected) 1f else 0.55f
            tv.visibility = if (selected) View.VISIBLE else View.GONE
        }
    }

    /** 当前会话的标题，给顶栏胶囊用；还没起名（新会话）就显示「新对话」。 */
    private fun currentSessionTitle(): String {
        val cur = AgentHost.currentSessionId()
        return AgentHost.listSessions().firstOrNull { it.id == cur }?.title ?: "新对话"
    }

    /**
     * 从这里分叉：把这条回答之前的全部内容复制进一个新对话，原对话一字不动。
     *
     * 分叉点是界面记下的历史下标；找不到（旧会话、历史被压缩过）就让 AgentHost
     * 按正文找回同一条回答，还找不到就明说没成，绝不切出一条内容不对的会话。
     */
    private fun forkHere(index: Int, answer: String) {
        val id = AgentHost.forkFrom(index, answer, currentSessionTitle())
        if (id == null) {
            toast("没分成：这条回答还没进历史，等这轮结束再试")
            return
        }
        // 新会话的历史 = 分叉点之前的内容，重画就是「接着那段往下聊」的样子
        showChat()
        toast("已分叉到新对话，原对话还在「☰」里")
    }

    /**
     * 把持久化的历史画回消息流。截图的 base64 没存（太大），只留一条说明；
     * 工具卡按 tool_call_id 配对结果，折叠状态与实时跑完一致。
     *
     * 数据源有两条：**流水账优先**（全量、带照片、不受压缩截断），老会话回退模型历史。
     */
    private fun restoreTranscript(view: ChatUi, history: org.json.JSONArray) {
        // 流水账是只追加、永不压缩的那份记录——豆包/DeepSeek 那种「往回翻全都在」
        // 靠的就是它。压缩摘要、240 条截断只作用于模型视角的 history，动不到这里。
        // 升级前的老会话流水账没记全（或还没记），回退到老渲染兜底。
        val sid = AgentHost.currentSessionId()
        val entries = if (sid != null) Transcript.read(this, sid) else emptyList()
        val chatEntries = entries.filter { e ->
            when (e.optString("type")) {
                "user", "assistant", "tool", "error" -> true
                else -> false
            }
        }
        // 至少有一条真消息（user/assistant）才走流水账：只有 tool/error 的空壳不如老路径。
        // user 带 photos（纯图消息，气泡不写字）也算——text 空不算假消息，
        // 误判会掉进 model-history 兜底渲染，用户发的照片就消失了。
        val hasChat = chatEntries.any {
            when (it.optString("type")) {
                "user" -> it.optString("text").isNotBlank() || it.optJSONArray("photos") != null
                "assistant" -> it.optString("text").isNotBlank()
                else -> false
            }
        }
        if (hasChat) {
            restoreFromTranscript(view, chatEntries)
            return
        }
        restoreFromModelHistory(view, history)
    }

    /**
     * 从流水账画全量历史。照片按文件名从磁盘解码（后台线程，几张 JPEG 别卡主线程）。
     * 分叉锚点传 -1：按正文找回回答的位置（AgentHost.forkFrom 自带兜底）。
     */
    private fun restoreFromTranscript(view: ChatUi, entries: List<JSONObject>) {
        val photoNames = LinkedHashSet<String>()
        for (e in entries) {
            val arr = e.optJSONArray("photos") ?: continue
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let { photoNames.add(it) }
            }
        }
        Thread {
            val bitmaps = HashMap<String, Bitmap>()
            for (name in photoNames) {
                val f = java.io.File(java.io.File(filesDir, "photos"), name)
                if (!f.exists()) continue
                runCatching { BitmapFactory.decodeFile(f.absolutePath) }
                    .getOrNull()?.let { bitmaps[name] = it }
            }
            runOnUiThread { paintTranscript(view, entries, bitmaps) }
        }.start()
    }

    private fun paintTranscript(view: ChatUi, entries: List<JSONObject>, bitmaps: Map<String, Bitmap>) {
        val answers = StringBuilder()
        for ((ei, e) in entries.withIndex()) {
            when (e.optString("type")) {
                "user" -> {
                    val photos = ArrayList<Bitmap>()
                    val arr = e.optJSONArray("photos")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            bitmaps[arr.optString(i)]?.let { photos.add(it) }
                        }
                    }
                    val text = AgentLoop.visibleUserText(e.optString("text"))
                    // 空文字又没照片的条目（理论上不该有）不画，省一条空气泡
                    if (text.isNotEmpty() || photos.isNotEmpty()) {
                        view.collapseTurn()
                        view.addUser(text, photos)
                    }
                }
                "assistant" -> {
                    val text = e.optString("text")
                    if (text.isBlank()) continue
                    view.addAssistant(text, -1)
                    view.closeAssistant()
                    // 只有最终回答才参与「按名字补产物卡」：中途说明里照样会提脚本名
                    // （「find_fonts.py 写好了」），全扫进来，重进一次就堆回一屏
                    // 中间产物卡（2026-11-24 实录）。最终回答 = 后面不再跟工具调用。
                    val midTurn = entries.getOrNull(ei + 1)?.optString("type") == "tool"
                    if (!midTurn) answers.append(text).append('\n')
                }
                "tool" -> {
                    val name = e.optString("name")
                    val args = runCatching { JSONObject(e.optString("args")) }
                        .getOrDefault(JSONObject())
                    view.addTool(toolLabel(name), compactArgs(args))
                    val okFlag = e.optBoolean("ok", true)
                    val result = e.optString("result")
                    view.finishTool(okFlag, toolSummary(result), prettyResult(result))
                    // 写文件类工具补产物卡——但只补登记过的成品，和实时路径
                    // （AgentLoop 只给 isDelivered 的出卡）同一份判定；中间脚本
                    // 靠上面的最终回答点名兜底。不滤的话重进一次堆一屏。
                    if (okFlag && (name == "fs_write" || name == "fs_edit")) {
                        val p = Regex("\"path\"\\s*:\\s*\"([^\"]+)\"").find(result)
                            ?.groupValues?.get(1).orEmpty()
                        if (p.isNotEmpty() && AgentHost.isDeliveredArtifact(p)) view.addArtifact(p)
                    }
                }
                "error" -> {
                    view.collapseTurn()
                    view.addAssistant("（那次任务出错了：" + e.optString("message") + "）")
                    view.closeAssistant()
                }
            }
        }
        revealMentionedArtifacts(answers.toString())
        view.collapseTurn()
    }

    private fun restoreFromModelHistory(view: ChatUi, history: org.json.JSONArray) {
        val resultsById = HashMap<String, String>()
        for (i in 0 until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") == "tool") {
                resultsById[m.optString("tool_call_id")] = m.optString("content")
            }
        }
        val answers = StringBuilder()
        for (i in 0 until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "user" -> {
                    val content = m.opt("content")
                    if (content is String) {
                        // 压缩摘要（系统注入的，不是用户说的）：画成居中注记行。
                        // 只显示目标和折叠量，过程行是给模型看的流水账，人看没意义。
                        if (AgentLoop.isSummaryMessage(m)) {
                            // 套娃摘要（旧版 bug 的存量数据）：剥到最内层拿原始任务；
                            // 剥出来还是摘要头（被截断、原始目标丢了）就不显示目标。
                            val goal = AgentLoop.summaryGoalOf(content)
                            val clean = goal.isNotEmpty() && !goal.startsWith(AgentLoop.SUMMARY_PREFIX)
                            view.addNote(
                                if (clean) "—— 早期消息已压缩，任务目标：$goal ——"
                                else "—— 此处早期消息已压缩成摘要 ——"
                            )
                            continue
                        }
                        // 带文件的历史：正文只给过模型，气泡里逐份裁掉，留一句「含文件 a、b」。
                        // 一次分享多个文件时历史里会有好几个同样的标记，只认第一个会把
                        // 后面的正文整段留在气泡里——所以按标记切，名字全列出来。
                        val marker = "\n---\n【用户附上文件："
                        val shown = AgentLoop.visibleUserText(if (content.contains(marker)) {
                            val head = content.substringBefore(marker).trim()
                            val names = content.split(marker).drop(1)
                                .map { it.substringBefore("】").trim() }
                                .filter { it.isNotEmpty() }
                            "$head（含文件 ${names.joinToString("、")}）".trim()
                        } else content)
                        if (shown.isNotEmpty()) {
                            // 上一轮在这里收尾：过程收进一个折叠行，跟跑完时同一个形态
                            view.collapseTurn()
                            view.addUser(shown)
                        }
                    } else if (content is org.json.JSONArray) {
                        // 多模态消息（用户发的图片 / 屏幕截图）：只还原文字部分，
                        // base64 不进界面也不进气泡，末尾标一句「含图片」让上下文说得通。
                        val text = StringBuilder()
                        var hasImage = false
                        for (j in 0 until content.length()) {
                            val part = content.optJSONObject(j) ?: continue
                            if (part.optString("type") == "text") text.append(part.optString("text"))
                            if (part.optString("type") == "image_url") hasImage = true
                        }
                        val shown = AgentLoop.visibleUserText(text.toString())
                        if (shown.isNotEmpty()) {
                            // 上一轮在这里收尾：过程收进一个折叠行，跟跑完时同一个形态
                            view.collapseTurn()
                            view.addUser(if (hasImage) "$shown（含图片）" else shown)
                        }
                    }
                }
                "assistant" -> {
                    // 思考先于正文出现：当时它就是在回答之前想的，顺序不能倒。
                    // 只有工具调用的轮次也照样有思考，所以这段放在判断 content 之前。
                    val think = m.optString(AgentLoop.THINK_KEY, "")
                    if (think.isNotEmpty()) view.addThinkingHistory(think)
                    val calls = m.optJSONArray("tool_calls")
                    val content = m.opt("content")
                    if (content is String && content.isNotEmpty()) {
                        // 带上历史下标：长按菜单的「从这里分叉」按它切历史
                        view.addAssistant(content, i)
                        view.closeAssistant()
                        // 只有无 tool_calls 的 assistant 才是最终回答。带调用的中途
                        // 说明照样会提脚本名，全扫进来恢复时就堆一屏中间产物卡
                        // （2026-11-24 实录；实时路径只扫 finalText，这里对齐它）。
                        if (calls == null) answers.append(content).append('\n')
                    }
                    val callList = calls ?: continue
                    for (j in 0 until callList.length()) {
                        val call = callList.optJSONObject(j) ?: continue
                        val fn = call.optJSONObject("function") ?: continue
                        val name = fn.optString("name")
                        val args = runCatching { JSONObject(fn.optString("arguments")) }
                            .getOrDefault(JSONObject())
                        view.addTool(toolLabel(name), compactArgs(args))
                        val result = resultsById[fn.optString("id")] ?: ""
                        // 失败判定走解析：org.json 键序不定，ok 未必排在串首，
                        // startsWith 会把失败当成功（子代理熔断静默失效就是它）
                        val okFlag = runCatching { JSONObject(result).optBoolean("ok", true) }
                            .getOrDefault(true)
                        view.finishTool(
                            okFlag,
                            toolSummary(result),
                            prettyResult(result),
                        )
                        // 产物卡跟着历史画回来，但只补登记过的成品——与实时路径
                        // （AgentLoop 只给 isDelivered 的出卡）同一份判定；中间脚本
                        // 靠最终回答点名兜底。不滤的话重进一次堆一屏中间产物。
                        if (name == "fs_write" || name == "fs_edit") {
                            val p = runCatching { JSONObject(result).optString("path") }
                                .getOrNull().orEmpty()
                            if (okFlag && p.isNotEmpty() && AgentHost.isDeliveredArtifact(p)) {
                                view.addArtifact(p)
                            }
                        }
                    }
                }
            }
        }
        // 兜底：上下文压缩可能把 fs_write 的 tool 消息折掉了，光靠结果补不回卡片。
        // 把历史里所有回答扫一遍，认出工作台里真实存在的文件补卡——
        // 「闪退重启后产物卡消失」就是这么来的，光修渲染不够，入口也得还在。
        revealMentionedArtifacts(answers.toString())
        // 最后一段对话没有下一条 user 消息来触发收拢，在这里补上
        view.collapseTurn()
    }

    // ---------------------------------------------------------------- 登录

    private fun startLogin() {
        board()?.setLoginWaiting(true)
        Thread {
            AgentHost.login(
                openUrl = { url ->
                    runOnUiThread {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (e: Exception) {
                            toast("打不开浏览器，请手动访问：\n$url")
                        }
                    }
                },
                onDone = { ok, message ->
                    runOnUiThread {
                        if (ok) {
                            settings.lastAccountName = AgentHost.accountName
                            board()?.setLoginDone(AgentHost.accountName)
                        } else {
                            board()?.setLoginWaiting(false)
                            toast(message)
                        }
                    }
                }
            )
        }.start()
    }

    // ---------------------------------------------------------------- 对话

    /**
     * 发送。气泡里显示的是 [text]；[filePayload] 不为空时表示带了文件附件，
     * 给模型的历史用 payload（含文件正文），界面上只留用户那句话。
     * [images] 是这次附带的照片（data URL，可多张）。
     */
    private fun send(text: String, images: List<String>? = null, filePayload: String? = null) {
        val view = chat ?: return
        // ensureSessionId：删掉当前会话后直接发消息也能拿到 id，和 ask 里用的是同一个
        val sid = AgentHost.ensureSessionId()
        // 只挡「这个会话」：别的会话在跑不影响这里开新一轮（并行多对话）。
        if (AgentHost.isBusy(sid)) {
            toast("这个会话还在跑，先点停止，或者开个新会话并行")
            return
        }
        val toModel = filePayload ?: text
        // 发图问话不需要操控手机（「这张图里是什么」），无障碍关了也放行；
        // 但只要模型想动手机，工具会报错——所以纯问图/发文件才走这条捷径。
        val withAttachment = !images.isNullOrEmpty() || filePayload != null
        if (!withAttachment && !accessibilityOn) {
            // 授权过的话，这大概率是刚被系统摘掉：给一次机会让 keeper 写回来，别急着让人去翻设置。
            if (A11yKeeper.granted(this)) {
                A11yKeeper.check(this, force = true)
                view.addAssistant("无障碍刚被系统关掉了，我正在把它写回来。\n两秒后再发一次就行。")
            } else {
                view.addAssistant("无障碍没开，我现在看不到你的屏幕，也没法点。开一下再试。")
                view.setOffline(true)
            }
            return
        }
        // 开关开着、服务还没绑上：系统刚把它拉起来，再等一会儿就能用。
        // 这时候直接跑任务，每个工具都会报 NO_ACCESSIBILITY，白白烧一轮 token。
        if (!withAttachment && !connected()) {
            A11yKeeper.check(this, force = true)
            view.addAssistant("无障碍开关是开的，但服务还没就绪。等一秒钟再发一次就行。")
            return
        }
        stream.setLength(0)
        streamMark = 0
        view.addUser(text, photoUrls = images ?: emptyList())
        if (withAttachment) view.clearPendingImage()
        view.resetFooter()
        view.setRunning(true, "正在准备…")
        running = true
        uiSession = sid
        // 照片落盘：流水账是全量历史的显示源，图片必须以文件形式留下来，
        // 不然恢复会话时只剩「（含图片）」一行字——用户发过的照片就再也看不到了。
        // dataUrl 本身就是压好的 JPEG，解码写文件是毫秒级，不值得为它开线程。
        val photoFiles = savePhotoFiles(sid, images)
        AgentHost.ask(toModel, sessionListener(sid), images, displayText = text, photoFiles = photoFiles)
    }

    /**
     * 把这次附带的照片存进 filesDir/photos/，返回文件名列表（按发送顺序）。
     * 文件名带会话 id 前缀：删会话时 AgentHost 按前缀清理，不留孤儿文件。
     * 单张解码失败不影响其余——少一张图总好过整条消息发不出去。
     */
    private fun savePhotoFiles(sid: String, images: List<String>?): List<String> {
        if (images.isNullOrEmpty()) return emptyList()
        val dir = java.io.File(filesDir, "photos").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val saved = ArrayList<String>()
        for ((i, dataUrl) in images.withIndex()) {
            val payload = dataUrl.substringAfter(',', "")
            if (payload.isEmpty()) continue
            val f = java.io.File(dir, "$sid-$stamp-$i.jpg")
            val ok = runCatching {
                f.writeBytes(android.util.Base64.decode(payload, android.util.Base64.NO_WRAP))
            }.isSuccess
            if (ok) saved.add(f.name)
        }
        return saved
    }

    // ---------------------------------------------------------------- 附件

    /** 拍照 / 相册：拿系统界面选图，回来后压成 data URL 挂到待发区。 */
    private fun pickPhoto(camera: Boolean) {
        val intent = if (camera) AttachPicker.cameraIntent(this) else AttachPicker.galleryIntent()
        if (intent == null) {
            toast("这台设备上没有可用的相机应用")
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, if (camera) AttachPicker.REQ_CAMERA else AttachPicker.REQ_GALLERY)
        } catch (e: Exception) {
            toast("打不开：${e.message ?: "没有可用的应用"}")
        }
    }

    /** 文件：系统文件选择器，md/txt/代码/docx/pptx/pdf/zip 都从这进。 */
    private fun pickFile() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(AttachPicker.fileIntent(), AttachPicker.REQ_FILE)
        } catch (e: Exception) {
            toast("打不开文件选择器：${e.message ?: "没有可用的应用"}")
        }
    }

    @Deprecated("startActivityForResult 是旧 API，但工程不引 androidx，够用且零依赖")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uris: List<android.net.Uri> = when (requestCode) {
            AttachPicker.REQ_CAMERA -> listOfNotNull(AttachPicker.lastCamera())
            // 多选：clipData 里是全部勾选的；单选/老机型回退到 data.data
            AttachPicker.REQ_GALLERY -> {
                val list = ArrayList<android.net.Uri>()
                val clip = data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { list.add(it) }
                    }
                }
                if (list.isEmpty()) data?.data?.let { list.add(it) }
                list
            }
            AttachPicker.REQ_FILE -> listOfNotNull(data?.data)
            else -> return
        }
        if (uris.isEmpty()) return
        // 解码 / 抽取是纯 CPU 活，放主线程会卡一下（大文件能卡半秒）
        Thread {
            if (requestCode == AttachPicker.REQ_FILE) {
                receiveFile(uris.first())
            } else {
                val picked = ArrayList<AttachPicker.Picked>()
                for (u in uris) {
                    if (picked.size >= MAX_ATTACH_IMAGES) {
                        runOnUiThread { toast("一次最多带 $MAX_ATTACH_IMAGES 张，已取前 $MAX_ATTACH_IMAGES 张") }
                        break
                    }
                    AttachPicker.pick(this, u)?.let { picked.add(it) }
                }
                runOnUiThread {
                    if (picked.isEmpty()) {
                        toast("这些图都读不出来，换几张试试")
                    } else {
                        chat?.setPendingImages(picked)
                        if (picked.size == 1) toast("读好了，补一句话就能发")
                    }
                }
            }
            AttachPicker.cleanup(this)
        }.start()
    }

    /**
     * 文件选好了：拷进 cache → 按类型抽内容 → 挂到待发区。
     * 文本类直读，docx/pptx 抽 Markdown，PDF 渲染成图走视觉通道；
     * 其余格式明说支持范围，不让模型收一份乱码。
     */
    private fun receiveFile(uri: android.net.Uri) {
        val name = AttachPicker.displayName(this, uri, "文件")
        val local = AttachPicker.copyToCache(this, uri, name)
        if (local == null) {
            runOnUiThread { toast("文件太大或读不了（上限 20MB）") }
            return
        }
        val kind = FileText.route(name)
        if (kind == "pdf") {
            renderPdf(local, name)
            AttachPicker.cleanup(this)
            return
        }
        // zip 走 dsh-Go 的路数：不替模型读包，把真文件放进工作台、给它 zip_unpack
        // 让它自己解压自己浏览。附件文本只带条目清单（路径）+ 存放位置。
        if (kind == "zip") {
            val uploads = java.io.File(AgentHost.workDir(), "uploads").apply { mkdirs() }
            val stored = java.io.File(uploads, "z${System.currentTimeMillis()}_${local.name}")
            runCatching { local.copyTo(stored, overwrite = true) }
                .onFailure {
                    runOnUiThread { toast("zip 存进工作台失败：${it.message?.take(50)}") }
                    AttachPicker.cleanup(this)
                    return
                }
            val ex = FileText.extract(local, name)
            runOnUiThread {
                chat?.setPendingFile(
                    name,
                    ex.text + "\n\n〔这个 zip 已存到工作台 uploads/${stored.name}。" +
                        "要读包内文件：zip_unpack 解压（可整包或按 entry 单解）后用 fs_list/fs_read 浏览〕",
                )
                toast("读好了，补一句话就能发")
            }
            AttachPicker.cleanup(this)
            return
        }
        val ex = FileText.extract(local, name)
        runOnUiThread {
            when {
                ex.kind == "unsupported" -> toast(ex.text)
                ex.text.isBlank() -> toast("这个文件里读不出文字，换一份试试")
                else -> {
                    chat?.setPendingFile(name, ex.text)
                    toast("读好了，补一句话就能发")
                }
            }
        }
        AttachPicker.cleanup(this)
    }

    // ---------------------------------------------------------------- 分享入口

    /** 分享文件的大小上限。全类型接之后最常见的超限就是视频，明确人话拒绝，不默默失败。 */
    private val SHARE_MAX_BYTES = 50L * 1024 * 1024

    /**
     * 一次分享里所有文件正文加起来的字数上限。
     *
     * 单份已经被 [FileText.MAX_CHARS]（48,000）截过，但多份加起来没上限：
     * 一次分享五个大文件就是二十多万字直接进上下文，等于开局就顶到压缩线。
     * 超出的那份降级成一行路径备注，模型要读就自己 fs_read——总比整轮直接被压掉强。
     */
    private val PENDING_TEXT_TOTAL_MAX = 96_000

    /**
     * 别的 App 分享进来（SEND / SEND_MULTIPLE，全类型接）。
     *
     * 两个入口都会走到这里：分享面板冷启动时 intent 在 onCreate 里，
     * 月溯正开着时在 onNewIntent 里——只接一处，另一种情况就是静默丢内容。
     *
     * 最关键的一条：分享来的 content:// 只在对方授权那一刻能读，**必须立刻拷走字节**，
     * 之后只用工作台里的路径。所以解析放后台线程紧跟着做，不在 UI 队列里排队。
     *
     * 第一版只「接住 + 挂草稿」，不替用户猜意图：文字进输入框、图挂待发区、
     * 文件存工作台后把路径挂进输入框——用户补一句话再发（和语音听写同一个哲学）。
     */
    private fun maybeHandleShare(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        // 消费完清掉 action：转屏/重建时 getIntent() 还是同一份，不清会重复导入一遍
        runCatching { intent.action = null }
        setIntent(intent)

        // 分享进来通常是一件新事：开新会话挂草稿（newChat 同款语义：旧会话在跑也继续跑）
        container.post {
            // 工作台现在是 tab：分享当新事处理时把它收掉（showChat 会切回聊天 tab）
            workspaceShowing = false
            if (settingsShowing) closeSettings()
            if (artifactShowing) closeArtifact()
            showChat()
            newChat()
        }

        Thread {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            // EXTRA_STREAM 按规范是 ArrayList（SEND 单张也在数组里）；有些 App 塞单个 Uri，都认
            @Suppress("DEPRECATION")
            val streams: List<Uri> = runCatching {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    ?: intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { listOf(it) }
                    ?: emptyList<Uri>()
            }.getOrDefault(emptyList())

            // 图先走视觉路（AttachPicker.pick 解不出来的一律当文件，不信 mime——
            // 网上不少「图片」挂着 application/octet-stream 的名）
            val picked = ArrayList<AttachPicker.Picked>()
            val fileUris = ArrayList<Uri>()
            var imgDropped = 0
            for (u in streams) {
                val p = runCatching { AttachPicker.pick(this, u) }.getOrNull()
                if (p != null) {
                    if (picked.size < MAX_ATTACH_IMAGES) picked.add(p) else imgDropped++
                } else {
                    fileUris.add(u)
                }
            }

            // 非图的流：立刻拷进工作台 uploads/。纯文本/office 抽正文挂待发区，
            // pdf/zip/不认识的存路径、只留一行备注。
            //
            // 为什么正文不再拼进输入框：那样等于全文进了用户消息——每轮重发、参与压缩，
            // 一份几万字的文件直接把人顶到压缩线；而输入框里堆着半屏正文，用户也没法
            // 往上补自己那句话。待发区本来就有这条路（附件选择器在用），正文只留在内存，
            // 发送时才随 payload 进模型历史。
            val pendingFiles = ArrayList<Pair<String, String>>() // (名字, 正文)
            var pendingChars = 0
            val shortNotes = ArrayList<String>() // 只留路径的一行行备注
            var overLimit = 0
            var fileFail = 0
            val uploads = java.io.File(AgentHost.workDir(), "uploads").apply { mkdirs() }
            // 名字里光有毫秒时间戳不够：一次分享里两个同名文件（两个文件夹都叫 report.pdf）
            // 会在同一毫秒内处理，第二个把第一个覆盖掉。序号保证批内唯一。
            var fi = 0
            for (u in fileUris) {
                val name = AttachPicker.displayName(this, u, "文件")
                val safe = name.substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("[\\\\/:*?\"<>|]+"), "_").take(80).ifEmpty { "file" }
                val stored = java.io.File(uploads, "share_${System.currentTimeMillis()}_${fi}_$safe")
                fi++
                val copied = runCatching {
                    contentResolver.openInputStream(u)?.use { src ->
                        java.io.FileOutputStream(stored).use { dst ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            var over = false
                            while (true) {
                                val n = src.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > SHARE_MAX_BYTES) { over = true; break }
                                dst.write(buf, 0, n)
                            }
                            if (over) "over" else if (stored.length() > 0) "ok" else "empty"
                        }
                    } ?: "fail"
                }.getOrDefault("fail")
                if (copied == "over") { overLimit++; stored.delete(); continue }
                if (copied != "ok") { fileFail++; continue }

                val rel = "uploads/${stored.name}"
                when (val kind = FileText.route(name)) {
                    // PDF 正文走渲染通道。整次分享只有一个文件且是 PDF 时直接复用
                    // renderPdf（≤上限整本拼长图挂待发区，超了弹选页框）——「分享一篇
                    // 文档让月溯看看」是最常见场景，不该让用户再手动发一次。
                    "pdf" -> if (fileUris.size == 1 && picked.isEmpty()) {
                        shortNotes.add(
                            "〔分享的 PDF《$name》已存到工作台 $rel，正文按页渲染成图挂在待发区〕")
                        renderPdf(stored, name)
                    } else {
                        // 混着图/多文件时不动视觉通道（待发区一次只有一份图，别互相顶掉），存路径指路
                        shortNotes.add(
                            "〔分享的 PDF《$name》已存到工作台 $rel；要读内容可从工作台打开，或重新发一次这个文件〕")
                    }
                    // 不认识的类型不拦、不猜：存下来，模型自己看着办
                    "unsupported" -> shortNotes.add(
                        "〔分享的文件 $name 已存到工作台 $rel（约 ${stored.length() / 1_000_000} MB），月溯读不了这类内容〕")
                    else -> {
                        val ex = FileText.extract(stored, name)
                        // zip 的解压指引跟正文拼在一起（和附件选择器同一条路），
                        // 不另起一行备注：进了待发区还往输入框塞提示，用户不补话直接发，
                        // 气泡里就冒出一段技术黑话。
                        val body = if (kind == "zip") {
                            ex.text + "\n\n〔这个 zip 已存到工作台 $rel。" +
                                "要读包内文件：zip_unpack 解压后用 fs_list/fs_read 浏览〕"
                        } else ex.text
                        when {
                            body.isBlank() -> shortNotes.add("〔$name 已存到工作台 $rel，但读不出文字内容〕")
                            // 总量再卡一道：单文件有 FileText.MAX_CHARS 截断，多文件一起发
                            // 还得防「一次把上下文灌爆」。超了的降级成路径，模型自己 fs_read。
                            pendingChars + body.length <= PENDING_TEXT_TOTAL_MAX -> {
                                pendingFiles.add(name to body)
                                pendingChars += body.length
                            }
                            else -> shortNotes.add("〔$name 已存到工作台 $rel（正文太长，这次只发了路径）〕")
                        }
                    }
                }
            }

            runOnUiThread {
                // 顺序不能反：setPendingImages 会清掉待发文件（选择器单选语义），
                // 所以先挂图、再挂文件——分享时两者可以同时出现在待发区。
                if (picked.isNotEmpty()) chat?.setPendingImages(picked)
                if (pendingFiles.isNotEmpty()) {
                    chat?.setPendingFiles(pendingFiles.map { PendingFile(it.first, it.second) })
                }
                // 输入框只留：用户随分享带过来的那句话 + 路径备注。
                // 正文一律不进输入框，有待发文件时留空等用户补一句。
                val bits = ArrayList<String>()
                if (text.isNotEmpty()) bits.add(text)
                bits.addAll(shortNotes)
                if (bits.isNotEmpty()) {
                    chat?.setVoiceText(bits.joinToString("\n"))
                    // 没有待发附件时顺手聚焦：纯文字分享可以直接改字发出去
                    if (picked.isEmpty() && pendingFiles.isEmpty()) chat?.focusInput()
                }
                if (picked.isEmpty() && pendingFiles.isEmpty() && bits.isEmpty()) {
                    toast("这条分享里没有能接住的内容")
                }
                if (imgDropped > 0) toast("一次最多带 $MAX_ATTACH_IMAGES 张，多出的 $imgDropped 张没接")
                if (overLimit > 0) toast("$overLimit 个文件超过 50MB，没接住")
                if (fileFail > 0) toast("$fileFail 个文件拷不进来（对方可能已退出分享）")
            }
            AttachPicker.cleanup(this)
        }.start()
    }

    /**
     * PDF 没有本地文字抽取，用系统的 PdfRenderer 把页渲染成位图，竖着拼成一张长图
     * 走视觉通道。页数在 [MAX_PDF_PAGES] 以内直接整本拼；超过就先问用户要哪几页——
     * 拼图越拼越长，视觉模型会把长图整体压糊，与其悄悄丢页不如让用户圈范围。
     */
    private fun renderPdf(file: java.io.File, name: String) {
        val total = try {
            android.os.ParcelFileDescriptor.open(
                file, android.os.ParcelFileDescriptor.MODE_READ_ONLY
            ).use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (e: Exception) {
            runOnUiThread { toast("PDF 打不开：${e.message?.take(60) ?: "文件可能损坏"}") }
            return
        }
        if (total <= MAX_PDF_PAGES) {
            renderPdfPages(file, name, (1..total).toList(), total)
            return
        }
        runOnUiThread { askPdfRange(file, name, total) }
    }

    /**
     * 超过单次上限的 PDF：弹输入框让用户挑页码范围（1 基，"7-12" 或 "1-3,8"）。
     * 填错不猜意图，提示重选；取消就把这次的缓存清掉。
     */
    private fun askPdfRange(file: java.io.File, name: String, total: Int) {
        val pad = dp(20)
        val box = android.widget.EditText(this).apply {
            setText("1-$MAX_PDF_PAGES")
            setSingleLine(true)
            textSize = 15f
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(pad, dp(12), pad, dp(12))
            setSelectAllOnFocus(true)
        }
        val wrap = android.widget.FrameLayout(this).apply {
            addView(box)
        }
        Dlg.alert(this) {
            title = "选页码范围"
            message = "《$name》共 $total 页。页数太多拼成一张长图会被压糊，一次最多带 $MAX_PDF_PAGES 页——填页码或范围（如 7-12，也可写 1-3,8）。"
            view = wrap
            positive = "发送"
            onPositive = {
                val pages = FileText.parsePages(box.text.toString(), total, MAX_PDF_PAGES)
                if (pages == null) {
                    toast("页码没看懂（例：7-12），重新发一次文件再选")
                    AttachPicker.cleanup(this@MainActivity)
                } else {
                    Thread { renderPdfPages(file, name, pages, total) }.start()
                }
            }
            negative = "取消"
            onNegative = { AttachPicker.cleanup(this@MainActivity) }
            onCancel = { AttachPicker.cleanup(this@MainActivity) }
        }
    }

    /** 把选定页渲染拼图。pages 是 1 基页码，来自整本或用户圈的范围。 */
    private fun renderPdfPages(file: java.io.File, name: String, pages: List<Int>, total: Int) {
        try {
            val pfd = android.os.ParcelFileDescriptor.open(
                file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = android.graphics.pdf.PdfRenderer(pfd)
            val n = pages.size
            var stitched: android.graphics.Bitmap? = null
            var canvas: android.graphics.Canvas? = null
            var y = 0
            for (pageNo in pages) {
                renderer.openPage(pageNo - 1).use { page ->
                    val scale = PDF_PAGE_WIDTH.toFloat() / page.width
                    val w = PDF_PAGE_WIDTH
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                    val pageBmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    pageBmp.eraseColor(android.graphics.Color.WHITE)
                    page.render(pageBmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    stampPageNo(pageBmp, pageNo)
                    if (stitched == null) {
                        stitched = android.graphics.Bitmap.createBitmap(
                            w, h * n, android.graphics.Bitmap.Config.ARGB_8888)
                        stitched!!.eraseColor(android.graphics.Color.WHITE)
                        canvas = android.graphics.Canvas(stitched!!)
                    }
                    canvas!!.drawBitmap(pageBmp, 0f, y.toFloat(), null)
                    y += h
                    pageBmp.recycle()
                }
            }
            renderer.close()
            pfd.close()
            val bmp = stitched
            if (bmp == null) {
                runOnUiThread { toast("这个 PDF 一页都渲染不出来，可能是加密的") }
                return
            }
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            val dataUrl = "data:image/jpeg;base64," +
                android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            val thumb = android.graphics.Bitmap.createScaledBitmap(
                bmp, 220, (220f * bmp.height / bmp.width).toInt().coerceAtLeast(1), true)
            val span = if (n == 1) "第 ${pages[0]} 页" else "第 ${pages.first()}-${pages.last()} 页"
            val label = if (n < total) "$name · $span（共 $total 页）" else name
            runOnUiThread {
                chat?.setPendingImages(listOf(AttachPicker.Picked(dataUrl, thumb, label)))
                if (n < total) toast("带了 $n 页（共 $total 页），要别的页重新发一次文件选范围")
            }
        } catch (e: Exception) {
            runOnUiThread { toast("PDF 打不开：${e.message?.take(60) ?: "文件可能损坏"}") }
        }
    }

    /** 每页右上角盖一枚「第 N 页」角标：模型引用页码、用户核对范围都靠它。 */
    private fun stampPageNo(bmp: android.graphics.Bitmap, pageNo: Int) {
        val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x88000000.toInt()
        }
        val fg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 30f
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val label = "第 $pageNo 页"
        val rf = android.graphics.RectF(
            bmp.width - fg.measureText(label) - 46f, 18f, bmp.width - 18f, 66f)
        val c = android.graphics.Canvas(bmp)
        c.drawRoundRect(rf, 24f, 24f, bg)
        c.drawText(label, rf.centerX(), rf.centerY() - (fg.ascent() + fg.descent()) / 2f, fg)
    }

    /**
     * 给每次任务配一个「认会话」的监听器：只有事件属于**当前显示的会话**才画到界面上。
     * 后台会话的事件不进界面——它们留在自己 Runtime 的历史里，切回去时整段恢复。
     * 没有这层，两个会话并行时对方的回复会串到眼前这个对话里。
     */
    private fun sessionListener(sid: String): AgentLoop.Listener = object : AgentLoop.Listener {
        private val mine: Boolean get() = AgentHost.currentSessionId() == sid && uiSession == sid

        override fun onText(delta: String) = post { if (mine) uiOnText(delta) }
        // 思考增量：不显示的话，用户面对的就是几秒纯空白，感觉「卡住了」
        override fun onThinking(delta: String) = post { if (mine) uiOnThinking(delta) }
        override fun onToolStart(name: String, args: JSONObject) = post { if (mine) uiOnToolStart(name, args) }
        override fun onToolEnd(name: String, args: JSONObject, result: String, ok: Boolean) = post { if (mine) uiOnToolEnd(name, result, ok) }
        override fun onImage(dataUrl: String) = post { if (mine) uiOnImage(dataUrl) }

        // 每轮结束就落一次盘：App 中途被杀（闪退、系统回收）最多丢当前这轮，
        // 不会再像之前那样「闪退一次，整段对话和产物卡全没了」。
        override fun onTurnEnd(turn: Int) {
            AgentHost.saveSession(sid)
            // 这一轮的文本已经落地，重来时的回退点就该推到这儿。
            // 用 post 保证「回退点」一定排在 onText 的队列之后，不会抢在文本前面。
            post { streamMark = stream.length }
        }

        /** 网络层退避重发：界面必须说一句，否则就是一段没有任何动静的空白。 */
        override fun onRetry(why: String) = post { if (mine) chat?.setRunningText(why) }

        /** 这一轮作废重来：撤掉已经流出来的半截，重试的内容从头写。 */
        override fun onRestart() = post { if (mine) uiOnRestart() }

        /**
         * 后台子代理的进度。
         *
         * 只更新状态条那一行字，绝不进气泡：子代理的中间过程不是主线说的话，
         * 混进去用户会以为「它怎么开始自己聊起来了」。
         */
        override fun onSubProgress(note: String) = post { if (mine) chat?.setRunningText(note) }

        override fun onCompact(removed: Int, kept: Int) = post {
            if (mine) toast("较早的 $removed 条消息已折叠，保留最近 $kept 条")
        }

        override fun onArtifact(path: String) {
            AgentHost.saveSession(sid)
            post { if (mine) chat?.addArtifact(path) }
        }

        override fun onOpenHtml(path: String) {
            AgentHost.saveSession(sid)
            post { if (mine) showArtifactPreview(path) }
        }

        override fun onFinished(finalText: String, turns: Int, toolCalls: Int) = post {
            if (mine) {
                uiOnFinished(finalText)
            } else {
                toast("后台会话完成了，去「☰」里看结果")
            }
        }

        override fun onError(message: String) = post {
            if (mine) {
                uiOnError(message)
            } else {
                toast("后台会话出错了：$message")
            }
        }
    }

    private fun uiOnText(delta: String) {
        stream.append(delta)
        chat?.appendAssistant(delta)
        chat?.setRunningText("正在回复…")
    }

    /**
     * 思考增量落到界面。
     *
     * 这是「感觉慢」的直接解药：同样 4.8 秒的一轮，空白 4.8 秒和文字从 1.4 秒开始流，
     * 体感完全是两回事。文字压暗显示，明确它只是过程。
     */
    private fun uiOnThinking(delta: String) {
        chat?.appendThinking(delta)
        chat?.setRunningText("正在思考…")
    }

    private fun uiOnToolStart(name: String, args: JSONObject) {
        chat?.addTool(toolLabel(name), compactArgs(args))
        chat?.setRunningText(toolRunningText(name))
    }

    private fun uiOnToolEnd(name: String, result: String, ok: Boolean) {
        chat?.finishTool(ok, toolSummary(result), prettyResult(result))
        // 浏览器每走一步刷一次状态卡（原地更新同一张，不新发一条消息）。
        // 数据从 BrowserPage 的快照取，不看工具返回值——返回值里没有标题、没有缩略图。
        if (name.startsWith("browser_")) refreshBrowserCard()
        // relay 跑完一次：如果是 browse，就从返回里取 task_id 开始盯状态文件。
        // 这里不等用户开口——「任务一跑起来卡就自己出来」靠的就是这一下。
        if (name == "relay") RelayWatch.offer(result)
        // 工具做完到模型出字之间有 1~3 秒的服务端处理（预填充/排队/思考），
        // 不说点什么的话，状态条就停在上一个动作上，看着像卡死。
        chat?.setRunningText("正在思考…")
    }

    private fun uiOnImage(dataUrl: String) {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return
        val payload = dataUrl.substring(comma + 1)
        // 解码 1080 宽的 JPEG 要几十毫秒，别放在主线程。
        Thread {
            val bitmap = runCatching {
                val bytes = Base64.decode(payload, Base64.NO_WRAP)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bitmap != null) runOnUiThread { chat?.addImage(bitmap) }
        }.start()
    }

    private fun uiOnError(message: String) {
        stream.setLength(0)
        streamMark = 0
        // 提示语在 AgentLoop 那一层已经翻成人话了（Errors.humanize），这里不再套前缀，
        // 否则会变成「这一步没成：请求太频繁……进度都还在」这种半截话。
        chat?.addAssistant(message)
        chat?.setRunning(false)
        running = false
    }

    /**
     * 网络断了、这一轮作废重来：把已经流出来的半截从界面上撤掉。
     *
     * 不撤的后果很具体：重发的内容会接在半截后面，用户看到的是「说了半句 + 又从开头说一遍」，
     * 比直接报错还难受。回退点用 [streamMark]，只吃这一轮，不动前面几轮。
     */
    private fun uiOnRestart() {
        if (stream.length > streamMark) stream.setLength(streamMark)
        chat?.restartTurn()
        chat?.setRunningText("连接断了，正在重试…")
    }

    private fun uiOnFinished(finalText: String) {
        val streamed = stream.toString()
        stream.setLength(0)
        streamMark = 0
        if (streamed.isEmpty() && finalText.isNotEmpty()) {
            chat?.addAssistant(finalText)
        } else if (finalText.length > streamed.length && finalText.startsWith(streamed)) {
            chat?.appendAssistant(finalText.substring(streamed.length))
        }
        // 这一轮的回答刚进历史，把下标钉到气泡上——之后长按分叉就按它切
        chat?.bindAnswerIndex(AgentHost.lastAnswerIndex())
        chat?.closeAssistant()
        // 兜底：模型说「已整理成 xxx.md」但这一轮没走 fs_write（或卡片因别的原因没弹），
        // 只要文件真的在工作台里，就补一张预览卡——用户要的是能点开的东西，不是一句话。
        revealMentionedArtifacts(finalText.ifEmpty { streamed })
        chat?.setRunning(false)
        // 整轮跑完：工具调用与中途说明收进一个折叠行，眼前只留最终回答和产物卡。
        // 放在 setRunning(false) 之后——它会把还没收的过程组先收掉。
        chat?.collapseTurn()
        // 会话标题在落盘时才定（取第一条 user 消息），跑完这一轮顺手回填顶栏
        chat?.setSessionTitle(currentSessionTitle())
        chat?.showRoundSummary(AgentHost.lastServerModel(), AgentHost.modelLabel(), AgentHost.usageText())
        // 开了「语音朗读」就把这轮答案念出来。关着不动——办公室/地铁里自动出声是打扰。
        if (settings.voiceOn) {
            chat?.lastAnswerText()?.takeIf { it.length >= 8 }?.let { speakAnswer(it) }
        }
        running = false
    }

    // ---------------------------------------------------------------- 语音

    private var voice: VoiceOut? = null
    private var mic: VoiceIn? = null
    private var micListening = false

    private fun voiceOut(): VoiceOut = voice ?: VoiceOut(this).also { voice = it }

    private val micCallback = object : VoiceIn.Callback {
        override fun onPartial(text: String) {
            // 边说边填：用户能看见它在听，也能提前发现听错
            chat?.setVoiceText(text)
        }

        override fun onFinal(text: String) {
            chat?.setVoiceText(text)
            toast("识别完了，改一改就能发")
        }

        override fun onError(message: String) = toast(message)

        override fun onListening(listening: Boolean) {
            micListening = listening
            chat?.setListening(listening)
        }
    }

    /**
     * 点麦克风。语音输入走讯飞听写 API（VoiceIn 自己录音自己转写），
     * 不依赖设备的 RecognitionService——这台 vivo 什么识别服务都没有，
     * 云端转写也被 chat 网关拒过（HTTP 400 code 11101）。剩下唯一的闸门是麦克风权限。
     */
    private fun toggleVoice() {
        if (micListening) {
            mic?.stop()
            return
        }
        startVoice()
    }

    private fun startVoice() {
        val engine = mic ?: VoiceIn(this, micCallback).also { mic = it }
        if (!engine.available) {
            explainNoVoice()
            return
        }
        if (!micGranted()) {
            // 系统权限框回来后才真正开始听（见 onRequestPermissionsResult）
            runCatching {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }
            return
        }
        engine.start()
    }

    private fun micGranted(): Boolean =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 设置页「语音输入」那一行的副标题：直接说清缺什么，别让用户猜。 */
    private fun voiceStatusText(): String = when {
        Config.IAT_APP_ID.isBlank() -> "未配置听写 API · 暂时用键盘话筒"
        micGranted() -> "可用 · 点输入框旁的 🎤"
        else -> "缺麦克风权限 · 点这里授权"
    }

    /** 设置页点「语音输入」：按缺的那一环给出下一步，而不是一句泛泛的提示。 */
    private fun voiceCheck() {
        when {
            Config.IAT_APP_ID.isBlank() -> explainNoVoice()
            !micGranted() -> runCatching {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }
            else -> toast("语音输入可用：回对话页点输入框旁的 🎤 说话，说完点 ■")
        }
    }

    /**
     * 听写 API 没配置（或想引导键盘话筒）时的说明框。重点不是解释为什么，
     * 而是**给出当下就能用的一条路**：输入法自带的话筒。
     * 那套识别跟着输入法走（讯飞/搜狗/百度输入法都有），识别结果直接写进输入框。
     */
    private fun explainNoVoice() {
        Dlg.alert(this) {
            title = "这台手机没有语音识别服务"
            message =
                "月溯不做离线识别，声音要靠系统里的「语音转文字」服务，这台设备没装。\n\n" +
                "· 用键盘话筒（立刻可用）：点下面的按钮弹出键盘，再按输入法上的 🎤 说，字会直接进输入框；\n" +
                "· 或者装一个带识别能力的应用（Google、讯飞语记等），回来再点 🎤。"
            positive = "打开键盘"
            onPositive = { chat?.focusInput() }
            negative = "知道了"
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            // 从设置页点的「语音输入」只更新状态，不回对话页偷偷开始听
            if (settingsShowing) {
                toast("麦克风权限已开，回对话页点 🎤 就能说")
                showSettings()
            } else {
                startVoice()
            }
        } else {
            toast("没给麦克风权限，语音输入用不了：设置 → 应用 → 月溯 → 权限 → 麦克风")
        }
    }

    private fun speakAnswer(text: String) {
        chat?.setSpeaking(true)
        voiceOut().speak(text) { runOnUiThread { chat?.setSpeaking(false) } }
    }

    /** 当前在界面上显示的会话；事件过滤用它，防止后台会话的回复串到眼前的对话里。 */
    private var uiSession: String? = null

    /** 二进制产物：预览器读不了，给说明卡 + 分享。 */
    private val BINARY_ARTIFACTS = setOf(
        "pdf", "pptx", "docx", "xlsx", "zip", "png", "jpg", "jpeg", "webp", "gif", "mp3", "mp4",
    )

    /**
     * 开新会话。当前会话就算在跑也放行：任务在自己的 Runtime 里继续，
     * 跑完自动落盘——这就是「同时进行多对话」的入口。
     */
    private fun newChat() {
        AgentHost.newSession()
        chat?.welcome()
        chat?.resetFooter()
        toast("已开启新会话；旧的就算在跑也会继续跑完")
    }

    /**
     * 会话抽屉：从左边滑出，照 dsh-Go 的侧边栏布局——
     *
     * ```
     * (logo) 月溯               (✎ 新对话)
     * (🔍 搜索对话…                  )
     * [全部] [今天] [更早]
     * 今天
     *   浏览器打开学习通网页版登录
     * 昨天
     *   GitHub热门项目
     *   …
     * ─────────────────────────────
     * ▢ 工作台            ( ⚙ )
     * ```
     *
     * 列表按「今天 / 昨天 / 更早」分组；搜索框实时过滤标题；点行切换、
     * 长按删除；底部一排是工作台入口和设置——设置收进抽屉，
     * 是 dsh-Go 的放法，聊天页顶栏因此不用再挂 ⋯。
     */
    private fun showSessions() {
        val metas = AgentHost.listSessions()
        val cur = AgentHost.currentSessionId()
        val busyIds = AgentHost.runningSessionIds()

        val sheet = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = android.widget.FrameLayout(this)
        // 遮罩色和 dsh-Go 一样带一点蓝，不用纯黑
        scrim.setBackgroundColor(0x590B111F)
        scrim.setOnClickListener { sheet.dismiss() }

        val drawer = Ui.column(this)
        // 左侧贴屏幕边，右侧两角大圆
        drawer.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(0, dp(22), dp(22), 0))
        drawer.setPadding(dp(14), dp(16), dp(14), dp(12))

        // ---- 头部：标志 + 名字 + 新对话主按钮
        val head = Ui.row(this)
        head.addView(Ui.logo(this, 36, 12, 13f))
        val nameCol = Ui.column(this)
        nameCol.setPadding(dp(10), 0, 0, 0)
        nameCol.addView(Ui.text(this, "月溯", 16.5f, Ui.INK, true))
        nameCol.addView(Ui.text(this, "${metas.size} 个会话", 11f, Ui.INK3).apply {
            setPadding(0, dp(3), 0, 0)
        })
        head.addView(nameCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val newBtn = Ui.text(this, "✎ 新对话", 13f, Color.WHITE, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = Ui.solid(this@MainActivity, Ui.BRAND, 20)
            setOnClickListener {
                sheet.dismiss()
                newChat()
            }
        }
        head.addView(newBtn)
        drawer.addView(head)

        // ---- 搜索框
        val search = android.widget.EditText(this).apply {
            hint = "搜索对话"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            background = Ui.solid(this@MainActivity, Ui.SOFT, 20)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setSingleLine(true)
        }
        drawer.addView(search, Ui.margin(this, top = 12))

        // ---- 过滤 chips：全部 / 今天 / 更早
        var filter = "全部"
        val chipsRow = Ui.row(this)
        chipsRow.setPadding(0, dp(10), 0, dp(2))
        val listBox = Ui.column(this)
        val chipViews = LinkedHashMap<String, TextView>()

        fun renderList() {
            listBox.removeAllViews()
            val q = search.text.toString().trim()
            val picked = metas.filter { m ->
                (q.isEmpty() || m.title.contains(q, true)) && when (filter) {
                    "今天" -> m.updatedAt >= todayStart()
                    "更早" -> m.updatedAt < todayStart()
                    else -> true
                }
            }
            var lastSection = ""
            for (m in picked) {
                val section = when {
                    m.updatedAt >= todayStart() -> "今天"
                    m.updatedAt >= todayStart() - 86_400_000L -> "昨天"
                    else -> "更早"
                }
                if (filter == "全部" && section != lastSection) {
                    listBox.addView(Ui.text(this, section, 11.5f, Ui.INK4, true).apply {
                        setPadding(dp(6), dp(12), dp(6), dp(4))
                    })
                    lastSection = section
                }
                val isCur = m.id == cur
                val row = Ui.row(this)
                row.setPadding(dp(12), dp(11), dp(12), dp(11))
                row.background = if (isCur) Ui.solid(this@MainActivity, Ui.BRAND_BG, 12) else null
                if (isCur) {
                    row.addView(View(this).apply {
                        background = Ui.solid(this@MainActivity, Ui.BRAND, 2)
                    }, LinearLayout.LayoutParams(dp(3), dp(30)).apply { rightMargin = dp(10) })
                }
                val text = Ui.column(this)
                val title = Ui.text(this, m.title, 14f, if (isCur) Ui.ON_BRAND_BG else Ui.INK, isCur)
                title.maxLines = 1
                title.ellipsize = android.text.TextUtils.TruncateAt.END
                text.addView(title)
                val isBusy = m.id in busyIds
                val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINESE)
                    .format(java.util.Date(m.updatedAt))
                val tag = when {
                    isBusy -> " · ● 任务进行中"
                    isCur -> " · 当前"
                    else -> ""
                }
                text.addView(Ui.text(this, "${m.count} 条消息 · $time$tag",
                    11f, when {
                        isBusy -> Ui.OK
                        isCur -> Ui.BRAND
                        else -> Ui.INK3
                    }).apply { setPadding(0, dp(3), 0, 0) })
                row.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnClickListener {
                    if (m.id == cur) {
                        sheet.dismiss()
                        return@setOnClickListener
                    }
                    val saved = AgentHost.switchSession(m.id)
                    chat?.clear()
                    val h = saved
                    if (h != null && h.length() > 0) restoreTranscript(chat!!, h) else chat?.welcome()
                    chat?.setSessionTitle(currentSessionTitle())
                    chat?.resetFooter()
                    // 目标会话要是正在跑，停止条跟着点亮；流式回复会继续画到界面上
                    val busy = AgentHost.isBusy(m.id)
                    uiSession = m.id
                    running = busy
                    chat?.setRunning(busy)
                    // 切会话：旧会话的浏览器卡不该跟过来；新会话要是有在跑的任务，卡要挂回去
                    refreshBrowserCard()
                    sheet.dismiss()
                }
                row.setOnLongClickListener {
                    Dlg.alert(this) {
                        this.title = m.title
                        items = listOf(
                            "看流水账（每一步做了什么）" to {
                                sheet.dismiss()
                                showTranscript(m.id, m.title)
                            },
                            "删除这个会话" to {
                                Dlg.alert(this@MainActivity) {
                                    this.title = "删除这个会话？"
                                    message = "「${m.title}」的${m.count} 条消息会一起删掉，不可恢复。"
                                    danger = true
                                    positive = "删除"
                                    onPositive = {
                                        if (!AgentHost.deleteSession(m.id)) {
                                            toast("这个会话还有任务在跑，停了再删")
                                        } else {
                                            if (isCur) {
                                                chat?.welcome()
                                                chat?.resetFooter()
                                            }
                                            toast("已删除")
                                            sheet.dismiss()
                                            showSessions()
                                        }
                                    }
                                    negative = "算了"
                                }
                            }
                        )
                    }
                    true
                }
                listBox.addView(row, Ui.margin(this, top = 2, bottom = 2))
            }
            if (picked.isEmpty()) {
                listBox.addView(Ui.text(this,
                    if (q.isEmpty()) "还没有历史会话。说完第一句话，这里就有了。"
                    else "没有匹配「$q」的会话",
                    12.5f, Ui.INK3).apply { setPadding(dp(6), dp(18), dp(6), dp(18)) })
            }
        }

        fun syncChips() {
            for ((label, chip) in chipViews) {
                val on = label == filter
                chip.background = if (on) Ui.solid(this, Ui.BRAND_BG, 16)
                else Ui.solid(this, Ui.GLASS_SOFT, 16)
                chip.setTextColor(if (on) Ui.ON_BRAND_BG else Ui.INK2)
            }
        }

        for (label in listOf("全部", "今天", "更早")) {
            val chip = filterChip(label, label == filter) {
                filter = label
                syncChips()
                renderList()
            }
            chipViews[label] = chip
            chipsRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(7) })
        }
        drawer.addView(chipsRow)

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = renderList()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })

        val scroll = android.widget.ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listBox)
        }
        drawer.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dp(4) })

        // ---- 底部：工作台 + 设置（都是文字，同字号同高度）
        drawer.addView(View(this).apply { setBackgroundColor(Ui.LINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        val foot = Ui.row(this)
        foot.gravity = android.view.Gravity.CENTER_VERTICAL
        foot.setPadding(dp(8), dp(8), dp(4), dp(4))
        val ws = Ui.text(this, "工作台", 13.5f, Ui.INK, true).apply {
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener {
                sheet.dismiss()
                showWorkspace()
            }
        }
        foot.addView(ws, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 设置直接用文字，跟左边「工作台」同字号同高度——图标画得再像也不如两个字清楚
        foot.addView(Ui.text(this, "设置", 13.5f, Ui.INK, true).apply {
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener {
                sheet.dismiss()
                showSettings()
            }
        })
        drawer.addView(foot)

        scrim.addView(drawer, android.widget.FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.84f).toInt(),
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        // 点抽屉本身不穿透到遮罩
        drawer.setOnClickListener { }
        sheet.setContentView(scrim)
        sheet.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        renderList()
        syncChips()
        sheet.show()
    }

    /** 今天 0 点的时间戳，抽屉里「今天 / 昨天 / 更早」分组的分界。 */
    private fun todayStart(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(java.util.Calendar.HOUR_OF_DAY, 0)
        c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /** 抽屉里的过滤 chip，选中态由 [showSessions] 里的 syncChips 统一刷。 */
    private fun filterChip(label: String, on: Boolean, onClick: () -> Unit): TextView =
        Ui.text(this, label, 12.5f, if (on) Ui.ON_BRAND_BG else Ui.INK2, true).apply {
            setPadding(dp(13), dp(7), dp(13), dp(7))
            background = Ui.solid(this@MainActivity,
                if (on) Ui.BRAND_BG else Ui.GLASS_SOFT, 16)
            setOnClickListener { onClick() }
        }

    /**
     * 模型自检。点一下就知道「切换到底生效没有」——结果里并排放着
     * 我们请求的模型和服务端回传的模型，不一致会直接说不一致。
     */
    private fun checkModel() {
        toast("发一条最小请求确认…")
        AgentHost.probeModel { report ->
            runOnUiThread {
                Dlg.alert(this) {
                    title = "模型自检"
                    message = report
                    positive = "知道了"
                }
            }
        }
    }

    private fun checkGateway() {
        toast("经本地网关发一条…")
        AgentHost.probeGateway { report ->
            runOnUiThread {
                Dlg.alert(this) {
                    title = "网关自检"
                    message = report
                    positive = "知道了"
                }
            }
        }
    }

    // ------------------------------------------------- AgentLoop 回调（经 sessionListener 过滤后到这里）

    /**
     * 从这轮的回答里认出工作台里真实存在的文件，补产物卡。
     *
     * 只认「带常见文本扩展名的文件名」，且必须能在工作台（最多三层）里找到同名文件；
     * 已经有卡的不重复出。宁可少认，不可把不存在的路径画成卡片——点开报「文件不见了」
     * 比没有卡片更糟。
     */
    private fun revealMentionedArtifacts(text: String) {
        if (text.isBlank()) return
        val view = chat ?: return
        val dir = getExternalFilesDir(null) ?: filesDir
        val rx = Regex(
            """[\p{L}\p{N}_.\-/]+\.(?:md|txt|json|csv|py|js|ts|html|log|ya?ml|pdf|pptx|docx|xlsx|zip|png|jpe?g|webp)""",
            RegexOption.IGNORE_CASE
        )
        for (m in rx.findAll(text)) {
            val name = m.value.trimStart('/')
            if (name.length > 120 || view.hasArtifact(name)) continue
            val guess = java.io.File(dir, name)
            val hit = if (guess.isFile) guess else dir.walkTopDown().maxDepth(3)
                .firstOrNull { it.isFile && it.name == guess.name }
            if (hit == null || !hit.isFile) continue
            view.addArtifact(hit.relativeTo(dir).path.replace('\\', '/'))
        }
    }

    override fun onStateChanged(state: AgentHost.State, detail: String) {
        runOnUiThread {
            // 「在跑」看的是**当前会话**：别的会话在后台跑，不该把这里的停止条点亮。
            val busy = AgentHost.isBusy(AgentHost.currentSessionId())
            chat?.setRunning(busy)
            if (!busy) running = false
            KeepAliveService.refresh(this)
        }
    }

    override fun onLogAppended(line: String) = Unit

    // ---------------------------------------------------------------- 无障碍状态

    private fun refreshAccessibility() {
        val enabled = ServiceHealth.enabled(this)
        accessibilityOn = enabled
        // 系统里是开着的，说明用户确实要用这个能力。记下来，之后掉了才敢自动写回。
        if (enabled) settings.a11yWanted = true
        chat?.setOffline(!enabled)
        onboarding?.let { if (it.currentStep() == 2) it.setPermission(enabled) }
        // 常驻服务不再"无障碍开着才起"：它是自愈的手，开关被关掉时正需要它活着。
        KeepAliveService.ensureRunning(this)
        A11yKeeper.check(this, force = true)
    }

    /**
     * 开关开着但服务没绑上，是最容易误判的状态：显示已开启，点下去全失败。
     * 这种情况多说一句，比让任务跑到一半报错强。
     */
    private fun connected(): Boolean = ServiceHealth.connected()

    private fun openAccessibilitySettings() {
        if (!ServiceHealth.enabled(this) && !connected()) {
            toast("在列表里找到「月溯」打开开关")
        }
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { toast("打不开设置页，请手动到 设置 → 无障碍") }
    }

    /**
     * 直接打开本应用的无障碍详情页（整页只有一个开关）。
     * 这是 Android 8 起才有的入口，老系统上退回列表页。
     */
    private fun openAccessibilityDetails() {
        val detail = Intent(Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS)
            .setData(Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(detail) }.isSuccess) {
            toast("把「月溯」的开关打开即可")
            return
        }
        openAccessibilitySettings()
    }

    private fun openAppInfo() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        }.onFailure { toast("打不开应用信息页") }
    }

    private fun openBatterySettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.isSuccess
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        toast("把这个应用设为「不优化」，在系统里锁定后台；vivo 再到应用信息里允许「后台弹出界面」")
    }

    // ---------------------------------------------------------------- 审批

    /**
     * 由 [ApprovalUi] 在主线程调用。必须在这台手机上点——任务就发生在这儿，
     * 让用户在别处确认等于把最后一道防线架在离现场最远的地方。
     */
    fun showApproval(request: ApprovalRequest, onDecision: (ApprovalDecision) -> Unit) {
        if (approvalShownFor == request.id && approvalSheet?.isShowing() == true) return
        dismissApproval()
        approvalShownFor = request.id
        val sheet = ApprovalSheet(this, request, onDecision)
        approvalSheet = sheet
        // Activity 正在销毁时 show() 会抛 BadTokenException。闸门不该因为界面没了就崩：
        // 它还有超时兜底，等不到回应按拒绝处理。
        runCatching { sheet.show() }.onFailure {
            approvalSheet = null
            toast("这一步需要你确认，但界面没能弹出来")
        }
    }

    fun dismissApproval() {
        val sheet = approvalSheet ?: return
        approvalSheet = null
        runCatching { sheet.dismiss() }
    }

    // ---------------------------------------------------------------- 设置

    /** 设置页正盖在对话页上；返回键先收设置页，不直接退 App。 */
    private var settingsShowing = false

    /** 上次设置页的滚动位置：拨开关/异步回调都是整页重画，不恢复就弹回顶部（真机反馈）。 */
    private var settingsScroll = 0

    // ---- 定时任务页（列表 / 编辑）----
    private var scheduledShowing = false
    /** 正在编辑的任务 id；null = 不在编辑页，空串 = 新建。 */
    private var scheduledEditing: String? = null

    /**
     * 工作台各层目录的滚动位置（key = 子目录相对路径，"" = 根目录）。
     * 一层一个位置：进子页、退回上层、开预览再回来，都各自回原处。
     * 早先用单个变量，从子页返回时把子页的偏移量套到根目录上，列表会莫名往上一跳（真机反馈）。
     */
    private val workspaceScrolls = HashMap<String, Int>()

    private fun workspaceKey(folder: String?): String = folder ?: ""

    /** container 当前整页里第一个纵向 ScrollView（设置/工作台/预览的滚动容器）。 */
    private fun pageScroll(): android.widget.ScrollView? {
        if (container.childCount == 0) return null
        fun find(v: View): android.widget.ScrollView? {
            if (v is android.widget.ScrollView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(container.getChildAt(0))
    }

    private fun rememberScroll(): Int = pageScroll()?.scrollY ?: 0

    /** 重画后把滚动位置放回去；post 到下一帧，内容变矮时 layout 自动钳到底部。 */
    private fun restoreScroll(y: Int) {
        if (y <= 0) return
        val sv = pageScroll() ?: return
        sv.post { sv.scrollTo(0, y) }
    }

    /**
     * 设置页各行动态值文字的登记表（标题 → 值 TextView）。建页时填，整页拆掉时清。
     * 值变了不再整页重画——重画那一帧整页闪一下，就算把滚动位置救回来也看得见晃动
     * （真机反馈），改用 [refreshSettings] 原地改文字。
     */
    private val settingsValueViews = LinkedHashMap<String, android.widget.TextView>()

    /**
     * 各行动态值的唯一来源：建页时用它填初值，值变了 [refreshSettings] 也用它重算，
     * 两处永远不会算岔。返回空串表示这行是静态文字，刷新时跳过。
     */
    private fun settingValue(title: String): String = when (title) {
        "模型" -> AgentHost.selection().summary()
        "API 通道" -> {
            val custom = AgentHost.providers().filterNot { it.builtin }
            when {
                custom.isEmpty() -> "只用 WorkBuddy"
                custom.size == 1 -> "1 条 · ${custom[0].label}"
                else -> "${custom.size} 条 · ${custom[0].label}…"
            }
        }
        "思考深度" -> thinkStatusText()
        // 两家都没填也能搜（免 key + 抓取），所以这里说的是「怎么搜」而不是「能不能搜」
        "搜索 API" -> SearchKeys.summary(this)
        "手机操控" -> if (accessibilityOn) "已开启" else "未开启"
        "悬浮状态窗" ->
            if (!settings.floatOn) "关"
            else if (FloatStatus.permitted(this)) "开" else "需要授权"
        "审批悬浮卡" ->
            if (ApprovalOverlay.permitted(this)) "已授权 · 点这里试一下"
            else "未授权 · 每次都要切回月溯"
        "长期记忆" -> if (!settings.memoryOn) "关"
        else {
            val dir = getExternalFilesDir(null) ?: filesDir
            val n = Memory.entries(dir).size
            if (n == 0) "暂无记忆" else "已记 $n 条"
        }
        // 任务被用户在定时任务里删掉时，开关还开着——这里以「任务卡是否还在」为准，
        // 显示「关」，避免设置页说开、实际不跑。
        "每早简报" -> when {
            !settings.briefOn -> "关"
            !briefTaskAlive() -> "关（任务卡被删了，点一下重开）"
            else -> "每天 " + briefTaskTime() + " · 有值得说的才推"
        }
        "技能包" -> if (!settings.skillsOn) "关"
        else {
            val all = AgentHost.skillItems()
            val on = all.count { it.name !in settings.disabledSkills }
            when {
                all.isEmpty() -> "暂无"
                on == all.size -> "已启用 ${all.size} 个"
                else -> "已启用 $on / ${all.size}"
            }
        }
        "自动恢复无障碍" -> if (A11yKeeper.granted(this)) "已授权" else "未授权"
        "执行命令（shell）" -> if (settings.shellOn) "已打开" else "已关闭"
        "Python 环境" -> pyStatusText()
        "MCP 服务" -> mcpStatusText()
        "虚拟屏（聊天用）" -> bgStatusText()
        "自动朗读回答" -> if (settings.voiceOn) "每轮都念" else "关"
        "语音输入" -> voiceStatusText()
        "人情味" -> if (settings.emotionOn) "开 · 回答带温度" else "关"
        "任务后自动回对话页" -> if (settings.autoReturn) "开" else "关"
        "定时任务" -> {
            val tasks = TaskScheduler.store(this).all()
            if (tasks.isEmpty()) "没建过"
            else "已启用 ${tasks.count { it.enabled }} / ${tasks.size}"
        }
        "状态行" -> "手机操控 " + (if (accessibilityOn) "已开启" else "未开启") +
            " · 命令行 " + (if (settings.shellOn) "开" else "关") +
            " · Python " + (if (settings.pyOn) "开" else "关")
        else -> ""
    }

    /**
     * 值变了只原地改各行的值文字，整页不动——不闪、滚动位置天然不丢。
     * 结构变化（进出预览/换页）仍走整页重画。
     */
    private fun refreshSettings() {
        if (!settingsShowing) return
        for ((title, tv) in settingsValueViews) {
            val v = settingValue(title)
            if (v.isNotEmpty()) tv.text = v
        }
    }

    /**
     * 设置页：整页自绘，照 dsh-Go 的设置版式——
     * 顶部返回圆钮 + 大标题，下面是账户卡 + 分组卡片（AI / 权限 / 通用），
     * 每行一个彩色圆徽章 + 标题 + 当前值 + ›。系统 AlertDialog 的白底方角
     * 和这套雾蓝界面不是一路的，而且 12 行列表塞进对话框也没法分组。
     */
    private fun showSettings() {
        // 重画（拨开关/弹窗回调）时记住原位置；首次进入用上次离开时记的位置
        if (settingsShowing) settingsScroll = rememberScroll()
        settingsShowing = true
        container.removeAllViews()
        container.addView(buildSettingsPage(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        restoreScroll(settingsScroll)
        updateBottomBar()
    }

    private fun closeSettings() {
        settingsScroll = rememberScroll()
        settingsShowing = false
        settingsValueViews.clear()   // 值视图已随整页拆掉，别留悬挂引用
        reattachChat()
    }

    override fun onBackPressed() {
        if (scheduledEditing != null) {
            // 编辑页返回回列表，不直接退出
            showScheduled()
        } else if (scheduledShowing) {
            closeScheduled()
        } else if (browserShowing) closeBrowser()
        else if (artifactShowing) closeArtifact()
        else if (vocabShowing) closeVocab()
        else if (extManageShowing) closeExtManage()
        else if (extCardPage != null) closeExtCard()
        else if (settingsShowing) closeSettings()
        // 工作台/拓展是 tab：返回键不抢，交给系统（退出）——切 tab 用底栏
        else super.onBackPressed()
    }

    private fun buildSettingsPage(): View {
        val page = Ui.column(this)
        page.background = Ui.screen(this)
        settingsValueViews.clear()

        // ---- 顶栏：返回圆钮 + 大标题
        val head = Ui.row(this)
        head.setPadding(dp(14), dp(14), dp(14), dp(4))
        head.addView(Ui.text(this, "←", 17f, Ui.INK).apply {
            gravity = android.view.Gravity.CENTER
            contentDescription = "返回"
            background = Ui.solid(this@MainActivity, Ui.GLASS, 20)
            setOnClickListener { closeSettings() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(Ui.text(this, "设置", 20f, Ui.INK, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(head)

        val scroll = android.widget.ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val body = Ui.column(this)
        body.setPadding(dp(16), dp(8), dp(16), dp(24))

        // ---- 账户卡：头像 + 账号名 + 一行运行状态
        val account = Ui.column(this)
        account.background = Ui.solid(this, Ui.CARD, 18, Ui.LINE, 1)
        val who = Ui.row(this)
        who.setPadding(dp(14), dp(13), dp(14), dp(11))
        who.addView(Ui.logo(this, 46, 23, 16f))
        val whoText = Ui.column(this)
        whoText.setPadding(dp(12), 0, 0, 0)
        val accountName = AgentHost.accountName.ifBlank { "未登录" }
        whoText.addView(Ui.text(this, accountName, 15.5f, Ui.INK, true))
        whoText.addView(Ui.text(this,
            if (accountName == "未登录") "登录后才能对话" else "已登录 · 网关就绪",
            11.5f, Ui.INK3).apply { setPadding(0, dp(3), 0, 0) })
        who.addView(whoText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        account.addView(who)
        account.addView(View(this).apply { setBackgroundColor(Ui.LINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        val status = Ui.row(this)
        status.setPadding(dp(16), dp(11), dp(14), dp(11))
        status.addView(View(this).apply {
            background = Ui.circle(this@MainActivity, if (accessibilityOn) Ui.OK else Ui.WARN, 7)
        }, LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(9) })
        val statusTv = Ui.text(this, settingValue("状态行"), 12f, Ui.INK3)
        settingsValueViews["状态行"] = statusTv
        status.addView(statusTv)
        account.addView(status)
        body.addView(account, Ui.margin(this, bottom = 18))

        // ---- AI
        body.addView(settingsGroup("AI", listOf(
            settingsRow("✦", Ui.BRAND_BG, Ui.ON_BRAND_BG, "模型",
                settingValue("模型")) { showModelPicker() },
            // 和「模型」分开一行：那个是「用哪个」，这个是「有哪些能用」。
            // 放一起会让「加一条通道」这件事埋在模型列表最右那个小小的 ＋ 里，找不到。
            settingsRow("＋", Ui.BRAND_BG, Ui.ON_BRAND_BG, "API 通道",
                settingValue("API 通道")) {
                showProviderList()
            },
            // 「模型」管对话走哪条通道，「搜索 API」管联网查资料走哪个引擎。
            // 分成两行是因为它们的 key 来自完全不同的两个服务，放在一起只会互相误导。
            settingsRow("⌕", Ui.BRAND_BG, Ui.ON_BRAND_BG, "搜索 API",
                settingValue("搜索 API")) { showSearchApi() },
            settingsRow("◐", Ui.BRAND_BG, Ui.ON_BRAND_BG, "思考深度",
                settingValue("思考深度")) { showThinkPicker() },
            settingsRow("⇅", Ui.BRAND_BG, Ui.ON_BRAND_BG, "模型自检",
                "发一条最小请求") { checkModel() },
            settingsRow("◇", Ui.BRAND_BG, Ui.ON_BRAND_BG, "网关自检",
                "验 dsh-Go 那条路") { checkGateway() },
            settingsRow("⊞", Ui.BRAND_BG, Ui.ON_BRAND_BG, "接入 dsh-Go",
                "本地网关 · 仅 WorkBuddy") { showDshGoSetup() },
        )), Ui.margin(this, bottom = 18))

        // ---- 权限
        body.addView(settingsGroup("权限", listOf(
            settingsRow("◉", Ui.OK_BG, Ui.OK, "手机操控",
                settingValue("手机操控")) { openAccessibilityDetails() },
            settingsRow("◈", Ui.BRAND_BG, Ui.ON_BRAND_BG, "悬浮状态窗",
                settingValue("悬浮状态窗")) {
                if (!settings.floatOn) {
                    settings.floatOn = true
                    if (!FloatStatus.permitted(this)) FloatStatus.openPermissionPage(this)
                    toast("切到别的应用也能看到它在干什么")
                } else {
                    settings.floatOn = false
                    FloatStatus.refresh(this)
                    toast("已关闭悬浮状态窗")
                }
                if (settingsShowing) refreshSettings()
            },
            // 跟「悬浮状态窗」分开：那个是看进度用的、可以关；这个是确认框能不能
            // 直接浮在目标应用上，关掉就得每次切回月溯点允许。
            settingsRow("◇", Ui.WARN_BG, Ui.WARN, "审批悬浮卡",
                settingValue("审批悬浮卡")) {
                if (ApprovalOverlay.permitted(this)) {
                    // 就地自检：不用真跑一个任务，也能确认卡片能不能浮起来、按钮能不能点。
                    // 排查过「卡片一闪就没 / 一直卡在等待审批」，这类问题肉眼两秒就能看出来。
                    val demo = ApprovalRequest(
                        id = -1L,
                        action = "demo",
                        rule = "demo",
                        reason = "试一下：审批卡直接浮在当前应用上面，点按钮不用切回来",
                        target = "示例 · 微信",
                        critical = false,
                        timeoutSeconds = 5,
                    )
                    val ok = runCatching { ApprovalOverlay.show(this, demo) {} }.getOrDefault(false)
                    toast(if (ok) "卡片应该已经浮在屏幕底部，5 秒后自动消失" else "挂不上，看看是不是权限被系统收回了")
                    android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed({ ApprovalOverlay.dismiss() }, 5000)
                } else {
                    FloatStatus.openPermissionPage(this)
                    toast("打开「显示在应用上层」后返回，确认框就会浮在目标应用上")
                }
            },
            settingsRow("◎", Ui.BRAND_BG, Ui.BRAND, "长期记忆",
                settingValue("长期记忆")) { showMemory() },
            settingsRow("◷", Ui.BRAND_BG, Ui.BRAND, "每早简报",
                settingValue("每早简报")) {
                toggleBriefing()
                if (settingsShowing) refreshSettings()
            },
            settingsRow("◈", Ui.BRAND_BG, Ui.BRAND, "技能包",
                settingValue("技能包")) { showSkills() },
            settingsRow("↺", Ui.OK_BG, Ui.OK, "自动恢复无障碍",
                settingValue("自动恢复无障碍")) { showKeeperGuide() },
            settingsRow("❯", Ui.WARN_BG, Ui.WARN, "执行命令（shell）",
                settingValue("执行命令（shell）")) {
                toggleShell()
                if (settingsShowing) refreshSettings()   // 值变了，原地刷新
            },
            settingsRow("⌗", Ui.BRAND_BG, Ui.ON_BRAND_BG, "Python 环境",
                settingValue("Python 环境")) {
                togglePy()
                if (settingsShowing) refreshSettings()
            },
            settingsRow("⇄", Ui.BRAND_BG, Ui.BRAND, "MCP 服务",
                settingValue("MCP 服务")) {
                showMcp()
                if (settingsShowing) refreshSettings()
            },
            settingsRow("▢", Ui.BRAND_BG, Ui.BRAND, "虚拟屏（聊天用）",
                bgStatusText()) {
                // 四段引导流：装 → 连 → 授权 → 自检。卡在哪段就引导哪段。
                when {
                    !ShizukuClient.installed(this) ->
                        toast("先安装 Shizuku 管理器（GitHub 搜 rikka-shizuku，或应用商店）")

                    !ShizukuClient.running() ->
                        toast("Shizuku 在跑但月溯没连上：把月溯从最近任务划掉重开一次，binder 才会送到")

                    !ShizukuClient.ready() -> {
                        // 弹 Shizuku 的授权确认框（透明页）。同意后权限监听会刷新状态
                        ShizukuClient.requestPermission(0)
                        toast("在弹出的确认框里允许月溯，然后再点这里自检")
                    }

                    else -> {
                        toast("正在自检虚拟屏…")
                        Thread {
                            val r = BackgroundDisplay.selfCheck(this)
                            val msg = if (r.optBoolean("ok"))
                                "就绪：displayId=${r.optInt("displayId")}，读到 ${r.optInt("nodes")} 个元素（空屏 0 个属正常）"
                            else "不可用：${r.optString("error")}"
                            runOnUiThread {
                                toast(msg)
                                settingsValueViews["虚拟屏（聊天用）"]?.let { it.text = bgStatusText() }
                            }
                        }.start()
                    }
                }
            },
        )), Ui.margin(this, bottom = 18))

        // ---- 语音
        body.addView(settingsGroup("语音", listOf(
            settingsRow("◍", Ui.BRAND_BG, Ui.BRAND, "自动朗读回答",
                settingValue("自动朗读回答")) {
                settings.voiceOn = !settings.voiceOn
                toast(
                    if (settings.voiceOn) "以后每轮回答自动念出来（长回答只说重点）"
                    else "已关闭自动朗读，想听点回答下面的「朗读」"
                )
                if (settingsShowing) refreshSettings()
            },
            settingsRow("🎤", Ui.BRAND_BG, Ui.ON_BRAND_BG, "语音输入",
                settingValue("语音输入")) { voiceCheck() },
        )), Ui.margin(this, bottom = 18))

        // ---- 通用
        body.addView(settingsGroup("通用", listOf(
            settingsRow("♡", Ui.BRAND_BG, Ui.BRAND, "人情味",
                settingValue("人情味")) {
                settings.emotionOn = !settings.emotionOn
                toast(
                    if (settings.emotionOn) "以后回答先接情绪再干活，像聊天一样（下一条消息生效）"
                    else "已切回干练模式"
                )
                if (settingsShowing) refreshSettings()
            },
            settingsRow("▢", Ui.SOFT2, Ui.INK2, "工作台目录",
                "文件写在这里") { closeSettings(); showWorkspace("settings") },
            settingsRow("⇄", Ui.SOFT2, Ui.INK2, "任务后自动回对话页",
                settingValue("任务后自动回对话页")) {
                settings.autoReturn = !settings.autoReturn
                toast(if (settings.autoReturn) "做完会自动回到对话页" else "已关闭，做完不再自动回来")
                if (settingsShowing) refreshSettings()
            },
            settingsRow("✎", Ui.SOFT2, Ui.INK2, "开启新会话",
                "旧的保留在抽屉里") {
                closeSettings()
                newChat()
            },
            settingsRow("≡", Ui.SOFT2, Ui.INK2, "查看运行日志") { showLog() },
            settingsRow("⌗", Ui.SOFT2, Ui.INK2, "这个会话的流水账",
                "每一步调了什么、返回了什么") {
                closeSettings()
                val sid = uiSession ?: AgentHost.currentSessionId()
                if (sid == null) toast("还没有会话") else showTranscript(sid, currentSessionTitle())
            },
        )), Ui.margin(this, bottom = 18))

        // ---- 定时任务
        body.addView(settingsGroup("定时任务", listOf(
            settingsRow("◷", Ui.BRAND_BG, Ui.ON_BRAND_BG, "定时任务",
                settingValue("定时任务")) {
                closeSettings()
                showScheduled()
            },
        )), Ui.margin(this, bottom = 18))

        // ---- 危险区
        body.addView(settingsGroup("账户", listOf(
            settingsRow("⎋", Ui.SOFT2, Ui.DANGER, "退出登录") { confirmLogout() },
        )))

        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    /** 设置页的一行：彩色圆徽章 + 标题 + 当前值 + ›。 */
    private fun settingsRow(
        icon: String, iconBg: Int, iconFg: Int,
        title: String, value: String = "", onClick: () -> Unit,
    ): View {
        val row = Ui.row(this)
        row.setPadding(dp(14), dp(12), dp(14), dp(12))
        val badge = Ui.text(this, icon, 14f, iconFg).apply {
            gravity = android.view.Gravity.CENTER
            background = Ui.solid(this@MainActivity, iconBg, 17)
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(11) })
        row.addView(Ui.text(this, title, 14f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value.isNotEmpty()) {
            val tv = Ui.text(this, value, 12f, Ui.INK3).apply {
                setPadding(0, 0, dp(7), 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(140)
            }
            settingsValueViews[title] = tv   // 值变了由 refreshSettings() 原地改
            row.addView(tv)
        }
        row.addView(Ui.text(this, "›", 15f, Ui.INK4))
        row.setOnClickListener { onClick() }
        return row
    }

    /** 设置页的一个分组：小节标题 + 一张圆角卡，行间用发丝线分隔。 */
    private fun settingsGroup(title: String, rows: List<View>): View {
        val wrap = Ui.column(this)
        wrap.addView(Ui.text(this, title, 12f, Ui.INK3, true).apply {
            setPadding(dp(6), 0, 0, dp(7))
        })
        val card = Ui.column(this)
        card.background = Ui.solid(this, Ui.CARD, 16, Ui.LINE, 1)
        rows.forEachIndexed { i, r ->
            if (i > 0) {
                card.addView(View(this).apply { setBackgroundColor(Ui.LINE) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
            card.addView(r)
        }
        wrap.addView(card)
        return wrap
    }

    // ---------------------------------------------------------------- 定时任务

    private fun showScheduled() {
        scheduledShowing = true
        scheduledEditing = null
        // 任务库有变（立即跑完/闹钟跑完/删除）自动重画列表——跑完还停在「还没跑过」
        // 是第一版被真机抓出来的毛病：页面只画一次，落盘了 UI 不知道
        TaskScheduler.onChanged = scheduledRefresher
        container.removeAllViews()
        container.addView(buildScheduledListPage(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    /** 列表页在显示时才响应库变更；编辑页不挂（重画会冲掉没保存的输入）。 */
    private val scheduledRefresher = {
        if (scheduledShowing && scheduledEditing == null) showScheduled()
    }

    /** 从编辑页返回回列表；从列表页返回回对话页。 */
    private fun closeScheduled() {
        scheduledShowing = false
        scheduledEditing = null
        TaskScheduler.onChanged = null
        reattachChat()
    }

    private fun scheduledHead(title: String, onBack: () -> Unit, addBtn: (() -> Unit)? = null): View {
        val head = Ui.row(this)
        head.setPadding(dp(14), dp(14), dp(14), dp(4))
        head.addView(Ui.text(this, "←", 17f, Ui.INK).apply {
            gravity = android.view.Gravity.CENTER
            contentDescription = "返回"
            background = Ui.solid(this@MainActivity, Ui.GLASS, 20)
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(Ui.text(this, title, 20f, Ui.INK, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (addBtn != null) {
            head.addView(Ui.text(this, "＋", 17f, Ui.ON_BRAND_BG).apply {
                gravity = android.view.Gravity.CENTER
                contentDescription = "新建任务"
                background = Ui.solid(this@MainActivity, Ui.BRAND_BG, 20)
                setOnClickListener { addBtn() }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        return head
    }

    private fun buildScheduledListPage(): View {
        val page = Ui.column(this)
        page.background = Ui.screen(this)
        page.addView(scheduledHead("定时任务", { closeScheduled() }) { showScheduledEdit(null) })

        val scroll = android.widget.ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val body = Ui.column(this)
        body.setPadding(dp(16), dp(8), dp(16), dp(24))

        val tasks = TaskScheduler.store(this).all().sortedBy { it.nextRunAt }
        if (tasks.isEmpty()) {
            val empty = Ui.column(this)
            empty.background = Ui.solid(this, Ui.CARD, 18, Ui.LINE, 1)
            empty.setPadding(dp(18), dp(20), dp(18), dp(20))
            empty.addView(Ui.text(this, "还没建任务", 15f, Ui.INK, true))
            empty.addView(Ui.text(this,
                "到点它会自己跑：每天早报、定时提醒、定期汇总。右上角 ＋ 建一个，\n" +
                    "先「立即跑」一次，跑通了再交给每天。", 12.5f, Ui.INK3).apply {
                setPadding(0, dp(8), 0, 0)
            })
            body.addView(empty, Ui.margin(this, bottom = 12))
        }

        for (t in tasks) {
            val card = Ui.column(this)
            card.background = Ui.solid(this, Ui.CARD, 16, Ui.LINE, 1)
            card.setPadding(dp(14), dp(12), dp(14), dp(10))

            // 第一行：名字 + 启用开关
            val r1 = Ui.row(this)
            r1.addView(Ui.text(this, t.name, 15f, Ui.INK, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r1.addView(Ui.text(this, if (t.enabled) "已启用" else "已停用", 12f,
                if (t.enabled) Ui.OK else Ui.INK4).apply {
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = Ui.solid(this@MainActivity, if (t.enabled) Ui.OK_BG else Ui.SOFT2, 12)
                setOnClickListener {
                    val updated = t.copy(enabled = !t.enabled)
                    TaskScheduler.save(this@MainActivity, updated)
                    showScheduled()   // 整页重画：行数少，重画比原地改简单可靠
                }
            })
            card.addView(r1)

            // 第二行：时间 + 授权档（锁屏也跑的任务额外标一下——它半夜会真的跑起来，
            // 用户得能一眼看出这张卡不会安静跳过）
            card.addView(Ui.text(this,
                t.scheduleLabel() + " · " + authLabel(t.authTier) +
                    (if (t.lockPolicy == LockPolicy.RUN_LOCKED) " · 锁屏也跑" else ""),
                12f, Ui.INK3).apply {
                setPadding(0, dp(5), 0, 0)
            })
            // 第三行：下次运行 / 最近状态
            val next = if (t.enabled && t.nextRunAt > 0)
                "下次 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date(t.nextRunAt)) else "不重复"
            val last = when (t.lastStatus) {
                RunStatus.OK -> "上次成功：" + t.lastNote.take(40)
                RunStatus.SKIPPED -> "上次跳过：" + t.lastNote.take(40)
                RunStatus.FAILED -> "上次失败：" + t.lastNote.take(40)
                null -> "还没跑过"
            }
            card.addView(Ui.text(this, "$next\n$last", 12f, Ui.INK3).apply {
                setPadding(0, dp(5), 0, 0)
            })

            // 操作行：立即跑 / 编辑 / 删除
            val ops = Ui.row(this)
            ops.setPadding(0, dp(8), 0, 0)
            fun op(label: String, danger: Boolean = false, onClick: () -> Unit): View =
                Ui.text(this, label, 12.5f, if (danger) Ui.DANGER else Ui.BRAND).apply {
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = Ui.solid(this@MainActivity, Ui.SOFT, 14)
                }.also { o ->
                    o.setOnClickListener { onClick() }
                    ops.addView(o)
                    (ops as ViewGroup).addView(
                        View(this@MainActivity),
                        LinearLayout.LayoutParams(dp(8), 1)
                    )
                }
            op("立即跑") {
                SchedulerService.runNow(this@MainActivity, t.id)
                toast("已启动「${t.name}」")
            }
            op("编辑") { showScheduledEdit(t) }
            op("删除", danger = true) {
                Dlg.alert(this@MainActivity) {
                    title = "删除「${t.name}」"
                    message = "闹钟一并取消，运行记录清空。"
                    danger = true
                    positive = "删除"
                    onPositive = {
                        TaskScheduler.delete(this@MainActivity, t.id)
                        showScheduled()
                    }
                    negative = "算了"
                }
            }
            card.addView(ops)
            body.addView(card, Ui.margin(this, bottom = 12))
        }

        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    private fun authLabel(tier: AuthTier): String = when (tier) {
        AuthTier.READ_ONLY -> "只读"
        AuthTier.PAUSE_BEFORE_SIDE_EFFECT -> "对外动作先停下"
        AuthTier.ALLOWLIST -> "白名单"
        AuthTier.FULL_DELEGATE -> "全权委托"
    }

    private fun showScheduledEdit(task: ScheduledTask?) {
        scheduledShowing = true
        scheduledEditing = task?.id ?: ""
        container.removeAllViews()
        container.addView(buildScheduledEditPage(task), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateBottomBar()
    }

    private fun buildScheduledEditPage(task: ScheduledTask?): View {
        val page = Ui.column(this)
        page.background = Ui.screen(this)
        page.addView(scheduledHead(
            if (task == null) "新建任务" else "编辑任务",
            { showScheduled() },
        ))

        val scroll = android.widget.ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val body = Ui.column(this)
        body.setPadding(dp(16), dp(10), dp(16), dp(24))

        val nameInput = EditText(this).apply {
            hint = "任务名，比如：每日早报"
            textSize = 14f
            setSingleLine(true)
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            setText(task?.name ?: "")
            background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(nameInput, Ui.margin(this, bottom = 10))

        val promptInput = EditText(this).apply {
            hint = "任务原文——就是平时跟它说话的那句话，比如：查一遍邮箱，把重要邮件汇总成三条"
            textSize = 14f
            setSingleLine(false)
            minLines = 4
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            setText(task?.prompt ?: "")
            background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(promptInput, Ui.margin(this, bottom = 12))

        // 用局部变量持有当前档位，循环行只改文字
        var kind = task?.kind ?: ScheduleKind.DAILY
        var time = task?.time?.takeIf { it.isNotEmpty() } ?: "08:00"
        var lock = task?.lockPolicy ?: LockPolicy.WAIT_UNLOCK
        var tier = task?.authTier ?: AuthTier.PAUSE_BEFORE_SIDE_EFFECT

        val timeInput = EditText(this).apply {
            hint = "08:00"
            textSize = 14f
            setSingleLine(true)
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            setText(time)
            background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        fun kindLabel(k: ScheduleKind): String = when (k) {
            ScheduleKind.DAILY -> "每天"
            ScheduleKind.WEEKDAYS -> "工作日"
            ScheduleKind.WEEKLY -> "每周几"
            ScheduleKind.ONCE -> "只跑一次"
        }

        fun lockLabel(l: LockPolicy): String = when (l) {
            LockPolicy.WAIT_UNLOCK -> "亮屏等解锁（5 分钟）"
            LockPolicy.ONLY_UNLOCKED -> "亮屏未锁才跑"
            LockPolicy.RUN_LOCKED -> "锁屏也跑（只做后台）"
        }

        // 三档各是什么意思，说在当场：这行字的差别决定了半夜是「安静地跑完」
        // 还是「手机突然亮起来等你解锁」，光看档名猜不出来
        fun lockHint(l: LockPolicy): String = when (l) {
            LockPolicy.WAIT_UNLOCK ->
                "到点先点亮屏幕叫你，5 分钟内解锁就开跑，等不到跳过并通知。"
            LockPolicy.ONLY_UNLOCKED ->
                "到点屏幕锁着就直接跳过，不留痕、不亮屏。"
            LockPolicy.RUN_LOCKED ->
                "跑脚本、联网搜索、整理文件这类不用看屏幕的活，锁着也照跑：" +
                    "不点亮屏幕、不碰任何屏幕工具，做不了的部分会在结论里写清要你解锁。" +
                    "半夜的活建议配「只读」，否则没人能点确认。"
        }

        val kindRow = Ui.row(this)
        kindRow.setPadding(dp(14), dp(12), dp(14), dp(12))
        kindRow.background = Ui.solid(this, Ui.CARD, 16, Ui.LINE, 1)
        kindRow.addView(Ui.text(this, "重复", 13.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val kindValue = Ui.text(this, kindLabel(kind), 13f, Ui.BRAND).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Ui.solid(this@MainActivity, Ui.BRAND_BG, 12)
            setOnClickListener {
                kind = when (kind) {
                    ScheduleKind.DAILY -> ScheduleKind.WEEKDAYS
                    ScheduleKind.WEEKDAYS -> ScheduleKind.ONCE
                    ScheduleKind.ONCE -> ScheduleKind.DAILY
                    ScheduleKind.WEEKLY -> ScheduleKind.DAILY
                }
                text = kindLabel(kind)
            }
        }
        kindRow.addView(kindValue)
        body.addView(kindRow, Ui.margin(this, bottom = 10))

        body.addView(Ui.text(this, "时间（24 小时制，如 08:00）", 12f, Ui.INK3).apply {
            setPadding(dp(4), 0, 0, dp(6))
        })
        body.addView(timeInput, Ui.margin(this, bottom = 12))

        val lockRow = Ui.row(this)
        lockRow.setPadding(dp(14), dp(12), dp(14), dp(12))
        lockRow.background = Ui.solid(this, Ui.CARD, 16, Ui.LINE, 1)
        lockRow.addView(Ui.text(this, "锁屏时", 13.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 提示行先建：档位按钮的点击回调要改它的文字（局部变量必须先声明后使用）
        val lockHintView = Ui.text(this, lockHint(lock), 11.5f, Ui.INK3)
        val lockValue = Ui.text(this, lockLabel(lock), 13f, Ui.BRAND).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Ui.solid(this@MainActivity, Ui.BRAND_BG, 12)
            setOnClickListener {
                // 三档循环：亮屏等解锁 → 亮屏未锁才跑 → 锁屏也跑
                lock = when (lock) {
                    LockPolicy.WAIT_UNLOCK -> LockPolicy.ONLY_UNLOCKED
                    LockPolicy.ONLY_UNLOCKED -> LockPolicy.RUN_LOCKED
                    LockPolicy.RUN_LOCKED -> LockPolicy.WAIT_UNLOCK
                }
                text = lockLabel(lock)
                lockHintView.text = lockHint(lock)
            }
        }
        lockRow.addView(lockValue)
        body.addView(lockRow, Ui.margin(this, bottom = 6))
        lockHintView.setPadding(dp(4), 0, 0, dp(10))
        body.addView(lockHintView)

        val tierRow = Ui.row(this)
        tierRow.setPadding(dp(14), dp(12), dp(14), dp(12))
        tierRow.background = Ui.solid(this, Ui.CARD, 16, Ui.LINE, 1)
        tierRow.addView(Ui.text(this, "无人值守", 13.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        var tierBeforeFull: AuthTier? = null // 兼作"确认中"标记，防重复弹卡
        val tierValue = Ui.text(this, authLabel(tier), 13f, Ui.BRAND).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Ui.solid(this@MainActivity, Ui.BRAND_BG, 12)
            setOnClickListener {
                when (tier) {
                    AuthTier.PAUSE_BEFORE_SIDE_EFFECT -> {
                        tier = AuthTier.READ_ONLY
                        text = authLabel(tier)
                    }

                    AuthTier.READ_ONLY -> {
                        // 全权委托危险：点过去先弹确认，不确认就留在原档，不误触；
                        // 确认框还开着就不再叠一层
                        if (tierBeforeFull == null) {
                            tierBeforeFull = tier
                            Dlg.alert(this@MainActivity) {
                                title = "全权委托确认"
                                message = "这个任务到点运行时，所有拦截都会自动放行——" +
                                    "包括点付款、转账、删除按钮，不会问你。" +
                                    "只有任务内容完全可信、你自己担责时才开。"
                                danger = true
                                positive = "确认全权委托"
                                onPositive = {
                                    tier = AuthTier.FULL_DELEGATE
                                    text = authLabel(tier)
                                    tierBeforeFull = null
                                }
                                negative = "算了"
                                onNegative = { tierBeforeFull = null }
                            }
                        }
                    }

                    else -> {
                        tier = AuthTier.PAUSE_BEFORE_SIDE_EFFECT
                        text = authLabel(tier)
                    }
                }
            }
        }
        tierRow.addView(tierValue)
        body.addView(tierRow, Ui.margin(this, bottom = 6))
        body.addView(Ui.text(this,
            "只读：只查只汇总，对外动作直接不做（无人值守最稳）。\n" +
                "先停下：查和准备自动做，付款、发送前发通知等你点。\n" +
                "全权委托：所有拦截自动放行，包括付款和删除——保存时还会再确认一次。",
            11.5f, Ui.INK3).apply {
            setPadding(dp(4), 0, 0, dp(10))
        })

        val save = Ui.text(this, "保存", 15f, Ui.ON_BRAND_BG).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(13), 0, dp(13))
            background = Ui.solid(this@MainActivity, Ui.BRAND, 16)
            setOnClickListener {
                val name = nameInput.text.toString().trim()
                val prompt = promptInput.text.toString().trim()
                val t = timeInput.text.toString().trim()
                if (name.isEmpty()) { toast("先给任务起个名字"); return@setOnClickListener }
                if (prompt.isEmpty()) { toast("任务原文不能为空"); return@setOnClickListener }
                if (ScheduledTask.parseTime(t).let { (h, m) -> h * 60 + m } == 8 * 60 &&
                    t != "08:00" && !t.contains(":")) {
                    toast("时间写成 HH:mm，比如 08:30"); return@setOnClickListener
                }
                val now = System.currentTimeMillis()
                val base = task ?: ScheduledTask(
                    id = ScheduledTask.newId(), name = name, prompt = prompt,
                    kind = kind, time = t, createdAt = now,
                )
                val onceAt = if (kind == ScheduleKind.ONCE) {
                    val cal = java.util.Calendar.getInstance()
                    val (h, m) = ScheduledTask.parseTime(t)
                    cal.set(java.util.Calendar.HOUR_OF_DAY, h)
                    cal.set(java.util.Calendar.MINUTE, m)
                    cal.set(java.util.Calendar.SECOND, 0)
                    if (cal.timeInMillis <= now) cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                    cal.timeInMillis
                } else base.onceAt
                val updated = base.copy(
                    name = name, prompt = prompt, kind = kind, time = t,
                    lockPolicy = lock, authTier = tier,
                ).let { if (kind == ScheduleKind.ONCE) it.copy(onceAt = onceAt) else it }
                if (tier == AuthTier.FULL_DELEGATE) {
                    Dlg.alert(this@MainActivity) {
                        title = "全权委托确认"
                        message = "这个任务里所有审批都会自动放行，包括付款和发送。" +
                            "只有你自己担责时才开。"
                        danger = true
                        positive = "确认全权委托"
                        onPositive = {
                            TaskScheduler.save(this@MainActivity, updated.copy(authTier = AuthTier.FULL_DELEGATE))
                            showScheduled()
                        }
                        negative = "算了"
                    }
                } else {
                    TaskScheduler.save(this@MainActivity, updated)
                    showScheduled()
                }
            }
        }
        body.addView(save, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    // ---------------------------------------------------------------- 工作台

    /**
     * 工作台目录说明。
     *
     * 一旦允许模型读写文件，用户第一反应必然是「写到哪去了」。不告诉他，等于在他手机里
     * 留了一个看不见的抽屉——那比不给这个能力更糟。
     */
    /** 工作台整页正盖在对话页上；返回键先收工作台。 */
    private var workspaceShowing = false

    /** 工作台当前浏览的子目录（null = 根目录）。点文件夹进子页，返回回上一层。 */
    private var workspaceFolder: String? = null

    /** 工作台是从哪进来的（chat / settings），返回时回到原处。 */
    private var workspaceFrom = "chat"

    /**
     * 工作台：现在是底部 tab 之一（原来是从聊天盖上来的覆盖页）。
     * [from] 只剩记录用途（子目录刷新回调还认它），返回逻辑不再依赖——
     * 想回聊天点底栏第一个 tab 就行。子目录导航照旧在容器里换页。
     */
    private fun showWorkspace(from: String = "chat") {
        // 重画（删除文件/弹窗回调）时把当前位置记到当前这一层。
        // 只认「工作台真的在展示」的情况：从聊天 tab 切过来时容器里是聊天页，
        // 这时候量到的滚动值不是工作台的，记进去就把原位置覆盖成 0（真机反馈：
        // 每次回工作台都停在同一个位置）。
        stashWorkspaceScroll()
        workspaceFrom = from
        workspaceShowing = true
        extManageShowing = false
        currentTab = 1
        renderWorkspace(workspaceKey(workspaceFolder))
        updateBottomBar()
    }

    /** 离开工作台 tab 前记下当前层的滚动位置；只有工作台页确实在展示时才算数。 */
    private fun stashWorkspaceScroll() {
        if (workspaceShowing && currentTab == 1) {
            workspaceScrolls[workspaceKey(workspaceFolder)] = rememberScroll()
        }
    }

    /** 工作台页左上角的返回钮：子目录回上一层；根目录切回聊天 tab。 */
    private fun backOutOfWorkspace() {
        if (workspaceFolder.isNullOrEmpty()) showChat() else showWorkspaceAt(
            workspaceFolder!!.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null })
    }

    /** 进入某个子目录页（null = 回根目录）。删除文件等回调里的 showWorkspace(workspaceFrom) 会停在当前目录。 */
    private fun showWorkspaceAt(folder: String?) {
        // 换层之前先按「旧层」的 key 记账——否则旧页的偏移量会被记到目标层头上
        stashWorkspaceScroll()
        workspaceFolder = folder
        workspaceShowing = true
        renderWorkspace(workspaceKey(folder))
    }

    /** 画出工作台并恢复 [restoreKey] 那一层的位置（换页统一走这里，避免各处口径不一致）。 */
    private fun renderWorkspace(restoreKey: String) {
        container.removeAllViews()
        container.addView(buildWorkspacePage(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        restoreScroll(workspaceScrolls[restoreKey] ?: 0)
    }

    /**
     * 覆盖页（设置/定时任务/阅读页）关闭时回到**当前 tab**——不再是写死回聊天：
     * 从工作台 tab 进设置又关掉，该回工作台还是回工作台。
     */
    private fun reattachChat() {
        when (currentTab) {
            1 -> {
                workspaceShowing = true
                renderWorkspace(workspaceKey(workspaceFolder))
                updateBottomBar()
            }
            2 -> showExt()
            else -> showChat()
        }
    }

    private fun buildWorkspacePage(): View {
        val root = getExternalFilesDir(null) ?: filesDir
        val folder = workspaceFolder
        val dir = if (folder.isNullOrEmpty()) root else java.io.File(root, folder)
        // 隐藏文件（.artifacts.json 成品登记表）不进列表
        val files = dir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }
            .sortedByDescending { it.lastModified() }
            .take(500)
            .toList()

        // 分组判定，两层：①登记过的成品永远置顶（脚本也能是成品——Workbench 登记
        // 了就认）；②没登记的按扩展名兜底分文档类。其余按顶层文件夹分组，
        // 文件夹跟文件一样是一张白卡，点开进子目录页——2026-11-20 ACM 押题实录：
        // 40 个字体子集 + 一堆 .py 把 PDF 压在下面
        val artifactSet = runCatching {
            val arr = org.json.JSONArray(java.io.File(root, ".artifacts.json").readText())
            (0 until arr.length()).map { arr.optString(it) }.toHashSet()
        }.getOrDefault(hashSetOf())
        val DELIVER_EXT = setOf("pdf", "docx", "pptx", "xlsx", "csv", "html")

        fun relOf(f: java.io.File) = f.relativeTo(dir).path.replace('\\', '/')
        // 登记表记的是相对工作台根目录的路径；子页里换算成相对当前目录再比对
        fun registered(f: java.io.File): Boolean {
            val rel = relOf(f)
            if (folder.isNullOrEmpty()) return rel in artifactSet
            return "$folder/$rel" in artifactSet
        }
        val deliverables = files.filter { registered(it) || it.extension.lowercase() in DELIVER_EXT }
        val rest = files.filter { it !in deliverables }
        // 其余文件按顶层文件夹分组：当前目录散件一组，每个子目录一组
        val byFolder = rest.groupBy { f ->
            val rel = relOf(f)
            if ('/' in rel) rel.substringBefore('/') else ""
        }
        val loose = byFolder[""] ?: emptyList()
        val folders = byFolder.keys.filter { it.isNotEmpty() }.sorted()

        val page = Ui.column(this)
        page.background = Ui.screen(this)

        // ---- 顶栏：返回圆钮 + 大标题 + 复制路径。子目录页标题显示目录名，返回回上一层
        val head = Ui.row(this)
        head.setPadding(dp(14), dp(14), dp(14), dp(4))
        head.addView(Ui.text(this, "←", 17f, Ui.INK).apply {
            gravity = android.view.Gravity.CENTER
            contentDescription = "返回"
            background = Ui.solid(this@MainActivity, Ui.GLASS, 20)
            setOnClickListener {
                if (folder.isNullOrEmpty()) backOutOfWorkspace() else showWorkspaceAt(
                    folder.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null })
            }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(Ui.text(this,
            if (folder.isNullOrEmpty()) "工作台" else folder.substringAfterLast('/'),
            20f, Ui.INK, true).apply {
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.textButton(this, "复制路径", Ui.INK2, 12.5f) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("path", dir.absolutePath))
            toast("路径已复制")
        })
        page.addView(head)

        val scroll = android.widget.ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        val body = Ui.column(this)
        body.setPadding(dp(16), dp(8), dp(16), dp(24))

        body.addView(Ui.text(this,
            "${dir.absolutePath.replace("/storage/emulated/0", "内部存储")} · 共 ${files.size} 个文件",
            10.5f, Ui.INK4).apply { setPadding(dp(2), dp(4), dp(2), dp(12)) })

        // 一个文件行卡片：文件名 + 大小 + 改动时间 + 删除钮，点开进阅读页预览
        fun fileRow(f: java.io.File) {
            val rel = f.relativeTo(dir).path.replace('\\', '/')
            val row = Ui.row(this)
            row.setPadding(dp(13), dp(11), dp(13), dp(11))
            row.background = Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)

            val text = Ui.column(this)
            val name = Ui.text(this, rel, 13f, Ui.INK, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            text.addView(name)
            val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINESE)
                .format(java.util.Date(f.lastModified()))
            text.addView(Ui.text(this, "${humanSize(f.length())} · $time", 11f, Ui.INK3)
                .apply { setPadding(0, dp(3), 0, 0) })
            row.addView(text, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 删除钮：视觉小但热区 44dp；先确认再删，误触一次长按或点到不会直接丢文件
            row.addView(Ui.text(this, "🗑", 13f, Ui.INK4).apply {
                gravity = android.view.Gravity.CENTER
                contentDescription = "删除 $rel"
                setOnClickListener { confirmDeleteFile(f, rel) }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            row.addView(Ui.text(this, "›", 14f, Ui.INK4))

            // 预览统一按工作台根目录解析（对话页产物卡片、.artifacts.json 都是根相对）。
            // 子目录页里 rel 是相对当前目录的，直接传会解析到根下不存在的路径——
            // 2026-11-25 实录：文件夹里的每个文件点开都报「文件不见了」，用户还当技能
            // 坏了把 hot-events-digest 删了。这里补上目录前缀，换成根相对再交出去。
            val relForOpen = if (folder.isNullOrEmpty()) rel else "$folder/$rel"
            row.setOnClickListener { showArtifactPreview(relForOpen) }
            body.addView(row, Ui.margin(this, bottom = 8))
        }

        fun section(label: String, hint: String) {
            body.addView(Ui.text(this, label, 12.5f, Ui.INK, true).apply {
                setPadding(dp(2), dp(10), dp(2), dp(2))
            })
            body.addView(Ui.text(this, hint, 10.5f, Ui.INK4).apply {
                setPadding(dp(2), 0, dp(2), dp(8))
            })
        }

        if (files.isEmpty()) {
            val empty = Ui.column(this)
            empty.gravity = android.view.Gravity.CENTER
            empty.setPadding(dp(20), dp(60), dp(20), dp(20))
            empty.addView(Ui.text(this, "还是空的", 16f, Ui.INK2, true))
            empty.addView(Ui.text(this, "让助手写点什么，文件就会出现在这里。\n比如「写一个 todo.md」。",
                12.5f, Ui.INK3).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
            })
            body.addView(empty)
        } else {
            if (deliverables.isNotEmpty()) {
                section("成品文件", "任务产出的交付物，直接点开用")
                for (f in deliverables) fileRow(f)
            }
            // 文件夹行：跟文件行同一张白卡（圆角、描边、内距一致），点开进子目录页
            if (folders.isNotEmpty()) {
                section("文件夹", "按目录分组，点开进入")
                for (name in folders) {
                    val items = byFolder[name] ?: continue
                    val head = Ui.row(this)
                    head.setPadding(dp(13), dp(11), dp(13), dp(11))
                    head.gravity = android.view.Gravity.CENTER_VERTICAL
                    head.background = Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)
                    val text = Ui.column(this)
                    text.addView(Ui.text(this, name, 13f, Ui.INK, true).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    })
                    text.addView(Ui.text(this, "${items.size} 个文件", 11f, Ui.INK3)
                        .apply { setPadding(0, dp(3), 0, 0) })
                    head.addView(text, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    head.addView(Ui.text(this, "›", 14f, Ui.INK4))
                    head.setOnClickListener {
                        showWorkspaceAt(if (folder.isNullOrEmpty()) name else "$folder/$name")
                    }
                    body.addView(head, Ui.margin(this, bottom = 8))
                }
            }
            if (loose.isNotEmpty()) {
                section("其他文件", "脚本与中间产物")
                for (f in loose) fileRow(f)
            }
        }

        // ---- 底部危险操作：清空（只在根目录给，子目录里误触会波及整库）
        if (files.isNotEmpty() && folder == null) {
            body.addView(Ui.textButton(this, "清空工作台", Ui.DANGER, 13f) {
                confirmWipeWorkspace(dir)
            }, Ui.margin(this, top = 10))
        }

        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    /** 文件大小的说法：B / KB / MB，一位小数都嫌多就去掉。 */
    private fun humanSize(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format(java.util.Locale.CHINESE, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(java.util.Locale.CHINESE, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    // ---------------------------------------------------------------- 产物预览

    /** 阅读页正盖在对话页上；返回键先收阅读页，不直接退 App。 */
    private var artifactShowing = false

    /** 前台浏览器页盖在对话页上。WebView 不随页面关闭销毁，回来还能接着用。 */
    private var browserShowing = false

    /**
     * 把浏览器页推到界面上。
     *
     * 入口三个：卡片上的「回到浏览器」、附件菜单里的「浏览器」、以及看直播
     * （[BrowserPage.openViewer] → onOpenPage）。**agent 开页不走这里**——
     * 它只把 WebView 停进停放位，聊天界面不动，用户看卡片上的缩略图就行。
     */
    private fun showBrowser() {
        if (browserShowing) return
        // 没有活着的页面就别开一张空白浏览器页：那上面只有一个地址栏和「关闭」，
        // 用户点进来只会以为界面坏了。说一句「让它开一个」比空页有用。
        if (!BrowserPage.isOpen()) {
            chat?.addNote("浏览器还没打开页面：跟月溯说「打开 xxx」就行。")
            return
        }
        browserShowing = true
        container.removeAllViews()
        updateBottomBar()
        container.addView(
            BrowserPage.build(this, onClose = { closeBrowser() }),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    /**
     * 看服务器浏览器的直播。
     *
     * 地址现取现用，**只交给 WebView**：不打印、不进聊天、不写日志（验收 5 就是这条）。
     * 关掉这个页面不会停服务器上的任务——[BrowserPage.openViewer] 不碰 /stream/stop，
     * 真要停是在直播页里点「结束」。
     */
    private fun openLiveView() {
        val url = RelayWatch.viewerUrl()
        if (url == null) {
            chat?.addNote("看直播要先配好 relay 的 token（工作台 skills/relay/token.txt）。")
            return
        }
        if (!BrowserPage.openViewer(url)) {
            chat?.addNote("App 不在前台，直播页开不了。切回月溯再点。")
            return
        }
        showBrowser()
    }

    private fun closeBrowser() {
        browserShowing = false
        // 收起页面 ≠ 结束任务：WebView 挪进停放位接着跑（不调 onPause），
        // agent 在聊天里发的指令照做。销毁或摘掉的话，页面、表单、登录态全没了，
        // 而且宽高变 0，状态卡的缩略图也就再也刷新不了。
        BrowserPage.dock(browserDock)
        reattachChat()
        updateBottomBar()
        refreshBrowserCard()
    }

    /**
     * 状态卡上的动作。
     *
     * `pause_toggle` 的方向在这里判，不看按钮上的字：卡片是异步刷新的，
     * 用户手快时按钮文案可能落后一帧，以引擎当前状态为准永远是对的。
     */
    private fun onBrowserCardAction(action: String) {
        when (action) {
            "open" -> showBrowser()
            // 服务器那张卡：点它就是看直播。地址含 token，只进 WebView，不进聊天、不进日志。
            "relay_open" -> openLiveView()
            "pause_toggle" ->
                if (BrowserPage.snapshot().paused) BrowserPage.resume()
                else BrowserPage.pause("你点了暂停")
            "end" -> {
                // 结束 = 彻底释放：页面已经销毁，别再把 WebView 挪进停放位（那里已经空了）。
                // 收完直接回聊天，卡片留一条「已结束」的灰记录。
                BrowserPage.endTask()
                if (browserShowing) {
                    browserShowing = false
                    reattachChat()
                    updateBottomBar()
                }
            }
        }
        refreshBrowserCard()
    }

    /**
     * 把引擎的状态推给聊天里的卡。
     *
     * 只画、不碰 WebView——状态卡的数据只能来自 BrowserEngine（红线）。
     * 别的会话的任务不显示：卡片跟着任务走，不跟着会话走，新开会话不该看见旧任务的卡。
     */
    private fun refreshBrowserCard() {
        val c = chat ?: return
        val sid = AgentHost.currentSessionId().orEmpty()
        // 服务器任务先画：它和手机上的浏览器是两张卡、两个槽，互不顶替。
        // 换会话就把旧会话那张留在原地（不重画），和前台卡一个口径。
        RelayWatch.snapshot()?.let { r ->
            if (r.session.isEmpty() || r.session == sid) c.browserCard(r)
        }
        val s = BrowserPage.snapshot()
        if (s.taskId == 0L) return
        if (s.session.isNotEmpty() && s.session != sid) return
        c.browserCard(s)
    }

    /**
     * 点产物卡片：整页阅读视图（照 dsh-Go 的预览版式）。
     *
     * Markdown 渲染成排版（标题/表格/引用/列表/代码井），不是 Markdown 的
     * 文件整篇进等宽代码井。超 40 万字符只读前段，末尾注明后面还有多少。
     */
    private fun showArtifactPreview(path: String) {
        val dir = getExternalFilesDir(null) ?: filesDir
        val f = java.io.File(dir, path)
        if (!f.exists() || !f.isFile) {
            toast("文件不见了：$path")
            return
        }
        // 二进制产物分三路：PDF/图片本机真渲染；pptx/docx/zip 是 zip 包着 XML，
        // 解出正文转 Markdown 走阅读视图；其余给说明卡 + 分享。
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext in BINARY_ARTIFACTS) {
            artifactShowing = true
            container.removeAllViews()
            updateBottomBar()
            if (ext == "pdf" || ext in BinaryPreview.IMAGE_EXT) {
                container.addView(
                    BinaryPreview.build(this, f, path,
                        onClose = { closeArtifact() },
                        onShare = { shareArtifact(f, path) }),
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                return
            }
            if (ext in setOf("pptx", "docx", "xlsx", "zip")) {
                val md = when (ext) {
                    "pptx" -> OfficeText.pptxToMarkdown(f)
                    "docx" -> OfficeText.docxToMarkdown(f)
                    "xlsx" -> OfficeText.xlsxToMarkdown(f)
                    else -> OfficeText.zipToMarkdown(f)
                }
                if (md != null) {
                    container.addView(
                        ArtifactReader.build(
                            this, path, md, null,
                            onClose = { closeArtifact() },
                            onCopy = {
                                val cm = getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("content", md))
                                toast("已复制提取的文本")
                            },
                            onShare = { shareArtifact(f, path) },
                        ),
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    )
                    return
                }
            }
            val sizeKb = f.length() / 1024
            val desc = when (ext) {
                "pptx" -> "PPT 演示文稿，可在 WPS / PowerPoint 里编辑"
                else -> "二进制文件"
            }
            container.addView(
                ArtifactReader.build(
                    this, path, "# $path\n\n这是一个 **$desc**，共 $sizeKb KB。\n\n" +
                        "预览器暂不支持直接显示，点下面的「分享」用 WPS、浏览器或其他应用打开。\n",
                    null,
                    onClose = { closeArtifact() },
                    onCopy = { toast("二进制文件没有可复制的内容") },
                    onShare = { shareArtifact(f, path) },
                ),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            return
        }
        var tail: String? = null
        // HTML 不进代码井：进内置 WebView 全屏渲染（真浏览器内核，localStorage、
        // 相对路径资源都可用）。渲染服务起不来才退回文本预览。
        if (ext in setOf("html", "htm")) {
            try {
                artifactShowing = true
                container.removeAllViews()
                updateBottomBar()
                container.addView(
                    HtmlPreview.build(this, dir, f, path,
                        onClose = { closeArtifact() },
                        onOpenBrowser = { openHtmlInBrowser(path) }),
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                return
            } catch (e: Exception) {
                toast("网页渲染失败，退回文本预览：${e.message ?: ""}")
            }
        }
        val content = try {
            val cap = 400_000
            var read = if (f.length() > cap) {
                val head = f.inputStream().use { input ->
                    val buf = ByteArray(cap)
                    val n = input.read(buf)
                    String(buf, 0, n.coerceAtLeast(0), Charsets.UTF_8)
                }
                tail = "…后面还有，共 ${f.length()} 字节"
                head
            } else {
                f.readText()
            }
            // 模型把 / 过度转义成 \/ 落盘的老文件：预览和复制都按归一后的内容给，
            // 和微信等 CommonMark 阅读器的显示口径一致，复制出去也不再带斜线
            if (read.contains("\\/")) read = read.replace("\\/", "/")
            read
        } catch (e: Exception) {
            toast("读不出来，可能是二进制文件")
            return
        }

        artifactShowing = true
        // 从工作台点进预览前记住列表位置——返回时列表重画要回到原地
        if (workspaceShowing) workspaceScrolls[workspaceKey(workspaceFolder)] = rememberScroll()
        container.removeAllViews()
        updateBottomBar()
        container.addView(
            ArtifactReader.build(
                this, path, content, tail,
                onClose = { closeArtifact() },
                onCopy = {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("content", content))
                    toast("已复制 ${content.length} 个字符")
                },
                onShare = { shareArtifact(f, path) },
            ),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun closeArtifact() {        artifactShowing = false
        if (workspaceShowing) {
            // 从工作台点进来的预览：返回键回到工作台列表，不跳回对话
            container.removeAllViews()
            container.addView(buildWorkspacePage(), FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // 列表重画后回到点进来时的位置（弹回顶部是真机反馈的不便）
            restoreScroll(workspaceScrolls[workspaceKey(workspaceFolder)] ?: 0)
        } else {
            reattachChat()
        }
        updateBottomBar()
    }

    /**
     * 用系统浏览器打开工作台里的网页。
     *
     * 为什么不走 content://：手机浏览器普遍不认这个 scheme，vivo 自带浏览器直接把
     * URI 整段当搜索词发给搜索引擎（2026-11-17 用户实测，cet6-reading-lab 打不开）。
     * 改走 ArtifactServer 的 http://127.0.0.1 回环地址——浏览器全都认识。
     */
    private fun openHtmlInBrowser(path: String) {
        val dir = getExternalFilesDir(null) ?: filesDir
        if (!ArtifactServer.start(dir)) {
            toast("本机网页服务没起来，稍后再试")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(ArtifactServer.url(path)))
        try {
            startActivity(intent)
        } catch (e: Exception) {
            toast("手机上找不到浏览器：${e.message ?: ""}")
        }
    }

    /** 通过只读 provider 把文件交给别的应用（WPS、浏览器、文件管理器）。 */
    private fun shareArtifact(f: java.io.File, path: String) {
        // 网页文件一律走本机 HTTP：content:// 交给浏览器只会变成一次搜索
        if (path.substringAfterLast('.', "").lowercase() in setOf("html", "htm")) {
            openHtmlInBrowser(path)
            return
        }
        val uri = android.net.Uri.Builder()
            .scheme("content")
            .authority("$packageName.artifacts")
            .encodedPath("/" + path.trimStart('/'))
            .build()
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            // 没有应用能打开这个类型：退到系统分享面板，让用户自己挑
            val share = Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, "打开 $path"))
        }
    }

    /**
     * shell 开关。
     *
     * 关闭直接关，开启要过一个说人话的确认——这是唯一一个能力超出沙箱的开关，
     * 值得多问一句。默认关，不是不信任模型，是让用户知道自己给了什么。
     */
    private fun toggleShell() {
        if (settings.shellOn) {
            settings.shellOn = false
            toast("已关闭：助手不能再执行命令")
            return
        }
        Dlg.alert(this) {
            title = "允许执行命令？"
            message =
                "打开后，助手可以在工作台目录里执行 shell 命令，批量处理文件会快很多。\n\n" +
                "它没有 root 权限，碰不到系统和其他应用的数据。但命令能做的事比读写文件多，" +
                "建议先用几天文件工具，觉得信得过再打开。"
            positive = "打开"
            onPositive = {
                settings.shellOn = true
                toast("已打开。下一次对话生效")
            }
            negative = "算了"
        }
    }

    /**
     * Python 环境开关。
     *
     * 关闭直接关（不删已下载的 rootfs——重新开不用再下载几十 MB）；
     * 开启要过一个说人话的确认：首次使用会下载约 16MB 运行环境。
     */
    private fun togglePy() {
        if (settings.pyOn) {
            settings.pyOn = false
            toast("已关闭：助手不能跑 Python 了（已下载的环境保留）")
            return
        }
        Dlg.alert(this) {
            title = "打开 Python 环境？"
            message =
                "打开后，助手可以在一个完整的 Linux 环境（Alpine + Python 3 + pip）里运行脚本，" +
                "数据处理、画图、跑现成的 .py 代码都会更顺手。\n\n" +
                "首次使用会自动在 Wi-Fi/流量下下载约 16MB 的运行环境（下载后占用约 60MB 存储）。" +
                "全程没有 root 权限，只能在应用自己的目录里活动。"
            positive = "打开"
            onPositive = {
                settings.pyOn = true
                // 开关打开就着手准备，别等会话里第一次调用才动——用户在这里
                // 看着状态行呢，立刻给出「准备中 + 进度」的反馈才对。
                // prepare() 幂等：已在下载/已就绪时直接返回，不会重复下。
                PyRuntime.shared?.prepare()
                toast("已打开。正在后台准备环境（约 16MB）")
                if (settingsShowing) refreshSettings()   // 弹窗回调晚于建页，这里补一次
            }
            negative = "算了"
        }
    }

    /** 设置行上 Python 的状态小字。 */
    /** 虚拟屏（聊天用）的设置行状态：装/连/授/屏四道门，卡在哪道就说哪道。 */
    private fun bgStatusText(): String = when {
        // 版本是硬门槛：getWindowsOnAllDisplays 是 API 30+，以下读屏/输入/截图
        // 三处直接报 UNSUPPORTED。放第一行，用户一眼就知道不是没装没授权。
        Build.VERSION.SDK_INT < 30 -> "需要 Android 11+（当前 Android ${Build.VERSION.RELEASE}）"
        !ShizukuClient.installed(this) -> "未安装 Shizuku"
        !accessibilityOn -> "需要无障碍服务"
        !ShizukuClient.running() -> "Shizuku 未连接（重启月溯）"
        !ShizukuClient.ready() -> "Shizuku 未授权 · 点我授权"
        // 屏在就是就绪：熄屏时系统会把虚拟屏标成暗态，但窗口树还在，照常操作
        BackgroundDisplay.isAlive() -> "就绪"
        else -> "未启动 · 点我自检"
    }

    private fun pyStatusText(): String {
        if (!settings.pyOn) return "已关闭"
        // 下载中的进度优先（rootfs 目录要在解包阶段才出现，光看文件系统
        // 分不出「没下」和「在下」）
        PyRuntime.shared?.progressLabel()?.let { return "准备中（$it）" }
        val dir = java.io.File(filesDir, "rootfs")
        return when {
            java.io.File(dir, "pyver.txt").isFile -> "已就绪"
            dir.isDirectory -> "准备中"
            else -> "待下载（约 16MB）"
        }
    }

    /** 设置行上 MCP 的状态小字：开关 + 库存里启用了几个服务。 */
    private fun mcpStatusText(): String {
        if (!AgentHost.mcpOn()) return "已关闭"
        val all = AgentHost.mcpServers()
        return if (all.isEmpty()) "已打开 · 库存里还没有服务"
        else "已打开 · ${all.count { AgentHost.mcpServerOn(it.name) }}/${all.size} 个服务启用"
    }

    /**
     * MCP 总开关。开启前过一遍确认，并顺便告诉用户配置文件在哪、格式长什么样——
     * 这个能力没有引导页，设置弹窗就是唯一的说明书。
     */
    private fun toggleMcp() {
        if (AgentHost.mcpOn()) {
            AgentHost.setMcpOn(false)
            toast("已关闭：外部工具服务不再接入")
            return
        }
        val n = AgentHost.mcpServers().size
        Dlg.alert(this) {
            title = "打开 MCP 服务？"
            message =
                "打开后，助手可以调用你在工作台 mcp.json 里配置的外部工具服务（MCP 协议，HTTP 传输）。\n\n" +
                (if (n == 0)
                    "当前还没配置服务。配置方法：让助手在工作台建 mcp.json，格式：\n" +
                    "{\"servers\":[{\"name\":\"名字\",\"url\":\"https://…/mcp\"," +
                    "\"headers\":{\"Authorization\":\"Bearer 凭证\"}," +
                    "\"tools\":[\"只要的工具名\"]}]}\n\n"
                else "已配置 $n 个服务，下次对话生效。\n\n") +
                "注意：mcp.json 可以由助手写入，但这里只放库存——具体连哪几个，进服务清单一个个拨。" +
                "总开关和每服务开关都只有你能拨——配置里别放不想让它用的凭证。"
            positive = "打开"
            onPositive = {
                AgentHost.setMcpOn(true)
                toast("已打开。去服务清单里挑要用的")
                if (settingsShowing) refreshSettings()
                showMcp()
            }
            negative = "算了"
        }
    }

    /**
     * MCP 服务清单面板：看库存、单独开关。
     *
     * mcp.json 是库存（模型随时能写、能加新服务），这里拨的是「允许连接」的闸——
     * 新出现的服务一律默认不连，总开关和每服务开关都只有用户能拨。
     * 面板不做配置编辑：改库存该在工作台改 mcp.json（助手一句话就能帮改），手机上塞
     * 一个 JSON 编辑器是帮倒忙。
     */
    private fun showMcp() {
        val servers = AgentHost.mcpServers()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)

        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM
        scrim.setOnClickListener { dialog.dismiss() }

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))
        // 点卡片不该把卡片关掉（点击事件别冒泡到遮罩）
        card.isClickable = true

        val head = Ui.row(this)
        head.addView(Ui.text(this, "MCP 服务", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this,
            "工作台 mcp.json 里存着的服务都在这。新加的默认不连——拨「已启用」才接入下一次对话。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })

        // ---- 总开关
        val master = Ui.row(this)
        master.setPadding(dp(13), dp(12), dp(13), dp(12))
        master.background = Ui.solid(this, Ui.SOFT, 14)
        master.addView(Ui.text(this, "启用 MCP 服务", 14.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        master.addView(Ui.text(this, if (AgentHost.mcpOn()) "开" else "关", 13f,
            if (AgentHost.mcpOn()) Ui.BRAND else Ui.INK3, true))
        master.setOnClickListener {
            if (AgentHost.mcpOn()) {
                AgentHost.setMcpOn(false)
                toast("已关闭：外部工具服务不再接入")
                if (settingsShowing) refreshSettings()
                dialog.dismiss()
                showMcp()
            } else {
                // 开要走确认弹窗（顺带看格式说明），确认后 onPositive 会重开本面板
                dialog.dismiss()
                toggleMcp()
            }
        }
        card.addView(master, Ui.margin(this, bottom = 10))

        // ---- 库存清单
        val list = Ui.column(this)
        if (servers.isEmpty()) {
            list.addView(Ui.text(this,
                "库存里还没有服务。让助手在工作台建 mcp.json，格式：\n" +
                    "{\"servers\":[{\"name\":\"名字\",\"url\":\"https://…/mcp\"," +
                    "\"headers\":{\"Authorization\":\"Bearer 凭证\"}," +
                    "\"tools\":[\"只要的工具名\"]}]}",
                12.5f, Ui.INK3).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(2), dp(10), dp(2), dp(10))
            })
        }
        for (s in servers) {
            val name = s.name
            val on = AgentHost.mcpServerOn(name)
            val row = Ui.row(this)
            row.setPadding(dp(13), dp(11), dp(13), dp(11))
            row.background = Ui.solid(this, if (on) Ui.CARD else Ui.SOFT, 14, Ui.LINE, 1)

            val textBox = Ui.column(this)
            textBox.addView(Ui.text(this, name, 14.5f, if (on) Ui.INK else Ui.INK3, true))
            textBox.addView(Ui.text(this, s.url, 11f, Ui.INK3).apply {
                setPadding(0, dp(3), 0, 0)
            })
            // 白名单服务显示取几个工具：聚合型服务不筛会把工具表占满，这个数字是唯一的提示
            if (s.tools.isNotEmpty()) {
                textBox.addView(Ui.text(this, "只取 ${s.tools.size} 个指定工具", 10.5f, Ui.INK3).apply {
                    setPadding(0, dp(2), 0, 0)
                })
            }
            // 工具选择入口：点这里进清单勾选，不触发整行的启用开关
            textBox.addView(Ui.textButton(this, "选工具 ›", Ui.BRAND, 11f) {
                showMcpTools(s)
            }.apply { setPadding(0, dp(4), 0, 0) })
            row.addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 整行点击就是开关：这里没有「正文」可看，开关就是全部操作
            row.addView(Ui.text(this, if (on) "已启用" else "未启用", 11.5f,
                if (on) Ui.BRAND else Ui.INK3, on).apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
            })
            row.setOnClickListener {
                val nowOn = AgentHost.toggleMcpServer(name)
                toast(
                    if (nowOn) "已启用「$name」，下一次对话接入"
                    else "已停用「$name」，工具不再注册"
                )
                if (settingsShowing) refreshSettings()
                dialog.dismiss()
                showMcp()
            }
            list.addView(row, Ui.margin(this, bottom = 8))
        }

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
        }
        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            // 超过 4 个才限高滚动，否则底部留一大片空白更难看
            if (servers.size > 4) height = dp(340)
        })

        scrim.addView(card)
        dialog.setContentView(scrim)
        dialog.show()
    }

    /** 服务 → 工具清单的内存缓存：面板反复开关不用每次都真连一遍。 */
    private val mcpToolCache = HashMap<String, List<McpClient.McpToolDef>>()

    /**
     * 单个服务的工具清单：勾选哪些就只注册哪些（写回 mcp.json 的 tools 字段）。
     * 读取要真连服务（initialize + tools/list），放后台线程；勾选即存，不用「完成」按钮。
     * 一个都不勾 = 不过滤（默认取前 10 个）——和 mcp.json 里不写 tools 字段同义。
     */
    private fun showMcpTools(server: McpServer) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)

        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM
        scrim.setOnClickListener { dialog.dismiss() }

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))
        card.isClickable = true

        val head = Ui.row(this)
        head.addView(Ui.text(this, server.name, 16f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this, server.url, 11f, Ui.INK3).apply { setPadding(0, dp(3), 0, 0) })

        val status = Ui.text(this, "正在读取工具清单…", 12f, Ui.INK3).apply { setPadding(0, dp(10), 0, dp(4)) }
        card.addView(status)

        val listBox = Ui.column(this)
        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listBox)
        }
        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            height = dp(380)
        })

        // 「不过滤」行 + 已勾选集合。勾了任何工具就是过滤模式；全不勾就是不过滤。
        val selected = server.tools.toMutableSet()
        val hint = Ui.text(this, "一个都不勾 = 不过滤（默认取前 10 个）", 11f, Ui.INK3)
            .apply { setPadding(0, dp(6), 0, 0) }
        card.addView(hint)

        /** 按当前 selected 重画全部行。 */
        fun renderTools(tools: List<McpClient.McpToolDef>) {
            listBox.removeAllViews()
            status.text = "共 ${tools.size} 个工具，已选 ${selected.size} 个" +
                (if (selected.isEmpty()) "（不过滤）" else "")
            for (t in tools) {
                val picked = t.name in selected
                val row = Ui.row(this)
                row.setPadding(dp(10), dp(9), dp(10), dp(9))
                row.background = Ui.solid(this, if (picked) Ui.SOFT else Ui.CARD, 12, Ui.LINE, 1)
                val box = Ui.column(this)
                box.addView(Ui.text(this, (if (picked) "✓ " else "○ ") + t.name, 13f,
                    if (picked) Ui.BRAND else Ui.INK, picked))
                if (t.desc.isNotEmpty()) {
                    box.addView(Ui.text(this, t.desc.replace('\n', ' ').take(64), 10.5f, Ui.INK3).apply {
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                row.addView(box)
                row.setOnClickListener {
                    if (t.name in selected) selected.remove(t.name) else selected.add(t.name)
                    saveMcpTools(server, selected.toList())
                    renderTools(tools)
                }
                listBox.addView(row, Ui.margin(this, bottom = 6))
            }
        }

        // 先用缓存画（有的话），再后台刷新
        mcpToolCache[server.name]?.let { renderTools(it) }
        Thread {
            val res = runCatching {
                McpClient(server.name, server.url, server.headers).connect()
            }.getOrNull()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (res == null || !res.ok) {
                        if (mcpToolCache[server.name] == null) {
                            status.text = "读取失败：${res?.error ?: "连接不上服务"}"
                        }
                    } else {
                        mcpToolCache[server.name] = res.tools
                        renderTools(res.tools)
                    }
                }
            }
        }.start()

        scrim.addView(card)
        dialog.setContentView(scrim)
        dialog.show()
    }

    /** 把白名单写回 mcp.json 的 tools 字段（其他服务、其他字段原样保留）。 */    private fun saveMcpTools(server: McpServer, tools: List<String>) {
        val f = java.io.File(AgentHost.workDir(), "mcp.json")
        val parsed = runCatching {
            org.json.JSONObject(f.readText(Charsets.UTF_8))
        }.getOrElse {
            toast("mcp.json 读不出来，改动没保存")
            return
        }
        val arr = parsed.optJSONArray("servers") ?: run {
            toast("mcp.json 格式不对，改动没保存")
            return
        }
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            if (s.optString("name") != server.name) continue
            if (tools.isEmpty()) s.remove("tools")
            else s.put("tools", org.json.JSONArray(tools))
        }
        runCatching {
            f.writeText(parsed.toString(1), Charsets.UTF_8)
            AgentHost.refreshMcpRegistration()
        }.onFailure {
            toast("写 mcp.json 失败：${it.message}")
        }
    }

    /** 删单个文件：确认一次再动手，删完好回列表。 */
    private fun confirmDeleteFile(f: java.io.File, rel: String) {
        Dlg.alert(this) {
            title = "删除这个文件？"
            message = "$rel\n\n删了就找不回来了。"
            danger = true
            positive = "删除"
            onPositive = {
                if (f.delete()) toast("已删除 $rel") else toast("没删掉：文件可能被占用")
                // 整页重画：计数、空状态、列表都要跟着变
                if (workspaceShowing) showWorkspace(workspaceFrom)
            }
            negative = "取消"
        }
    }

    private fun confirmWipeWorkspace(dir: java.io.File) {
        Dlg.alert(this) {
            title = "清空工作台？"
            message = "会删掉助手写在这个目录里的所有文件，不可撤销。"
            danger = true
            positive = "删掉"
            onPositive = {
                val n = dir.walkTopDown().count { it.isFile }
                dir.deleteRecursively()
                dir.mkdirs()
                toast("已删除 " + n + " 个文件")
                // 整页重画：列表和空状态要跟着变
                if (workspaceShowing) showWorkspace(workspaceFrom)
            }
            negative = "取消"
        }
    }

    // ---------------------------------------------------------------- 接入 dsh-Go

    /**
     * 把 WorkBuddy 网关交给 dsh-Go 用的三样东西：Base URL、API Key、模型 ID。
     *
     * 不改 dsh-Go 一行代码的理由：它的「自定义渠道」就是标准 OpenAI 协议，
     * `normalizeBaseUrl` 对 OpenAI 风格地址只去尾斜杠、不会硬塞 `/v1`，
     * 所以 `…/v2` 正好拼成 `/v2/chat/completions`；API Key 也只校验可打印 ASCII，
     * JWT 直接能过。真正会过期的是令牌，所以这一页把到期时间摆在明面上。
     */
    private fun showDshGoSetup() {
        val token = Auth.accessToken()
        if (token == null) {
            toast("还没登录，先登录再来配置")
            return
        }
        val expiry = TokenInfo.expirySeconds(token)
        val now = System.currentTimeMillis() / 1000L
        val modelIds = ModelRegistry.OPTIONS.joinToString("\n") { it.id }
        val local = GatewayPlan.localBaseUrl(LocalGateway.port)

        val box = Ui.column(this)
        box.setPadding(dp(2), dp(10), dp(2), dp(2))

        box.addView(sectionTitle("推荐：走本地网关"))
        box.addView(
            Ui.text(
                this,
                "dsh-Go 装官方版，不用改。设置 › 模型 › 添加渠道，协议选 OpenAI，填下面三项。\n" +
                    "请求先到本机网关，再由它按官方客户端的形态发出去——直连会被服务端判成" +
                    "「非官方渠道」（11128），走这一层才稳。\n" +
                    "这条网关只代理 WorkBuddy 通道（登录令牌 + 官方身份头），" +
                    "和你在模型里选的自定义 API 通道无关。",
                12.5f, Ui.INK2
            ).apply { setLineSpacing(dp(3).toFloat(), 1f) },
            Ui.margin(this, bottom = 10)
        )

        box.addView(fieldRow("Base URL", local, local, "填在「Base URL」，末尾别加斜杠"))
        box.addView(fieldRow("API Key", "wb-local", "wb-local", "随便填一个非空值即可，令牌由本应用自动带上"))
        box.addView(
            fieldRow(
                "模型 ID",
                "hy4flash-free（当前倍率 x0.00）· glm-5.3-flash · deepseek-v4.1-flash …",
                modelIds,
                "现在「获取模型」能直接拉到整份清单；拉不到就手动添加 hy4flash-free"
            )
        )

        box.addView(gatewayStatusCard())

        LocalGateway.lastCaptureFile?.let { f ->
            box.addView(
                fieldRow(
                    "上次 dsh-Go 请求原文",
                    "（点一下复制，最多前 400KB）",
                    try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" },
                    "排查 11128 用：把复制到的东西发回来即可"
                )
            )
        }

        box.addView(sectionTitle("备用：直连网关（令牌会过期）"))
        box.addView(
            Ui.text(
                this,
                "只有在本地网关起不来时再用。Base URL 填 $DSH_GO_BASE，API Key 填下面这串，" +
                    "它 ${TokenInfo.expiryText(expiry)} 过期（${TokenInfo.remainingText(expiry, now)}）。",
                11.5f, if (expiry > 0 && expiry - now < 3 * 86_400L) Ui.WARN else Ui.INK3
            ).apply { setLineSpacing(dp(3).toFloat(), 1f) },
            Ui.margin(this, bottom = 8)
        )
        box.addView(fieldRow("直连 API Key", token, token, "点一下复制整串令牌"))

        Dlg.alert(this) {
            title = "接入 dsh-Go"
            view = ScrollView(this@MainActivity).apply { addView(box) }
            viewMaxHeightDp = 480
            positive = "复制全部"
            onPositive = { copy("dsh-Go 配置", dshGoText(local, modelIds)) }
            negative = "关闭"
        }
    }

    private fun sectionTitle(text: String): View =
        Ui.text(this, text, 12f, Ui.INK, true).apply {
            setPadding(0, dp(6), 0, dp(6))
        }

    /**
     * 网关状态卡：运行中/没起来、端口、上次转发结论。
     * 出问题时这一张卡就能说清是「没起来」「没收到请求」还是「上游拒绝」——不必再猜。
     */
    private fun gatewayStatusCard(): View {
        val on = LocalGateway.running
        val card = Ui.column(this)
        card.setPadding(dp(12), dp(10), dp(12), dp(10))
        card.background = Ui.solid(this, if (on) Ui.OK_BG else Ui.WARN_BG, 10, if (on) Ui.LINE else Ui.WARN_LINE, 1)
        card.addView(
            Ui.text(
                this,
                if (on) "本地网关：运行中 · 127.0.0.1:${LocalGateway.port}" else "本地网关：没起来（点这里启动）",
                11.5f, if (on) Ui.INK else Ui.WARN, true
            )
        )
        // 副标题必须与标题同源：没在运行时就不该出现「已监听」，哪怕上一次确实监听成功过。
        card.addView(
            Ui.text(
                this,
                if (on) LocalGateway.lastResult
                else "当前没在运行 · 点这张卡启动，dsh-Go 里填 " + GatewayPlan.localBaseUrl(GatewayPlan.PORT),
                10.5f, Ui.INK3
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        if (on) {
            card.addView(
                Ui.text(
                    this,
                    "请求体档位 ${LocalGateway.level}：" + GatewayPlan.levelNote(LocalGateway.level),
                    10f,
                    if (LocalGateway.level == 1) Ui.INK2 else Ui.WARN
                ).apply {
                    setPadding(0, dp(4), 0, 0)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
            )
        }
        if (LocalGateway.lastDetail.isNotEmpty()) {
            card.addView(
                Ui.text(this, "上次上游报错：" + LocalGateway.lastDetail, 10f, Ui.WARN).apply {
                    setPadding(0, dp(4), 0, 0)
                    maxLines = 5
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
            )
        }
        card.setOnClickListener {
            if (LocalGateway.running) {
                settings.gatewayOn = false
                LocalGateway.stop()
                toast("已停止本地网关")
            } else {
                settings.gatewayOn = true
                KeepAliveService.ensureRunning(this)
                LocalGateway.start(this)
                toast("已启动：" + GatewayPlan.localBaseUrl(LocalGateway.port))
            }
        }
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    /** 一行可复制的字段：标题 + 值（等宽、最多三行），点整块复制。 */
    private fun fieldRow(label: String, shown: String, copyValue: String, hint: String): View {
        val card = Ui.column(this)
        card.setPadding(dp(12), dp(10), dp(12), dp(10))
        card.background = Ui.solid(this, Color.WHITE, 10, Ui.LINE, 1)
        card.addView(Ui.text(this, label, 11f, Ui.INK3, true))
        card.addView(Ui.text(this, shown, 11.5f, Ui.INK).apply {
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(3), 0, 0)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (hint.isNotEmpty()) {
            card.addView(Ui.text(this, hint, 10.5f, Ui.INK3).apply { setPadding(0, dp(4), 0, 0) })
        }
        card.setOnClickListener { copy(label, copyValue) }
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
    }

    private fun copy(label: String, value: String) {
        runCatching {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(label, value))
        }.onSuccess { toast("已复制$label") }.onFailure { toast("复制失败，长按选中试一下") }
    }

    private fun dshGoText(localBase: String, modelIds: String): String = buildString {
        appendLine("dsh-Go › 设置 › 模型 › 添加渠道（兼容协议选 OpenAI）")
        appendLine("Base URL：$localBase")
        appendLine("API Key：wb-local（随便填，令牌由本机网关自动带）")
        appendLine("模型 ID：")
        append(modelIds)
    }

    /**
     * 选模型：底部升起的自绘卡片，顶部一排通道页签。
     *
     * 为什么要有页签：多通道之后「19 个模型」变成「几条通道 × 各自的清单」，
     * 一锅端列出来用户分不清哪些是官方计费、哪些是自己填的 key。页签上的状态点
     * 是必须的——自定义通道是用户自己加的，不标「配没配好」，点进去等一个 401 才知道就晚了。
     *
     * 列表仍是**单列**，没照 dsh-Go 的两列网格：那边模型名是「快速 / 均衡 / Hy3」两三个字，
     * 我们这边是 `DeepSeek-V4.1-Flash` 这种，还要带一句说明和倍率，两列会挤成两行标题、
     * 说明被吃掉，信息量反而比单列低。
     */
    private fun showModelPicker() {
        val providers = AgentHost.providers()
        var pid = AgentHost.selection().providerId
        var options = AgentHost.optionsOf(pid)
        var currentKey = AgentHost.selection().key()

        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))

        // ---- 标题行：选择模型 + 关闭
        val head = Ui.row(this)
        head.addView(Ui.text(this, "选择模型", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this,
            "同一通道内换模型不动对话历史，下一句话生效；换通道会重连，任务在跑时先等它结束。" +
                "倍率是相对基准价的系数，真实扣费以服务端返回的用量为准。" +
                "加通道、改地址和 Key 在「设置 → API 通道」，长按页签也能改。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(10))
        })

        // ---- 通道页签（横向可滚，最右是「＋」）
        val tabScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val tabRow = Ui.row(this)
        tabRow.setPadding(0, 0, 0, dp(10))
        tabScroll.addView(tabRow)
        card.addView(tabScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- 列表
        val rows = HashMap<String, LinearLayout>()
        val listHolder = Ui.column(this)
        val scroll = android.widget.ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listHolder)
        }

        fun pick(m: ResolvedModel) {
            AgentHost.setModel(m.key())
            // 从 AgentHost 再读一次：切通道可能被「任务在跑」挡回来，界面得跟着真实状态走
            chat?.setModel(AgentHost.selection())
            val now = AgentHost.selection()
            toast(
                if (now.key() == m.key()) "已切换到 ${m.summary()}，下一句话就生效"
                else "没切过去：任务在跑，先等它结束"
            )
            dialog.dismiss()
        }

        fun costOf(m: ResolvedModel): String = when {
            !m.builtin -> {
                val w = if (m.contextTokens >= 1000) "${m.contextTokens / 1000}K" else "${m.contextTokens}"
                if (m.vision) w else "$w · 无图"
            }
            // auto 这类由服务端按任务定价的，没有固定倍率——显示「浮动」，别留空让人以为没数据。
            // x0.00 不再翻译成「免费」：那是活动价，服务端一改这个数，写死的「免费」就成了假话
            m.credit.isEmpty() -> "浮动"
            else -> m.credit
        }

        fun renderRow(m: ResolvedModel) {
            val key = m.key()
            val picked = key == currentKey
            // 行结构固定为 [竖条 | 文字列 | 价签]，重画只换内容和底色，不重建视图
            val row = rows.getOrPut(key) {
                Ui.row(this@MainActivity).also { r ->
                    r.addView(View(this@MainActivity), LinearLayout.LayoutParams(
                        dp(3), dp(30)).apply { rightMargin = dp(11) })
                    r.addView(Ui.column(this@MainActivity), LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
            }
            row.setPadding(dp(12), dp(11), dp(12), dp(11))
            row.background = if (picked) Ui.solid(this@MainActivity, Ui.BRAND_BG, 14)
            else Ui.solid(this@MainActivity, Ui.CARD, 14, Ui.LINE, 1)

            // 竖条未选中时也占位同宽，避免整行文字左右跳
            row.getChildAt(0).background =
                Ui.solid(this@MainActivity, if (picked) Ui.BRAND else Color.TRANSPARENT, 2)

            val body = row.getChildAt(1) as LinearLayout
            body.removeAllViews()
            body.addView(Ui.text(this@MainActivity, m.label, 14.5f,
                if (picked) Ui.BRAND else Ui.INK, true))
            if (m.note.isNotEmpty()) {
                body.addView(Ui.text(this@MainActivity, m.note, 11.5f, Ui.INK3)
                    .apply { setPadding(0, dp(2), 0, 0) })
            }

            while (row.childCount > 2) row.removeViewAt(row.childCount - 1)
            val cost = costOf(m)
            row.addView(
                Ui.text(this@MainActivity, if (picked) "✓ $cost" else cost, 11.5f,
                    if (picked) Ui.BRAND else Ui.INK3, picked).apply {
                    setPadding(dp(10), 0, 0, 0)
                }
            )
            row.setOnClickListener {
                currentKey = key
                pick(m)
            }
        }

        fun renderList() {
            listHolder.removeAllViews()
            rows.clear()
            if (options.isEmpty()) {
                listHolder.addView(Ui.text(this,
                    "这条通道还没有模型。点上面的「＋」把模型补上。", 12f, Ui.INK3).apply {
                    setPadding(dp(4), dp(12), 0, dp(12))
                })
                return
            }
            // 内置通道分两组：四个「档位」是按任务自动挑的，和具体模型是两个决策
            val tierIds = setOf("auto", "fast-model", "balanced-model", "deep-model")
            val groups: List<Pair<String, List<ResolvedModel>>> =
                if (pid == Providers.WORKBUDDY) {
                    listOf(
                        "智能档位" to options.filter { it.modelId in tierIds },
                        "具体模型" to options.filterNot { it.modelId in tierIds },
                    ).filter { it.second.isNotEmpty() }
                } else {
                    listOf(((options.firstOrNull()?.providerLabel ?: "自定义") + " 的模型") to options)
                }
            for ((title, items) in groups) {
                listHolder.addView(Ui.text(this, title, 11f, Ui.INK3, true).apply {
                    setPadding(dp(4), dp(6), 0, dp(6))
                })
                for (m in items) {
                    renderRow(m)
                    rows[m.key()]?.let { listHolder.addView(it, Ui.margin(this, bottom = 7)) }
                }
            }
        }

        fun renderTabs() {
            tabRow.removeAllViews()
            for (p in providers) {
                val on = p.id == pid
                val ready = AgentHost.providerReady(p)
                val chip = Ui.row(this)
                chip.setPadding(dp(12), dp(8), dp(12), dp(8))
                chip.background = if (on) Ui.solid(this, Ui.BRAND_BG, 14)
                else Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)
                // 状态点：实心=配好了（内置=登录了，自定义=有 key），空心=还没配
                chip.addView(View(this).apply {
                    background = Ui.circle(this@MainActivity, if (ready) Ui.OK else Ui.INK4, 6)
                }, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                    rightMargin = dp(7)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                })
                chip.addView(Ui.text(this, p.label, 12.5f,
                    if (on) Ui.BRAND else Ui.INK2, on))
                chip.setOnClickListener {
                    if (pid == p.id) return@setOnClickListener
                    pid = p.id
                    options = AgentHost.optionsOf(pid)
                    renderTabs()
                    renderList()
                    scroll.scrollTo(0, 0)
                }
                // 长按自定义通道 = 编辑它（删、换 key、改模型都在那一页）
                if (!p.builtin) {
                    chip.setOnLongClickListener {
                        dialog.dismiss()
                        showProviderEditor(p) { reopenModelPicker() }
                        true
                    }
                }
                tabRow.addView(chip, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = dp(8) })
            }
            // 最右的「＋」：加一条通道
            val add = Ui.text(this, "＋", 15f, Ui.INK2, true).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                background = Ui.solid(this@MainActivity, Ui.SOFT, 14, Ui.LINE, 1)
                setOnClickListener {
                    dialog.dismiss()
                    showProviderEditor(null) { reopenModelPicker() }
                }
            }
            tabRow.addView(add)
        }

        renderTabs()
        renderList()

        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.52f).toInt()
        ))

        scrim.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }

        dialog.setContentView(scrim)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.show()
        // 打开就滚到当前选中项：19 行、半屏高，选中项常在第二屏开外，每次都要先找一遍
        scroll.post {
            val y = rows[currentKey]?.top ?: return@post
            scroll.scrollTo(0, (y - dp(6)).coerceAtLeast(0))
        }
    }

    /** 保存完通道后把选择器重新打开——用户多半是想立刻用它。 */
    private fun reopenModelPicker() {
        container.post { if (!settingsShowing) showModelPicker() }
    }

    // ---------------------------------------------------------------- 搜索 API

    /**
     * 设置 › 搜索 API：Tavily / Keenable 两把 key，用户自己填。
     *
     * 三条界面规矩（和自定义通道的 key 同一套）：
     *  - **不回显**：输入框只写占位「已填（留空不改）」，不把 key 读出来铺在屏幕上；
     *  - **空 = 不改**：只想补一家时另一家留空就行，不会被顺手清掉；
     *  - **清除要再确认一次**：删了就得重新去申请，不是一个手势的事。
     *
     * 为什么要这个入口：这两把 key 以前是编进包的，公开仓库一推送就等于公开。
     * 现在填不填都能搜（没填走免 key 公共端点 + 网页抓取），填了才回到双引擎。
     */
    private fun showSearchApi() {
        val box = Ui.column(this)
        box.setPadding(dp(2), dp(6), dp(2), dp(2))

        box.addView(Ui.text(this,
            "联网搜索用，填不填都能搜：\n" +
                "· 填了：按内容分流（中文走 Tavily，英文与评测走 Keenable），互为兜底。\n" +
                "· 没填：先试 Keenable 免 key 公共端点（3 秒超时），失败落到网页抓取链路；" +
                "免 key 连续失败 3 次会停 10 分钟，到点自动再试。\n" +
                "key 存在 AndroidKeyStore 加密的抽屉里，日志出口统一脱敏。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(2), 0, dp(6))
        })

        val inputs = LinkedHashMap<String, EditText>()
        for (item in SearchKeys.ALL) {
            val filled = SearchKeys.has(this, item.id)
            val head = Ui.row(this)
            head.addView(
                Ui.text(this, item.label, 12f, Ui.INK2, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            head.addView(Ui.text(this, if (filled) "已填" else "未填", 11f, if (filled) Ui.OK else Ui.INK4))
            box.addView(head, Ui.margin(this, top = 10, bottom = 2))
            box.addView(
                Ui.text(this, item.hint, 10.5f, Ui.INK4).apply { setPadding(dp(2), 0, 0, dp(4)) }
            )
            val input = EditText(this).apply {
                textSize = 13.5f
                // 不回显：已存的 key 一个字都不读出来
                hint = if (filled) "已填（留空不改）" else "粘贴 key"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
                setTextColor(Ui.INK)
                setHintTextColor(Ui.INK4)
                background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            inputs[item.id] = input
            box.addView(input)
        }

        box.addView(Ui.text(this, "免费额度与申请：", 10.5f, Ui.INK4).apply {
            setPadding(dp(2), dp(12), 0, dp(2))
        })
        for (item in SearchKeys.ALL) {
            box.addView(Ui.text(this, item.label + " → " + item.site, 11f, Ui.BRAND).apply {
                setPadding(dp(2), dp(2), 0, dp(2))
                setOnClickListener {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://" + item.site))
                        )
                    }
                }
            })
        }

        Dlg.alert(this) {
            title = "搜索 API"
            view = box
            viewMaxHeightDp = 460
            positive = "保存"
            onPositive = {
                var saved = 0
                val warns = ArrayList<String>()
                for (item in SearchKeys.ALL) {
                    val raw = inputs[item.id]?.text?.toString().orEmpty()
                    // 留空 = 不改：只想补一家的时候，另一家不该被顺手清掉
                    if (raw.isBlank()) continue
                    SearchKeys.set(this@MainActivity, item.id, raw)
                    saved++
                    SearchKeys.formatWarning(item.id, raw)?.let { warns.add(it) }
                }
                if (saved == 0) {
                    toast("没改动（留空 = 不改；要删就点「清除」）")
                } else {
                    toast("已保存 $saved 把 key，下一次搜索就生效")
                    // 格式明显不对时补一句，别让人等到搜索 401 再回来怀疑
                    warns.firstOrNull()?.let { toast(it) }
                }
                if (settingsShowing) refreshSettings()
            }
            neutral = "清除"
            onNeutral = { confirmClearSearchKeys() }
            negative = "取消"
        }
    }

    /** 清除是第二个确认框：key 删了就得重新去申请，不该一个手势完成。 */
    private fun confirmClearSearchKeys() {
        Dlg.alert(this) {
            title = "清除搜索 key"
            message = "清除后搜索改用 Keenable 免 key 公共端点（限流更严、条数可能偏少），" +
                "再不行落到网页抓取。要恢复双引擎得重新填 key。"
            positive = "清除"
            danger = true
            onPositive = {
                // 这里的隐式 this 是 Dlg.Builder，不是 Activity——要显式限定
                SearchKeys.ALL.forEach { SearchKeys.clear(this@MainActivity, it.id) }
                toast("已清除，搜索改用免 key + 网页抓取")
                if (settingsShowing) refreshSettings()
            }
            negative = "算了"
        }
    }

    // ---------------------------------------------------------------- 通道（自定义 API）

    /**
     * 设置里的「API 通道」：所有通道列一遍，点一条直接进编辑。
     *
     * 之前这一行点开只有「新增」：已有通道的编辑藏在模型选择器的长按页签里，一个字提示
     * 都没有，第一次用的人找不到（1.7.84 真机验收就卡在这）。通道是配置项，入口该在
     * 设置页；长按页签那条近路留着，但不再当唯一入口。
     */
    private fun showProviderList() {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))

        val head = Ui.row(this)
        head.addView(Ui.text(this, "API 通道", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)
        card.addView(Ui.text(this,
            "点一条进去改：地址、Key、模型清单，或者删掉。改完立刻生效，下一句话用新配置。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(10))
        })

        // 状态点：实心 = 配好了（内置=登录了，自定义=有 key），空心 = 还没配
        for (p in AgentHost.providers()) {
            val row = Ui.column(this)
            row.setPadding(dp(14), dp(11), dp(14), dp(11))
            row.background = Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)
            val line = Ui.row(this)
            line.addView(View(this).apply {
                background = Ui.circle(this@MainActivity,
                    if (AgentHost.providerReady(p)) Ui.OK else Ui.INK4, 6)
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                rightMargin = dp(9)
                gravity = android.view.Gravity.CENTER_VERTICAL
            })
            line.addView(Ui.text(this, p.label, 14.5f, Ui.INK, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(Ui.text(this, if (p.builtin) "官方" else "›", 12f, Ui.INK3))
            row.addView(line)
            // 自定义通道给「哪个域名 + 几个模型」：光看名字记不住是哪家的
            row.addView(Ui.text(this,
                if (p.builtin) "登录态通道 · 不用在这里配"
                else "${p.baseUrl.substringAfter("://", p.baseUrl).substringBefore("/")} · ${p.models.size} 个模型",
                11.5f, Ui.INK3).apply { setPadding(dp(15), dp(3), 0, 0) })
            row.setOnClickListener {
                if (p.builtin) {
                    toast("官方通道跟着登录态走，不用在这里配")
                    return@setOnClickListener
                }
                dialog.dismiss()
                showProviderEditor(p) { if (settingsShowing) refreshSettings() }
            }
            card.addView(row, Ui.margin(this, bottom = 8))
        }

        card.addView(Ui.text(this, "＋ 添加一条通道", 13f, Ui.BRAND, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            background = Ui.solid(this@MainActivity, Ui.BRAND_BG, 14)
            setOnClickListener {
                dialog.dismiss()
                showProviderEditor(null) { if (settingsShowing) refreshSettings() }
            }
        }, Ui.margin(this, top = 4))

        scrim.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }
        dialog.setContentView(scrim)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.show()
    }

    /**
     * 添加 / 编辑一条自定义通道。
     *
     * 表单刻意只有五格：名称、地址、路径、Key、模型清单。能力（窗口、视觉）跟着模型走，
     * 但第一版把它们塞进清单文本里（`id|64K`）而不是再摆一排开关——多一个开关就多一个
     * 填错的机会，而 90% 的人只需要「粘贴 base_url + key + 模型名」。
     *
     * 「能看图」单独一个开关而不是每个模型一个：同一家网关下模型的能力通常一致，
     * 逐条勾选只会让人放弃填。
     */
    private fun showProviderEditor(existing: Provider?, onDone: () -> Unit = {}) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))

        val head = Ui.row(this)
        head.addView(Ui.text(this, if (existing == null) "添加通道" else "编辑通道", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this,
            "填一个 OpenAI 兼容接口。地址填到域名（可带 /v1），路径默认 /v1/chat/completions；" +
                "本机 ollama 地址填 http://127.0.0.1:11434，Key 留空即可。" +
                "「能看图」默认关——多数自定义模型是纯文本，开着发图会直接被上游拒。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(10))
        })

        fun field(value: String, hint: String, multiline: Boolean = false, password: Boolean = false) =
            EditText(this).apply {
                textSize = 13.5f
                setText(value)
                this.hint = hint
                setSingleLine(!multiline)
                if (multiline) minLines = 4
                if (password) {
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                setTextColor(Ui.INK)
                setHintTextColor(Ui.INK4)
                background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }

        fun label(text: String) = Ui.text(this, text, 11f, Ui.INK3, true).apply {
            setPadding(dp(2), dp(8), 0, dp(4))
        }

        val labelIn = field(existing?.label ?: "", "给它起个名，比如「天翼」「本机 ollama」")
        val baseIn = field(existing?.baseUrl ?: "", "https://api.deepseek.com")
        val pathIn = field(existing?.path ?: Provider.DEFAULT_PATH, Provider.DEFAULT_PATH)
        // key 一律不回显：输入框里放密文只会让人以为「已经填对了」，改一个字又把整串覆盖
        val keyIn = field("", if (existing == null) "sk-…（本机服务可留空）" else "留空 = 不改原来的 key", password = true)
        val modelsIn = field(
            ProviderLines.format(existing?.models ?: emptyList()),
            "一行一个：deepseek-chat\n带窗口：deepseek-reasoner|64K", multiline = true
        )

        // 默认**关**：自定义通道里绝大多数是纯文本模型（Xing4.1、deepseek-chat 都是），
        // 默认打开的话，用户一贴图就是一次注定 400 的请求，错得还很隐蔽。
        var visionOn = existing?.models?.firstOrNull()?.vision ?: false
        val visionRow = Ui.row(this)
        visionRow.setPadding(dp(12), dp(11), dp(12), dp(11))
        visionRow.background = Ui.solid(this, Ui.SOFT, 12, Ui.LINE, 1)
        val visionText = Ui.text(this,
            if (visionOn) "这个通道的模型能看图（关掉后图片只存不发）"
            else "看不了图：图片只存不发。模型真能看图再打开",
            12f, Ui.INK2)
        visionRow.addView(visionText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        visionRow.addView(Ui.text(this, if (visionOn) "开" else "关", 12f,
            if (visionOn) Ui.BRAND else Ui.INK3, true))
        visionRow.setOnClickListener {
            visionOn = !visionOn
            visionText.text = if (visionOn) "这个通道的模型能看图（关掉后图片只存不发）"
            else "看不了图：图片只存不发。模型真能看图再打开"
            (visionRow.getChildAt(1) as android.widget.TextView).apply {
                text = if (visionOn) "开" else "关"
                setTextColor(if (visionOn) Ui.BRAND else Ui.INK3)
            }
        }

        // 用表单里的当前值拼一个 Provider，供「拉取模型」「测试连接」「保存」共用同一份解释。
        // 必须声明在这三者之前：Kotlin 的局部函数按顺序解析，放在后面会直接编不过。
        fun draft(): Provider {
            val key = keyIn.text.toString().trim()
            val keepsKey = existing != null && ProviderStore.hasKey(this, existing.id)
            return Provider(
                id = existing?.id ?: nextProviderId(),
                label = labelIn.text.toString().trim().ifBlank { "新通道" },
                baseUrl = baseIn.text.toString().trim(),
                path = pathIn.text.toString().trim().ifEmpty { Provider.DEFAULT_PATH },
                // 有 key 就一定按 Bearer 带。之前写成「没存过 key 就当不需要凭证」，
                // 于是新通道里填了 key 却没保存时，拉取/自检都是**不带凭证**发出去的，
                // 回来一个 401——用户会以为 key 错了。
                auth = if (key.isEmpty() && !keepsKey) ProviderAuth.None else ProviderAuth.Bearer,
                models = ProviderLines.parse(modelsIn.text.toString())
                    .map { it.copy(vision = visionOn) },
            )
        }

        // 模型区块的标题行：「拉取模型」贴着标题放，而不是塞进底部按钮组——
        // 它是「填这一格」的辅助，和「测试连接 / 保存」不是同一层决定
        val modelsHead = Ui.row(this)
        modelsHead.addView(label("模型（一行一个，窗口按 K token）"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modelsHead.addView(Ui.text(this, "拉取模型", 11.5f, Ui.BRAND, true).apply {
            setPadding(dp(12), dp(10), dp(2), dp(6))
            setOnClickListener {
                val p = draft()
                if (!p.addressLooksValid()) {
                    toast("地址要以 http:// 或 https:// 开头")
                    return@setOnClickListener
                }
                toast("正在向 ${p.label} 拉模型清单…")
                AgentHost.fetchProviderModels(p, keyIn.text.toString().trim()) { res ->
                    when (res) {
                        is ModelCatalog.Result.Fail -> Dlg.alert(this@MainActivity) {
                            title = "拉取模型失败"
                            message = res.message + "\n\n已经手填的内容不会动，可以继续用。"
                            positive = "知道了"
                        }
                        is ModelCatalog.Result.Ok -> {
                            if (res.models.isEmpty()) {
                                Dlg.alert(this@MainActivity) {
                                    title = "对方回了个空清单"
                                    message = "接口通了，但一个模型都没返回。多半是这把 key 没开通模型，" +
                                        "或者这个地址不是模型网关。可以先手填模型名。"
                                    positive = "知道了"
                                }
                            } else {
                                showProviderModelPick(res.models, modelsIn)
                            }
                        }
                    }
                }
            }
        })

        val body = Ui.column(this)
        body.addView(label("名称")); body.addView(labelIn, Ui.margin(this, bottom = 6))
        body.addView(label("地址")); body.addView(baseIn, Ui.margin(this, bottom = 6))
        body.addView(label("路径")); body.addView(pathIn, Ui.margin(this, bottom = 6))
        body.addView(label("API Key")); body.addView(keyIn, Ui.margin(this, bottom = 6))
        body.addView(modelsHead)
        body.addView(modelsIn, Ui.margin(this, bottom = 6))
        body.addView(visionRow, Ui.margin(this, bottom = 14))

        val scroll = android.widget.ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_NEVER }
        scroll.addView(body)
        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.46f).toInt()
        ))

        val actions = Ui.row(this)
        actions.addView(Ui.text(this, "测试连接", 13f, Ui.INK2, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            background = Ui.solid(this@MainActivity, Ui.SOFT, 14, Ui.LINE, 1)
            setOnClickListener {
                val p = draft()
                if (!p.addressLooksValid()) { toast("地址要以 http:// 或 https:// 开头"); return@setOnClickListener }
                if (p.models.isEmpty()) { toast("先填至少一个模型 id"); return@setOnClickListener }
                toast("正在连 ${p.label}…")
                AgentHost.testProvider(p, keyIn.text.toString().trim()) { report ->
                    Dlg.alert(this@MainActivity) {
                        title = "通道自检"
                        message = report
                        positive = "知道了"
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })

        actions.addView(Ui.text(this, "保存", 13f, Color.WHITE, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            background = Ui.solid(this@MainActivity, Ui.BRAND, 14)
            setOnClickListener {
                val p = draft()
                if (!p.addressLooksValid()) { toast("地址要以 http:// 或 https:// 开头"); return@setOnClickListener }
                if (p.models.isEmpty()) { toast("先填至少一个模型 id（一行一个）"); return@setOnClickListener }
                val key = keyIn.text.toString().trim()
                AgentHost.saveProvider(p, if (key.isEmpty()) null else key)
                // 新建通道后直接选第一个模型：用户加通道就是为了用它
                if (existing == null) AgentHost.firstModelOf(p.id)?.let { AgentHost.setModel(it.key()) }
                chat?.setModel(AgentHost.selection())
                dialog.dismiss()
                toast("已保存 ${p.label}" + (if (CompactionPolicy.tooSmall(p.models.first().contextTokens))
                    "，窗口偏小，长任务会压得比较勤" else ""))
                onDone()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(actions)

        if (existing != null) {
            card.addView(Ui.text(this, "删除这条通道", 12.5f, Ui.WARN).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(0, dp(12), 0, dp(4))
                setOnClickListener {
                    Dlg.alert(this@MainActivity) {
                        title = "删除「${existing.label}」"
                        message = "会一起删掉存着的 API Key。当前用它跑着的任务不会被打断，但之后就没这个选项了。"
                        danger = true
                        positive = "删除"
                        onPositive = {
                            AgentHost.deleteProvider(existing.id)
                            chat?.setModel(AgentHost.selection())
                            dialog.dismiss()
                            toast("已删除 ${existing.label}")
                            onDone()
                        }
                        negative = "取消"
                    }
                }
            })
        }

        scrim.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }
        dialog.setContentView(scrim)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // 键盘弹起来时不要让整张卡片被顶到看不见：软键盘模式跟随，底部留出空间
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
    }

    /**
     * 拉回来的模型清单：单列勾选，确认后写回模型文本框。
     *
     * 为什么不直接全量替换文本框：用户手填的 `|64K` 是**能力标注**，服务端的 `/models`
     * 只回 id；全量替换等于每拉一次就把窗口抹回默认值，压缩阈值跟着错，而且没有任何提示。
     * 所以同 id 沿用旧标注，「手填了但服务端没列出来」的那些原样留在尾部
     * （规则都在 [ModelCatalog.merge] 里，harness 钉着）。
     */
    private fun showProviderModelPick(server: List<ProviderModel>, target: EditText) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))

        val current = ProviderLines.parse(target.text.toString())
        val serverIds = server.map { it.id }.toSet()
        // 预勾选：已经手填过的那些。用户点「拉取」是想补全，不是想从头选一遍。
        val picked = LinkedHashSet(current.map { it.id })
        val extras = current.count { it.id !in serverIds }

        val head = Ui.row(this)
        head.addView(Ui.text(this, "拉到的模型（${server.size}）", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)
        card.addView(Ui.text(this,
            "勾上的会按这个顺序写进模型清单，同名模型的窗口标注（|64K）沿用原来的。" +
                (if (extras > 0) "手填的 $extras 个这次没在服务端出现，会原样保留。" else ""),
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(10))
        })

        val holder = Ui.column(this)
        val scroll = android.widget.ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(holder)
        }

        lateinit var confirm: android.widget.TextView
        fun paintCount() {
            confirm.text = if (picked.isEmpty()) "至少勾一个" else "写入这 ${picked.size} 个"
            confirm.setTextColor(if (picked.isEmpty()) Ui.INK4 else Color.WHITE)
        }

        for (m in server) {
            val on = m.id in picked
            val row = Ui.row(this)
            row.setPadding(dp(12), dp(9), dp(12), dp(9))
            row.background = Ui.solid(this, if (on) Ui.BRAND_BG else Ui.CARD, 12,
                if (on) Ui.BRAND_BG else Ui.LINE, 1)
            // 方框用字符而不是自绘控件：60 多行里塞 60 个 CheckBox，滚动会明显卡
            val box = Ui.text(this, if (on) "☑" else "☐", 15f,
                if (on) Ui.BRAND else Ui.INK4, true)
            box.setPadding(0, 0, dp(10), 0)
            row.addView(box)
            val col = Ui.column(this)
            col.addView(Ui.text(this, m.id, 13f, Ui.INK))
            // 服务端给的显示名/说明只在这里露一眼：回填格式只有 id，写不回文本里
            val sub = listOf(m.label, m.note).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotEmpty()) {
                col.addView(Ui.text(this, sub, 11f, Ui.INK3).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.setOnClickListener {
                val nowOn = if (m.id in picked) {
                    picked.remove(m.id)
                    false
                } else {
                    picked.add(m.id)
                    true
                }
                box.text = if (nowOn) "☑" else "☐"
                box.setTextColor(if (nowOn) Ui.BRAND else Ui.INK4)
                row.background = Ui.solid(this, if (nowOn) Ui.BRAND_BG else Ui.CARD, 12,
                    if (nowOn) Ui.BRAND_BG else Ui.LINE, 1)
                paintCount()
            }
            holder.addView(row, Ui.margin(this, bottom = 6))
        }

        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.46f).toInt()
        ))

        val actions = Ui.row(this)
        actions.addView(Ui.text(this, "取消", 13f, Ui.INK2, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            background = Ui.solid(this@MainActivity, Ui.SOFT, 14, Ui.LINE, 1)
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })

        confirm = Ui.text(this, "", 13f, Color.WHITE, true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            background = Ui.solid(this@MainActivity, Ui.BRAND, 14)
            setOnClickListener {
                if (picked.isEmpty()) {
                    toast("至少要勾一个模型")
                    return@setOnClickListener
                }
                // 顺序按服务端给的顺序，不按点击顺序：上游列表通常按推荐度排，
                // 用户勾完想要的顺序和界面顺序不一致只会更乱
                val merged = ModelCatalog.merge(server.filter { it.id in picked }, current, serverIds)
                target.setText(ProviderLines.format(merged))
                dialog.dismiss()
                toast("已写入 ${merged.size} 个模型，记得点「保存」")
            }
        }
        paintCount()
        actions.addView(confirm, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(actions, Ui.margin(this, top = 10))

        scrim.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }
        dialog.setContentView(scrim)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.show()
    }

    /** 生成一个不撞车的通道 id（不进界面，只进存储）。 */
    private fun nextProviderId(): String {
        val used = AgentHost.providers().map { it.id }.toHashSet()
        var n = 1
        while (used.contains("p$n")) n++
        return "p$n"
    }

    // ---------------------------------------------------------------- 思考深度

    /** 设置页那一行右侧的值。被上游拒过的模型要在这里说清楚，否则用户以为开关没生效。 */
    private fun thinkStatusText(): String {
        val level = AgentHost.thinkLevel()
        if (level == Think.STD) return "标准"
        return if (AgentHost.effortUnsupported()) "${Think.label(level)} · 此模型不支持"
        else Think.label(level)
    }

    /**
     * 思考深度选择器。
     *
     * 为什么值得单独一个入口：实测首字延迟 ≈ 1.35s + 0.0191 × 思考 token，
     * 也就是每 100 个思考字约 1.9 秒。砍提示词只值 0.27 秒，想快只能从「少想」下手。
     * 但这是**质量与速度的交换**，得让用户自己按任务挑，不能替他决定。
     */
    private fun showThinkPicker() {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))

        val head = Ui.row(this)
        head.addView(Ui.text(this, "思考深度", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        // 把账算给用户看：慢的不是网络，是模型在「想」。同时也得说清这一档不是保票——
        // 参数只对认它的上游有用，不认的时候和标准没差别，选错了反而白折腾。
        card.addView(Ui.text(this,
            "实测（同一道难题各跑三次）：低档思考量 1,221 tokens、整轮 36 秒；标准 4,592、" +
                "94 秒；高档和标准没差别。所以只想要快就选低；步骤容易走偏的活留标准。下一句话生效。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })

        val current = AgentHost.thinkLevel()
        for (level in Think.LEVELS) {
            val picked = level == current
            val row = Ui.column(this)
            row.setPadding(dp(14), dp(12), dp(14), dp(12))
            row.background = if (picked) Ui.solid(this, Ui.BRAND_BG, 14)
            else Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)
            val line = Ui.row(this)
            line.addView(Ui.text(this, Think.label(level), 14.5f,
                if (picked) Ui.BRAND else Ui.INK, true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (picked) line.addView(Ui.text(this, "✓", 13f, Ui.BRAND, true))
            row.addView(line)
            row.addView(Ui.text(this, Think.note(level), 11.5f, Ui.INK3)
                .apply { setPadding(0, dp(3), 0, 0) })
            row.setOnClickListener {
                AgentHost.setThinkLevel(level)
                toast(
                    if (level == Think.STD) "已回到标准档：请求体和以前一样"
                    else "思考深度「${Think.label(level)}」，下一句话生效"
                )
                dialog.dismiss()
                if (settingsShowing) refreshSettings()
            }
            card.addView(row, Ui.margin(this, bottom = 8))
        }

        // 被拒过就说明白：省得用户以为开关坏了，也不知道该换模型还是换档位。
        if (AgentHost.effortUnsupported()) {
            card.addView(Ui.text(this,
                "当前模型拒绝过这个参数，已自动按标准档走（不会再反复重试）。" +
                    "换个模型或换档位会重新试一次。",
                11.5f, Ui.WARN).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(2), dp(2), dp(2), 0)
            })
        }

        scrim.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.setOnClickListener { dialog.dismiss() }
        card.setOnClickListener { }

        dialog.setContentView(scrim)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.show()
    }

    /**
     * 自动恢复的授权说明。这条权限只能从电脑授一次，所以要把命令准备好、
     * 能一键复制，而不是让用户自己去拼包名。
     */
    fun showKeeperGuide() {
        val command = A11yKeeper.grantCommand(packageName)
        if (A11yKeeper.granted(this)) {
            Dlg.alert(this) {
                title = "自动恢复已授权"
                message =
                    "开关被系统关掉时，它会在两秒内自己写回去；重启手机后也会补回来。\n\n" +
                    "想彻底停用，先在设置里关掉这个功能，再去系统设置里关无障碍——" +
                    "否则你手动关掉，它会把开关又写回来。"
                positive = "知道了"
            }
            return
        }

        val body = TextView(this).apply {
            text = "有些系统（尤其国产 ROM）在你清理后台时会直接把无障碍开关关掉。" +
                "应用没有办法自己重新打开它——除非拿到一个特殊权限。\n\n" +
                "这条权限要用一条命令授予，一次就行，升级不丢：\n\n" +
                command + "\n\n" +
                "电脑用数据线连上手机、打开 USB 调试，在命令行里执行上面这条。\n" +
                "没有电脑的话，装 Shizuku 也能给同样的权限。\n\n" +
                "授权之后：开关掉了两秒内自己写回，你不用察觉；重启手机也会补回来。"
            textSize = 13.5f
            setTextColor(Ui.INK2)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(2), dp(0), dp(2), dp(0))
        }
        Dlg.alert(this) {
            title = "让它自己把开关写回来"
            view = body
            positive = "复制命令"
            onPositive = { copyToClipboard("wb-a11y-grant", command) }
            negative = "知道了"
        }
    }

    /**
     * 长期记忆面板：看清记了什么、删掉记错的、手动补一条。
     *
     * 为什么必须有这一页：记忆开始参与每一轮决策之后，「它凭什么这么说」就得有个地方能查。
     * 之前只能在文件管理器里翻 `memory.md`——看不见条数、改错一行还得自己找行号，
     * 结果是「答串了」只能靠猜。这里按最新在前排，删掉立刻生效（下一次请求就不带它）。
     */
    private fun showMemory() {
        val entries = AgentHost.memoryEntries().asReversed()   // 最新在上：找「刚记错的那条」最省事
        val enabled = AgentHost.memoryOn()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)

        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM
        scrim.setOnClickListener { dialog.dismiss() }

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))
        card.isClickable = true

        val head = Ui.row(this)
        head.addView(Ui.text(this, "长期记忆", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this,
            if (entries.isEmpty()) "还没有记忆。跟它说「记住我不吃香菜」，它就会记下来。"
            else "每轮会按本轮话题挑最多 ${Memory.INJECT_LINES} 条带上，不是全塞。删掉哪条，下一轮就不再带它。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })

        // 别名表：同一个东西你换个说法（老月 / 月溯）时，靠它把两边接上。
        // 没有别名表也能用（只是按字面匹配），所以入口做得很轻：点一下建模板，不占版面。
        val aliasFile = java.io.File(AgentHost.workDir(), Memory.ALIAS_FILE)
        card.addView(Ui.text(this,
            if (aliasFile.isFile) "别名表 aliases.md 生效中 · 点这里看怎么改"
            else "同一个东西叫法不一样？点这里建别名表（老月 = 月溯）",
            11.5f, Ui.INK3).apply {
            setPadding(0, 0, 0, dp(10))
            setOnClickListener {
                if (aliasFile.isFile) {
                    toast("在工作台里打开 aliases.md 就能改")
                } else {
                    runCatching {
                        aliasFile.parentFile?.mkdirs()
                        aliasFile.writeText(
                            "# 别名表：一行一条，左边是你平时说的，右边是记忆里写的（多个用顿号）\n" +
                                "# 只写确定是同一个东西的：老月 = 月溯\n" +
                                "# 名字像但其实是两回事的别写（小豆和豆包是两个应用）\n",
                            Charsets.UTF_8,
                        )
                    }.onSuccess { toast("已建 aliases.md，在工作台里改") }
                        .onFailure { toast("建不了：${it.message}") }
                }
            }
        })

        // ---- 总开关
        val master = Ui.row(this)
        master.setPadding(dp(13), dp(12), dp(13), dp(12))
        master.background = Ui.solid(this, Ui.SOFT, 14)
        master.addView(Ui.text(this, "启用长期记忆", 14.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        master.addView(Ui.text(this, if (enabled) "开" else "关", 13f,
            if (enabled) Ui.BRAND else Ui.INK3, true))
        master.setOnClickListener {
            AgentHost.setMemoryOn(!enabled)
            toast(if (!enabled) "已开启：新会话会带上记下的偏好和事实" else "已关闭：请求不再带记忆（文件还在）")
            if (settingsShowing) refreshSettings()
            dialog.dismiss()
            showMemory()
        }
        card.addView(master, Ui.margin(this, bottom = 10))

        // ---- 条数（攒到 REVIEW_AT 行时提醒整理；过时条目给出清理入口）
        if (entries.isNotEmpty()) {
            val outdated = entries.count {
                it.substringAfter(" · ", it).startsWith(Memory.OUTDATED)
            }
            val tip = buildString {
                append("共 ${entries.size} 条 · 最新在上 · 单条上限 ${Memory.MAX_ENTRY_CHARS} 字")
                if (outdated > 0) append(" · 过时 $outdated")
                if (entries.size >= Memory.REVIEW_AT) append(" · 该整理了")
            }
            card.addView(Ui.text(this, tip, 10.5f, Ui.INK3).apply { setPadding(dp(3), 0, 0, dp(8)) })
            if (outdated > 0) {
                card.addView(Ui.text(this, "清理已过时 ›", 12.5f, Ui.WARN, true).apply {
                    setPadding(dp(3), 0, 0, dp(8))
                    setOnClickListener {
                        Dlg.alert(this@MainActivity) {
                            title = "删掉 $outdated 条过时记忆？"
                            message = "被新记录取代的旧条目，留着只会占上下文预算。这步不能撤销。"
                            danger = true
                            positive = "清理"
                            onPositive = {
                                val n = Memory.removeOutdated(AgentHost.workDir())
                                toast("清掉了 $n 条")
                                if (settingsShowing) refreshSettings()
                                dialog.dismiss()
                                showMemory()
                            }
                            negative = "算了"
                        }
                    }
                })
            }
        }

        // ---- 清单
        val list = Ui.column(this)
        for (line in entries) {
            val row = Ui.row(this)
            row.setPadding(dp(13), dp(10), dp(6), dp(10))
            row.background = Ui.solid(this, Ui.CARD, 14, Ui.LINE, 1)

            val isOutdated = line.substringAfter(" · ", line).startsWith(Memory.OUTDATED)
            if (isOutdated) row.alpha = 0.62f

            val textBox = Ui.column(this)
            val stamp = line.removePrefix("- ").substringBefore(" · ")
            val bodyText = line.substringAfter(" · ", line).removePrefix(Memory.OUTDATED)
            if (stamp.length in 8..10 && stamp.count { it == '-' } == 2) {
                textBox.addView(Ui.text(this, stamp, 10f, Ui.INK3).apply {
                    setPadding(0, 0, 0, dp(3))
                })
            }
            textBox.addView(Ui.text(this, bodyText, 13.5f, Ui.INK).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
            })
            row.addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (isOutdated) {
                row.addView(Ui.text(this, "恢复", 12.5f, Ui.BRAND, true).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setOnClickListener {
                        Memory.unmarkOutdated(AgentHost.workDir(), line)
                        toast("已恢复，下轮请求会带上它")
                        if (settingsShowing) refreshSettings()
                        dialog.dismiss()
                        showMemory()
                    }
                })
            }

            // 删除入口做常驻的：左滑在透明浮层里手感差，而且没人会去试
            row.addView(Ui.text(this, "删", 12.5f, Ui.WARN, true).apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener {
                    Dlg.alert(this@MainActivity) {
                        title = "让它忘掉这条？"
                        message = bodyText
                        danger = true
                        positive = "删掉"
                        onPositive = {
                            AgentHost.forgetMemory(line)
                            toast("已删掉，下一轮请求就不带它了")
                            if (settingsShowing) refreshSettings()
                            dialog.dismiss()
                            showMemory()
                        }
                        negative = "留着"
                    }
                }
            })
            list.addView(row, Ui.margin(this, bottom = 8))
        }

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
        }
        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (entries.size > 5) height = dp(380)
        })

        // ---- 底部动作：手动记一条 / 全清
        val foot = Ui.row(this)
        foot.setPadding(0, dp(10), 0, 0)
        foot.addView(Ui.text(this, "＋ 手动记一条", 12.5f, Ui.BRAND, true).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { askMemory() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (entries.isNotEmpty()) {
            foot.addView(Ui.text(this, "清空全部", 12.5f, Ui.INK3).apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener {
                    Dlg.alert(this@MainActivity) {
                        title = "清空 ${entries.size} 条记忆？"
                        message = "记下的偏好和事实都会没掉，之后要重新教。这一步不能撤销。"
                        danger = true
                        positive = "清空"
                        onPositive = {
                            AgentHost.clearMemory()
                            toast("已清空")
                            if (settingsShowing) refreshSettings()
                            dialog.dismiss()
                            showMemory()
                        }
                        negative = "算了"
                    }
                }
            })
        }
        card.addView(foot)

        card.addView(Ui.text(this,
            "存在 工作台/memory.md，一行一条，也能直接用文件管理器改",
            10.5f, Ui.INK3).apply { setPadding(dp(2), dp(4), 0, 0) })

        scrim.addView(card)
        dialog.setContentView(scrim)
        dialog.show()
    }

    /** 手动记一条：不想为一句偏好专门开一轮对话时用。 */
    private fun askMemory() {
        val input = EditText(this).apply {
            hint = "比如：回答尽量短，别用列表"
            textSize = 14f
            setSingleLine(false)
            maxLines = 4
            setTextColor(Ui.INK)
            setHintTextColor(Ui.INK4)
            background = Ui.solid(this@MainActivity, Ui.SOFT, 12, Ui.LINE, 1)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val wrap = FrameLayout(this).apply { addView(input) }
        Dlg.alert(this) {
            title = "记一条"
            view = wrap
            positive = "记下"
            onPositive = {
                val saved = AgentHost.rememberManually(input.text.toString())
                toast(
                    when {
                        saved != null -> "记下了"
                        input.text.isBlank() -> "空白没记"
                        else -> "跟最近记过的重复，没再记一遍"
                    }
                )
                if (settingsShowing) refreshSettings()
                showMemory()
            }
            negative = "算了"
        }
    }

    /**
     * 技能包面板：看清单、单独开关。
     *
     * 这里不做内容编辑——技能就是工作台 `skills/` 里的 Markdown，改内容该在能看清全文的
     * 地方改（工作台或文件管理器）。手机上塞一个编辑器，编辑两行就得滑三屏，是帮倒忙。
     */
    private fun showSkills() {
        val items = AgentHost.skillItems()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)

        val scrim = Ui.column(this)
        scrim.setBackgroundColor(0x660B111F)
        scrim.gravity = android.view.Gravity.BOTTOM
        scrim.setOnClickListener { dialog.dismiss() }

        val card = Ui.column(this)
        card.background = Ui.solidRadii(this, Ui.CARD, intArrayOf(dp(22), dp(22), 0, 0))
        card.setPadding(dp(18), dp(16), dp(18), dp(18))
        // 点卡片不该把卡片关掉（点击事件别冒泡到遮罩）
        card.isClickable = true

        val head = Ui.row(this)
        head.addView(Ui.text(this, "技能包", 17f, Ui.INK, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(this, "关闭", 13f, Ui.INK3).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(head)

        card.addView(Ui.text(this,
            "模型平时只看到「名字 + 什么时候用」的清单，命中才加载正文——所以技能多也不占平时的额度。" +
                "点一行看正文，右边那个「已启用」才是开关。",
            11.5f, Ui.INK3).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })

        // ---- 总开关
        val master = Ui.row(this)
        master.setPadding(dp(13), dp(12), dp(13), dp(12))
        master.background = Ui.solid(this, Ui.SOFT, 14)
        master.addView(Ui.text(this, "启用技能包", 14.5f, Ui.INK),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        master.addView(Ui.text(this, if (AgentHost.skillsOn()) "开" else "关", 13f,
            if (AgentHost.skillsOn()) Ui.BRAND else Ui.INK3, true))
        master.setOnClickListener {
            AgentHost.setSkillsOn(!AgentHost.skillsOn())
            if (settingsShowing) refreshSettings()
            dialog.dismiss()
            showSkills()
        }
        card.addView(master, Ui.margin(this, bottom = 10))

        // ---- 清单
        val list = Ui.column(this)
        if (items.isEmpty()) {
            list.addView(Ui.text(this, "还没有技能。往工作台的 skills/ 目录放一个 .md 就会出现在这里。",
                12.5f, Ui.INK3).apply { setPadding(dp(2), dp(10), dp(2), dp(10)) })
        }
        for (item in items) {
            val on = item.name !in AgentHost.disabledSkills()
            val row = Ui.row(this)
            row.setPadding(dp(13), dp(11), dp(13), dp(11))
            row.background = Ui.solid(this, if (on) Ui.CARD else Ui.SOFT, 14, Ui.LINE, 1)

            val textBox = Ui.column(this)
            textBox.addView(Ui.text(this, item.title, 14.5f, if (on) Ui.INK else Ui.INK3, true))
            if (item.desc.isNotEmpty()) {
                textBox.addView(Ui.text(this, item.desc, 11.5f, Ui.INK3).apply {
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(3), 0, 0)
                })
            }
            textBox.addView(Ui.text(this, "${item.name} · ${item.bytes / 1024} KB", 10.5f, Ui.INK3).apply {
                setPadding(0, dp(3), 0, 0)
            })
            row.addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 开关做成右侧独立按钮：整行点击留给「看正文」——
            // 想知道某个技能到底写了什么，比想停用它频繁得多
            row.addView(Ui.text(this, if (on) "已启用" else "已停用", 11.5f,
                if (on) Ui.BRAND else Ui.INK3, on).apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener {
                    val nowOn = AgentHost.toggleSkill(item.name)
                    toast(if (nowOn) "已启用「${item.title}」" else "已停用「${item.title}」，清单里不再出现")
                    if (settingsShowing) refreshSettings()
                    dialog.dismiss()
                    showSkills()
                }
            })
            row.setOnClickListener { showSkillText(item) }
            list.addView(row, Ui.margin(this, bottom = 8))
        }

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
        }
        card.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            // 超过 4 个才限高滚动，否则底部留一大片空白更难看
            if (items.size > 4) height = dp(340)
        })

        card.addView(Ui.text(this,
            "工作台/skills/ · 放一个 .md 就是新技能，改文件内容立即生效",
            10.5f, Ui.INK3).apply { setPadding(0, dp(10), 0, 0) })

        scrim.addView(card)
        dialog.setContentView(scrim)
        dialog.show()
    }

    /**
     * 技能正文（只读）。
     *
     * 故意显示原始 Markdown 而不是排好版的富文本：这一页的用途是「看看它到底写了什么」，
     * 模型收到的也正好是这份原文——中间再过一层排版，看到的就是加工过的版本了。
     */
    private fun showSkillText(item: Skill.Item) {
        val body = TextView(this).apply {
            text = Skill.body(item).ifEmpty { "（这个文件读不出来，或者正文是空的）" }
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFC8D0DC.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF12141A.toInt())
            addView(body)
        }
        Dlg.alert(this) {
            title = "${item.title} · ${item.bytes / 1024} KB"
            view = scroll
            positive = "关闭"
            neutral = "复制"
            onNeutral = {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(item.name, Skill.body(item)))
                toast("已复制全文")
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("命令已复制，到电脑上粘贴执行")
    }

    private fun showLog() {
        // 除了内存里这份，磁盘上还留着上次运行的尾巴（见 AgentHost.restoreLog）：
        // 崩溃最需要日志，而崩溃正好把内存里的那几百行一起带走。
        val text = AgentHost.snapshotLog().ifEmpty { "还没有记录" }
        val body = TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFC8D0DC.toInt())
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF12141A.toInt())
            addView(body)
        }
        Dlg.alert(this) {
            title = "运行日志"
            view = scroll
            positive = "关闭"
            // 之前这里只有「关闭」：想反馈问题只能截图，一屏二十行，翻十屏也发不全
            negative = "复制全文"
            onNegative = {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("运行日志", text))
                toast("已复制全文，可以直接粘给我")
            }
        }
    }

    /**
     * 会话流水账：查「它当时到底做了什么」。
     *
     * 模型上下文会被压缩、被截断（省 token 必须如此），但发生过的事一条不落地在这份记录里：
     * 用户原话、每次工具调用的参数与结果、每轮耗时拆解、压缩和重试。
     * 答错了、点错了，先看这里，比靠回忆和截图猜要快得多。
     */
    private fun showTranscript(id: String, title: String) {
        val text = AgentHost.transcriptText(id)
        if (text.isBlank()) {
            toast("这个会话还没有流水账（跑过任务之后才有）")
            return
        }
        val shown = if (text.length > TRANSCRIPT_PREVIEW) {
            text.take(TRANSCRIPT_PREVIEW) + "\n\n… 还有 ${text.length - TRANSCRIPT_PREVIEW} 字，导出看全文"
        } else text
        val body = TextView(this).apply {
            this.text = shown
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFC8D0DC.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF12141A.toInt())
            addView(body)
        }
        AlertDialog.Builder(this)
            .setTitle("流水账 · $title")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNegativeButton("复制全文") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("流水账", text))
                toast("已复制全文")
            }
            .setNeutralButton("导出到工作台") { _, _ ->
                val name = AgentHost.exportTranscript(id)
                toast(if (name == null) "导出失败" else "已导出：工作台/$name")
            }
            .show()
    }

    /** 流水账在弹窗里最多显示多少字。再长就靠导出——TextView 塞几十万字会卡到划不动。 */
    private val TRANSCRIPT_PREVIEW = 60_000

    private fun confirmLogout() {
        Dlg.alert(this) {
            title = "退出登录"
            message = "会删掉本机保存的令牌，下次要重新登录。对话上下文也会清空。"
            danger = true
            positive = "退出"
            onPositive = {
                AgentHost.logout()
                settings.onboardingDone = false
                showOnboarding()
            }
            negative = "算了"
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        // 不给也行：审批框回到 App 仍会弹，只是切走时收不到提醒，常驻通知也不会显示。
        runCatching { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY) }
    }

    // ---------------------------------------------------------------- 文案

    private fun toolLabel(name: String): String = when (name) {
        "phone_status" -> "设备状态"
        "phone_read_screen" -> "读屏"
        "phone_tap" -> "点按"
        "phone_tap_at" -> "坐标点按"
        "phone_long_press" -> "坐标长按"
        "phone_input" -> "输入"
        "phone_press_key" -> "按键"
        "phone_swipe" -> "滑动"
        "phone_launch_app" -> "启动应用"
        "phone_screenshot" -> "截图"
        "fs_list" -> "列目录"
        "fs_read" -> "读文件"
        "fs_write" -> "写文件"
        "fs_edit" -> "改文件"
        "fs_search" -> "搜索内容"
        "web_fetch" -> "抓网页"
        "web_search" -> "联网搜索"
        "pdf_write" -> "生成 PDF"
        "pptx_write" -> "生成 PPT"
        "docx_write" -> "生成 Word"
        "xlsx_write" -> "生成表格"
        "chart_write" -> "画图表"
        "python_run" -> "跑 Python"
        "html_preview" -> "渲染网页"
        "text_shot" -> "生成运行截图"
        "memory_save" -> "记到长期记忆"
        "skill_load" -> "加载技能"
        "task" -> "派子代理"
        else -> name
    }

    private fun toolRunningText(name: String): String = when (name) {
        "phone_read_screen" -> "正在读屏…"
        "phone_screenshot" -> "正在截图…"
        "phone_tap", "phone_tap_at" -> "正在点按…"
        "phone_long_press" -> "正在长按…"
        "phone_launch_app" -> "正在打开应用…"
        "phone_input" -> "正在输入…"
        "fs_list" -> "正在列目录…"
        "fs_read" -> "正在读文件…"
        "fs_write" -> "正在写文件…"
        "fs_edit" -> "正在改文件…"
        "fs_search" -> "正在搜索…"
        "web_fetch" -> "正在抓网页…"
        "web_search" -> "正在联网查…"
        "pdf_write" -> "正在生成 PDF…"
        "pptx_write" -> "正在生成 PPT…"
        "docx_write" -> "正在生成 Word…"
        "xlsx_write" -> "正在生成表格…"
        "chart_write" -> "正在画图…"
        "python_run" -> "正在跑 Python…"
        "text_shot" -> "正在生成运行截图…"
        "memory_save" -> "正在记下…"
        "skill_load" -> "正在翻技能…"
        "task" -> "正在派子代理查…"
        else -> "正在执行…"
    }

    private fun compactArgs(args: JSONObject): String {
        if (args.length() == 0) return ""
        val parts = ArrayList<String>()
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = args.optString(key)
            parts.add(if (key == "text" || key == "value") "已填写" else value.take(28))
        }
        return parts.joinToString(" · ")
    }

    /** 把工具返回的 JSON 压成一句话。给模型看的原文仍然在展开后的详情里。 */
    private fun toolSummary(result: String): String = try {
        val obj = JSONObject(result)
        if (!obj.optBoolean("ok", true)) {
            listOf(obj.optString("error"), obj.optString("code"))
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
                .ifEmpty { "失败" }
        } else {
            val parts = ArrayList<String>()
            val keys = obj.keys()
            while (keys.hasNext() && parts.size < 2) {
                val key = keys.next()
                if (key == "ok") continue
                when (val value = obj.opt(key)) {
                    is String -> if (value.isNotEmpty() && value.length <= 40) parts.add(value)
                    is Int -> parts.add("$key $value")
                    is Boolean -> if (value) parts.add(key)
                }
            }
            parts.joinToString(" · ").ifEmpty { "完成" }
        }
    } catch (e: Exception) {
        result.replace("\n", " ").take(60)
    }

    private fun prettyResult(result: String): String =
        if (result.length > 600) result.take(600) + "\n…（还有 ${result.length - 600} 字）" else result

    // ---------------------------------------------------------------- 小工具

    private fun post(block: () -> Unit) {
        runOnUiThread(block)
    }

    private fun dp(value: Int): Int = Ui.dp(this, value)

    /**
     * 简报任务卡还在不在。
     *
     * 用户可以在「定时任务」里把这张卡删掉——那之后开关状态就不作数了，
     * 所以设置页的有效值以任务卡为准，而不是只看那个布尔值。
     */
    private fun briefTaskAlive(): Boolean =
        runCatching { TaskScheduler.store(this).get(Briefing.TASK_ID)?.enabled == true }
            .getOrDefault(false)

    /** 简报任务卡上的时间（用户在定时任务里改过，就以卡上的为准）。 */
    private fun briefTaskTime(): String =
        runCatching { TaskScheduler.store(this).get(Briefing.TASK_ID)?.time }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: Briefing.DEFAULT_TIME

    /** 每早简报开关：开就建/启用任务卡，关就停用（顺带撤闹钟）。 */
    private fun toggleBriefing() {
        val on = !briefTaskAlive()
        if (runCatching { BriefingRunner.sync(this, on) }.isFailure) {
            toast("设置失败，看看工作目录还在不在")
            return
        }
        settings.briefOn = on
        toast(
            if (on) "每天 ${Briefing.DEFAULT_TIME} 看一眼待办和热榜，有值得说的才提醒你（时间可在定时任务里改）"
            else "已关，不再推简报"
        )
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_NOTIFY = 1001

        /** PDF 附件：拼图里最多带的页数与单页渲染宽度（px）。 */
        private const val MAX_PDF_PAGES = 6
        private const val PDF_PAGE_WIDTH = 1000

        /** 一次最多带几张照片：每张图对模型都是上千 token，多了烧上下文还不聚焦。 */
        private const val MAX_ATTACH_IMAGES = 6

        /** 麦克风权限的请求码：听写 API 自己录音，授权后才开始听。 */
        private const val REQ_MIC = 1004

        /** 通知点进来时要直接落到无障碍开关页。 */
        const val EXTRA_OPEN_A11Y = "open_a11y"

        /**
         * 给 dsh-Go 填的 Base URL。它自己会拼 `/chat/completions`，
         * 拼出来正好是我们验证过的 `/v2/chat/completions`。
         */
        private const val DSH_GO_BASE = Config.BASE_URL + "/v2"
    }
}
