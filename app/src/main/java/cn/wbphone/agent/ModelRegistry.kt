package cn.wbphone.agent

/**
 * 可选模型清单。
 *
 * 这里列的是 WorkBuddy 主对话（agent 场景）里那个下拉框的内容——顺序、名字、倍率都照抄，
 * 因为用户看到的是同一个东西，两边不能对不上。`id` 是真正发给
 * `POST /v2/chat/completions` 的 `model` 字段。
 *
 * 刻意不引 Android API：清单和取值逻辑能跟着其他协议层文件一起在 JVM 上编译、跑断言。
 *
 * 倍率是相对基准价的计费系数，`x0.00` 表示当前免费。倍率只作展示，
 * 真实扣费以服务端返回的 usage 为准——手机上不做任何价格推算。
 */
object ModelRegistry {

    data class Option(
        /** 请求里 model 字段的值 */
        val id: String,
        /** 界面上显示的名字 */
        val label: String,
        /** 计费倍率，空串表示服务端没给 */
        val credit: String = "",
        /** 一句话说明，帮助选 */
        val note: String = "",
        /**
         * 上下文窗口（token）。**只用来算压缩阈值**（见 [CompactionPolicy]），不参与计费。
         *
         * 这一列是 2026-12-14 补的：原来压缩阈值是编译期常量 96,000 字，对 128K 窗口刚好，
         * 接一个 32K 的黑客松模型就会「阈值永远不触发、每轮先吃一发 400」。窗口必须跟着模型走。
         * 默认 128K —— 和原来的隐含假设一致，所以给老模型补这一列不改变任何行为。
         */
        val contextTokens: Int = 128_000,
        /** 看不看得懂图。false 时图片只落盘、不往它发（发了必 400，还被 catch 吞成空串）。 */
        val vision: Boolean = true,
    ) {
        /**
         * 「Hy4 flash · x0.00」这种一行摘要，给列表和设置项用。
         *
         * `x0.00` 不翻译成「免费」：那是活动价，活动一停服务端就会改这个数，
         * 而界面上写死的「免费」不会跟着变（1.7.85 之前那句「11/16–11/30 限时免费」
         * 就是这样过期了半年还在骗人）。显示倍率本身，等于永远和服务端一致。
         */
        fun summary(): String = if (credit.isEmpty()) label else "$label · $credit"
    }

    /**
     * 默认模型。
     *
     * 目录里 `isDefault: true` 的仍是它，所以默认值不换。它是 `x0.00`（活动档），
     * 活动结束后会按原价计费——所以**界面上不能把它说成「免费」**，倍率只作展示，
     * 真实扣费以服务端返回的 usage 为准。
     *
     * 2026-12-14 之前界面写「免费」、README 写「11/16–11/30 限时免费」。日期早过了，
     * 那句话从 12 月起就是在骗人；现在一律显示服务端给的倍率本身（`x0.00`），
     * 过期与否由服务端说，不由我们猜。
     */
    const val DEFAULT_ID = "hy4flash-free"

    /**
     * 改过名的模型 id → 现在的 id。
     *
     * 2026-12-14：`step-5-preview` 转正成 `step-5`。老用户存的是带 preview 的那个串，
     * 不做映射就会被 [resolve] 判成「认不出」而落回默认——他明明什么都没改，模型却换了。
     *
     * 映射放在这里而不是迁移一遍存储：存储有好几处（上次选择、会话里记的模型、
     * effortRejectedFor），每处都补一遍迁移必然漏一个；每次读都过 [find] 就不会漏。
     */
    private val ALIASES = mapOf("step-5-preview" to "step-5")

