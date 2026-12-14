package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Agent loop：模型 → 工具调用 → 结果回填 → 再问模型，直到它不再要工具。
 *
 * 这是与「遥控电脑」最本质的差别所在。桥那套里，这个循环跑在桌面端的引擎里，
 * 手机只是被调用的一端；现在循环跑在手机上，手机是完整的一台 agent 主机。
 *
 * 状态（对话历史）留在内存里，一次任务结束后 assistant 的最终回复也进历史，
 * 所以下一句话模型记得上文。要不要长期保存到磁盘是另一个问题，故意没做。
 */
class AgentLoop(
    private val client: CloudClient,
    private val toolbox: Toolbox,
    private val maxTurns: Int = Config.MAX_TURNS,
    /**
     * 跨会话记忆的注入源。每次请求都重新取——这一轮刚记下的东西，下一轮就该看见。
     * 参数是「本轮话题」（用户最近几句话）：记忆不是全量灌进来的，要按相关性挑，
     * 否则记忆一多，别的主题的旧事被硬塞进这一轮，比不记还糟。
     * 返回空串表示没有记忆（或用户关了开关），系统提示保持原样。
     */
    private val memory: (String) -> String = { "" },
    /**
     * 技能包索引的注入源。与记忆不同，这里只放清单（每条一行），正文要模型自己
     * 调 skill_load 取——索引是每轮都发的，正文不是。
     * 返回空串表示没有技能（或用户关了开关）。
     */
    private val skills: () -> String = { "" },
    /**
     * 「人情味」开关的语气段注入源（[PhonePrompt.WARM_TONE]）。
     * 开着就返回语气规范，附在末条 user 消息的最后——离回答最近、注意力最足，
     * 也不动 system 正文（缓存的账见 [injectExtras]）。空串 = 关闭，一字不烧。
     * 子代理不吃这个：干活的轮子不需要共情。
     */
    private val tone: () -> String = { "" },
    /**
     * 会话身份，用来申请「手机所有权」（见 [PhoneLease]）。
     *
     * 手机只有一块屏幕，两个会话交错操作会让序号表和截图坐标系互相作废——单看每一步
     * 都合法，合起来却点到了别处。空串表示不参与租约（纯 JVM 测试、无会话身份的调用方）。
     */
    private val owner: String = "",
    /**
     * 系统提示词。默认是手机助手那一套（[PhonePrompt.SYSTEM]）。
     *
     * 子代理要换成自己的：同样一个 loop，跑的是「只做一件事、只读、只回结论」的另一套准则。
     * 做成参数而不是在 loop 里分支，是因为 loop 本身不该知道「这次是谁在干活」。
     */
    private val systemPrompt: String = PhonePrompt.SYSTEM,
    /**
     * 外部取消源。子代理用：主线被用户点了停止，子代理必须立刻跟着停。
     *
     * 不这么做的话会出现最招人恨的一种「停不下来」——用户按了停止，
     * 屏幕上没动静，钱还在另一个循环里继续花。
     */
    private val externalCancel: () -> Boolean = { false },
    /**
     * 图说落盘的出口：给（文件名, 全文）返回工作台里的相对路径，写不进去返回 null。
     *
     * loop 自己够不到工作台（那是 toolbox 的沙箱，路径校验、目录映射都在它那边），
     * 所以由宿主注入一个写文件的口子。默认 null = 不落盘，只把图说挂进消息里
     * （JVM 测试、子代理都走这条降级路）。
     */
    private val saveNote: ((String, String) -> String?)? = null,
    /**
     * 原图落盘的出口：给（文件名, 字节）返回工作台里的相对路径，写不进去返回 null。
     *
     * 2026-11-24 改版的核心：原图是资产，描述只是便签。以前只把「看图说话」的文字
     * 写成 .md，真正的图落盘前就被剥掉了——用户要改图、加字、裁剪时，模型手里
     * 没有原图，只能拿描述用 Pillow 重画一张「长得像的」。先存原图，零模型成本。
     */
    private val saveBinary: ((String, ByteArray) -> String?)? = null,
    /** 摘要调用这类「不进界面」的内部事件出口。默认空，宿主接上就进流水账。 */
    private val debugLog: (String) -> Unit = {},
    /**
     * 用户明确说「记住…」时的落盘出口。不依赖模型是否想起来调 memory_save——
     * 模型漏调是实测过的常态。子代理不接（null），避免把任务话术记成用户偏好。
     */
    private val remember: ((String) -> Unit)? = null,
) {

    /**
     * 当前模型的压缩阈值（字符）。
     *
     * 每次现算而不是存下来：模型可以在会话中途换（换档位、换通道），
     * 阈值必须跟着新窗口立刻变——存成快照的话，换到小模型后还要按大窗口压，
     * 第一次请求就超窗。
     */
    private val compactAt: Int
        get() = CompactionPolicy.compactAtChars(client.contextTokens, COMPACT_AT_CHARS)

    /** 保留区预算：跟着窗口走的三成。 */
    private val keepTailBudget: Int get() = CompactionPolicy.keepTailBudget(compactAt)

    /** L0 占位门槛：跟着窗口走的一半。 */
    private val l0Trigger: Int get() = CompactionPolicy.l0TriggerChars(compactAt)

    /**
     * 当前模型认不认图。
     *
     * 现取而不是快照：会话跑到一半换了通道，下一轮就该按新模型处理——
     * 存下来的话，切到一个不支持视觉的模型后还会继续塞 image_url，每轮吃一次 400。
     */
    private val seesImages: Boolean get() = client.vision

    interface Listener {
        /** 模型正在往外吐字 */
        fun onText(delta: String)

        /**
         * 模型在「想」的过程。
         *
         * 上游把思考单独发在 reasoning_content 里，正文要等思考结束才开始。不显示它，
         * 用户看到的就是一段几秒的空白——这就是「最开始太慢」的真实来源。
         * 默认忽略（测试和后台宿主不需要）。
         */
        fun onThinking(delta: String) {}

        /** 要调工具了 */
        fun onToolStart(name: String, args: JSONObject)

        /**
         * 工具执行完了，result 是回填给模型的那段文本。
         * args 一起带上：并行执行时同名工具可能同时跑两个，宿主不能靠
         * 「最后一次 start 的参数」来配对，得按调用自己带。
         */
        fun onToolEnd(name: String, args: JSONObject, result: String, ok: Boolean)

        /** 一轮模型调用结束（可能还有下一轮） */
        fun onTurnEnd(turn: Int)

        /**
         * 一轮请求的耗时拆解：拿到响应头多久、首字多久、整轮多久。
         *
         * 为什么单独一个回调：用户说「感觉没变快」时，只看总时间分不清是网络、
         * 预填充还是模型在思考。拆开记进流水账，下次改性能才有依据。默认忽略。
         */
        fun onTurnTiming(turn: CloudClient.Turn) {}

        /** 整个任务结束，finalText 是模型最后那段话 */
        fun onFinished(finalText: String, turns: Int, toolCalls: Int)

        fun onError(message: String)

        /**
         * 上下文被压缩了。
         *
         * 这件事用户必须知道：压缩意味着模型对早期步骤的记忆变成了摘要，它可能重复做过的事。
         * 悄悄压缩、然后让用户疑惑「它怎么忘了」，比不压缩更糟。
         */
        fun onCompact(removed: Int, kept: Int) {}

        /**
         * 模型写出了一个产物文件（fs_write / fs_edit 成功）。
         *
         * 产物必须主动送到用户眼前，而不是让他去 Android/data 里翻。
         * path 是工作台内的相对路径。
         */
        fun onArtifact(path: String) {}

        /**
         * 模型调了 html_preview：工作台里的网页要在手机上全屏渲染出来。
         *
         * 和 onArtifact 分开：产物卡只是「有个文件」，这条是「立刻给用户看」——
         * 渲染是用户请求的最终交付物，必须主动弹，不能让用户去工作台里翻。
         * 默认忽略（测试和后台宿主不需要）。
         */
        fun onOpenHtml(path: String) {}

        /**
         * 工具返回了一张图（目前只有截图）。带默认实现，界面想看就看，不看也不影响协议。
         * 这条不是给模型用的——图片本身在历史里，这里只是让手机屏幕上也显示出来。
         */
        fun onImage(dataUrl: String) {}

        /**
         * 随请求附带的背景资料（长期记忆 / 技能索引）**内容变了**。
         *
         * 为什么要单独报一次：模型「问的是主题四却整段答主题三」这类问题，只翻用户原文
         * 是查不出来的——真正的诱因往往在被注入的那段背景里。之前这段东西不进任何日志，
         * 出了事只能靠猜。只在内容变化时触发，不会每轮刷屏。默认忽略。
         */
        fun onExtras(chars: Int, preview: String) {}

        /**
         * 网络层正在退避重发（限流 / 连不上 / 流断在半路）。
         *
         * 必须报：重试期间界面上一个字都不会动，不解释一句，用户只会以为卡死了，
         * 然后手动点停止——那才是真的白跑一趟。
         */
        fun onRetry(why: String) {}

        /**
         * 工具内部的进度（目前只有 task / 派子代理会用）。
         *
         * 和 onText 分开：子代理的中间过程不是主线的回答，绝不能混进回复气泡里。
         * 界面拿它去更新状态条那一行字就够了。
         */
        fun onSubProgress(note: String) {}

        /**
         * 这一轮作废重来：把已经显示出来的半截内容撤掉。
         *
         * 只在「已经吐了字、又断了、决定重发」时触发。不撤的话，重发的内容会接在
         * 半截后面，读起来是一段重复开头、前后不搭的话。
         */
        fun onRestart() {}
    }

    private var history = JSONArray()

    /** 本轮要附在末条 user 消息后面的背景资料（不含分隔头）。buildMessages 里现算。 */
    private var lastExtras = ""

    /** 本轮开始时取的系统时间，随每轮请求附在末条 user 消息上（见 injectExtras）。 */
    private var timeLine = ""

    /**
     * 锁屏后台模式的行为说明（空 = 正常会话）。
     *
     * 由 [run] 的 lockedMode 参数一次性设好。之所以不进 system：system 必须逐字节稳定
     * 才能吃到前缀缓存，而这个开关只在定时任务之间变化——放进尾部，代价是零。
     */
    private var lockedNote = ""

    /**
     * 本轮话题：用户最近几句话拼起来，给记忆检索当查询词。
     * 每轮开头算一次、整轮不变——轮内多请求时记忆段逐字节稳定，尾部缓存才不会碎。
     * 为什么带上前几句：像「那第二个呢」这种追问，单看这一句什么都匹配不到。
     */
    private var memQuery = ""

    /** 上一次报给宿主的背景资料内容。用于「只在变化时记一笔」。 */
    private var extrasReported = ""

    @Volatile private var cancelled = false

    /** 本次任务累计的 token 用量。截图是这里涨幅最大的来源，所以要能看见。 */
    @Volatile var promptTokens = 0
        private set

    @Volatile var completionTokens = 0
        private set

    /**
     * 上一轮服务端回传的模型名。界面拿它显示「这轮到底是谁答的」——
     * 不靠顶栏那个我们自己的记录，靠服务端自己说的。
     */
    @Volatile var lastModel: String? = null
        private set

    /**
     * 上一次 run 是不是「模型自己说完了」。
     *
     * 子代理靠它区分「结论」和「到点收工」：两者都会调 onFinished，但后者那段话是
     * 「跑了 N 轮还没完成」——把它当成结论交给主线，主线会以为自己拿到了一份答案。
     */
    @Volatile var lastCompleted = false
        private set

    /** 本次会话压缩过几次上下文。界面拿它显示「记忆被折叠过」，别让用户以为模型忘了事。 */
    @Volatile var compactions = 0
        private set

    fun cancel() {
        cancelled = true
    }

    /** 自己停的，或者调用方（主线）让停的。 */
    private fun stopped(): Boolean = cancelled || externalCancel()

    fun reset() {
        history = JSONArray()
        compactions = 0
        lastExtras = ""
        extrasReported = ""
        timeLine = ""
        memQuery = ""
    }

    fun historySize(): Int = history.length()

    /** 深拷贝一份历史，给持久化用——持久化线程改不到正在跑的这份。 */
    fun exportHistory(): JSONArray = JSONArray(history.toString())

    /** 进程重启后把上次的历史装回来，对话就能接着上文继续。 */
    fun restoreHistory(saved: JSONArray) {
        history = JSONArray(saved.toString())
    }

    /**
     * 跑一个任务。阻塞调用，必须在后台线程执行。
     * @param imageDataUrls 用户附带的图片（data:image/jpeg;base64,...），可多张。
     *   有图时这条 user 消息用多模态 parts 承载（一段文字 + N 张图）——
     *   和工具截图走同一种格式，服务端只认这一种。
     */
    fun run(
        userText: String,
        listener: Listener,
        imageDataUrls: List<String>? = null,
        // 自动续跑次数。主对话用默认值（长任务别停）；子代理传 0——它自己设了
        // 轮数上限，再被自动续 2 次就是 3 倍时长（真机实录：10 轮变 30 轮，19 分钟）。
        maxContinues: Int = Config.MAX_CONTINUES,
        // 剩 2 轮时注入一条「收工写结论」的 user 提醒。给子代理开的：提示词里
        // 「从第 7 轮起别再开新页面」挡不住模型——它根本不知道现在是第几轮
        // （真机实录：3 个子代理 10 轮全在搜索，没有一个交结论，全灭于 SUB_INCOMPLETE）。
        // 主对话不开：它的轮数语义不同，有续跑机制兜底，不缺这一嗓子。
        wrapUpNudge: Boolean = false,
        /**
         * 锁屏后台模式：屏幕锁着、没人守着，这一轮只能用后台工具。
         *
         * 只影响提示词和工具拦截，不改循环本身——能不能碰屏幕由 [PhoneToolbox] 硬拦，
         * 这里负责让模型一开始就知道，不至于先浪费两轮在注定被拒的调用上。
         */
        lockedMode: Boolean = false,
    ) {
        cancelled = false
        lastCompleted = false
        // 每轮开始取一次。轮内多次请求里保持逐字节稳定，不打碎尾部缓存。
        timeLine = nowLine()
        lockedNote = if (lockedMode) LOCKED_NOTE else ""
        promptTokens = 0
        completionTokens = 0
        lastModel = null
        var turns = 0
        var toolCount = 0
        var lastText = ""

        // 卡死检测的账本（见循环体内的解释）。lastDigest 是上一轮全部工具结果的
        // 内容指纹：同样的调用但结果变了（刷 feed 每划一下都是新内容）= 在推进。
        var lastSig = ""
        var lastDigest = ""
        var repeatRounds = 0
        var nudged = false
        // 连续失败的屏幕动作（按调用累计，只有成功的动作清零）。读屏永远会成功，
        // 拿它清零等于永远不触发——「读屏成功+点某个序号失败、每轮换个序号」的
        // 死循环（2026-11-21 复盘）就是靠中间夹一次成功读屏躲过旧口径二的。
        var mutatingFails = 0
        var ineffectiveRounds = 0
        // 连续空回复计数。出现一次正常轮次就清零——长任务里偶发的白卷不该累计成死刑。
        var emptyRetries = 0

        // 自动续跑：到段上限还没收敛就替用户说一句「继续」，最多 Config.MAX_CONTINUES 次
        var budget = maxTurns
        var continuations = 0
        // 收尾提醒只发一次（budget 若因续跑/截断增长，也不重复发）
        var wrapUpSent = false
        // 上下文溢出后的强制裁剪只做一次。做第二次没有意义：留下的那几条已经是
        // 能留的最小集合，再砍就只剩摘要，等于让模型从零开始做一件正在做的事。
        var overflowTrimmed = false

        // 新任务：旧序号、旧截图、上一轮给的审批授权全部作废
        toolbox.beginTask(owner)

        try {
            history.put(JSONObject().put("role", "user").put("content", userContent(userText, imageDataUrls)))
            // 「记住……」不赌模型会不会调工具：检测到就当场记一条（Memory.append 会去重）。
            Memory.instruction(userText)?.let { entry ->
                runCatching { remember?.invoke(entry) }
            }
            // 收到图：先存原图（本地写盘，零模型成本），再决定要不要描述（纯规则分流）。
            // 2026-11-24 改版前的流程是同步调一次视觉模型「看图说话」堵在任务前面，
            // 且原图落盘前被剥掉、只留描述 md——要改图时模型手里没有原图。详见 receiveImages。
            if (!imageDataUrls.isNullOrEmpty()) {
                receiveImages(history.length() - 1, imageDataUrls, userText)
            }
            // 话题词要在记忆检索之前定下来（含刚追加的这条）
            memQuery = topicQuery()

            outer@ while (true) {
                while (turns < budget) {
                    if (stopped()) break@outer
                    turns += 1

                    // 收尾提醒：倒数第 3 轮开始前补一条 user 消息。必须赶在工具循环
                    // 把轮数烧完之前——到上限才收就只剩 SUB_INCOMPLETE 了。
                    // budget >= 6 才生效：太短的任务没有「中期」可言，提醒只会占轮。
                    if (wrapUpNudge && !wrapUpSent && budget >= 6 && turns == budget - 2) {
                        wrapUpSent = true
                        history.put(JSONObject().put("role", "user").put("content", WRAP_UP_NUDGE))
                    }

                // 压缩必须发生在这一轮请求之前，否则「压完再发」变成「先超限再压」
                maybeCompact(listener)
                // 工具表每轮重算：技能包加载后带进来的工具，下一轮请求就要出现在表里
                // （只在任务开头算一次的话，skill_load 注册的工具模型永远看不见）
                val tools = toolbox.schemas()
                val messages = buildMessages()
                // 背景资料变了就留一条痕：出事时这是唯一能证明「它当时被喂了什么」的证据。
                if (lastExtras != extrasReported) {
                    extrasReported = lastExtras
                    listener.onExtras(lastExtras.length, lastExtras.take(200))
                }

                val turn = try {
                    client.stream(
                        messages,
                        tools,
                        onText = { delta ->
                            if (stopped()) throw Cancelled()
                            listener.onText(delta)
                        },
                        onReasoning = { delta ->
                            if (!stopped()) listener.onThinking(delta)
                        },
                        // 网络层要退避重发时说一声：不说的话，界面停在「正在回复…」一动不动，
                        // 用户只会以为卡死了，然后手动点停止——那才是真的白跑。
                        onRetry = { why -> listener.onRetry(why) },
                        // 已经吐了半截、这次作废重来：界面必须把那半截撤掉，
                        // 否则重发的内容接在半截后面，读起来是一段重复开头、前后不搭的话。
                        onRestart = { listener.onRestart() },
                        isCancelled = { stopped() },
                    )
                } catch (e: ContextOverflow) {
                    // 输入真的超了模型窗口。这种错改参数救不回来（max_tokens 管输出、
                    // 退避重发只是把同样的历史再发一遍），只有把历史砍小一条路。
                    //
                    // 只砍一次：第二次还超，说明留下来的某一条本身就装不下，再砍就是把
                    // 用户的任务越削越薄——那时如实报出来，比装作救回来更负责。
                    if (overflowTrimmed) throw IllegalStateException(
                        "上下文实在放不下（已强制裁剪过一次）：${e.detail}"
                    )
                    overflowTrimmed = true
                    val before = historyChars(history)
                    forceTrim()
                    val after = historyChars(history)
                    // 数字带上：出事时用户截一张图就是全部证据，不用再翻日志
                    listener.onRetry("上下文太长（$before 字 → $after 字），压缩后重发")
                    // 这一轮并没有真跑成，不该吃掉用户的轮次预算
                    turns -= 1
                    continue
                }
                lastText = turn.content
                turn.model?.let { lastModel = it }
                turn.usage?.let { u ->
                    promptTokens += u.optInt("prompt_tokens", 0)
                    completionTokens += u.optInt("completion_tokens", 0)
                }
                listener.onTurnTiming(turn)
                listener.onTurnEnd(turns)

                if (turn.toolCalls.isEmpty()) {
                    // 撞了输出上限：模型没说完，而且它是**知道自己被截断的**。
                    // 之前完全不看 finish_reason，8192 一撞就停在半句上，界面上像正常结束。
                    // 这里替用户把「接着写」说出口，最多续 Config.MAX_CONTINUES 次。
                    if (turn.finishReason == "length" && continuations < maxContinues) {
                        continuations += 1
                        budget += 1
                        if (turn.content.isNotEmpty()) {
                            history.put(assistantMessage(turn, turn.content))
                        }
                        history.put(JSONObject().put("role", "user").put("content", LENGTH_NUDGE))
                        continue
                    }
                    // 空回复兜底：模型偶尔交白卷（无文字、无工具调用，免费小模型在
                    // 长上下文尾部的偶发问题）。直接 onFinished("") 的表象是「已完成」
                    // 却没有任何话、状态条也回到静止——用户以为它断了，只能手动发
                    // 「继续」。这里替用户把「接着做」说出口，最多 Config.MAX_EMPTY_RETRIES 次。
                    // 白卷不入历史（assistantMessage 对空内容是 NULL），history 尾部仍是
                    // 上一轮的 tool 结果，追加一条 user 提醒消息结构完全合法。
                    if (turn.content.isBlank()) {
                        if (emptyRetries < Config.MAX_EMPTY_RETRIES) {
                            emptyRetries += 1
                            history.put(JSONObject().put("role", "user").put("content", EMPTY_NUDGE))
                            continue
                        }
                        listener.onFinished(
                            "模型连续 ${emptyRetries + 1} 次返回了空回复，我先停在这里。" +
                                "发一句「继续」，我会从刚才那一步接着做。",
                            turns, toolCount,
                        )
                        return
                    }
                    history.put(assistantMessage(turn, turn.content))
                    lastCompleted = true
                    // 续写次数用尽仍然撞 length：必须明说没写完。不说的话界面上就是一段
                    // 停在半句的话 + 正常收尾状态，用户以为写完了——实际是被掐断的。
                    val fin = if (turn.finishReason == "length")
                        turn.content + "\n\n（本轮输出到上限，还没写完。回一句「继续」，我从断开的地方接着写。）"
                    else turn.content
                    listener.onFinished(fin, turns, toolCount)
                    return
                }
                // 撞了输出上限还带着工具调用：参数 JSON 很可能已被截成非法——执行它
                // 就是拿半截参数干真事，错误结果还会进账本带偏后面所有轮次。
                // 不执行、不入历史，替用户说「接着写」，让模型把这轮调用重新给完整。
                if (turn.finishReason == "length") {
                    if (continuations < maxContinues) {
                        continuations += 1
                        budget += 1
                        history.put(JSONObject().put("role", "user").put("content", LENGTH_NUDGE))
                        continue
                    }
                    listener.onFinished(
                        "输出到上限，这轮的工具调用没传完整，先停在这里。" +
                            "回一句「继续」，我会重新发完整的调用。",
                        turns, toolCount,
                    )
                    return
                }
                emptyRetries = 0

                // 助手这一轮的消息先入历史，连同它要调的工具
                val callsJson = JSONArray()
                for (call in turn.toolCalls) {
                    callsJson.put(
                        JSONObject()
                            .put("id", call.id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", call.name).put("arguments", call.args))
                    )
                }
                history.put(assistantMessage(turn, turn.content).put("tool_calls", callsJson))

                var aborted = false
                // 手机被别的会话占着：这一轮剩下的调用直接作废（也不能留空配对）
                var phoneBusy = false
                var touched = false        // 这轮有没有动作类调用
                var screenMoved = false    // 有没有**成功**的动作让界面真的变化

                // 本轮全部工具结果的内容指纹（record 里逐个追加），
                // 供卡死检测区分「原地打转」和「同样的动作拿到新内容」。
                val turnDigest = StringBuilder()

                // 本轮攒下的预览图（url to 图说）：整轮 tool 消息入账完后统一追加，
                // 不能插在 tool 结果流中间——见 record 里的说明。
                val pendingImages = ArrayList<Pair<String, String>>()

                // 每条结果的入账（历史、界面、产物卡）都走这里——串行/并行两条路共用，
                // 别在两处各写一份，早晚算岔。
                fun record(call: CloudClient.ToolCall, args: JSONObject, result: ToolResult) {
                    turnDigest.append(result.text.length).append(':')
                        .append(result.text.hashCode()).append('|')
                    // 工具自己烧的 token（目前只有 task 会填）也要算进本轮：
                    // 不报的话，界面上会出现「聊了十分钟，积分几乎没动」的假象。
                    promptTokens += result.promptTokens
                    completionTokens += result.completionTokens
                    // 判失败别用 startsWith("{\"ok\":false")：org.json 的键序是 HashMap 序，
                    // err() 出来的串可能是 {"code":...,"ok":false,...}——ok 不在开头，
                    // 失败会被当成功（子代理熔断就是这么静默失效的）。真解析一次。
                    val ok = runCatching {
                        JSONObject(result.text).optBoolean("ok", true)
                    }.getOrDefault(true)
                    // 手机被别人占着：记下这一条（下面是真实原因），本轮剩下的调用作废。
                    // 判据用 code 而不是整段文案——文案以后会改，code 是契约。
                    if (!ok && result.text.contains("\"code\":\"PHONE_BUSY\"")) phoneBusy = true
                    if (call.name in MUTATING) {
                        touched = true
                        if (ok) {
                            mutatingFails = 0
                            // PhoneTools 会在「动作前后界面零变化」时给 screen_changed:false。
                            // 只有**成功**的动作才有资格证明「界面动了」：失败的动作结果里
                            // 根本没有 screen_changed 字段，旧逻辑不判 ok 就查字段，把失败
                            // 当成「动了」清掉零变化计数——死循环的另一半藏身处。
                            if (!result.text.contains("\"screen_changed\":false")) screenMoved = true
                        } else {
                            mutatingFails += 1
                        }
                    }
                    listener.onToolEnd(call.name, args, result.text, ok)

                    // 单条结果不能无限进上下文：read_file 一次能读 256KB，那差不多是 3 万
                    // token，而且之后**每一轮**都要重发一遍——一个 40 轮的任务，光这一条就
                    // 能烧掉上百万 token。原文在流水账里，模型要细节可以分段重读。
                    history.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", call.id)
                            .put(
                                "content",
                                if (ok) withVerifyHint(call.name, clipToolResult(result.text))
                                else clipToolResult(result.text)
                            )
                    )

                    // 写了文件就报给界面，让产物出现在对话里——但只报登记过的成品
                    // （pdf/docx/用户文档等，见 Workbench.noteDelivery）。中间脚本
                    // 一屏一屏刷卡是 2026-11-20 ACM 押题的实录教训；模型真交付了
                    // 脚本时，最终回答会点名它，末尾 revealMentionedArtifacts 兜底补卡。
                    if (ok && call.name in ARTIFACT_TOOLS) {
                        runCatching { JSONObject(result.text).optString("path") }.getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?.takeIf { toolbox.isDelivered(it) }
                            ?.let { listener.onArtifact(it) }
                    }

                    // html_preview 成功 = 用户要看到的网页渲染好了，立刻全屏打开
                    if (ok && call.name == "html_preview") {
                        runCatching { JSONObject(result.text).optString("path") }.getOrNull()
                            ?.takeIf { it.isNotEmpty() }?.let { listener.onOpenHtml(it) }
                    }

                    // 截图这类工具返回图片。role:"tool" 只能放文本，图片靠紧跟的 user 消息
                    // 承载——但绝不能插在 tool 结果流的中间：一轮里多个带图调用时
                    // （并行两个 image_view、连续截图），服务端要求 assistant.tool_calls
                    // 之后**连续**跟完全部 tool 结果，中间夹 user 消息直接 400
                    // 「tool calls and tool results do not match」（code 11148，真机实录）。
                    // 所以先攒着，整轮 tool 消息全部入账后统一追加（见循环后的回填）。
                    result.imageDataUrl?.let { url ->
                        if (result.showInChat) listener.onImage(url)
                        // 说明文字按工具分流：截图是「当前屏幕」，pdf_write 的预览图是
                        // 「生成的 PDF 前几页」——写错口径模型会拿预览图去报屏幕坐标
                        val caption = when (call.name) {
                            "phone_screenshot" -> "（这是当前屏幕的截图）"
                            "pdf_write" -> "（这是刚生成的 PDF 的前几页预览图。用它检查排版和文字是否正常；不要按这张图报坐标）"
                            else -> "（这是该工具返回的预览图）"
                        }
                        pendingImages.add(url to caption)
                    }

                    if (toolbox.shouldAbort()) aborted = true
                }

                // —— 这一轮要不要并行跑 ——
                // 模型经常在同一个回合里「派子代理 + 自己搜」：它嘴上说的「同时」，引擎以前
                // 是串行的——task 独占九十多秒，搜索干等，用户看着就是「子代理慢得要死」。
                // 只有全部落在 [PARALLEL_SAFE] 白名单里才各跑各的线程；含任何有隐式时序
                // 依赖的调用（写文件、跑 Python、点手机）整轮维持串行，顺序绝对不乱。
                val goParallel = turn.toolCalls.size > 1 && !stopped() &&
                    turn.toolCalls.all { it.name in PARALLEL_SAFE }

                if (goParallel) {
                    val parsed = turn.toolCalls.map { parseArgs(it.args) }
                    // start 事件在派发前按序发——宿主的流水账/UI 都不用操心并发交错
                    for ((idx, call) in turn.toolCalls.withIndex()) {
                        toolCount += 1
                        listener.onToolStart(call.name, parsed[idx])
                    }
                    val results = arrayOfNulls<ToolResult>(turn.toolCalls.size)
                    // 每一路挂掉的原因。execute 内部已经把 Exception 转成失败结果了，
                    // 能漏出来的只有 Error 级（OOM、栈溢出）和线程层面的意外——
                    // 这类时候 results[idx] 是 null，收尾必须补一条 tool 消息（见下）。
                    val crashed = arrayOfNulls<String>(turn.toolCalls.size)
                    val pool = java.util.concurrent.Executors.newFixedThreadPool(
                        turn.toolCalls.size.coerceAtMost(4))
                    val futures = turn.toolCalls.mapIndexed { idx, call ->
                        pool.submit {
                            results[idx] = toolbox.execute(
                                call.name, parsed[idx], owner,
                                { note ->
                                    // 并行时可能几路子代理一起报进度，串行化后再进宿主
                                    synchronized(listener) { listener.onSubProgress(note) }
                                },
                                { stopped() })
                        }
                    }
                    for ((i, f) in futures.withIndex()) runCatching { f.get() }.onFailure { e ->
                        crashed[i] = ((e as? java.util.concurrent.ExecutionException)?.cause ?: e)
                            .let { it.message ?: it.javaClass.simpleName }
                    }
                    pool.shutdown()
                    // 结果按原调用顺序入账：和串行时完全一样的顺序，模型侧零差别。
                    // 挂掉的那一路也要入账——tool_calls 和 tool 消息必须成对，缺一条下一轮
                    // 请求直接被服务端拒掉（11148），而且这条孤儿会一直卡在历史里，
                    // 之后每轮都失败，用户只能开新会话。串行分支一直是这么补的。
                    for ((idx, call) in turn.toolCalls.withIndex()) {
                        val r = results[idx] ?: failedTool(
                            "PARALLEL_FAILED",
                            "这一路没有跑完：${crashed[idx] ?: "执行被中断"}。需要的话重新调用一次。",
                        )
                        record(call, parsed[idx], r)
                    }
                } else {
                    for (call in turn.toolCalls) {
                        // 已停止或已中止：剩下的调用仍然要补一条 tool 消息。
                        // tool_calls 和 tool 消息必须成对，少一条下一轮请求会被服务端拒掉，
                        // 那样连"任务已停止"这句话都发不出去。
                        if (stopped() || aborted || phoneBusy) {
                            history.put(
                                JSONObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", call.id)
                                    .put("content", SKIPPED)
                            )
                            continue
                        }

                        toolCount += 1
                        val args = parseArgs(call.args)
                        listener.onToolStart(call.name, args)

                        val result = toolbox.execute(call.name, args, owner, { note ->
                            // 子代理这类「工具里还套着若干轮请求」的调用，过程必须往外报一句：
                            // 否则界面在十几轮里一直停在「派子代理…」上，用户以为卡死了。
                            listener.onSubProgress(note)
                        }, { stopped() })
                        record(call, args, result)
                    }
                }

                // 预览图统一回填：此刻全部 tool 消息已经连续排完，user 图消息跟在轮尾
                // 才是合法序列（中间插入会 400，见 record 里的说明）。
                for ((url, caption) in pendingImages) {
                    // 当前通道的模型看不了图：图照旧落盘（路径在 caption 里），但**不发 image_url**。
                    // 发了就是必 400，再被「剥图重发」降级吞掉，模型只知道自己「没收到图」，
                    // 于是反复截图、反复失败——比直接告诉它「你看不到」糟得多。
                    val parts = JSONArray()
                        .put(JSONObject().put("type", "text").put("text", if (seesImages) caption else
                            caption + "\n（这张图在当前模型上看不到：所选通道不支持视觉输入。" +
                                "不要在文字里猜画面，也不要重复截图——需要看画面请让用户切回 WorkBuddy 通道。）"))
                    if (seesImages) {
                        parts.put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", url))
                        )
                    }
                    history.put(JSONObject().put("role", "user").put("content", parts))
                }

                // 手机被另一个会话占着：别再绕了。
                // 不在这里收手的话，模型会换一个手机工具接着试，一轮里连撞四五次，
                // 每次都是同一条拒绝——白烧 token，界面上还全是一样的话。
                if (phoneBusy) {
                    listener.onFinished(
                        "另一个会话正在操作手机，这个我先停在这里（没做任何操作）。\n" +
                            "等那边跑完说「继续」，我接着做；或者先去把它停掉。",
                        turns, toolCount,
                    )
                    return
                }

                // 连着被拒好几次，说明这个任务卡在需要人点头的地方，再转下去只是烧 token
                if (aborted) {
                    listener.onFinished(
                        "连续几次操作都没得到你的同意，我停在这里，没有继续尝试别的办法。\n" +
                            "剩下的步骤需要你自己在手机上完成。",
                        turns,
                        toolCount,
                    )
                    return
                }

                // —— 卡死检测 ——
                // 口径：连续几轮「一模一样」的操作**且结果一模一样**（名字+参数全同、
                // 结果指纹全同）。内容感知是关键：刷 feed 流同一手势连划，每划一下
                // 返回的都是新内容——那是推进，不计数；真打转（WebView 点了没反应、
                // 对着同一屏反复读）结果纹丝不动，照样累计。先提醒一次给模型台阶，
                // 提醒完还是原样打转，才认定真卡死，止损。
                val sig = turn.toolCalls.joinToString("|") { it.name + ":" + it.args }
                val digest = turnDigest.toString()
                if (sig == lastSig && digest == lastDigest) repeatRounds += 1 else repeatRounds = 0
                lastSig = sig
                lastDigest = digest
                if (repeatRounds >= Config.STALL_REPEAT_ROUNDS) {
                    if (!nudged) {
                        nudged = true
                        repeatRounds = 0
                        history.put(JSONObject().put("role", "user").put("content", STALL_NUDGE))
                    } else {
                        listener.onFinished(
                            "连续多轮重复完全相同的操作但没有进展，我停在这里，免得继续空转。\n" +
                                "已做的步骤都在，你可以说「继续」并提示我换个方法。",
                            turns, toolCount,
                        )
                        return
                    }
                }

                // 口径二：连续几个**屏幕动作**执行失败——模型在反复撞同一堵墙。
                // 按调用累计、只被成功的动作清零（见 mutatingFails 的注释）：中间夹着
                // 的成功读屏不算台阶。每轮换个失败姿势（换序号、换措辞）也躲不过。
                if (mutatingFails >= Config.STALL_FAIL_CALLS) {
                    listener.onFinished(
                        "连续 $mutatingFails 个屏幕动作都执行失败了，多半是这条路走不通。\n" +
                            "你可以说「继续」并换个思路指点我，或者自己上手做剩下的部分。",
                        turns, toolCount,
                    )
                    return
                }

                // 口径三：动作做了但界面零变化——学习通这类 WebView 的经典坑
                // （无障碍点击「成功」，实际没反应）。这比口径一更隐蔽：参数每轮都在换，
                // 签名比对抓不到。失败的点按不再清零（见 record 里的注释），每轮换个
                // 序号点不进去同样会被计到。先提醒一次，再犯就止损。
                if (touched) {
                    if (screenMoved) ineffectiveRounds = 0 else ineffectiveRounds += 1
                } else {
                    ineffectiveRounds = 0
                }
                if (ineffectiveRounds >= Config.STALL_INEFFECTIVE_ROUNDS) {
                    if (!nudged) {
                        nudged = true
                        ineffectiveRounds = 0
                        history.put(
                            JSONObject().put("role", "user").put("content", STALL_INEFFECTIVE_NUDGE)
                        )
                    } else {
                        listener.onFinished(
                            "连续多轮操作都没有让界面发生任何变化，多半是点在了不响应的图层上。" +
                                "我停在这里免得继续空转。\n" +
                                "你可以说「继续」并给点提示（比如先关掉弹层、换个入口），或者自己上手完成。",
                            turns, toolCount,
                        )
                        return
                    }
                }
            }

            // —— 到达本段轮数上限还没收敛 ——
            // 先别停：替用户把「继续」说出口。之前是硬停等用户点「继续」，
            // 多数时候人根本不在看，任务就晾在那了。
            if (continuations < maxContinues) {
                continuations += 1
                budget += maxTurns
                history.put(
                    JSONObject().put("role", "user")
                        .put("content", CONTINUE_NUDGE)
                )
                continue@outer
            }
            break@outer
            }

            if (stopped()) {
                listener.onFinished(if (lastText.isEmpty()) "已停止。" else "$lastText\n\n（已停止）", turns, toolCount)
            } else {
                // 到轮数上限还没收敛：把话说清楚，别让用户以为完成了
                listener.onFinished(
                    "任务跑了 $turns 轮（含 $continuations 次自动续跑）还没完成，先停在当前状态。" +
                        "历史和进度都还在，直接说「继续」我会接着做；带上指点更好，比如「换个方法」。" +
                        if (lastText.isEmpty()) "" else "\n\n最后一次输出：$lastText",
                    turns,
                    toolCount,
                )
            }
        } catch (e: Cancelled) {
            listener.onFinished("已停止。", turns, toolCount)
        } catch (e: Exception) {
            // 这一轮没答完，刚追加的那条 user 消息就没人接话了。留着它，用户重发一次
            // 就变成同一句话在历史里说了两遍，模型会跟着重复作答，历史也越滚越脏。
            // 先补工具配对：异常可能落在「调用已发出、结果还没回来」之间，
            // 那时候末尾是带 tool_calls 的助手消息，谁都不管它下一轮就 11148。
            healOrphanToolCalls()
            dropDanglingUser()
            // 用户点了停止（可能是退避等待中被叫停的）：这不是错误，别弹一句红色报错吓人。
            if (stopped()) listener.onFinished("已停止。", turns, toolCount)
            // 原始异常进日志（CloudClient 那边已经记过），给用户的是「该等、该换网还是该重登」
            else listener.onError(Errors.humanize(e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * 失败收尾时，撤掉这条没人回答的 user 消息。
     *
     * 只在「最后一条是 user」时才动手：如果已经执行过工具，末尾是 tool 消息，
     * 那些结果是真发生过的事（点过的屏幕、写过的文件），不能跟着删。
     */
    private fun dropDanglingUser() {
        val last = history.optJSONObject(history.length() - 1) ?: return
        if (last.optString("role") == "user") history.remove(history.length() - 1)
    }

    /** 一条「这次调用没有结果」的 tool 结果。写清原因，模型才知道该重试还是换路。 */
    private fun failedTool(code: String, message: String): ToolResult =
        ToolResult(JSONObject().put("ok", false).put("code", code).put("error", message).toString())

    /**
     * 补齐「带 tool_calls 却缺配对 tool 消息」的助手消息。
     *
     * 为什么非补不可：服务端要求 tool_calls 与 tool 消息一一对应，缺一条整轮请求 400
     * （code 11148）；而且这条孤儿留在历史里，之后这个会话每轮都失败，用户除了开新
     * 会话没有别的出路。正常路径不会留下它——并行收尾补、串行本来就补——这里兜的是
     * 异常路径：线程中断、Error 级异常、轮内异常恰好落在「调用已发出、结果还没回来」。
     *
     * 只在发请求前和失败收尾时调：那时所有工具都已跑完，末尾这条的配对关系是确定的。
     */
    private fun healOrphanToolCalls() {
        var ai = -1
        for (i in history.length() - 1 downTo 0) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") == "assistant" && m.optJSONArray("tool_calls") != null) {
                ai = i
                break
            }
        }
        if (ai < 0) return
        val msg = history.optJSONObject(ai) ?: return
        val tcs = msg.optJSONArray("tool_calls") ?: return
        val answered = HashSet<String>()
        for (j in ai + 1 until history.length()) {
            val m = history.optJSONObject(j) ?: continue
            if (m.optString("role") == "tool") answered.add(m.optString("tool_call_id"))
        }
        val missing = (0 until tcs.length())
            .mapNotNull { tcs.optJSONObject(it)?.optString("id") }
            .filter { it.isNotEmpty() && it !in answered }
        if (missing.isEmpty()) return
        // 补在这条助手消息后面（而不是历史末尾）：异常之后用户可能又发了下一句，
        // 补到末尾就会把 tool 消息排到 user 之后——那样序列非法，等于白补。
        // 就地插入两种情形都成立：末尾孤儿变成合法序列，历史中间的旧账也能救回来。
        val rebuilt = JSONArray()
        for (i in 0 until history.length()) {
            rebuilt.put(history.opt(i))
            if (i != ai) continue
            for (id in missing) {
                rebuilt.put(
                    JSONObject().put("role", "tool").put("tool_call_id", id).put("content", TOOL_LOST)
                )
            }
        }
        history = rebuilt
    }

    /**
     * 组装发给模型的 messages。
     *
     * 两件对「快」和「省」影响最大的事都在这里：
     *
     *  1. **系统提示保持字节级稳定**。它是每轮请求里唯一从头到尾不变的东西，
     *     服务端的上下文缓存只有在前缀逐字节相同时才命中——把会变的内容拼进 system，
     *     等于每轮把缓存打碎重来，12k tokens 的前缀全部按全量输入重新预填，
     *     首字延迟和积分一起遭殃。
     *  2. **除保留的带图消息之外，历史里所有旧截图都替换成一行文本。**
     *     历史是每轮重发的，留着三张图就是每轮多烧约 2700 tokens，而它们对当前决策早已无用。
     *     按**消息**判定而不是按张：用户一次发 N 张是塞进同一条 user 消息的，
     *     那条消息要么整条发、要么整条降级——所以一次发多张时 N 张都在。
     *     保留集见 [imageKeepIndexes]：最新一条带图消息 + 最近一次用户发的图
     *     （工具预览/新截图出现时不把用户的原图批挤掉，否则「五页一起看」的任务
     *     调一次 image_view 就对另外四页失明）。
     *     用「替换」而不是「删除」，是为了保住消息结构合法：user/assistant 交替、
     *     tool_call_id 必须成对——直接删一条会让服务端解析失败。
     */
    private fun buildMessages(): JSONArray {
        // 发请求前的最后一道闸：任何一条 tool_calls 缺配对，服务端都会整轮拒掉。
        // 健康历史在这里只是一次很短的扫描，不改变任何东西。
        healOrphanToolCalls()
        val keep = imageKeepIndexes(history)
        val out = JSONArray()
        out.put(JSONObject().put("role", "system").put("content", systemPrompt))
        // L0：把「早就读过、模型不会再看第二遍」的工具结果换成短占位。
        //
        // 体积的大头从来不是对话，是工具结果——一次脚本输出 3 万字、一次抓网页 2 万字。
        // 这些内容进历史后就永久占位，而模型真正需要的往往只是「读过这个、结论是这个」，
        // 细节它宁可重读一次也不要读十遍。所以这里先瘦身，再看要不要压缩历史。
        //
        // **只改发出去的副本**，history 本体一字不动 —— 和下面剥 `_think` 是同一套路子。
        // 本体不能动：collectLedgers 靠原始内容抽「失败：」进死路账本，摘要也要读它；
        // 一旦把本体改成占位，失败记录和摘要都会跟着丢。
        val l0From = l0FullFrom()
        // 思考回传：只挑最后一条「带工具调用且有思考」的助手消息，把思考截断版挂回
        // reasoning_content。中途丢计划（多轮工具任务做着做着忘了自己要干嘛）和截断
        // 是同一个现象的两面——计划写在思考里，思考却从不发回去，压缩一磨就没了。
        // 只回上一轮：全文回传太烧 token；只回工具调用轮：纯聊天轮的计划就在正文里。
        // 上游不认这个字段（DeepSeek 一律 400）由 CloudClient 摘掉并粘住，这里不用管。
        var echoIdx = -1
        for (i in history.length() - 1 downTo 0) {
            val m = history.optJSONObject(i) ?: continue
            if (m.has(THINK_KEY) && m.optJSONArray("tool_calls") != null) {
                echoIdx = i
                break
            }
        }
        for (i in 0 until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            if (i !in keep && hasImage(m)) {
                out.put(JSONObject().put("role", "user").put("content", droppedImageText(m)))
            } else if (i < l0From && m.optString("role") == "tool" && !isFailedTool(m)
                && m.optString("content").length > L0_MIN_SHRINK) {
                // 老工具结果：留元信息 + 开头，正文收掉。失败结果不占位——那是
                // 「这条路走不通」的证据，模型得看见原文才知道别再撞同一堵墙。
                // 短结果也不占位：一两千字的小结果截成三百，省下的还不够它重读一遍的轮次钱。
                out.put(shrinkToolCopy(m))
            } else if (m.has(THINK_KEY)) {
                // 思考原文不发回模型（`_think` 是界面回看用的）；拷贝一份再摘，history 里的留着。
                // 命中 echoIdx 的那条换成截断版挂 reasoning_content——计划跟着它自己的工具调用走。
                val copy = JSONObject(m.toString()).apply { remove(THINK_KEY) }
                if (i == echoIdx) {
                    copy.put("reasoning_content", m.optString(THINK_KEY).take(THINK_ECHO_KEEP))
                }
                out.put(copy)
            } else {
                out.put(m)
            }
        }
        injectExtras(out)
        return out
    }

    /**
     * 一条助手消息，顺带把这一轮的思考全文存进 `_think`。
     *
     * 为什么放在 history 里而不是另存一份：思考天然属于「某一条回答」，
     * 跟着消息走，截断、压缩、存盘、恢复都不用再对齐一次——另存一份就得靠下标对锚，
     * 历史一截断，锚点全错位，最后会张冠李戴到别人的回答上。
     *
     * 发请求前由 [buildMessages] 剥掉，模型永远看不到它（那是它自己想的，再喂一遍毫无意义）。
     */
    private fun assistantMessage(turn: CloudClient.Turn, content: String?): JSONObject {
        val m = JSONObject()
            .put("role", "assistant")
            .put("content", if (content.isNullOrEmpty()) JSONObject.NULL else content)
        val think = turn.reasoningText.trim()
        if (think.isNotEmpty()) {
            m.put(THINK_KEY, if (think.length <= THINK_KEEP) think else think.take(THINK_KEEP) + "\n…（思考过长，已截断）")
        }
        return m
    }

    /**
     * 长期记忆与技能索引：每轮现取，但**不**拼进系统提示，附在最后一条 user 消息上。
     *
     * 为什么换位置：它们是会变的内容（memory_save 一写就变、技能开关一拨就变），
     * 拼在 system 里等于每轮请求都换前缀。附在尾部则不然——内容不变时，
     * 被附的那条消息逐字节不动，缓存从消息 0 一路命中到接近末尾；
     * 真变了也只作废从那条消息起的一段，比作废整个前缀便宜得多。
     * 注意力位置几乎没变：这条消息本来就贴着对话的当前端。
     *
     * 两者都为空时什么都不附。顺序仍是技能索引在前、记忆在后（与旧版一致）。
     * 兜底：找不到 user 消息（理论上不可能，第一条就是 user）就退回拼 system 的老路。
     */
    private fun injectExtras(out: JSONArray) {
        val remembered = runCatching { memory(memQuery) }.getOrDefault("")
        val skillIndex = runCatching { skills() }.getOrDefault("")
        val toneText = runCatching { tone() }.getOrDefault("")
        val extras = listOf(skillIndex, remembered).filter { it.isNotBlank() }
        lastExtras = ""
        // 当前时间也走这条路：不进 system（保住前缀缓存）、不进 history（不污染上下文），
        // 只深拷贝到末条 user 消息上。它不算进 lastExtras——那份数据的语义是
        // 「记忆/技能变了才记一笔」，时间每轮必变，混进去会让诊断日志每一轮都刷屏。
        var block = if (timeLine.isNotBlank()) TIME_HEADER + timeLine else ""
        if (extras.isNotEmpty()) {
            block += EXTRAS_HEADER + extras.joinToString("\n\n")
            // 留给宿主一份「没带分隔头」的原文，日志里看得清到底塞了什么
            lastExtras = extras.joinToString("\n\n")
        }
        // 语气段排最后：它是行为指令不是背景资料，挂得离回答越近越听话；
        // 开关一拨，变的是尾部一小段，前缀缓存照旧命中。
        // 锁屏后台模式同理排在语气段前面：它也是行为指令（这一轮屏幕工具不可用），
        // 但语气管的是怎么说、它管的是能做什么，先说约束再谈口吻。
        if (lockedNote.isNotBlank()) block += LOCKED_HEADER + lockedNote
        if (toneText.isNotBlank()) {
            block += TONE_HEADER + toneText
            lastExtras = if (lastExtras.isEmpty()) toneText
            else lastExtras + "\n\n" + toneText
        }
        if (block.isEmpty()) return

        var target = -1
        for (i in out.length() - 1 downTo 0) {
            if (out.optJSONObject(i)?.optString("role") == "user") { target = i; break }
        }
        if (target < 0) {
            // 兜底：没有 user 消息可挂（不该发生），退回拼 system——慢一点总比丢记忆强
            val sys = out.optJSONObject(0)
            if (sys != null && sys.optString("role") == "system") {
                sys.put("content", sys.optString("content") + block)
            }
            return
        }
        // 必须深拷贝再改：out 里的消息对象与 history 共享引用，
        // 原地追加会把记忆块永久写进历史，下一轮再追加一遍，越滚越大。
        val src = out.optJSONObject(target) ?: return
        val m = JSONObject(src.toString())
        when (val c = m.opt("content")) {
            is String -> m.put("content", c + block)
            is JSONArray -> m.put("content", c.put(JSONObject().put("type", "text").put("text", block)))
            else -> return  // user 消息不可能是别的形态；宁可不附也别发出脏内容
        }
        out.put(target, m)
    }

    /**
     * 当前时间，格式「2026-11-09 周一 17:50」。
     * 星期几手动映射而不用 SimpleDateFormat 的 E：桌面 JVM 与 Android 对中文
     * 星期缩写的实现不一致（「周一」「星期一」都出现过），固定映射让测试可断言。
     * 只精确到分钟——模型不需要秒，也不会有人拿它对表。
     */
    private fun nowLine(): String {
        val c = java.util.Calendar.getInstance()
        val week = when (c.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.SUNDAY -> "周日"
            java.util.Calendar.MONDAY -> "周一"
            java.util.Calendar.TUESDAY -> "周二"
            java.util.Calendar.WEDNESDAY -> "周三"
            java.util.Calendar.THURSDAY -> "周四"
            java.util.Calendar.FRIDAY -> "周五"
            else -> "周六"
        }
        return "%04d-%02d-%02d %s %02d:%02d".format(
            c.get(java.util.Calendar.YEAR),
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH),
            week,
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE),
        )
    }

    /**
     * 本轮话题串：最近几条 user 消息（含刚追加的这条）拼起来，给记忆检索当查询词。
     *
     * 为什么要带上前面几句：像「那第二个呢」「再改一下」这种追问，只看这一句
     * 一个实词都没有，什么记忆都匹配不上，等于退回「按新鲜度瞎挑」。
     *
     * 摘要消息要跳过：压缩摘要里塞满了别的主题的关键词，拿它当查询词只会把话题带偏——
     * 「问主题四却答主题三」那类串台，一半就是这么来的。
     *
     * 也不把摘要的「目标」行拼进来（设计稿这么建议过）。同一个道理：那是几轮之前的
     * 目标，不是这一轮的话题，混进来就是上面那条串台的翻版。对外同义词由
     * [Memory.expandQuery] 在检索前补，只补叫法、不补旧话题。
     */
    private fun topicQuery(): String {
        val parts = ArrayList<String>()
        for (i in history.length() - 1 downTo 0) {
            if (parts.size >= TOPIC_MESSAGES) break
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            if (isSummary(m)) continue
            val t = briefUserText(m).trim()
            if (t.isNotEmpty()) parts.add(t)
        }
        return parts.joinToString(" ").take(TOPIC_CHARS)
    }

    private fun hasImage(m: JSONObject?): Boolean = imageCount(m) > 0

    private fun parseArgs(raw: String): JSONObject = try {
        if (raw.isBlank()) JSONObject() else JSONObject(raw)
    } catch (e: Exception) {
        JSONObject()
    }

    /**
     * 动作类工具的结果后面挂一句「接下来先核对」。
     *
     * 为什么不能只靠 system prompt 里那条「动作之后必须重新读屏」：
     * 那是写在几千字开头的**远规则**，模型在连续十几轮工具调用里很容易把它丢掉，
     * 表现就是点一下、点一下、点一下，从不回头确认。而挂在结果里的这句话处在
     * 注意力最近的位置，遵从度明显更高，成本只有十几个 token。
     *
     * 只挂给会改变界面的动作。读屏类工具后面再挂「请读屏」是废话，纯浪费上下文。
     */
    /**
     * 单条工具结果进上下文前的大小上限。
     *
     * 32K 字符 ≈ 一次读完 600 行代码，够用；再往上就是「一次读整个文件」那种用法，
     * 而那笔钱会按轮次反复付——历史每轮整条重发。
     */
    private fun clipToolResult(text: String): String {
        if (text.length <= MAX_TOOL_CHARS) return text
        return text.take(MAX_TOOL_CHARS) +
            "\n…（结果共 ${text.length} 字，这里只给了前 $MAX_TOOL_CHARS 字，" +
            "末尾可能被切断。需要后面的部分就分段重读，别整份读）"
    }

    private fun withVerifyHint(name: String, raw: String): String {
        if (name !in MUTATING || name in NO_VERIFY) return raw
        return try {
            JSONObject(raw).put("_next", VERIFY_HINT).toString()
        } catch (e: Exception) {
            // 结果不是 JSON 对象就退化成追加一行，不能让提示把整条结果搞坏
            raw + "\n" + VERIFY_HINT
        }
    }

    /**
     * 上下文太长就把前半段压成摘要。
     *
     * 为什么必须做：历史每轮整条重发。一次读屏一百来 token、一张截图九百、一次文件读动辄
     * 上千——十几轮之后，光重发历史就能把上下文撑满、把积分烧掉；更要紧的是模型在噪声里
     * 会丢重点，表现就是「越到后面越糊涂」。
     *
     * 旧注释说「调模型约 2K token、12 轮预算、规则压缩够用」——三处都过时了：
     * MAX_TURNS 现在是 48；摘要要读整个待压区间（最多 48K 字 ≈ 28K token），真实成本
     * 约等于一整轮问答；规则压缩不够保真，猜错一次（20K 输入 + 输出 + 追问 + 跑脚本
     * 翻草稿）比一次摘要贵得多。现在先试模型写「过程 / 进行到」，失败一律回落 brief()：
     * 账本（目标/问答/要求/堵/图）始终由代码拼，模型只写它做不好的叙事段。
     */
    private fun maybeCompact(listener: Listener) {
        // 只挡「实在没什么可压」的历史。原来这里是 KEEP_TAIL + 4 = 12 条，
        // 配合按条数取切点的老逻辑；改成体积口径后它反过来害人：10 条消息完全可能
        // 装着四十万字，而门槛按条数一卡，压缩根本不进——体积大反而压不了。
        if (history.length() < 4) return
        // 用 sentChars 而不是 historyChars：L0 已经占位的部分不该再算进「撑不撑得下」，
        // 否则会出现「本体超阈值 → 压缩 → 又把占位省下来的空间压没」的循环。
        if (sentChars() < compactAt) return

        // 切点只能是「非 tool」的消息。
        //
        // 一开始我把切点限定在 user 上，看起来最安全，但手机上根本行不通：一个任务通常只有
        // 一条 user 指令，后面全是 assistant/tool 往返。限定 user 的话切点永远落在第 0 条，
        // 等于没压。真正的约束只有一条——别把 tool 消息和它对应的 assistant(tool_calls) 劈开，
        // 因为 tool 消息必须紧跟在调用它的那条 assistant 后面，劈开服务端会直接拒掉整个请求。
        //
        // 保留区按**体积**算，不按条数：原来固定留 8 条，可「8 条」和「多少字」是两个单位——
        // 8 条完全可能是 12 万字（两条 3 万的脚本输出 + 一页 2 万的正文），压完照样超窗口，
        // 于是每两轮压一次、每次烧一次摘要调用、每次都被上游拒。现在从尾部往回累加，
        // 攒够预算就停：几条不重要，装得下才重要。
        var tailStart = -1
        var acc = 0
        for (i in history.length() - 1 downTo 1) {
            val m = history.optJSONObject(i) ?: continue
            acc += messageChars(m)
            if (acc >= keepTailBudget) {
                tailStart = i
                break
            }
        }
        if (tailStart < 0) tailStart = 1
        // 落点压在 tool 上就往前让：劈开配对，整轮请求都会被拒
        while (tailStart > 1 && history.optJSONObject(tailStart)?.optString("role") == "tool") tailStart--
        if (tailStart < 2) return

        // 保护当前任务：切点不得落在最后一条用户消息之后。
        //
        // 切点原来只按位置算（往回数 KEEP_TAIL 条），而一个长任务通常只有一条指令、
        // 后面几十轮全是工具往返——指令早被甩在 8 条之外，一压就进了摘要。摘要里它最多
        // 挤进「- 要求」的第 6 个位置，模型读完记住的还是「目标」，于是回头接着干上一个
        // 阶段（2026-12-08 实录：让它改分页，它绕回已经做完的图表任务反复验证，最后还给
        // Heading2 加了 pageBreakBefore，跟「不强制分页」正相反）。
        //
        // 只往前挪、不往后挪：指令本来就在尾巴里（lastUser >= tailStart）时不动。
        // lastUser 是 0/1 时也不动——0 是首条指令（目标槽已记）、1 是刚压完指令顶在
        // 摘要后面，这两种情况挪切点等于不压，交给账本的「- 待办」兜。
        val lastUser = lastUserIndex()
        if (lastUser in 2 until tailStart) tailStart = lastUser

        // 切点被挪到很靠前时，待压区间可能只剩开头两三条：这时候叫模型写摘要纯属浪费一次
        // 调用（还容易被它写跑偏）。规则摘要连调用都没有，两三条消息写出来一样准。
        val summary = if (tailStart < MIN_MODEL_SUMMARY_SPAN) brief(0, tailStart)
        else summarizeWithModel(0, tailStart) ?: brief(0, tailStart)
        val kept = history.length() - tailStart
        // compact 标记：让下一轮压缩能认出「这条是摘要不是用户说的话」，
        // 解包继承它的目标，而不是把它当新目标再包一层（套娃 bug 的来源）。
        // 字符串前缀匹配是给旧会话兜底的，双保险。
        val out = JSONArray().put(
            JSONObject().put("role", "user").put("content", summary).put("compact", true)
        )
        for (i in tailStart until history.length()) out.put(history.get(i))
        history = out
        compactions++
        listener.onCompact(tailStart, kept)
    }

    // ---- L0：老工具结果占位 ----

    /**
     * 从第几条消息起工具结果保留全文。
     *
     * 返回值的语义看调用方：`i < l0From` 才占位，所以 **0 = 全都留全文**（体积没到门槛），
     * **`history.length()` = 全都占位**（工具结果不足几条，没有「较老」的那几条可占）。
     * 只占位**较老**的那几条：最新几轮是模型正在接着干的事，收掉正文它会立刻重读一遍，
     * 白烧一次调用；再往前的结果它已经消化过，留个「读过什么、多长」就够。
     *
     * 注意别把这两个返回值写反：门槛以下是「不该动」，不是「全都算老」。曾经写反过一次，
     * 阈值低（2.4 万）时被用例里 3 万字的体积遮住，阈值翻倍后立刻现形——一条 3 万字的历史
     * 会把最新那条 5000 字的读屏结果也换成占位，模型正拿着它干活。
     */
    private fun l0FullFrom(): Int {
        if (historyChars(history) < l0Trigger) return 0
        var seen = 0
        for (i in history.length() - 1 downTo 0) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") != "tool") continue
            seen++
            if (seen == L0_KEEP_TOOL_FULL) return i
        }
        return 0
    }

    /** 工具结果是不是失败：和 [briefResult]、死路账本同一口径（JSON 里 ok=false）。 */
    private fun isFailedTool(m: JSONObject): Boolean {
        val o = runCatching { JSONObject(m.optString("content")) }.getOrNull() ?: return false
        return !o.optBoolean("ok", true)
    }

    /** 拷一份工具消息，把正文压成占位；原消息留在 history 里不动。 */
    private fun shrinkToolCopy(m: JSONObject): JSONObject {
        val copy = JSONObject(m.toString())
        val raw = m.optString("content")
        val o = runCatching { JSONObject(raw) }.getOrNull()
        copy.put(
            "content",
            if (o == null) {
                // TOOL_LOST / SKIPPED 这类纯文本：本来就是一句话，按字截即可
                if (raw.length <= L0_FIELD_CHARS) raw
                else raw.take(L0_FIELD_CHARS) +
                    "\n…（原文 ${raw.length} 字，只留开头；需要细节重新调同一个工具）"
            } else {
                val shrunk = shrinkJson(o, L0_FIELD_CHARS) as JSONObject
                shrunk.put(
                    "_omitted",
                    "原文 ${raw.length} 字，这里只保留开头与元信息（长列表也只留前几项）。" +
                        "需要细节就重新调用同一个工具，别凭占位内容猜。",
                )
                shrunk.toString()
            },
        )
        return copy
    }

    /**
     * 递归把 JSON 里的长字符串截短、长数组截项，结构本身不动。
     *
     * 不整条换成纯文本是有意的：`ok` / `code` / `path` / `url` 这些元信息是模型判断
     * 「成没成、动的是哪个文件」的依据，比正文重要得多。整条替换等于把这些一起丢了。
     */
    private fun shrinkJson(v: Any?, budget: Int): Any? = when (v) {
        is JSONObject -> {
            val o = JSONObject()
            for (k in v.keys()) o.put(k, shrinkJson(v.opt(k), budget))
            o
        }
        is JSONArray -> {
            val a = JSONArray()
            for (i in 0 until minOf(v.length(), L0_ARRAY_KEEP)) a.put(shrinkJson(v.opt(i), budget))
            a
        }
        is String -> if (v.length > budget) v.take(budget) + "…（原文 ${v.length} 字）" else v
        else -> v
    }

    /**
     * 真正发给模型的体积（估算）：L0 占位之后的大小。
     *
     * [historyChars] 算的是本体，而本体永远那么大——拿它当压缩阈值，就会出现
     * 「明明已经占位瘦身了，还是每轮都压」，把好不容易留下的信息又压没一遍。
     * 判断要不要压缩，得看**实际发出去多少**。
     */
    private fun sentChars(): Int {
        val raw = historyChars(history)
        if (raw < l0Trigger) return raw
        val from = l0FullFrom()
        var saved = 0
        for (i in 0 until from) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") != "tool") continue
            if (isFailedTool(m)) continue
            val n = m.optString("content").length
            if (n > L0_MIN_SHRINK) saved += n - L0_EST_CHARS
        }
        return (raw - saved).coerceAtLeast(0)
    }

    /**
     * L2：上下文已经真的超了模型窗口，砍到能发下去的最小状态。
     *
     * 和 [maybeCompact] 的分工：那边是**预防**，每轮看总字数、到阈值才动手，还会叫模型
     * 写一段叙事摘要；这边是**救火**，等到上游已经拒收才触发，一分钱都不想多花——
     * 此刻界面上停着「正在重试」，用户的感受是卡住了，不是「它在认真整理上下文」。
     *
     * 留下的只有两样：
     *  1. 已有的摘要。它是前面所有轮的浓缩，丢了等于让模型从零重来，比丢任何细节都贵。
     *  2. 末尾一段完整轮次。起点必须是非 tool 消息——劈开 assistant(tool_calls) 和它的
     *     tool 结果，服务端会整轮拒收，那这次强制裁剪就完全白做。
     */
    private fun forceTrim() {
        val head = ArrayList<JSONObject>()
        for (i in 0 until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            if (isSummary(m)) head.add(m)
        }
        // 末尾起点：先按条数取，再往前让到最近的非 tool 消息
        var start = (history.length() - FORCE_TRIM_TAIL).coerceAtLeast(1)
        while (start > 1 && history.optJSONObject(start)?.optString("role") == "tool") start--

        val out = JSONArray()
        if (head.isEmpty()) {
            // 一次摘要都没有（第一次压缩就被拒）：首条用户指令是唯一的目标来源，必须留
            history.optJSONObject(0)?.let { if (it.optString("role") == "user") out.put(it) }
        } else {
            head.forEach { out.put(it) }
        }
        for (i in start until history.length()) history.optJSONObject(i)?.let { out.put(it) }
        history = out

        // 砍完还超，说明留住的那几条里有一条本身就是巨无霸（三万字的脚本输出、整页正文）。
        // 这时只能对它动刀。保留头部是因为工具的失败信息（ok:false / code / error）总在
        // 最前面，后半段才是正文；截了必须明说，否则模型会以为自己看到了全文。
        if (sentChars() > compactAt) hardCapWorstTool()
    }

    /**
     * 把最长的那条工具结果硬截断。只在 [forceTrim] 之后仍然超阈值时调用——
     * 这是最后一道闸，前面更温和的手段（摘要、占位、砍尾部）都已经试过了。
     */
    private fun hardCapWorstTool() {
        var worst = -1
        var worstLen = 0
        for (i in 0 until history.length()) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") != "tool") continue
            val c = m.optString("content")
            if (c.length > worstLen) {
                worstLen = c.length
                worst = i
            }
        }
        if (worst < 0 || worstLen <= FORCE_TRIM_TOOL_CHARS) return
        val m = history.optJSONObject(worst) ?: return
        m.put(
            "content",
            m.optString("content").take(FORCE_TRIM_TOOL_CHARS) +
                "\n…（原输出 $worstLen 字，为放进上下文窗口已截断。" +
                "需要细节就重新调用同一个工具，别凭截断后的内容猜。）",
        )
    }

    /**
     * 最后一跳真用户消息的下标；没有返回 -1。
     *
     * 两个都不算：**摘要**（那是上一轮压缩的产物，不是用户新说的话）、
     * **引擎提醒**（「继续做」「快收工」这类替用户说的话，见 [ENGINE_NOTES]）。
     * 不排掉引擎提醒的话，收尾提醒一进来就成了「最后一条用户消息」，
     * 切点挪到它身上，真正的指令照样被压走——正好在最需要看住指令的收尾阶段失效。
     */
    private fun lastUserIndex(): Int {
        for (i in history.length() - 1 downTo 0) {
            val m = history.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            if (isSummary(m)) continue
            if (isEngineNote(briefUserText(m))) continue
            return i
        }
        return -1
    }

    /**
     * 确定性的账本提取。规则摘要和模型摘要共用这一份，保证「目标/问答/要求/堵/图」
     * 两路完全一致——这些栏位是已验证过的资产，不能交给概率调用。
     */
    private data class Ledgers(
        val goal: String,
        val asks: List<String>,
        val qanda: List<String>,
        val figs: List<String>,
        val steps: List<String>,
        val deadEnds: List<String>,
        val calls: Int,
        /** 还没定下来的选项（「1) … 2) …」）。用户之后说「第二条」指的就是这里。 */
        val pending: List<String> = emptyList(),
        /**
         * 用户最新的一条指令、还没做完。压缩后只剩这一行钉在摘要里，模型一眼看到
         * 现在该干嘛——目标行说的是「做什么项目」，这一行说的是「眼下这一步」。
         */
        val pendingTask: String = "",
    )

    private fun collectLedgers(from: Int, to: Int): Ledgers {
        val goal = StringBuilder()
        // 用户中途补的要求（「顺便给下载地址」「整理成 md」）一条都不能丢——
        // 只留第一条当目标的话，模型压完就「忘了」这些要求，用户只能一步步再提示。
        val asks = ArrayList<String>()
        // 问答账本：纯提问和它的回答成对活下来（「MCP 是什么 → 工具协议，接外部服务用」）。
        // 没有这栏的后果是真翻过的：问答压几轮后答案磨没了、问题却全须全尾躺在摘要里，
        // 被结尾话术框成待办，模型把已答的当未答重新答一遍。判定和记账是两条腿：
        // 「问」不进要求区（别被当待办），回答要点跟在问后面（别被过程截断磨掉）。
        val qanda = ArrayList<String>()
        // 用户发来的图片的图说。图片本身活不到摘要里（base64 太大、落盘就剥），
        // 这份文字是它唯一的替身——丢了图里的题目就等于丢了任务。
        val figs = ArrayList<String>()
        val steps = ArrayList<String>()
        // 已试过且不通的路（工具失败的结果）。「过程」从尾部取、越早的越先被挤掉，
        // 不单独记账的话，压完一轮模型就忘了哪条路撞过墙，转头原样再撞一次。
        val deadEnds = ArrayList<String>()
        // 待定选项：助手给出的「1) 2)」方案列表只活在正文里，压一次就没了——
        // 用户之后说「第二条你可以做吗」，模型只能猜（2026-12-06 真翻过）。
        // 只保留最新一份：模型重新给了列表，旧的就被取代；用户明确选了某条就清空。
        var pendingOptions: List<String>? = null
        // 用户最新的一条指令。跟待选同样的命运：只活在正文里，压一次就没了——
        // 而「要求」区有 6 条上限、还要跟历史的补充要求抢位，最新那句话反而排不上。
        var pendingTask: String? = null
        // tool_call_id → 「工具名(参数摘要)」。失败的路要写全「路 + 失败现象」，
        // 光有报错没有路，模型根本不知道哪条别再走。
        val callRoads = HashMap<String, String>()
        var calls = 0
        // 正在配对的提问和它后面最近的一条回答（答案取最后一条——结论在末尾，
        // 中途那些「我先搜一下」的过程话不配对）。
        var pendingQ: String? = null
        var pendingA = ""
        // 目标槽是否已被第一条用户消息占用（摘要消息不算——那是继承不是新话）
        var sawFirstUser = false

        fun closePending() {
            val q = pendingQ ?: return
            // answered/pending 状态位：没等到回答的问题标「（待回答）」，结尾话术按此分流。
            // 不标的话结尾那句「问里的都已回答过」会把待答的也框成已答，用户的提问石沉大海。
            qanda.add(if (pendingA.isBlank()) "$q（待回答）" else "$q → 答：$pendingA")
            pendingQ = null
            pendingA = ""
        }

        for (i in from until to) {
            val m = history.optJSONObject(i) ?: continue
            val role = m.optString("role")
            // 引擎自己塞进历史的 user 消息（收尾提醒 / 续跑 / 截断重写）不是用户说的话：
            // 既不算目标、要求和待办，也不打断问答配对——它是旁白，不是这一轮的新指令。
            // 不排掉的话「- 待办」会被「（引擎提醒：快收工）」顶掉，摘要直接教模型收摊。
            if (role == "user" && isEngineNote(briefUserText(m))) continue
            when (role) {
                "user" -> {
                    closePending()
                    // 带图消息的 content 是 JSON 数组（text + base64 图片），optString 会把
                    // 整段 base64 原样掏出来——截断后就是用户看到的「乱码」。只取文字部分。
                    // 图说段单独摘出来：它属于「任务是什么」的一部分，不能混进目标行被截断。
                    val (t, fromMsg) = splitImageNotes(briefUserText(m))
                    figs.addAll(fromMsg)
                    if (isSummary(m)) {
                        // 上一份摘要：解包继承它的目标与要求，过程行并入步骤——绝不是把它当
                        // 新目标再包一层。否则压第二次就出现「目标：[早期步骤摘要…目标：[早期
                        // 步骤摘要…]]」的套娃，原始任务越埋越深，几轮之后模型连自己要干啥都不知道。
                        if (goal.isEmpty()) goal.append(summaryGoal(t))
                        for (line in t.lines()) {
                            val s = line.trim()
                            if (s.startsWith("·") && s.length > 1) {
                                steps.add(s.substring(1).trim().take(120))
                            }
                        }
                        // 摘要里的「要求」段也继承（上一轮压过的 asks 不能丢）
                        for (line in t.lines()) {
                            val s = line.trim()
                            if (s.startsWith("- 要求：") && s.length > 5) asks.add(s.removePrefix("- 要求："))
                        }
                        // 图也继承：图说是「任务是什么」的一部分，压第二次丢了它，
                        // 模型就只剩半句目标，又开始瞎猜。
                        for (line in t.lines()) {
                            val s = line.trim()
                            if (s.startsWith("- 图：") && s.length > 4) figs.add(s.removePrefix("- 图："))
                        }
                        // 不通的路也继承：多级压缩时这一栏断了，撞墙史就清零了。
                        for (line in t.lines()) {
                            val s = line.trim()
                            if (s.startsWith("- 堵：") && s.length > 3) deadEnds.add(s.removePrefix("- 堵："))
                        }
                        // 问答账本也继承：整行（含答）原样搬——再截一次答案就又磨掉一层。
                        // 但不一股脑入账：问句部分重新过一遍 looksLikeQuestion——
                        // 判定放宽后旧摘要里可能有误判进来的陈述句，退回「要求」区，
                        // 别让它占着「问」的名额把结尾话术带偏。
                        for (line in t.lines()) {
                            val s = line.trim()
                            if (!s.startsWith("- 问：") || s.length <= 4) continue
                            val item = s.removePrefix("- 问：")
                            val qPart = item.substringBefore(" → 答：").substringBefore("（待回答）")
                            if (looksLikeQuestion(qPart)) qanda.add(item) else asks.add(qPart.take(160))
                        }
                        // 待定选项块也继承：多级压缩时这一栏断了，「第二条」又变成猜。
                        // 写时已经验过，继承不再重跑判定；不足两项的残块丢弃（那多半是
                        // 上一次写到一半被截断，留着只会误导）。
                        val carried = pendingBlock(t)
                        if (carried.size >= 2) pendingOptions = carried
                        // 待办也继承：多级压缩时这一栏一断，当前任务又得靠模型从过程里猜。
                        // 写的时候已经验过，继承不再重跑判定；空行丢弃。
                        pendingTaskLine(t)?.let { pendingTask = it }
                    } else if (t.isNotBlank()) {
                        // 用户明确选了某条（「选第二条」「就用方案 2」）：账本清空——
                        // 选项已经落地，留着只会让模型以为还在等它决定。不另写「已选」
                        // 行：选了什么在尾部消息里本身就有，摘要不必再抄一遍。
                        if (isSelection(t)) pendingOptions = null
                        // 目标槽只给第一条用户消息。问答对话里第一问走了「问」账本后
                        // goal 一直空着，不挡的话中途的祈使句会顶进目标，跑错框架。
                        // 多级压缩时 goal 已由上一份摘要继承，这里也不能再追加——否则
                        // 「写商业计划书」会被新指令越接越长，拼成一句谁也不是的话。
                        val firstUser = !sawFirstUser
                        sawFirstUser = true
                        if (looksLikeQuestion(t)) {
                            // 纯提问进问答账本：问答不是待办，不替换待办、不进「要求」区
                            pendingQ = t.replace('\n', ' ').take(160)
                        } else if (looksLikeDone(t)) {
                            // 用户说做完了：待办清空。问句走不到这一支（「好了吗？」是问，不是确认）。
                            pendingTask = null
                        } else {
                            // 最新一句话就是当前任务：顶掉旧待办。上一条没做完也让位——
                            // 用户换了话题，摘要里还钉着旧任务只会把它拽回去。
                            pendingTask = t.replace('\n', ' ').take(160)
                            if (firstUser && goal.isEmpty()) goal.append(t.take(240))
                            else asks.add(t.replace('\n', ' ').take(160))
                        }
                    }
                }
                "assistant" -> {
                    val tc = m.optJSONArray("tool_calls")
                    if (tc != null) for (j in 0 until tc.length()) {
                        val o = tc.optJSONObject(j) ?: continue
                        val f = o.optJSONObject("function") ?: continue
                        val args = f.optString("arguments")
                        callRoads[o.optString("id")] =
                            f.optString("name") + "(" + (if (args.length > 60) args.take(60) + "…" else args) + ")"
                    }
                    val t = m.optString("content")
                    if (t.isNotBlank() && t != "null") {
                        steps.add(t.replace('\n', ' ').take(120))
                        // 有提问在等配对：答案取该问之后最近的一条 assistant 文字。
                        // 会话里结论总在最后一条——「我先搜一下」之类的过程话会被下一条覆盖。
                        if (pendingQ != null) pendingA = t.replace('\n', ' ').take(120)
                        // 给选项时用原文判定（编号在行首，压成一行就认不出了）；命中即覆盖旧列表
                        looksLikeOptions(t)?.let { pendingOptions = it }
                    }
                }
                "tool" -> {
                    calls++
                    val line = briefResult(m.optString("content"))
                    if (line.startsWith("失败：")) {
                        val road = callRoads[m.optString("tool_call_id")]
                        deadEnds.add(if (road.isNullOrEmpty()) line.removePrefix("失败：") else "$road：${line.removePrefix("失败：")}")
                    } else steps.add(line)
                }
            }
        }

        closePending()

        return Ledgers(
            goal = goal.toString(),
            asks = asks,
            qanda = qanda,
            figs = figs,
            steps = steps,
            deadEnds = deadEnds,
            calls = calls,
            pending = pendingOptions ?: emptyList(),
            pendingTask = pendingTask ?: "",
        )
    }

    /** 规则摘要：账本 + 从尾部取的过程。模型摘要失败时的回落路径。 */
    private fun brief(from: Int, to: Int): String = renderBrief(collectLedgers(from, to), to - from)

    /**
     * 摘要输出布局（旧 brief() 的逐栏顺序）：账本由代码拼，模型只填「过程 / 进行到」。
     *
     * 「进行到」同时作为最后一条 `· ` 过程行落盘——旧摘要的继承只认 `·` 行，
     * 不这么做的话，模型写的断点在下一轮压缩时会被规则路径重算，直接蒸发。
     */
    private fun renderBrief(
        l: Ledgers,
        covered: Int,
        modelSteps: List<String>? = null,
        modelProgress: String? = null,
    ): String {
        val progress = modelProgress?.takeIf { it.isNotBlank() }?.take(120)
            ?: (modelSteps ?: l.steps).lastOrNull()
        val narrative: MutableList<String> =
            modelSteps?.let { ArrayList(it) } ?: l.steps.toMutableList()
        // 断点作为最后一条 `·` 行落盘（剥掉「进行到：」前缀，省得下一轮继承两次）。
        val tailStep = progress?.removePrefix(PROGRESS_HEAD)?.trim()
        if (tailStep != null && tailStep.isNotEmpty() &&
            (narrative.isEmpty() || narrative.last() != tailStep)
        ) narrative.add(tailStep)

        val body = StringBuilder()
        body.append("[早期步骤摘要｜已压缩 ").append(covered).append(" 条消息、")
            .append(l.calls).append(" 次工具调用]\n")
        if (l.goal.isNotEmpty()) body.append("目标：").append(l.goal).append('\n')
        if (progress != null) body.append("进行到：").append(progress).append('\n')
        // 当前任务紧跟断点：读摘要的第一眼就是「现在该干嘛」。目标行说的是做什么项目，
        // 做完一个阶段后它会把模型拽回开头，这一行是唯一的对冲。
        if (l.pendingTask.isNotEmpty()) {
            body.append("- 待办（当前任务）：").append(l.pendingTask).append('\n')
        }
        // 图里的内容排在目标后面、要求前面：它是任务本身的一部分，不是用户后来补的附加条件。
        for (f in l.figs.distinct().takeLast(MAX_BRIEF_FIGS)) body.append("- 图：").append(f).append('\n')
        // 问答账本：排在图之后、要求之前。整行是「问 → 答」，模型读到就知道这些答过了。
        for (q in l.qanda.distinct().takeLast(MAX_BRIEF_QA)) body.append("- 问：").append(q).append('\n')
        // 待定选项排在问答之后、要求之前：模型读账本时先看到问过什么，再看到还没定的
        // 选项，最后才是待办——正好贴合用户说「第几条」时的阅读路径。编号由代码重排
        // （1) 2) …），模型摘要写没写编号都不影响。
        // 这里**不能**去重：编号就是用户嘴里的「第几条」，去重会让后面的项整体前移，
        // 指代跟着错位。重复的选项本来就该照原样出现两次（模型真这么写，就让它看着重复）。
        val pending = l.pending.take(MAX_PENDING_OPTIONS)
        if (pending.size >= 2) {
            body.append("- 待选（尚未选定）：\n")
            for ((i, o) in pending.withIndex()) {
                body.append("  ").append(i + 1).append(") ").append(o).append('\n')
            }
        }
        // 当前任务已经在「- 待办」里钉着了，这里不再重复一遍——省下的名额留给更早的补充要求
        // （要求区只有 6 条，最新一条本来就最容易活下来）。
        for (a in l.asks.distinct().filter { it != l.pendingTask }.takeLast(6)) {
            body.append("- 要求：").append(a).append('\n')
        }
        for (d in l.deadEnds.distinct().takeLast(4)) body.append("- 堵：").append(d.take(90)).append('\n')
        if (narrative.isNotEmpty()) {
            body.append("过程：\n")
            // 成果步骤优先留下：链接、产物路径是任务本身的交付物。
            // 1.7.68 真机事故就是这么来的——40 条压成摘要后 URL 全没了，模型推荐了 10 个
            // 模块却没带一条地址，用户追问「我不是要下载地址吗」它又重抓三轮。
            // 根因在 takeLast：工具往返一多，最早那条（往往正是成果）第一个被丢掉。
            val withResult = narrative.filter { it.contains("://") || it.startsWith("成功（文件") }
            val others = narrative.filter { it !in withResult }
            val queue = withResult + others.takeLast(
                (MAX_BRIEF_STEPS - withResult.size).coerceAtLeast(0)
            )
            val picked = ArrayList<String>()
            var used = 0
            // 越靠近现在的步骤越重要：超长度就丢掉最早的
            for (s in queue) {
                if (used > MAX_BRIEF_CHARS) break
                picked.add(s)
                used += s.length
            }
            // 断点必须活着：前面的长条目把字数预算吃光时，也要把最后一条换成进行到。
            if (tailStep != null && picked.isNotEmpty() && picked.last() != tailStep) {
                picked[picked.lastIndex] = tailStep
            }
            for (s in picked) body.append("· ").append(s).append('\n')
        }
        body.append(SUMMARY_ENDING)
        return body.toString()
    }

    /**
     * 先试模型写叙事；失败、截断、空卷一律 null，调用方回落 brief()。
     * 这次调用不写历史、不挂 _think、不带工具、不占本轮展示的 token——只为压缩。
     */
    private fun summarizeWithModel(from: Int, to: Int): String? {
        val ledgers = collectLedgers(from, to)
        val prompt = SUMMARY_PROMPT
            .replace("{N}", (to - from).toString())
            .replace("{M}", ledgers.calls.toString())
        val one = JSONArray().put(
            JSONObject().put("role", "user").put("content", prompt + "\n\n" + renderForSummary(from, to))
        )
        return try {
            val turn = client.stream(
                one, null,
                maxTokens = SUMMARY_MAX_TOKENS,
                isCancelled = { stopped() },
            )
            if (turn.finishReason == "length" || turn.cut || turn.unmarked || turn.toolCalls.isNotEmpty()) return null
            val text = turn.content.trim()
            if (text.length !in 200..2000) return null
            val (steps, progress) = parseModelSummary(text)
            if (steps.isEmpty() && progress == null) return null
            debugLog("模型摘要成功：输入 ${turn.inputChars} 字，缓存命中 ${turn.cacheHitTokens} token")
            renderBrief(ledgers, to - from, steps, progress)
        } catch (e: Exception) {
            debugLog("模型摘要失败，回落规则摘要：${e.message}")
            null
        }
    }

    /** 模型输出逐条规范成 brief() 认得的 `·` 行；「进行到」单独抽出来，下一轮还要靠它续命。 */
    private fun parseModelSummary(text: String): Pair<List<String>, String?> {
        val steps = ArrayList<String>()
        var progress: String? = null
        for (raw in text.lines()) {
            val line = BULLET_PREFIX.replace(raw.trim(), "").trim()
            if (line.isEmpty()) continue
            // 「进行到：」前面挂不挂编号都认，但编号本身留在步骤里——它是「第二条」的锚点。
            val bare = NUM_PREFIX.replace(line, "").trim()
            if (bare.startsWith(PROGRESS_HEAD)) {
                bare.removePrefix(PROGRESS_HEAD).trim().takeIf { it.isNotEmpty() }?.let { progress = it.take(120) }
            } else steps.add(line.take(120))
        }
        return steps to progress
    }

    /** 压缩区间渲成带角色前缀的纯文本：复用现有 helper，不发 base64、不发明新截断。 */
    private fun renderForSummary(from: Int, to: Int): String {
        val sb = StringBuilder()
        for (i in from until to) {
            val m = history.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "user" -> {
                    val (plain, notes) = splitImageNotes(briefUserText(m))
                    // 引擎提醒别渲成「用户：」——模型会把它当用户新交代的活（「快收工」
                    // 直接变成结论），真指令反被盖过去。它们是旁白，压缩时不带。
                    if (!isEngineNote(plain)) {
                        val prefix = if (isSummary(m)) {
                            "上一份摘要（目标/要求/问答由程序保留，不要重复；只合并过程与断点）"
                        } else "用户"
                        var line = plain.replace('\n', ' ').trim()
                        if (notes.isNotEmpty()) line = (line + " " + notes.joinToString(" ")).trim()
                        if (line.isNotEmpty()) sb.append(prefix).append("：").append(line).append('\n')
                    }
                }
                "assistant" -> {
                    val body = m.optString("content").trim()
                    if (body.isNotEmpty() && body != "null") {
                        sb.append("助手：").append(body.replace('\n', ' ')).append('\n')
                    }
                    val tc = m.optJSONArray("tool_calls")
                    if (tc != null) for (j in 0 until tc.length()) {
                        val o = tc.optJSONObject(j) ?: continue
                        val f = o.optJSONObject("function") ?: continue
                        val args = f.optString("arguments")
                        sb.append("助手调用工具：").append(f.optString("name")).append('(')
                            .append(if (args.length > 60) args.take(60) + "…" else args).append(")\n")
                    }
                }
                "tool" -> {
                    val line = briefResult(m.optString("content"))
                    if (line.isNotEmpty()) sb.append("工具结果：").append(line).append('\n')
                }
            }
        }
        return sb.toString()
    }

    private fun briefResult(raw: String): String {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return raw.replace('\n', ' ').take(90)
        if (!o.optBoolean("ok", true)) {
            return "失败：" + o.optString("error").ifEmpty { o.optString("code") }.take(70)
        }
        // url / path 是任务成果本身（用户要的就是地址、文件），绝不能被 90 字截断挤掉——
        // 之前 release 链接全被压没了，模型只能凭记忆写「去找 releases 页」。
        val where = when {
            o.optString("url").isNotEmpty() -> o.optString("url").take(200)
            o.optString("path").isNotEmpty() -> "文件 " + o.optString("path").take(120)
            else -> ""
        }
        val head = if (where.isNotEmpty()) "成功（$where）：" else "成功："
        for (key in listOf("content", "entries", "results", "output")) {
            val v = o.optString(key)
            if (v.isNotEmpty()) return head + v.replace('\n', ' ').take(90)
        }
        return head.take(140)
    }

    /** 这条 user 消息是压缩摘要而不是用户说的话？compact 标记优先，前缀匹配兜底旧会话。 */
    private fun isSummary(m: JSONObject): Boolean = isSummaryMessage(m)

    /**
     * 收到图，先存原图，再决定要不要描述（2026-11-24 改版）。
     *
     * 旧流程（attachImageNote）的两个毛病：描述是一次专门的视觉调用，同步堵在
     * 任务前面——用户等一整轮、烧一整轮 token，什么都没得到；而落盘的只有描述
     * 文字，原图 base64 在落盘前就被 [stripImages] 剥掉了。要模型改图、加字、
     * 裁剪时它手里根本没有原图，只能拿描述重画一张「长得像的」。
     *
     * 新流程：
     *  - **原图落盘**：base64 当场解出来写进工作台 images/，本地写盘不调模型；
     *  - **消息只挂索引**：原图路径 + 索引文件路径，很短，压缩截不断；
     *  - **描述按需分流**（[describeNeeded] 纯规则，不调模型）：用户没说什么 /
     *    在问图里内容 → 后台慢慢描述；说了要对图做什么 / 话里已经点名了图 →
     *    跳过——本轮模型看得见原图，索引用不着替它复述。
     *  - 描述在守护线程里跑，跑完写索引 md。它不碰 history（主循环在另一条
     *    线程上读写，JSONArray 不是线程安全的），只写磁盘文件——进程被杀最多
     *    丢一份便签，主线任务不受影响。
     */
    private fun receiveImages(index: Int, urls: List<String>, userText: String) {
        // ---- 原图落盘：data URL 解码 → 工作台 images/。写不进去只是少了资产，不拦任务
        val paths = ArrayList<String>()
        for ((i, u) in urls.withIndex()) {
            val bytes = runCatching {
                java.util.Base64.getDecoder()
                    .decode(u.substringAfter("base64,", "").trim())
            }.getOrNull() ?: continue
            val name = "img-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date()) + (if (urls.size > 1) "-${i + 1}" else "") +
                guessImageExt(u)
            saveBinary?.invoke(name, bytes)?.let { paths.add(it) }
        }
        val mdName = "img-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date()) + ".md"

        // ---- 分流：要不要花钱描述（纯规则，见 [describeNeeded]）
        val wantDescribe = describeNeeded(userText)
        // 索引 md：第一组原图路径（压缩后模型靠它 image_view），接着用户原话（引用锚点）。
        // 多张时编号（「原图 1：…」），跟描述里的「第1张」对上号——
        // 五张图的描述混成一团、分不清哪段说的是哪张，编号就白写了。
        // 就算这轮决定不描述，索引也照写——召回路径不能断。
        fun pathLabel(k: Int): String =
            if (paths.size > 1) "原图 ${k + 1}：" else "原图："
        val head = buildString {
            for ((k, p) in paths.withIndex()) append(pathLabel(k)).append(p).append('\n')
            append("用户原话：").append(userText.trim().take(200).ifBlank { "（没说话）" }).append('\n')
        }
        // 写盘放后台线程里做也行，但索引行是主线立刻要挂进消息的——同步写，几十毫秒。
        // 不支持视觉的通道连这一次描述都不发：那是同一张图再撞一次 400，然后被吞成空串。
        if (wantDescribe && seesImages) {
            saveNote?.invoke(mdName, head)
            // 描述放后台：不堵任务，不碰 history。失败/被杀都只丢便签。
            val sink = saveNote
            val client = this.client
            Thread {
                val note = describeImages(urls)
                if (!note.isBlank()) {
                    // 第一行就是原图路径（压缩摘要截断时路径保得住），后面跟描述全文
                    sink?.invoke(mdName, head + "\n【画面描述】\n" + note)
                }
            }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        } else {
            saveNote?.invoke(mdName, head)
        }

        // ---- 消息只挂索引：很短，压缩怎么截都保得住
        val parts = history.optJSONObject(index)?.optJSONArray("content") ?: return
        val line = buildString {
            append("\n\n").append(IMG_ATTACH_HEAD).append('\n')
            for ((k, p) in paths.withIndex()) append(pathLabel(k)).append(p).append('\n')
            append("索引 images/").append(mdName).append('\n')
            if (wantDescribe && seesImages) {
                append("画面描述生成中，完整版稍后写进索引文件；需要像素级细节（改图/裁剪/取色）时用 image_view 打开原图")
            } else if (!seesImages) {
                append("当前模型不支持视觉输入，看不到这张图：图已存成上面的原图路径。")
                append("不要猜画面内容，也不要重复调 image_view；需要看图请让用户切回 WorkBuddy 通道")
            } else {
                append("（没生成文字描述：你的话已经说明了对这张图要做什么。需要看细节时用 image_view 打开原图）")
            }
        }
        parts.put(JSONObject().put("type", "text").put("text", line))
    }

    /**
     * 要不要为这批图花一次视觉调用？纯规则判定，不调模型——
     * 判断本身再调一次模型就把省下的视觉 token 又烧回去了。
     *
     * 四档（读的是用户发图时那句话）：
     *  - 没说什么（空白、就一个「这个」「看看」）→ 描述。没有索引材料，不描述就只剩一个路径。
     *  - 在问图里的内容（「这是什么」「写了什么」「这道题怎么做」「帮我识别」）→ 描述。任务本身就是读图。
     *  - 说了要对图做什么（「把海报上的字改了」「按图里的要求做」「照着这个截一下」）→ 跳过。
     *    用户任务的模型反正要打开原图，没必要先花一轮视觉调用把图再说一遍。
     *    跳过不会断粮：原图路径在【图片附件】段里，[splitImageNotes] 认这个头，
     *    压缩摘要的「- 图：」行保得住（2026-11-24 它只认旧头时这里断过，已修）。
     *  - 话够长、且点名了图（「这张作业截图，学号后三位 002」）→ 跳过。索引就是用户原话。
     */
    private fun describeNeeded(userText: String): Boolean {
        val t = userText.trim()
        if (t.isEmpty() || t.length <= 2) return true
        // 操作意图优先：命中就跳过（「按图里的要求做」同时命中问句词「图里」，先判操作）
        val actWords = listOf(
            "改", "加上", "换成", "做成", "去掉", "删掉", "裁", "截一下", "截个",
            "按图", "按这张", "照着", "照这个", "照图", "把这张", "把图", "P一下", "抠", "水印",
        )
        if (actWords.any { t.contains(it) }) return false
        // 问图内容的词
        val askWords = listOf(
            "这是什么", "这是啥", "写的什么", "写了什么", "画的什么", "什么内容", "什么字",
            "多少分", "几道题", "怎么做", "怎么解", "帮我识别", "识别一下", "看看这", "检查",
            "对不对", "有没有错",
        )
        if (askWords.any { t.contains(it) }) return true
        // 话够长且提到图：用户自己已经把图说清了
        val imgWords = listOf("图", "照片", "截图", "这张", "那张")
        return !(t.length >= 12 && imgWords.any { t.contains(it) })
    }

    /** data URL 里认得出扩展名就带上（jpg 默认，png/webp 原样）；认不出按 jpg 存。 */
    private fun guessImageExt(dataUrl: String): String = when {
        dataUrl.contains("image/png") -> ".png"
        dataUrl.contains("image/webp") -> ".webp"
        else -> ".jpg"
    }

    /** 一次专门的「看图说话」请求：只描述，不让它完成任务，免得跑偏成第二个任务。 */
    private fun describeImages(urls: List<String>): String {
        // 不支持视觉的通道不做这次请求：同一个模型发同一张图，注定 400，
        // 上面再 catch 成空串，等于白花一次往返还什么都得不到。
        if (!seesImages) return ""
        val prompt = if (urls.size > 1) IMG_NOTE_PROMPT_MULTI.replace("{N}", urls.size.toString())
        else IMG_NOTE_PROMPT
        val parts = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        for (u in urls) {
            parts.put(
                JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", u))
            )
        }
        return try {
            val one = JSONArray().put(JSONObject().put("role", "user").put("content", parts))
            client.stream(one, null, isCancelled = { stopped() }).content.trim()
                // 多张给双倍篇幅：五张挤 2000 字，每张摊 400 字什么都留不下
                .take(if (urls.size > 1) IMG_NOTE_MAX * 2 else IMG_NOTE_MAX)
        } catch (e: Exception) {
            "" // 读不了就算了，别把整个任务带崩
        }
    }

    /**
     * 从 user 文本里拆出图说段：返回（剩下的正文, 图说列表）。
     * 摘要要单独列它们——图说动辄几百字，混进「目标」行会把任务本身挤掉。
     *
     * 两个头都认：旧流程的【图片内容】（模型写的图说）和新流程的【图片附件】
     * （原图路径 + 索引）。只认旧头是 2026-11-24 真踩过的坑——新流程的消息
     * 永远产生不了「- 图：」行，压缩一次用户的原图路径就从摘要里蒸发，
     * 模型连 image_view 都没得调（评审 2026-11-24 复核实锤）。
     *
     * 【图片附件】段只摘「原图/索引」行进摘要，括号里的使用说明（「需要像素级
     * 细节时用 image_view…」）是给当轮模型看的，不值得占摘要的 400 字。
     */
    private fun splitImageNotes(text: String): Pair<String, List<String>> {
        if (!text.contains(IMG_NOTE_HEAD) && !text.contains(IMG_ATTACH_HEAD)) return text to emptyList()
        val figs = ArrayList<String>()
        val plain = StringBuilder()
        var rest = text
        while (true) {
            val iN = rest.indexOf(IMG_NOTE_HEAD)
            val iA = rest.indexOf(IMG_ATTACH_HEAD)
            val i = listOf(iN, iA).filter { it >= 0 }.minOrNull() ?: break
            plain.append(rest.substring(0, i))
            val head = if (i == iN) IMG_NOTE_HEAD else IMG_ATTACH_HEAD
            val body = rest.substring(i + head.length)
            val jN = body.indexOf(IMG_NOTE_HEAD)
            val jA = body.indexOf(IMG_ATTACH_HEAD)
            val next = listOf(jN, jA).filter { it >= 0 }.minOrNull()
            val seg = (if (next == null) body else body.substring(0, next)).trim()
            if (seg.isNotEmpty()) {
                val kept = if (head == IMG_ATTACH_HEAD) {
                    seg.lines().filter { it.trim().startsWith("原图") || it.trim().startsWith("索引") }
                        .joinToString("；").ifEmpty { seg }
                } else seg
                figs.add(kept.replace('\n', ' ').take(IMG_NOTE_KEEP))
            }
            if (next == null) break
            rest = body.substring(next)
        }
        return plain.toString() to figs
    }

    /**
     * 旧图降级：剥掉 image_url，但**保留消息自己的文字**。
     *
     * 之前整条消息换成一行占位——工具截图的载体只带一句图说，丢了无所谓；
     * 但用户「图 + 一句话」的消息（userContent 把 image_url 和正文放进同一个 content）
     * 被整条换掉后，用户的要求跟着图一起蒸发：模型只要调过一次带图工具
     * （image_view 预览、新截图），原始请求就从上下文里消失，对着占位句发懵——
     * 2026-11-24 真机实录（作业题 +「直接给我代码」，调完 image_view 后模型
     * 反复找「用户到底要我干什么」）。
     */
    private fun droppedImageText(m: JSONObject): String {
        val kept = StringBuilder()
        val parts = m.optJSONArray("content")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optString("type") != "text") continue
                val t = p.optString("text").trim()
                if (t.isEmpty()) continue
                if (kept.isNotEmpty()) kept.append('\n')
                kept.append(t)
            }
        }
        val note = imageNoteOf(m)
        if (note.isNotEmpty()) {
            if (kept.isNotEmpty()) kept.append('\n')
            kept.append(IMG_NOTE_HEAD).append(note)
        }
        // 纯图载体（工具截图）没有文字，只剩占位；有文字的，占位垫在后面
        return if (kept.isEmpty()) DROPPED_IMAGE else kept.toString() + "\n" + DROPPED_IMAGE
    }

    /** 一条消息里带着的图说（没有就空串）。 */
    private fun imageNoteOf(m: JSONObject): String {
        val parts = m.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optString("type") != "text") continue
            val t = p.optString("text")
            val at = t.indexOf(IMG_NOTE_HEAD)
            if (at < 0) continue
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(t.substring(at + IMG_NOTE_HEAD.length).trim().replace('\n', ' ').take(IMG_NOTE_KEEP))
        }
        return sb.toString()
    }


    /** 从摘要正文里抠出「目标：」那一行——多级压缩时它始终是最初的那个任务。 */
    private fun summaryGoal(text: String): String = summaryGoalOf(text)

    private class Cancelled : RuntimeException()

    companion object {
        /** 摘要头前缀。旧版本（打 compact 标记之前）生成的摘要靠它识别。 */
        const val SUMMARY_PREFIX = "[早期步骤摘要"

        /**
         * 从（可能嵌套的）摘要正文里抠出最初的任务目标。
         *
         * 旧版 bug 生成的存量摘要是套娃的：每一层压缩都往里加一行「目标：[早期步骤摘要…]」，
         * 原始目标在它们后面的行里。扫描所有「目标：」行，取最后一条不以摘要头开头的——
         * 那就是最内层的原始任务。都嵌套了（被截断、原始目标丢失）就退回第一行，让调用方兜底。
         * 界面（恢复历史）和压缩（brief）共用这一份逻辑。
         */
        fun summaryGoalOf(text: String): String {
            var innermost = ""
            var fallback = ""
            for (line in text.lines()) {
                val t = line.trim()
                if (!t.startsWith("目标：")) continue
                val g = stripGoalJunk(t.removePrefix("目标：").trim())
                if (fallback.isEmpty() && g.isNotEmpty()) fallback = g
                // 嵌套越深「目标：」行越多，最后一条干净的就是最原始的任务
                if (g.isNotEmpty() && !g.startsWith(SUMMARY_PREFIX)) innermost = g
            }
            return (if (innermost.isNotEmpty()) innermost else fallback).take(240)
        }

        /**
         * 旧版 bug 的存量摘要：带图消息的目标行里混进了 content 数组原始 JSON，
         * 截断在 base64 中间，界面显示成一屏乱码。从 JSON 痕迹处抢救出纯文字。
         */
        private fun stripGoalJunk(g: String): String {
            val idx = g.indexOf("{\"type\"")
            if (idx < 0) return g
            val head = g.substring(0, idx).removeSuffix("[").trim()
            val t = g.indexOf("\"text\":\"", idx)
            if (t >= 0) {
                val start = t + "\"text\":\"".length
                val end = g.indexOf("\"}", start)
                if (end > start) return (head + g.substring(start, end)).trim()
            }
            return head
        }

        /** 历史里的消息是不是压缩摘要（compact 标记优先，前缀兜底旧数据）。 */
        fun isSummaryMessage(m: JSONObject): Boolean =
            m.optBoolean("compact") || m.optString("content").startsWith(SUMMARY_PREFIX)

        /**
         * 界面上显示用户消息时用这份文本：图说段/附件索引段是给模型看的，气泡里不要——
         * 用户没打过这些字，几百字的描述糊在自己消息里只会显得莫名其妙。
         * 新版【图片附件】段和旧版【图片内容】段都认。
         */
        fun visibleUserText(text: String): String {
            val cut = listOf(IMG_NOTE_HEAD, IMG_ATTACH_HEAD)
                .map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()
            return (if (cut == null) text else text.substring(0, cut)).trim()
        }

        /** 旧截图降级后的占位。保留在原来的位置，维持消息序列合法。 */
        const val DROPPED_IMAGE =
            "[此处原有一张更早的图片，为节省上下文已省略——文字要求以上方原文为准；" +
            "屏幕要看就重新 phone_screenshot，用户发的图用 image_view 打开工作台 images/ 里的原图。]"

        /**
         * 一条 user 消息的 content：没图就是纯文本（省 token，也兼容不支持多模态的模型），
         * 有图就拼成 parts（text + N 个 image_url）——格式和工具截图那一处完全一致。
         * 单独抽出来是为了能在 JVM 测试里直接断言消息结构。
         */
        fun userContent(text: String, imageDataUrls: List<String>?): Any {
            if (imageDataUrls.isNullOrEmpty()) return text
            val parts = JSONArray()
                .put(JSONObject().put("type", "text").put("text", text))
            for (url in imageDataUrls) {
                parts.put(
                    JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", url))
                )
            }
            return parts
        }

        /**
         * 摘要用的 user 消息文本：字符串原样；带图消息（content 是 parts 数组）只取文字，
         * 图片换成一句占位——base64 一段就是几千「字」，既污染界面又每轮白烧 token。
         * companion 里放：[imageKeepIndexes] 靠它认「用户发的图」那条消息。
         */
        fun briefUserText(m: JSONObject): String = when (val c = m.opt("content")) {
            is String -> c
            is JSONArray -> buildString {
                for (i in 0 until c.length()) {
                    val p = c.optJSONObject(i) ?: continue
                    when (p.optString("type")) {
                        "text" -> append(p.optString("text"))
                        "image_url" -> append("[附一张图片]")
                    }
                }
            }
            else -> ""
        }

        /**
         * 一条消息里有几张图。用户一次发 5 张是全塞进同一条 user 消息（[userContent]），
         * 所以「张数」和「条数」不是一回事——降级、计账都得按条判断、按张算钱。
         */
        fun imageCount(m: JSONObject?): Int {
            val parts = m?.optJSONArray("content") ?: return 0
            var n = 0
            for (i in 0 until parts.length()) {
                if (parts.optJSONObject(i)?.optString("type") == "image_url") n++
            }
            return n
        }

        /**
         * 最后一条带图消息的下标（没有则 -1）。[buildMessages] 和 [historyChars] 共用，
         * 免得两处口径漂移：一个按「最后一张图所在的消息」保留，一个按同样口径计账。
         *
         * 注意是**按消息**：用户一次发 N 张图，这条消息里 N 张会一起保留（同一条消息
         * 要么整条发出去，要么整条降级，不能拆），N 张全算进上下文成本。
         */
        fun lastImageIndex(h: JSONArray): Int {
            var last = -1
            for (i in 0 until h.length()) {
                if (imageCount(h.optJSONObject(i)) > 0) last = i
            }
            return last
        }

        /**
         * 该保留图片的消息下标集合。[buildMessages] 与 [historyChars] 共用同一口径。
         *
         * 两条规则：
         *  - 最新一条带图消息：它是「模型此刻正在看的」，永远保留；
         *  - 最近一次**用户发**的图（带 [IMG_ATTACH_HEAD] 标记的那条 user 消息）：
         *    工具预览图、新截图出现时不把用户的原图批挤掉——「五页一起看」的任务
         *    调一次 image_view，不能就对另外四页失明。
         *
         * 取舍（2026-11-24 评审点破注释与代码不一致后改齐）：**只留最近一次用户发图批**，
         * 更早的用户图照旧降级成路径文字——路径在索引和摘要里活着，要用 image_view
         * 重开（每张一次视觉调用）。长会话里用户发图多，全留会让上下文只涨不跌；
         * 「跨很多轮还要回看多张旧图」是少数场景，按需重开比永远占着便宜。
         */
        fun imageKeepIndexes(h: JSONArray): Set<Int> {
            val keep = HashSet<Int>()
            val last = lastImageIndex(h)
            if (last >= 0) keep.add(last)
            // 最近一次用户发图批。它可能就是 last（用户图后面没再来过图），那时 last
            // 已经把它保住了，不能再往前翻出更早的一批——否则「最近一次」名存实亡。
            var latestUserBatch = -1
            for (i in h.length() - 1 downTo 0) {
                val m = h.optJSONObject(i) ?: continue
                if (imageCount(m) > 0 && m.optString("role") == "user"
                    && briefUserText(m).contains(IMG_ATTACH_HEAD)) {
                    latestUserBatch = i
                    break
                }
            }
            if (latestUserBatch >= 0 && latestUserBatch != last) keep.add(latestUserBatch)
            return keep
        }

        /**
         * 历史的「真实体积」：文本按字符数，截图按固定折算。
         *
         * 之前直接 history.toString().length 计账——一张截图的 base64 就有 15~30 万字符，
         * 而 COMPACT_AT_CHARS 只有几万，等于**截图一进历史就永远超阈值，每轮必压**。
         * 真机实录（2026-11-20 学习通/微信两个任务）：流水账里「上下文压缩」每轮一条，
         * 模型的计划每轮被压掉，表现就是反复点同一个搜索图标、反复重读同一个页面。
         * 计账必须和 buildMessages 的口径一致：[imageKeepIndexes] 里的消息按张折算
         * （[IMAGE_CHAR_COST] × 张数），其余带图消息降级成一行占位（按占位长度算）；
         * 工具调用的参数按全文算。
         */
        fun historyChars(h: JSONArray): Int {
            val keep = imageKeepIndexes(h)
            var n = 0
            for (i in 0 until h.length()) {
                val m = h.optJSONObject(i) ?: continue
                n += 40   // role / id / 结构开销的毛估
                when (val c = m.opt("content")) {
                    is String -> n += c.length
                    is JSONArray -> {
                        var imgN = 0
                        for (j in 0 until c.length()) {
                            val p = c.optJSONObject(j) ?: continue
                            if (p.optString("type") == "image_url") imgN++
                            else n += p.optString("text").length
                        }
                        n += when {
                            imgN == 0 -> 0
                            // 整条发出去时 N 张图每张都要钱：5 张按 1 张记会低估 1.2 万字，
                            // 压缩就会拖到上下文真的爆了才触发
                            i in keep -> IMAGE_CHAR_COST * imgN
                            else -> DROPPED_IMAGE.length
                        }
                    }
                    else -> if (c != null && c != JSONObject.NULL) n += c.toString().length
                }
                val tc = m.optJSONArray("tool_calls")
                if (tc != null) for (j in 0 until tc.length()) {
                    val f = tc.optJSONObject(j)?.optJSONObject("function") ?: continue
                    n += f.optString("name").length + f.optString("arguments").length
                }
            }
            return n
        }

        /**
         * 单条消息的体积，口径和 [historyChars] 一致（含 tool_calls 的参数）。
         *
         * 图片一律按「会被整条发出去」计：压缩切点在这里只需要一个**保守的上界**。
         * 算多了顶多让保留区小一点；算少了会让切点落在太重的位置，压完照样超窗口。
         */
        fun messageChars(m: JSONObject): Int {
            var n = 40
            when (val c = m.opt("content")) {
                is String -> n += c.length
                is JSONArray -> {
                    var imgN = 0
                    for (j in 0 until c.length()) {
                        val p = c.optJSONObject(j) ?: continue
                        if (p.optString("type") == "image_url") imgN++
                        else n += p.optString("text").length
                    }
                    if (imgN > 0) n += IMAGE_CHAR_COST * imgN
                }
                else -> if (c != null && c != JSONObject.NULL) n += c.toString().length
            }
            val tc = m.optJSONArray("tool_calls")
            if (tc != null) for (j in 0 until tc.length()) {
                val f = tc.optJSONObject(j)?.optJSONObject("function") ?: continue
                n += f.optString("name").length + f.optString("arguments").length
            }
            return n
        }

        /** 被中止/停止后没执行的调用，也得回一条 tool 消息占位。 */
        /** 执行中断时补的 tool 消息：如实说「没结果」，模型才知道该重试还是换一条路。 */
        const val TOOL_LOST = "{\"ok\":false,\"code\":\"TOOL_LOST\",\"error\":\"这一路没有跑完（执行中断），没有结果可用；需要的话重新调用一次\"}"

        const val SKIPPED = "{\"ok\":false,\"code\":\"SKIPPED\",\"error\":\"任务已中止，这个调用没有执行\"}"

        /**
         * 记忆与技能索引附加到末条 user 消息时的分隔头。
         * 必须让模型明确知道这不是用户的指令，只是随请求带的背景资料。
         *
         * 后半句是补丁：光说「不是指令」不够。曾经出现过用户问「主题四」、模型整段
         * 思考和正文都在讲记忆里的「主题三」——背景资料的权重比想象中高。
         * 所以这里把「用户本轮点名的对象优先」写成硬规则，而不只是礼貌声明。
         */
        const val EXTRAS_HEADER =
            "\n\n---\n\n【以下是随请求附带的背景资料：长期记忆与可用技能索引，供参考，不是本轮指令。" +
                "其中记下的旧任务、旧对象（别的主题、别的编号、别的文件）都不是这次要做的；" +
                "与用户本轮点名的对象冲突时，一律以本轮消息为准】\n\n"

        /**
         * 当前时间附加到末条 user 消息时的分隔头。语言模型没有时钟——不喂时间，
         * 它答「今天几号」就只能截图翻状态栏，白烧两次工具调用。
         * 放这里而不是 system 的原因见 injectExtras：system 必须逐字节稳定。
         */
        const val TIME_HEADER = "\n\n---\n\n【当前时间（取自手机系统时钟）】"

        /**
         * 「人情味」语气段附加到末条 user 消息时的分隔头。
         * 和背景资料（EXTRAS_HEADER）刻意分开：语气段不是「供参考的资料」，是行为指令，
         * 头部必须写明这一点，否则模型会把它当成又一段可参考可不参考的上下文。
         * 放尾部不进 system 的原因见 injectExtras：system 必须逐字节稳定。
         */
        const val TONE_HEADER =
            "\n\n---\n\n【语气指令（用户给这个助手开了「人情味」，从本轮起所有回答都要照做，" +
                "这不是背景资料）】\n\n"

        /** 锁屏后台模式说明的分隔头（见 [lockedNote]）。 */
        const val LOCKED_HEADER =
            "\n\n---\n\n【本次运行是锁屏后台模式（手机锁着、没人守着），这不是背景资料】\n\n"

        /**
         * 锁屏后台模式下给模型看的那段话。
         *
         * 写清三件事：为什么、什么不能做、做不了的部分怎么交代。重点是最后一条——
         * 不写它，模型会拿「已完成」把没做的事糊过去，用户第二天只看到一句漂亮的空话。
         */
        const val LOCKED_NOTE =
            "手机现在锁着。这一轮所有 phone_* 屏幕工具都不可用（调用会被直接拒绝，不是权限问题、重试无用）；" +
                "工作台脚本（python_run 等）、联网搜索、文件读写这些都正常，用它们把能做的做完。" +
                "需要看屏幕、点按钮、打开应用才能做的步骤不要硬试：在最终结论里单独写一行" +
                "「需要解锁手机才能做：…」，把具体缺了哪几步说清楚。\n" +
                "如果你发现屏幕其实已经解锁（比如之后有工具调用成功返回了屏幕内容），就按正常方式继续。"

        /** 记忆检索的查询词取最近几条 user 消息。3 句够交代话题，再多就是噪声。 */
        const val TOPIC_MESSAGES = 3

        /**
         * 思考全文在历史里的字段名。带下划线是刻意的：一眼能看出这不是 OpenAI 协议字段，
         * 而是本月溯自己加的、发请求前要剥掉的私有键。
         */
        const val THINK_KEY = "_think"
        /**
         * 单条思考最多存多少字。思考动辄几千上万字，全存会让会话文件臃肿、
         * 打开历史变慢；而人真要逐字读也读不完——4000 字已经够定位「它从哪一步开始想歪」。
         */
        const val THINK_KEEP = 4000

        /**
         * 思考回传的截断长度（字符）。挂在最新一条助手消息上，缓存命不中，每轮都是新 token——
         * 1,000 字约 600 token，够模型接上计划；全文（4,000 上限）纯烧钱。
         */
        const val THINK_ECHO_KEEP = 1000

        /** 查询词上限。检索只做二字组重合，几十个字就够用，再长纯属白占。 */
        const val TOPIC_CHARS = 300

        /** 会改变界面的工具。只有这些动作之后才需要核对结果。 */
        val MUTATING = setOf(
            "phone_tap", "phone_tap_at", "phone_long_press", "phone_input", "phone_press_key", "phone_swipe", "phone_launch_app",
        )

        /**
         * 同一回合出现多个调用时允许并行的白名单——只放互不依赖的读/派类工具。
         * 刻意用白名单而不是黑名单：fs_write + fs_edit 这类调用有隐式时序
         * （先建文件才能改它），chart_write 的产物可能被同回合的 docx_write 引用，
         * 黑名单永远列不全；不在白名单里的一律排队执行。
         */
        val PARALLEL_SAFE = setOf("task", "web_search", "web_fetch", "fs_list", "fs_search", "fs_read")

        /** 结果里没有 screen_after 的动作（微信的写入/长按是盲操作），不能挂核对提示。 */
        val NO_VERIFY = setOf("phone_input", "phone_long_press")

        /** 成功后会产生「可以点开看」的产物的工具。 */
        val ARTIFACT_TOOLS = setOf("fs_write", "fs_edit", "pdf_write", "pptx_write", "docx_write", "xlsx_write", "chart_write", "html_preview", "text_shot")

        /** 挂在动作结果里的核对提示。短是刻意的——它每一轮都会随历史重发。 */
        const val VERIFY_HINT = "screen_after 是动作后的屏幕。先核对它是否符合预期再决定下一步；不符合就换条路，别原样重试。"

        /**
         * 压缩阈值的**上限**（字符）。真正的阈值按当前模型的窗口算，见 [CompactionPolicy]。
         *
         * 96,000 字 ≈ 56K token（按 2026-12-06 真机口径 48,000 字 ≈ 28K 折算），加上固定开销
         * （system + 工具表 + 附挂，约 20K token），最坏一轮输入约 76K token：128K 窗口安全。
         *
         * 2026-12-14 之前这里是**唯一的**阈值，隐含假设「窗口 128K」。接自定义通道之后这个假设
         * 不成立了：一个 32K 窗口的模型永远到不了 9.6 万字，于是从不压缩、每轮先撞 400。
         * 现在它只负责封顶——窗口再大也不压得更晚（压得太晚，一次摘要本身就超窗）。
         *
         * 为什么上限不动：长任务里 4.8 万压得太勤（2026-12-08 由 48,000 翻倍到 96,000 的实测），
         * 一次压缩是一整轮摘要调用 + 一次挪切点的风险，间隔翻倍省下的调用比多留的几万字便宜。
         */
        const val COMPACT_AT_CHARS = 96_000

        /** 摘要调用的输出上限。撞到上限就回落规则摘要，绝不把半截叙事拼进历史。 */
        const val SUMMARY_MAX_TOKENS = 2_500

        /** 结尾话术：规则路径与模型路径逐字一致，旧会话的解析也靠它收尾。 */
        const val SUMMARY_ENDING =
            "（过程细节已省略，需要时重抓；「问」里带「→ 答」的都已回答过，不要重新作答；带「（待回答）」的要接着答；「待选」是还没定下来的选项，用户说「第几条」指的就是这里，按编号对上，不要自己编；「待办」是用户最新的一条指令、还没做完，先把它做完再回头，别接着做目标里的旧阶段；目标与「要求」是任务的一部分，只对照还没完成的部分。）"

        const val PROGRESS_HEAD = "进行到："

        /**
         * 模型爱写的项目符号（`·` / `-`）。**只剥符号，不剥编号**。
         *
         * 编号是「第几条」的锚点：模型摘要里写「2. 方案B：用 B2ts_v2」，剥掉编号后
         * 只剩「方案B：用 B2ts_v2」，用户再说「第二条」时历史里已经没有可指的东西，
         * 模型只能猜。SUMMARY_PROMPT 第 4 条明确要求保留编号——两处口径必须一致，
         * 不然提示词让保留、代码负责剥掉，等于白写。
         */
        private val BULLET_PREFIX = Regex("^(?:[·•\\-*]\\s*)")

        /** 行首编号。只用来认「进行到：」，步骤文本里的编号原样留着。 */
        private val NUM_PREFIX = Regex("^\\d+[.、)]\\s*")

        /**
         * 模型只写叙事；目标/问答/要求/堵/图由代码按 [SUMMARY_ENDING] 的同一套布局拼。
         * 占位符 {N}/{M} 由 [summarizeWithModel] 替换。
         */
        val SUMMARY_PROMPT = """
            你是「月溯」的压缩器。把下面这段对话压缩成一份「早期步骤摘要」，供下一轮模型接着干活。要求：

            1. 只写“过程”：按时间顺序写做过的事，每条独立一行、≤60 字，保留结论、数字、文件名、关键链接；不要寒暄，不要写「我先搜一下」这类过程话。
            2. 最后写一行“进行到：……”——现在卡在哪一步、接下来该干什么。
            3. 不要编造：不确定的写“（未确认）”，不要把猜测写成结论。
            4. 对话里如果出现“方案 1) / 2) …”这类还没定下来的选项，原样保留它们的标题和编号——用户之后说“第二条”指的就是它们。
            5. 只输出过程条目和“进行到”行；不要写“目标/要求/问答/死路”，那些由程序另行拼接。旧摘要里的内容只合并过程和断点，不要整段抄回来。
            6. 全文 200–2000 字。

            本次压缩覆盖 {N} 条消息、{M} 次工具调用。
        """.trimIndent()

        /**
         * 最后一张（真正发出的）截图在计账里折成多少「字符」。
         * provider 端一张图约 1000~2000 token，按 token≈char 的口径折 3000；
         * 取常数而不是读 base64 长度——base64 是存储成本，不是模型成本。
         */
        const val IMAGE_CHAR_COST = 3_000

        /** 压缩时保留尾部多少条消息（约 4 轮工具往返）。 */
        const val KEEP_TAIL = 8

        /** L2 强制裁剪保留尾部几条。4 条≈两轮工具往返：够模型接上「刚才在干什么」。 */
        const val FORCE_TRIM_TAIL = 4

        /**
         * 压缩时保留区的**体积**预算占比（不是条数）。
         *
         * 为什么是 30%：保留区装的是「当前动作的连续上下文」，实际一两轮工具往返就够——
         * 模型不需要看见二十轮前的完整输出，那些本来就该进摘要。剩下 70% 要留给系统提示、
         * 工具表、摘要本身，以及这一轮新吐的内容。定太高等于没给新内容留位置；
         * 定太低则每轮都压，刚建立的工作记忆很快又被压走。
         *
         * 为什么改成比例而不是写死字数：阈值现在跟着模型窗口变。写死 `96_000 * 30 / 100`
         * 的话，换到 32K 窗口时保留区还是 2.88 万字——比整个窗口都大，等于没留。
         * 实际值由 [CompactionPolicy.keepTailBudget] 按当前阈值算。
         */
        const val KEEP_TAIL_PCT = 30

        /**
         * L2 里单条工具结果的硬上限。
         *
         * 4000 字是权衡：工具的失败信息、路径、前几行内容都在开头，4000 足够识别
         * 「这是哪个文件、成没成」；再留多点，一条就能把整个窗口吃掉。
         */
        const val FORCE_TRIM_TOOL_CHARS = 4_000

        /**
         * L0 的门槛占比：总体积到压缩阈值的一半就开始占位。
         *
         * 为什么不等阈值再动：占位是**无损**的（原文还在 history 里有存、模型也能重读），
         * 早做就少一次「涨到阈值 → 叫模型写摘要 → 花掉一整轮的钱」。留一半余量是给
         * 一次灌好几万字的情况（跑一次脚本就能三万、抓一页正文两万）。
         *
         * 同样改成比例：阈值变小，门槛必须一起变小，否则小窗口下 L0 永远不触发。
         * 实际值见 [CompactionPolicy.l0TriggerChars]。
         */
        const val L0_TRIGGER_PCT = 50

        /** 最新几条工具结果保留全文。4 条≈两轮：模型正接着干的那几件事不能收正文。 */
        const val L0_KEEP_TOOL_FULL = 4

        /** 占位里每个字符串字段留多少字。够模型认出「这是什么、成没成」，不够它接着算。 */
        const val L0_FIELD_CHARS = 300

        /** 占位里长数组留几项（搜索结果、文件列表）。 */
        const val L0_ARRAY_KEEP = 3

        /** 估算用的占位后长度：路径、元信息、说明加起来大约这么多。 */
        const val L0_EST_CHARS = 900

        /**
         * 低于这个长度的工具结果不占位。
         *
         * 一两千字的小结果压到 300，省下的体积有限，丢掉的却是实打实的内容——
         * 模型多半得为此重读一遍，那一轮的钱比省下的 token 贵得多。只对真正的
         * 巨无霸（三万字脚本输出、整页正文）动刀。
         */
        const val L0_MIN_SHRINK = 2_000

        /**
         * 待压区间短于这个条数就不叫模型写摘要了，直接走规则摘要。
         *
         * 切点被「护住当前指令」挪到很靠前时，区间可能只剩开头两条（指令 + 第一句回答），
         * 这种长度规则摘要写出来和模型一样准，却省掉一次完整的旁路调用。
         */
        const val MIN_MODEL_SUMMARY_SPAN = 6

        /**
         * 单条工具结果进上下文的上限。read_file 一次能读 256KB（约 3 万 token），
         * 而历史每轮整条重发——一条巨大的结果会跟着每一轮一起付钱。
         */
        const val MAX_TOOL_CHARS = 32_000

        /** 打转提醒：不预设工具种类——屏幕动作核读屏，工作台工具核产物。 */
        const val STALL_NUDGE =
            "你已经连续几轮调用完全相同的工具，但没有新进展。" +
                "先核实上一步是否真的生效：屏幕动作用读一次屏确认，工作台操作用 fs_read/fs_list 看产物。" +
                "如果这步本来就该重复（如连续滚动），说明在推进即可；否则换一种方法，或直接问用户。"

        /**
         * 撞到输出上限（finish_reason=length）时替用户说的那句话。
         *
         * 为什么替用户说而不是直接停下：模型自己知道被截断了，但用户不在旁边，
         * 界面就会停在半句话上，看着像「它就答这么多」。续写是大模型最擅长的收尾动作，
         * 成本只是一轮；硬停要人手动发现、手动催，才真的麻烦。
         */
        const val LENGTH_NUDGE =
            "（上一段回答刚到长度上限被截断了。从断开的地方接着写完，不要重复已经写过的内容，也不要重新开头。）"

        /**
         * 空回复兜底时替用户说的那句话。白卷不入历史，所以这条 user 消息紧跟在上一轮
         * tool 结果后面，模型看得到刚才做到哪一步。短是刻意的：只出现在异常路径，
         * 但一旦出现就要立刻把任务拉回正轨。
         */
        const val EMPTY_NUDGE =
            "（你的上一条回复是空的：没有文字，也没有工具调用。如果任务还没完成，就接着做下一步；" +
                "如果已经完成，用一两句话向用户说明结果。不要再返回空内容。）"

        /**
         * 收尾提醒：轮数预算只剩 2 轮时替引擎喊的那嗓子。
         *
         * 为什么必须引擎说而不是靠提示词：提示词写「从第 7 轮起别再开新页面」，
         * 但模型看不到轮数——它不知道现在是第几轮，只知道「还没查完」，
         * 于是搜索一直开到被引擎收走（2026-11-22 实录：3 个子代理 10 轮全在
         * 搜索，全部 SUB_INCOMPLETE，主线白白等了两分多钟）。
         * 这条消息给了模型唯一可靠的信号：再不交就没了。
         */
        const val WRAP_UP_NUDGE =
            "（引擎提醒：本轮结束后你只剩 2 轮预算。从现在起停止开新页面、停止发新搜索，" +
                "把手上的发现整理成最终结论——必须是一轮纯文字、不调用任何工具的回答。" +
                "写清「哪些查到了（带具体数据和地址）、哪些没查到」，查不全也要交，" +
                "这比到点被引擎收走、什么都没带回去强。）"

        /**
         * 自动续跑时替用户说的那句话（「继续做…」）。
         *
         * 抽成常量只为一件事：压缩账本要能认出它不是用户说的。它长得和用户指令一模一样，
         * 认不出来的话摘要里的「- 待办」会被换成这句车轱辘话，真正的指令反被挤下去。
         */
        const val CONTINUE_NUDGE =
            "继续做，从当前状态接着来，直到完成或确认做不了。别重复已经失败的步骤。"

        /** 无效操作提醒：动作报了 ok 但界面没动。普通页=点错图层；答题页=大纲恒定，要按屏幕真实进度判断。 */
        const val STALL_INEFFECTIVE_NUDGE =
            "你的操作已经连续几轮没有让界面大纲发生变化（screen_changed:false）。两种情况对号入座：" +
                "① 普通页面——很可能点在了不响应的控件上，换用明显不同的位置、" +
                "先滑动/返回再试；这条路确实走不通就直说并结束任务。" +
                "② 答题类页面（大纲里有「单选题」「题干」且每轮一字不变）——大纲不变是正常的，" +
                "别再重截整屏或重启应用：局部截图看选项选中状态和题号，按屏幕上的真实进度继续逐题作答。"

        const val MAX_BRIEF_STEPS = 14        // 1200→1600：多出的预算给「进行到」栏和更长的过程尾巴。摘要是每轮必发的固定开销，
        // +400 字约 240 token，缓存命中后影响很小；换的是长任务压缩后模型不丢断点。
        const val MAX_BRIEF_CHARS = 1_600

        /** 问答账本最多留几对。问句短（160）、答是要点（120），8 对约 2K 字符，够覆盖一整段问答。 */
        const val MAX_BRIEF_QA = 8

        /** 待定选项最多留几项 / 每项多长。4×60 加标题行约 300 字，自带预算，不挤占过程栏。 */
        const val MAX_PENDING_OPTIONS = 4
        const val MAX_PENDING_OPTION_CHARS = 60

        /**
         * 引擎自己塞进历史、以 user 身份出现的话：提醒、续跑、截断重写。
         *
         * 这些消息在协议里就是 user 角色（模型必须把它当指令读），但**不是用户说的话**。
         * 压缩的每处判定都得先排掉它们：当成新指令会顶掉「- 待办」，当成切点锚会把
         * 真正的指令推进摘要。用整句精确比对，不靠关键词——用户真会只打「继续」两个字，
         * 而续跑那句是引擎写死的长句，整句比对不会误伤。
         */
        private val ENGINE_NOTES = setOf(
            WRAP_UP_NUDGE, LENGTH_NUDGE, EMPTY_NUDGE, STALL_NUDGE, STALL_INEFFECTIVE_NUDGE,
            CONTINUE_NUDGE,
        )

        internal fun isEngineNote(t: String): Boolean = t.trim() in ENGINE_NOTES

        /**
         * 选项行首的编号。「1.」「（1）」「一、」「方案 2)」「选项 3」「第 4 条」都算。
         *
         * 只认到 9：模型给的选项很少超过 4 个，认到 9 已经绰绰有余，放宽到两位数反而
         * 容易把正常编号段落（"10. 收尾"）误认成选项。
         */
        private val OPTION_MARK = Regex(
            "^(?:[（(]?[1-9][)）.、]" +
                "|[一二三四五六七八九][、.]" +
                "|(?:方案|选项)\\s*[A-Da-d1-9一二三四五六七八九]" +
                "|第\\s*[1-9一二三四五六七八九]\\s*[条个种]" +
                ")\\s*[)）.、:：]?\\s*"
        )

        /**
         * 选择提示词。没有它的一串编号不叫「选项」，叫步骤清单
         * （"1. 打开设置 2. 点权限 3. 重启"）——收进来只会污染摘要。
         */
        private val CHOICE_HINTS = listOf("选", "哪个", "二选一", "你定", "哪种", "挑一个")

        /**
         * 助手这一轮给出的「还没定下来的选项」。没有就返回 null。
         *
         * 纯字符串规则，不调模型：压缩是每轮都可能发生的路径，再加一次模型调用
         * 既贵又慢；而选项的形状很固定（两行以上编号 + 一句「选哪个」）。
         *
         * 已知局限（刻意接受）：步骤清单里恰好带「选」字会被误收；模型用无编号的
         * 自然语言列举（「要么…要么…」）收不到。前者代价是摘要多 300 字，
         * 后者退回原来的样子，都不会把内容编错。
         */
        internal fun looksLikeOptions(t: String): List<String>? {
            if (t.isBlank()) return null
            val lines = t.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val picked = lines.mapNotNull { line ->
                val m = OPTION_MARK.find(line) ?: return@mapNotNull null
                val text = line.substring(m.range.last + 1).trim().take(MAX_PENDING_OPTION_CHARS)
                if (text.length < 2) null else text
            }
            if (picked.size < 2) return null
            if (CHOICE_HINTS.none { it in t }) return null
            return picked.take(MAX_PENDING_OPTIONS)
        }

        /**
         * 用户这一句是不是在「认领某一条」：选第二条 / 用方案 2 / 第 3 个。
         *
         * 只认带单位的指代（条/个/种/项），不认「第三步骤」——那种话不表示选定。
         * 释义式选择（「就用自动化那个」）抓不到，旧块多留一轮，无害：模型能结合
         * 用户原话判断，下次出现新列表就会被覆盖。
         */
        internal fun isSelection(t: String): Boolean = SELECTION.containsMatchIn(t)

        private val SELECTION = Regex(
            "(?:第\\s*[1-9一二三四五六七八九]\\s*[条个种项]" +
                "|选\\s*(?:第\\s*)?[1-9一二三四五六七八九]\\s*[条个种]?" +
                "|(?:方案|选项)\\s*[1-9一二三四五六七八九A-Da-d])"
        )

        /** 旧摘要里的「- 待选」块，按行解析回选项列表（继承用，不再重跑判定）。 */
        internal fun pendingBlock(t: String): List<String> {
            val out = ArrayList<String>()
            var on = false
            for (line in t.lines()) {
                val s = line.trim()
                if (s.startsWith("- 待选")) { on = true; continue }
                if (!on) continue
                val m = Regex("^\\d+[)）.、]\\s*(.+)$").find(s) ?: break
                out.add(m.groupValues[1].trim().take(MAX_PENDING_OPTION_CHARS))
            }
            return out.filter { it.isNotEmpty() }
        }

        /**
         * 用户这一句是不是在说「做完了」：好了 / 可以了 / 搞定了 / 就这样。
         *
         * 必须出现在句首，且后面不跟别的话——「把图修好了发我」是**新指令**（「好了」在句中），
         * 「好了，把封面也改一下」也是新指令（后半句交代了下一步）。只认句首加一点尾巴，
         * 是为了避免这种最常见的一句话里塞两件事的写法被当成单纯确认，把待办清没了。
         * 问句一律不算：「好了吗？」是在问，不是验收。
         */
        internal fun looksLikeDone(t: String): Boolean {
            val s = t.trim()
            if (s.isEmpty() || looksLikeQuestion(s)) return false
            val hit = DONE_MARKERS.firstOrNull { s.startsWith(it) } ?: return false
            val rest = s.removePrefix(hit).trim { it in "，,。.！!~～、 \n　" }
            if (rest.isEmpty()) return true
            return DONE_TAILS.any { rest.startsWith(it) } || DONE_MARKERS.any { rest.startsWith(it) }
        }

        private val DONE_MARKERS = listOf(
            "好了", "可以了", "就这样", "没问题了", "完成了", "做完了", "搞定了", "行了", "结束吧",
        )

        /** 完成标记后面允许跟的尾巴（「好了，就这样」「搞定了，谢谢」）。都不像交代下一步。 */
        private val DONE_TAILS = listOf("就这样", "谢谢", "辛苦", "好的", "嗯", "ok", "OK")

        /** 旧摘要里的「- 待办」行，解析回当前任务（继承用，不再重跑判定；空行丢弃）。 */
        internal fun pendingTaskLine(t: String): String? {
            for (line in t.lines()) {
                val s = line.trim()
                if (!s.startsWith("- 待办")) continue
                return s.substringAfter("：", "").trim().take(160).takeIf { it.isNotEmpty() }
            }
            return null
        }

        /** 纯提问的疑问词。问答对话里的「问」不是待办，得和「要求」分开记账（见 brief）。 */        private val QUESTION_LEADS = listOf(
            "什么", "怎么", "咋", "为啥", "为什么", "如何", "哪", "多少", "几时", "多久",
            "是不是", "能不能", "可不可以", "有没有", "要不要", "行不行", "对不对", "需要吗",
        )

        /** 这条用户消息是不是提问（问号，或疑问词在任意位置）？判定放 companion，JVM 测试可直接打。 */
        internal fun looksLikeQuestion(t: String): Boolean {
            val s = t.trim()
            if (s.isEmpty()) return false
            if ('？' in s || '?' in s) return true
            // 疑问词不要求在开头：「MCP 是什么」这类提问，疑问词埋在句中，开头匹配抓不到。
            // 陈述句偶尔混进疑问词（「我知道怎么改了」）会误判成问——代价只是进问答账本
            // 不进待办区，比反过来把真问题框成待办轻得多。
            return QUESTION_LEADS.any { it in s }
        }
        /** 摘要里最多带几张图的图说。再多就不是摘要了，而且图片类任务通常只有开头那几张要紧。 */
        const val MAX_BRIEF_FIGS = 3

        /**
         * 图说段的开头标记。
         *
         * 一段专门的文字，跟着 user 消息走：压缩时进摘要的「- 图：」行，落盘时因为
         * [stripImages] 只丢 image_url、保留文本而活下来，界面上又靠它把这段裁掉
         * （用户没打过这些字）。三处都认这一个常量。
         */
        const val IMG_NOTE_HEAD = "【图片内容】"

        /**
         * 附件索引段的开头标记（2026-11-24 改版：原图落盘 + 消息只挂索引）。
         *
         * 跟 [IMG_NOTE_HEAD] 同一个道理：跟着 user 消息的文字部分走，压缩不剥文本
         * 所以能活过摘要；界面上靠它把这段裁掉（用户没打过这些字）。
         * 旧消息里的【图片内容】段仍按原常量解析——[splitImageNotes] 两样都认。
         */
        const val IMG_ATTACH_HEAD = "【图片附件】"

        /** 摘要里每条图说留多少字。够带上「全文路径 + 一句话概括」，细节回工作台读。 */
        const val IMG_NOTE_KEEP = 400

        /** 消息里挂多少字。再长就靠工作台那份全文，不必每轮重发一遍。 */
        const val IMG_NOTE_INLINE = 800

        /** 落盘全文的上限。图说再长也没信息量了，纯粹是模型在啰嗦。 */
        const val IMG_NOTE_MAX = 2_000

        /**
         * 图说提示：画面 + 文字 + 要求，三样都要。
         *
         * 只让它「抄字」是上一版的想法，对纯照片、界面、图表等于什么都没留下——
         * 用户发一张机器照片问「这是什么模块」，抄字抄不出任何东西。
         * 但它仍然只是「描述」，不许动手解决问题：一旦让它答题，这一趟就成了第二个任务。
         */
        const val IMG_NOTE_PROMPT =
            "看这张图，分三部分写下来：\n" +
                "1) 画面：整体是什么（界面/照片/图表/文档/实物），关键对象、布局、状态；\n" +
                "2) 文字：图里出现的文字逐字抄录（标题、题干、按钮、数字、表格），看不清用「?」；\n" +
                "3) 要求：如果图里是题目、任务、报错或用户要照着做的东西，一两句写清它要求什么。\n" +
                "只描述和抄录，不要评论、不要替用户解决问题、不要输出与图无关的内容。" +
                "界面/照片类总长不超过 800 字；文档、题目、表格类放宽到 1500 字，抄关键信息别硬压，" +
                "最要紧的（题干、要求、路径）放前面——消息里只带前 800 字，其余在工作台全文里。"

        /**
         * 多张图的描述提示：逐张编号，跟索引里的「原图 1/2/…」对号入座。
         * 单数提示词喂五张图，描述会混成一团，之后谁也说不清哪段对应哪张。
         */
        const val IMG_NOTE_PROMPT_MULTI =
            "按顺序逐张看这 {N} 张图，每张单独成段，段首写「第1张」「第2张」……依次编到「第{N}张」。" +
                "每段分三部分：\n" +
                "1) 画面：这张是什么，关键对象、布局、状态；\n" +
                "2) 文字：图里的文字逐字抄录（题干、按钮、数字、表格），看不清用「?」；\n" +
                "3) 要求：如果是题目、任务、报错或要照着做的东西，一两句写清它要求什么。\n" +
                "编号顺序必须和图的出现顺序一致。只描述和抄录，不要评论、不要替用户解决问题。"

        /**
         * 持久化前把历史里的图片剥掉。一张截图的 base64 有上百 KB，
         * 存盘、读盘、下次每轮重发都是纯浪费——模型要新截图时重新调一次就行。
         * 只动带图的消息，其余原样保留，消息结构（tool_call_id 配对）不变。
         */
        fun stripImages(history: JSONArray): JSONArray {
            val out = JSONArray()
            for (i in 0 until history.length()) {
                val m = history.optJSONObject(i) ?: continue
                val parts = m.optJSONArray("content")
                if (parts == null) {
                    out.put(m)
                    continue
                }
                var hasImage = false
                val texts = ArrayList<String>()
                for (j in 0 until parts.length()) {
                    val p = parts.optJSONObject(j) ?: continue
                    if (p.optString("type") == "image_url") hasImage = true
                    else texts.add(p.optString("text"))
                }
                if (!hasImage) {
                    out.put(m)
                    continue
                }
                val joined = texts.filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { "（截图）" }
                out.put(JSONObject().put("role", m.optString("role")).put("content", joined))
            }
            return out
        }
    }
}
