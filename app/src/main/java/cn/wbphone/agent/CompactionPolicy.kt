package cn.wbphone.agent

/**
 * 压缩阈值：什么时候开始压历史、留多少尾巴、L0 什么时候开始占位。
 *
 * 原来这三个数是编译期常量，隐含假设「窗口 128K」：96,000 字 ≈ 56K token，
 * 加固定开销 20K ≈ 76K，对 128K 安全。接一个 32K 或 8K 窗口的模型（自己的 key、
 * 本地 ollama、便宜的小模型）之后，这套假设整个失效：
 *
 *  - 阈值 9.6 万字，8K 窗口的模型永远到不了 → 一次都不压；
 *  - 于是每轮输入都超窗，靠 L2（砍历史后重发）硬救；
 *  - 结果是每一轮都慢一倍、日志全是 400，而用户完全不知道为什么。
 *
 * 所以阈值必须跟着**当前模型的窗口**走。这里只做算术，纯 JVM，边界直接在 harness 里喂数。
 */
object CompactionPolicy {

    /**
     * 字符/token 折算：中英混排实测约 1.7。
     *
     * 宁可高估（压得早一点）也别低估——低估等于「以为还装得下」，然后每轮吃 400。
     */
    private const val CHARS_PER_TOKEN_NUM = 17
    private const val CHARS_PER_TOKEN_DEN = 10

    /**
     * 系统提示 + 工具表 + 附挂（记忆、技能索引、浏览器状态）的固定开销，token。
     *
     * 按实测的 2 万估：工具表本身就有一百多个字段说明，这一块不随对话变，但每轮都要付。
     * 小窗口模型真正的瓶颈就是它——32K 窗口下，2 万固定开销之后只剩 1.2 万给历史。
     */
    const val FIXED_OVERHEAD_TOKENS = 20_000

    /** 历史最多占窗口的 60%。剩下的留给固定开销和这一轮新吐的内容。 */
    private const val HISTORY_SHARE_PCT = 60

    /**
     * 阈值下限。再低就变成「每两轮压一次」：一次压缩是一整轮摘要调用，
     * 钱和延迟都不划算，而省下来的 token 还不够抵摘要本身的输出。
     */
    const val MIN_CHARS = 8_000

    /**
     * 历史体积到阈值的多少成时开始 L0 占位（无损占位，原文还在 history 里）。
     *
     * 一半：留出余量给「一次灌好几万字」的情况（跑一次脚本就三万、抓一页正文两万），
     * 等真到阈值再动手往往已经晚了。
     */
    private const val L0_TRIGGER_PCT = 50

    /** 保留区的体积占比（占阈值）。装的是「当前动作的连续上下文」，一两轮工具往返就够。 */
    private const val KEEP_TAIL_PCT = 30

    /**
     * 按窗口算压缩阈值（字符）。
     *
     * @param contextTokens 当前模型的上下文窗口；<= 0 表示不知道，按上限走（保守，行为同旧版）
     * @param max 上限。再大的窗口也不压得更晚——长会话压太晚，一次要吐的摘要本身就超窗
     */
    fun compactAtChars(contextTokens: Int, max: Int): Int {
        if (contextTokens <= 0) return max
        val usable = contextTokens.toLong() * HISTORY_SHARE_PCT / 100 - FIXED_OVERHEAD_TOKENS
        // 窗口小到连固定开销都装不下：没有「合理阈值」这回事，只能给下限，
        // 让压缩尽力而为，同时由「添加模型」那边提前警告用户换个窗口大点的模型。
        if (usable <= 0) return MIN_CHARS
        val chars = usable * CHARS_PER_TOKEN_NUM / CHARS_PER_TOKEN_DEN
        return chars.coerceIn(MIN_CHARS.toLong(), max.toLong()).toInt()
    }

    /** 保留区预算：阈值的三成。 */
    fun keepTailBudget(compactAt: Int): Int = compactAt * KEEP_TAIL_PCT / 100

    /** L0 占位门槛：阈值的一半。 */
    fun l0TriggerChars(compactAt: Int): Int = compactAt * L0_TRIGGER_PCT / 100

    /**
     * 窗口是不是小到「能跑但会很挤」。
     *
     * 判据是固定开销的两倍：2 万给系统提示和工具表，另外 2 万给历史，低于这个数
     * 历史只剩几条消息，压缩一开就是空转。这个判断只用于界面提示，不阻止用户保存——
     * 有人就是想拿 16K 的模型试一下，别替他做主。
     */
    fun tooSmall(contextTokens: Int): Boolean =
        contextTokens in 1 until FIXED_OVERHEAD_TOKENS * 2

    /** 界面/日志里的一行说明，告诉你「为什么压得勤」。 */
    fun describe(contextTokens: Int, max: Int): String {
        val at = compactAtChars(contextTokens, max)
        val window = if (contextTokens <= 0) "未知" else "${contextTokens / 1000}K"
        return "窗口 $window → 压缩阈值 ${at / 1000}K 字"
    }
}