    /**
     * 顺序照抄桌面端选择器：先是 Auto 与三档通用档位，再是具体模型。
     * 只放能在 agent 场景用（`supportsToolCall = true`）的模型；纯补全、文生图那类不放进来。
     *
     * 数据源是客户端本地缓存的整份 models 目录（`~/.workbuddy/local_storage` 里的 bootstrap），
     * 取其中 agent 的 `models[]` 顺序。**2026-12-14 对了一遍**（当天的缓存）：
     *  - 新上 `minimax-m4`（x0.35）、`glm-5.4`（x0.69）；
     *  - `step-5-preview` 转正为 `step-5`（见 [ALIASES]）；
     *  - 其余倍率未变，hy3 / hy4-preview 确认已下线，不在清单里。
     *
     * **这份清单仍会腐坏**：桌面端一改这边就落后。所以 [resolve] 必须能吞掉任何认不出的 id，
     * 而不是让一个野字符串把请求打废；自定义通道靠「拉取模型」现取，内置这份只能靠版本更新。
     *
     * 窗口口径：目录给的 `maxInputTokens` 是**上界**，不等于稳定可用——压缩阈值按它算会顶到
     * 96,000 字上限，窗口没这么大时每轮先吃一发 400。所以只有明确标过的才写 1M，
     * 其余按 128K 保守算（压得勤一点，但不会崩）。
     */
    val OPTIONS: List<Option> = listOf(
        Option("auto", "Auto", "", "自动匹配最优模型，倍率随之浮动"),
        Option("fast-model", "快速", "x0.15", "优先速度，适合简单任务"),
        Option("balanced-model", "均衡", "x0.50", "速度与质量兼顾"),
        Option("deep-model", "极致", "x1.00", "优先深度与准确性"),
        Option("hy4std", "Hy4", "x0.29", "最新旗舰，Agent 与多模态专长"),
        Option("hy4flash-free", "Hy4 flash", "x0.00", "轻量日常主力，活动档（以账单为准）"),
        Option("hy4flash", "Hy4 flash", "x0.03", "轻量高效，适合高频日常任务"),
        Option(
            "minimax-m4", "MiniMax-M4", "x0.35", "MiniMax 旗舰，办公与长程编码",
            contextTokens = 1_000_000,
        ),
        Option(
            "deepseek-v4.1-flash", "DeepSeek-V4.1-Flash", "x0.11", "1M 上下文，原生多模态",
            contextTokens = 1_000_000,
        ),
        Option(
            "glm-5.4", "GLM-5.4", "x0.69", "原生多模态，视觉理解与专业任务",
            contextTokens = 1_000_000,
        ),
        Option("glm-5.3", "GLM-5.3", "x0.69", "旗舰，复杂长程任务"),
        Option("glm-5.3-flash", "GLM-5.3-Flash", "x0.08", "原生多模态，便宜"),
        Option(
            "glm-5.2", "GLM-5.2", "x0.79", "1M 上下文，夜间 5 折",
            contextTokens = 1_000_000,
        ),
        Option("space-bunny", "Space-Bunny", "x0.08", "极快，原生多模态"),
        Option("minimax-m3.1-flash", "MiniMax-M3.1-Flash", "x0.08", "原生多模态"),
        Option(
            "kimi-k3.1-pro", "Kimi-K3.1-Pro", "x0.97", "Kimi 旗舰",
            contextTokens = 256_000,
        ),
        Option(
            "kimi-k3-1", "Kimi-K3", "x1.62", "最贵一档，前端与科研突出",
            contextTokens = 256_000,
        ),
        Option(
            "kimi-k2.8-preview", "Kimi-K2.8-Preview", "x0.77", "长程自主任务",
            contextTokens = 256_000,
        ),
        Option(
            "deepseek-v4-pro", "DeepSeek-V4-Pro", "x0.51", "旗舰，1M 上下文",
            contextTokens = 1_000_000,
        ),
        Option(
            "step-5", "Step-5", "x0.33", "新一代旗舰基模，软件工程与专业办公",
            contextTokens = 1_000_000,
        ),
        Option("mimo-v2.6-pro", "MiMo-V2.6-Pro", "x0.13", "长程复杂工作流"),
    )

    fun default(): Option = OPTIONS.first { it.id == DEFAULT_ID }

    /** 认别名。`step-5-preview` 这类改过名的老 id 也要能找到现在的项。 */
    fun find(id: String): Option? {
        val key = ALIASES[id] ?: id
        return OPTIONS.firstOrNull { it.id == key }
    }

    /**
     * 存储值可能来自旧版本、手改、或者服务端下线了某个模型，
     * 认不出来就落回默认，绝不让一个野字符串把请求打废。
     */
    fun resolve(id: String?): Option = find(id ?: "") ?: default()

    fun labelOf(id: String?): String = resolve(id).label

    fun indexOf(id: String?): Int {
        // 走 find 而不是直接比字符串：别名要指到「现在那一项」的位置，
        // 否则选择器打开时不会滚到用户实际在用的模型上
        val target = find(id ?: "")?.id ?: DEFAULT_ID
        val i = OPTIONS.indexOfFirst { it.id == target }
        return if (i >= 0) i else OPTIONS.indexOfFirst { it.id == DEFAULT_ID }
    }
}
