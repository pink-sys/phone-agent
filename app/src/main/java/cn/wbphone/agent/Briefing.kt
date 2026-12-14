package cn.wbphone.agent

/**
 * 每早简报的「说什么」部分——纯规则、不碰 Android，测试里直接跑。
 *
 * 为什么纯代码、不调模型：每天早一次模型调用，一年 365 次只为说三句话；而
 * 「哪条待办今天到期」「热榜哪条对上我的兴趣」本质是字符串能不能对上，不需要理解。
 * 真需要解释的时候，用户点通知进来问一句就行——那一次调用是用户选的，不是我们替他烧的。
 *
 * 调度、通知、开关同步在 [BriefingRunner]（依赖 Android，不进纯 JVM 测试）。
 */
object Briefing {

    /** 固定 id：代码分支只看这个，用户给任务改名也照跑。 */
    const val TASK_ID = "briefing-daily"

    const val TASK_NAME = "每早简报"

    /** 默认时间。用户在定时任务里能改——改了就按他的来（[BriefingRunner.sync] 只补不改）。 */
    const val DEFAULT_TIME = "08:00"

    /** 任务卡上的说明，也是这活儿的口径：没有值得说的就不响。 */
    const val PROMPT = "（内置任务，由代码执行，不用模型）每天早上看一遍：" +
        "今天到期的待办、你关注的话题在今天热榜上的命中。有值得说的才提醒，没有就安静。"

    /** 通知 id 与「任务完成」分开，免得两条通知互相覆盖。 */
    const val NOTIFY_ID = 0x0B2

    /** 通知里最多说几件。超过三件就不是简报，是列表。 */
    const val MAX_LINES = 3

    data class Plan(val title: String, val lines: List<String>) {
        val isEmpty: Boolean get() = lines.isEmpty()
    }

    /**
     * 攒简报（纯函数，JVM 可测）。
     *
     * 排序即优先级：已过期的待办 > 今天到期的 > 兴趣命中。前两类是用户自己说过
     * 「到时候提醒我」的事，漏了就是失约；热点只是顺带的谈资。
     *
     * @param entries memory.md 里的活跃条目（整行，带日期戳和标签）
     * @param hotTitles 当天热榜标题（没有缓存就空）
     * @param today 今天日期 `2026-12-07`
     * @param aliases 别名表：同一个东西的两种写法靠它接上
     */
    fun compose(
        entries: List<String>,
        hotTitles: List<String>,
        today: String,
        aliases: Map<String, List<String>> = emptyMap(),
    ): Plan {
        val lines = ArrayList<String>()
        val seen = HashSet<String>()

        fun add(text: String) {
            // 热榜标题重复很常见（多平台同时转同一件事）
            if (seen.add(text.take(40))) lines.add(text)
        }

        // 1) 待办：过期 + 今天到期。ISO 日期的字典序就是时间序，不用解析成 Date。
        for (e in entries) {
            if (Memory.tagOf(e) != "待办") continue
            val due = Memory.dueOf(e) ?: continue
            val body = Memory.textOf(e).take(60)
            when {
                due < today -> add("已过期（原定 $due）：$body")
                due == today -> add("今天到期：$body")
            }
        }

        // 2) 兴趣 × 热榜。带标题比「你关注的 XX 上热搜了」有用——用户要的是那件事本身。
        if (hotTitles.isNotEmpty()) {
            for (e in entries) {
                if (Memory.tagOf(e) != "兴趣") continue
                val body = Memory.textOf(e)
                val q = Memory.expandQuery(body, aliases)
                val hit = hotTitles.firstOrNull { Memory.relevance(q, it) > 0 } ?: continue
                add("你关注「$body」：热榜上「$hit」")
            }
        }

        if (lines.isEmpty()) return Plan("", emptyList())
        val shown = lines.take(MAX_LINES)
        val title = if (lines.size > shown.size) {
            "早，${shown.size} 件事（还有 ${lines.size - shown.size} 件）"
        } else {
            "早，今天有 ${shown.size} 件事"
        }
        return Plan(title, shown)
    }
}
