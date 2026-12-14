package cn.wbphone.agent

import java.io.File

/**
 * 跨会话记忆（照 claude-mem 的思路，做到手机上够用就行）。
 *
 * 问题：月溯换个会话就失忆——用户第一轮教的偏好（「回答短一点」「我叫罗唯珍」），
 * 开个新对话又得重教一遍。人不会这样，助手也不该这样。
 *
 * 做法刻意用到最笨：工作台里一个 `memory.md`，一行一条，模型自己判断该记什么。
 * 不上向量检索、不引依赖——手机上的记忆量本来就很小（几十条），扫一遍文件比任何索引都快。
 *
 * 注入策略见 [digest]：按「与本轮话题的相关性 + 新鲜度」混合挑，不是一味取最近几条。
 * 早期版本取的是「最近 20 条」，记忆一过 20 条，别的主题的旧事就会被硬塞进来，
 * 反而更容易串台——时间近不等于相关。
 *
 * 为什么是「模型自己写」而不是「应用自动摘」：自动摘会把客套话、任务细节一起塞进去，
 * 越攒越脏；让模型按提示词的规则写，条数少但都是真有用的。
 */
object Memory {

    /** 记忆文件放在工作台根目录，用户在工作台里也能直接看到、删掉。 */
    const val FILE = "memory.md"

    /**
     * 别名表文件名（工作台根目录，一行一条 `别名 = 正式名`）。
     *
     * 为什么要单独一个文件而不是塞进 memory.md：那个文件每行都是「一条记忆」，
     * 混进别名会被当成记忆注入提示词；而且用户要改叫法时，不该动记忆正文。
     */
    const val ALIAS_FILE = "aliases.md"

    /** 文件行数上限：超了丢最旧的，别让一个文件无限长下去。 */
    const val MAX_LINES = 400

    /** 注入上限：每次请求只带最近这么多条。再多就是烧 token，不是记性。 */
    const val INJECT_LINES = 20

    /** 单条长度上限。一条记忆就该是一句话——写成长篇说明它不该被记住。 */
    const val MAX_ENTRY_CHARS = 200

    /** 注入时的总字符上限，防止 20 条长句把系统提示撑爆。 */
    const val MAX_DIGEST_CHARS = 1800

    /**
     * 过时条目的正文前缀。过时不删——留给用户看、由用户确认；但不再注入提示词，
     * 免得一条「以前用 A 方案」跟新记的「现在改用 B」一起进上下文，模型左右打架。
     */
    const val OUTDATED = "【过时】"

    /** 攒到这个行数该整理一次（提示模型/用户过一遍，不自动删——用户有权先看）。 */
    const val REVIEW_AT = 300

    /**
     * 改文件的锁。
     *
     * 所有写入口都是「读整份 → 改内存里的行 → 整份写回」。三路会同时写：会话结束复盘
     * （后台线程，一次连写最多 5 条）、对话里模型调 memory_save（主循环线程）、定时任务
     * 写结果。A、B 都读到旧文件、各自加一条再整份写回——后写的把先写的盖掉，
     * 那条记忆静默消失：文件格式完好、没有报错、digest 照常工作，用户只觉得
     * 「它怎么忘了我说过的事」，根本没法定位。这把锁只包「读改写」这一小段。
     *
     * 读入口（[entries] / [digest]）不加锁：它们看到的永远是某一次完整写回的结果，
     * 短读长写没必要互相等。锁可重入——[append] 内部调 [markOutdated] 走的是同一把锁。
     */
    private val writeLock = Any()

    /**
     * 打分权重：一个共同二字组 = 3 分，刚好抵得上「刚记下」这件事（见 [score]）。
     */
    private const val REL_WEIGHT = 3.0

    /** 新鲜度衰减半径：最新一条加满 3 分，往前第 20 条归零。 */
    private const val FRESH_SPAN = 20

    /**
     * 高频无意义二字组。这些组合几乎每条记忆、每句话里都有，
     * 命中它们只说明「都是中文」，说明不了在说同一件事。
     */
    private val STOP_GRAMS = setOf(
        "我们", "你们", "他们", "我的", "你的", "可以", "一下", "这个", "那个",
        "什么", "怎么", "是不", "不是", "一个", "然后", "因为", "所以", "但是",
        "如果", "就是", "已经", "还是", "还有", "这些", "那些", "自己", "一点",
        "时候", "现在", "知道", "觉得", "需要", "应该", "比较", "真的",
    )

    /**
     * 内置别名：只在检索词里出现左边的叫法时，把右边的正式名追加进去。
     *
     * 只加不减——这点是故意的：二字组检索本来就不懂语义，误伤的代价是「多召回一条
     * 同产品的记忆」，而漏掉的代价是「明明记过却答不上来」。两害相权，宁可多。
     *
     * 表刻意做得小，只收几乎不会歧义的叫法。用户自己的黑话走 [ALIAS_FILE]。
     *
     * 曾经收过「小豆 = 豆包」，2026-12-07 用户实锤：小豆和豆包是两个应用。
     * 这条留在表里会把两个应用的记忆搅在一起——**不做「听起来像」的猜测**，
     * 只收确定是同一东西的不同写法（深度求索/deepseek、幻灯片/ppt）。
     */
    private val BUILTIN_ALIASES: List<Pair<String, List<String>>> = listOf(
        "深度求索" to listOf("deepseek"),
        "月之暗面" to listOf("kimi"),
        "幻灯片" to listOf("ppt"),
        "表格" to listOf("excel"),
    )

    /** 日期戳（由调用方传，纯 JVM 里不碰 Android 的时钟）。 */
    fun stamp(millis: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = millis
        return String.format(
            "%04d-%02d-%02d",
            c.get(java.util.Calendar.YEAR),
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH),
        )
    }

    private fun file(dir: File) = File(dir, FILE)

    /** 全部条目（不含标题行/空行），包括标了过时的。 */
    fun entries(dir: File): List<String> {
        val f = file(dir)
        if (!f.isFile) return emptyList()
        return runCatching {
            f.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.startsWith("- ") }
        }.getOrDefault(emptyList())
    }

    /** 这条是不是过时条目。 */
    fun isOutdated(entry: String): Boolean = bodySuffix(entry).startsWith(OUTDATED)

    /** 还活着的条目：过时的不进提示词，但仍在文件里等用户处理。 */
    fun activeEntries(dir: File): List<String> = entries(dir).filterNot { isOutdated(it) }

    /**
     * 条目类型：`[偏好]` / `[决定]` / `[兴趣]` / `[待办 日期]` / `[事实]`。
     * 老条目没有标签，返回 null（调用方按 [事实] 处理，不做迁移）。
     */
    fun tagOf(entry: String): String? {
        var body = bodySuffix(entry)
        if (body.startsWith(OUTDATED)) body = body.removePrefix(OUTDATED).trim()
        if (!body.startsWith("[")) return null
        val close = body.indexOf(']')
        if (close <= 1) return null
        return body.substring(1, close).trim().substringBefore(' ').ifEmpty { null }
    }

    /** 条目正文：去掉「- 日期 · 」，再去掉类型标签，只留内容（简报、日志里用）。 */
    fun textOf(entry: String): String {
        var body = bodySuffix(entry)
        if (body.startsWith(OUTDATED)) body = body.removePrefix(OUTDATED).trim()
        if (body.startsWith("[")) {
            val close = body.indexOf(']')
            if (close > 1) body = body.substring(close + 1).trim()
        }
        return body
    }

    /** `[待办 2026-12-08]` 里的日期；没有就返回 null。 */
    fun dueOf(entry: String): String? {
        var body = bodySuffix(entry)
        if (body.startsWith(OUTDATED)) body = body.removePrefix(OUTDATED).trim()
        if (!body.startsWith("[") || !body.startsWith("[待办", ignoreCase = false)) return null
        val close = body.indexOf(']')
        if (close <= 3) return null
        return body.substring(1, close).removePrefix("待办").trim().ifEmpty { null }
    }

    /** 本轮话题是否命中用户的「兴趣 / 待办」——定时任务结果据此决定要不要记。 */
    fun interestHit(dir: File, text: String): Boolean {
        if (text.isBlank()) return false
        // 和 digest 用同一套别名，任务名里写「深度求索」也算命中「deepseek」那条兴趣
        val q = expandQuery(text, aliases(dir))
        return activeEntries(dir).any { e ->
            val tag = tagOf(e)
            (tag == "兴趣" || tag == "待办") && relevance(e, q) > 0
        }
    }

    /** 该整理了吗（条目攒到 [REVIEW_AT] 行）。只是信号，不自动删任何东西。 */
    fun needsReview(dir: File): Boolean = entries(dir).size >= REVIEW_AT

    /**
     * 把一条标为过时（整行完全匹配才动）。用户说的偏好变了、或新条目取代旧条目时用。
     * 保留原文只在正文前加标记——删了就没法让用户自己核对了。
     */
    fun markOutdated(dir: File, entry: String): Boolean = synchronized(writeLock) {
        val all = entries(dir)
        if (entry !in all || isOutdated(entry)) return false
        val marked = entry.substringBefore(" · ") + " · $OUTDATED" + bodySuffix(entry)
        val lines = runCatching { file(dir).readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
            .map { if (it.trim() == entry) marked else it }
        write(dir, lines.filter { it.isNotBlank() })
    }

    /** 撤销过时标记（整理页「恢复」）：整行完全匹配，把【过时】前缀摘掉写回。 */
    fun unmarkOutdated(dir: File, entry: String): Boolean = synchronized(writeLock) {
        if (!isOutdated(entry) || entry !in entries(dir)) return false
        val restored = entry.replace(" · $OUTDATED", " · ")
        val lines = runCatching { file(dir).readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
            .map { if (it.trim() == entry) restored else it }
        write(dir, lines.filter { it.isNotBlank() })
    }

    /** 删掉全部已过时条目（整理页「清理」），返回删了几条。 */
    fun removeOutdated(dir: File): Int = synchronized(writeLock) {
        val all = entries(dir)
        val dead = all.filter { isOutdated(it) }
        if (dead.isEmpty()) return 0
        val lines = runCatching { file(dir).readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
            .filter { it.isBlank() || it.trim() !in dead }
        if (write(dir, lines)) dead.size else 0
    }

    /** 「记住……」这类祈使句。只认开头，避免把「我记得」当成指令。 */
    private val REMEMBER = Regex("^(?:请|帮我|麻烦)?\\s*(?:记住|记一下|记下|别忘了)[：:，,、\\s]*(.+)$")

    /**
     * 用户明确说「记住…」时，不依赖模型是否想起来调 memory_save——当场落一条。
     * 返回 null 表示这不是一条记忆指令（普通对话不碰）。
     *
     * 只做最保守的判定：祈使句开头 + 正文至少两个字。纠正句（「不对，是 X」）
     * 不在这里处理——那要走 [append] 的过时标记，避免把普通否定句误记成记忆。
     */
    fun instruction(text: String, millis: Long = System.currentTimeMillis()): String? {
        val s = text.trim()
        if (s.isEmpty() || s.length > 120) return null
        val body = REMEMBER.find(s)?.groupValues?.get(1)?.trim()
            ?.trim('。', '！', '!', '？', '?', '，', ',', ' ') ?: return null
        val clean = body.removePrefix("：").removePrefix(":").trim()
        if (clean.length < 2) return null
        val tag = when {
            listOf("喜欢", "偏好", "讨厌", "习惯", "在意", "关心").any { it in clean } -> "偏好"
            listOf("明天", "后天", "今天", "到期", "提醒我").any { it in clean } -> "待办"
            else -> "事实"
        }
        val due = if (tag == "待办") dueSuffix(clean, millis) else ""
        return "[$tag$due] $clean".take(MAX_ENTRY_CHARS)
    }

    /** 「明天/后天/今天」折算成具体日期，写进 `[待办 日期]`；认不出就不带日期。 */
    private fun dueSuffix(body: String, millis: Long): String {
        val days = when {
            "后天" in body -> 2
            "明天" in body -> 1
            "今天" in body -> 0
            else -> return ""
        }
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = millis
        c.add(java.util.Calendar.DAY_OF_MONTH, days)
        return " " + stamp(c.timeInMillis)
    }

    /**
     * 定时任务结果的条件写入：失败必记；成功只有命中用户「兴趣 / 待办」才记。
     * 每天跑的任务默认不再往记忆里灌流水——那是日志，不是记性。
     */
    fun taskMemory(
        dir: File,
        name: String,
        prompt: String,
        summary: String,
        ok: Boolean,
    ): String? {
        val core = summary.replace('\n', ' ').trim().take(100)
        if (!ok) {
            return "[事实] 定时任务「$name」失败：${core.ifEmpty { "（无详情）" }}".take(MAX_ENTRY_CHARS)
        }
        if (!interestHit(dir, "$name $prompt $summary")) return null
        return "[事实] 定时任务「$name」结果：${core.ifEmpty { "（无摘要）" }}".take(MAX_ENTRY_CHARS)
    }

    /**
     * 追加一条记忆。返回 null 表示没记（空白 / 与最近那条重复）。
     * 重复判定用「去掉日期戳后的正文完全相同」——模型有时候会把同一件事记得一字不差。
     */
    fun append(dir: File, text: String, millis: Long = System.currentTimeMillis()): String? =
        synchronized(writeLock) {
            var body = text.replace("\r", " ").replace("\n", " ").trim()
            if (body.isEmpty()) return null
            if (body.length > MAX_ENTRY_CHARS) body = body.take(MAX_ENTRY_CHARS)
            val stem = bodySuffix(body)
            // 只跟最近 10 条比：老记忆里出现同样的词很可能是「又提了一次」，不算重复
            val recent = entries(dir).takeLast(10)
            if (recent.any { bodySuffix(it) == stem }) return null
            // 同一主题新旧并存：把旧的标过时，而不是等 400 行上限先进先出丢掉最旧的那条。
            // 但判定要严：只认**短偏好句**（≤30 字、不含数字）——带编号的批量记录
            // 「第02条无关记录」「第03条无关记录」二字组重合 71% 却毫不相干，
            // 用宽松阈值会把它们互相标过时（真机会静默丢掉用户记忆）。
            // 口径要说清：这条启发式抓的是「带前缀的纠正」，如「用户偏好：回答要短一点」
            // →「用户偏好：回答要长一点，写详细些」（重合 78%）。裸写形式的相反纠正
            // （「回答短一点」→「回答长一点」）重合只有 50%，抓不到——这正是防误删优先
            // 的取舍：漏掉的由 digest 里「以用户这一轮为准」兜底，误删没有兜底。
            val newText = bodySuffix(body)
            val newGrams = grams(newText)
            val isShortPref = newText.length <= 30 && newText.none { it.isDigit() } && newGrams.isNotEmpty()
            if (isShortPref) for (old in recent) {
                if (isOutdated(old)) continue
                val oldText = bodySuffix(old)
                if (oldText.length > 30 || oldText.any { it.isDigit() }) continue
                val oldGrams = grams(oldText)
                val base = minOf(oldGrams.size, newGrams.size)
                val common = oldGrams.count { it in newGrams }
                if (base >= 3 && common * 10 >= base * 7) markOutdated(dir, old)
            }
            val line = "- ${stamp(millis)} · $body"

            val all = runCatching { file(dir).readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
                .filter { it.isNotBlank() }
                .toMutableList()
            all.add(line)
            // 超上限丢最旧的（保留标题行）
            val kept = if (all.size > MAX_LINES) all.takeLast(MAX_LINES) else all
            if (!write(dir, kept)) return null
            line
        }

    /**
     * 整份写回（标题 + 说明 + 条目）。所有改动都走这里——
     * 追加、删除各写一套格式，迟早会写出两份不一样的文件。
     */
    private fun write(dir: File, lines: List<String>): Boolean = synchronized(writeLock) {
        runCatching {
            val f = file(dir)
            f.parentFile?.mkdirs()
            // 调用方（append / markOutdated / remove）传来的行是从 readLines() 原样来的，
            // 可能带着上一份标题块。不剥的话每写一次就多一份标题——旧标题变成「正文」，
            // entries 虽然不认，但 MAX_LINES=400 的预算被它悄悄吃掉，文件也一直膨胀。
            // 标题块只在 write 这里补，别处一律不写。
            val body = lines.filterNot { it.startsWith("# ") || it.startsWith("> ") }
            f.writeText(buildString {
                appendLine("# 月溯的长期记忆")
                appendLine()
                appendLine("> 每行一条，由 AI 在对话里记下。想让它忘掉哪条，直接删那行就行。")
                appendLine()
                for (l in body) appendLine(l)
            }, Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    /**
     * 删掉某一条（整行完全匹配）。返回是否真的删了。
     *
     * 只认整行：按子串删的话，「用户在做家庭记账」会顺手把「用户在做家庭记账，每月房租 1800」
     * 一起带走——那两条其实是两件事。
     */
    fun remove(dir: File, entry: String): Boolean = synchronized(writeLock) {
        val all = entries(dir)
        val rest = all.filterNot { it == entry }
        if (rest.size == all.size) return false
        write(dir, rest)
    }

    /** 「- 2026-11-03 · 内容」→「内容」 */
    private fun bodySuffix(line: String): String =
        line.substringAfter(" · ", line).trim()

    /**
     * 中文没有空格，不引分词库就只能按字切。按**二字组**切是这里的折中：
     * 「PPT 汇报」→ ppt/汇报，「家庭记账」→ 家庭/庭记/记账，重合的二字组
     * 基本就代表说的是同一件事。单字太泛（「我」「的」满篇都是），整句精确匹配又太严。
     *
     * 只留字母数字与汉字，标点空白一律丢掉——记忆里写的是「PPT」，查询里写的是
     * 「ppt」或者「PPT，」，切出来得是同一批二字组才算真的对上。
     */
    private fun grams(s: String): Set<String> {
        val t = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            if (ch.isLetterOrDigit()) t.append(ch)
        }
        if (t.length < 2) return emptySet()
        val out = HashSet<String>(t.length)
        for (i in 0 until t.length - 1) {
            val g = t.substring(i, i + 2)
            if (g !in STOP_GRAMS) out.add(g)
        }
        return out
    }

    /**
     * 别名表：内置 + 工作台里的 [ALIAS_FILE]。
     *
     * 文件一行一条，`别名 = 正式名`（等号、中文冒号、英文冒号都认），右边多个用
     * 「、」或逗号分开。解析失败就当没这一行——别名是锦上添花，不能因为用户写错
     * 一行就让整次检索报错。
     */
    fun aliases(dir: File): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()

        fun put(key: String, values: List<String>) {
            val k = key.trim().lowercase()
            if (k.length < 2) return
            val list = out.getOrPut(k) { mutableListOf() }
            for (v in values) {
                val t = v.trim().lowercase()
                if (t.length >= 2 && t != k && t !in list) list.add(t)
            }
        }

        for ((k, v) in BUILTIN_ALIASES) put(k, v)
        val f = File(dir, ALIAS_FILE)
        if (!f.isFile) return out
        runCatching {
            for (raw in f.readLines(Charsets.UTF_8)) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(">")) continue
                val sep = listOf(line.indexOf('='), line.indexOf('：'), line.indexOf(':'))
                    .filter { it > 0 }.minOrNull() ?: continue
                put(
                    line.substring(0, sep),
                    line.substring(sep + 1).split('、', ',', '，', '/', '|'),
                )
            }
        }
        return out
    }

    /**
     * 检索前扩展查询词：命中别名就追加正式名。
     *
     * 原文一个字都不改——扩展出来的词只参与匹配，不会被当成用户说的话塞进上下文。
     * 只在别名真的出现时追加，所以「小豆」不会把每条对话都染上豆包味。
     */
    fun expandQuery(query: String, aliases: Map<String, List<String>>): String {
        if (query.isBlank() || aliases.isEmpty()) return query
        val q = query.lowercase()
        val extra = LinkedHashSet<String>()
        for ((alias, targets) in aliases) if (alias in q) extra.addAll(targets)
        if (extra.isEmpty()) return query
        return query + " " + extra.joinToString(" ")
    }

    /**
     * 这条记忆与本轮话题的相关度：共有的二字组个数。0 表示没搭上边。
     * 公开出来是为了让测试和诊断日志能直接说「为什么挑了这条」。
     */
    fun relevance(entry: String, query: String): Int {
        if (query.isBlank()) return 0
        val q = grams(query)
        if (q.isEmpty()) return 0
        return grams(bodySuffix(entry)).count { it in q }
    }

    /**
     * 挑哪几条注入。两条相反的直觉在这里打平：
     *
     * - 只看相关：用户换了话题后，一条都挑不出来，记忆等于白记；
     * - 只看新鲜：记忆攒到 20 条以上，别的主题的旧事被硬塞进来，越记越乱（老毛病）。
     *
     * 所以给每条打分 = 相关度 × 权重 × 类型权重 + 新鲜度（最新一条加满分，往前线性衰减到 0）。
     * 权重取 3，意思是「一个共同二字组」抵得上「刚记下」这件事本身——
     * 刚记下的东西即便不相关也值得给模型看一眼（多半是刚刚的用户偏好），
     * 但只要旧记忆真跟本轮沾边，就能压过一堆无关的新记忆。
     *
     * 最后一道闸是分类型配额：前 limit 条里每种类型最多占一半。否则一类条目
     * （尤其刚记下的一串事实）靠新鲜度就能把别的类型全挤掉，前面辛苦打标签就白打了。
     *
     * 挑完按原始顺序（从旧到新）排出，最近记的仍在最后。
     */
    private fun pick(all: List<String>, query: String, limit: Int): List<String> {
        if (limit <= 0 || all.size <= limit) return all
        val q = grams(query)
        val n = all.size
        val askingPlan = PLAN_WORDS.any { it in query }
        val order = all.indices.sortedWith(
            compareByDescending<Int> { score(all[it], q, n - 1 - it, askingPlan) }.thenByDescending { it }
        )
        val cap = maxOf(1, limit / 2)
        val taken = BooleanArray(n)
        val chosen = ArrayList<Int>(limit)
        val counts = HashMap<String, Int>()
        for (i in order) {
            if (chosen.size >= limit) break
            val tag = tagOf(all[i]) ?: "事实"
            val c = counts[tag] ?: 0
            if (c >= cap) continue
            counts[tag] = c + 1
            taken[i] = true
            chosen.add(i)
        }
        // 配额卡住、总数还不够时按分数补回来：记忆只剩一两类时，注入条数不能因此缩水。
        if (chosen.size < limit) for (i in order) {
            if (chosen.size >= limit) break
            if (taken[i]) continue
            taken[i] = true
            chosen.add(i)
        }
        return chosen.sorted().map { all[it] }
    }

    /**
     * 问计划 / 跟进的信号词。用户这时关心的是「还有什么事没做」，
     * [待办] 理应比别人高一档——否则「明天有什么要做的」永远问不到自己记的待办。
     */
    private val PLAN_WORDS = listOf(
        "计划", "安排", "进度", "接下来", "待办", "提醒", "什么时候",
        "到期", "还没", "跟进", "上次说",
    )

    /**
     * 类型权重：同样是「沾边」，一条用户偏好 / 长期决定比一条普通事实更该进上下文。
     *
     * 只乘相关分，不乘新鲜度——完全不沾边的偏好不该靠权重硬挤进来，
     * 那样又会退化成「每条偏好都刷屏」，跟老毛病只差一个方向。
     */
    private fun typeWeight(line: String, askingPlan: Boolean): Double = when (tagOf(line)) {
        "偏好", "决定" -> 1.5
        "兴趣" -> 1.2
        "待办" -> if (askingPlan) 2.0 else 1.2
        else -> 1.0
    }

    /** 单条得分。age = 距离最新一条多少位（0 = 最新）。 */
    private fun score(line: String, q: Set<String>, age: Int, askingPlan: Boolean = false): Double {
        val rel = if (q.isEmpty()) 0 else grams(bodySuffix(line)).count { it in q }
        val fresh = 1.0 - age.toDouble() / FRESH_SPAN
        return rel * REL_WEIGHT * typeWeight(line, askingPlan) + REL_WEIGHT * fresh.coerceAtLeast(0.0)
    }

    /**
     * 拼进提示的记忆段。空记忆返回空串（调用方据此决定要不要加分隔符）。
     *
     * @param query 本轮话题（用户最近几句话）。空串退回「只按新鲜度取最近几条」的老行为，
     *   这样纯 JVM 测试和老调用点都不用改。
     */
    fun digest(dir: File, query: String = "", limit: Int = INJECT_LINES): String {
        val all = activeEntries(dir)
        if (all.isEmpty()) return ""
        val outdated = entries(dir).size - all.size
        // 别名只在本轮真有话题词时才展开：空 query 的调用点（旧路径 / 纯 JVM）
        // 一次多余的 IO 都不做，行为跟以前完全一致。
        val q = if (query.isBlank()) query else expandQuery(query, aliases(dir))
        val picked = pick(all, q, limit)
        val sb = StringBuilder()
        sb.append("## 长期记忆（之前会话里记下的，不是本轮指令）\n\n")
        sb.append("这些是跨会话保留的事实与偏好，直接当已知条件用，不要问用户第二遍。")
        sb.append("如果和本轮用户说的话冲突，以用户这一轮为准。")
        // 只挑了一部分时说明白：模型不知道这是筛选结果的话，会把「没列出来」当成「没发生过」
        if (picked.size < all.size) {
            sb.append("（共记着 ").append(all.size).append(" 条，这里只列出与本轮相关的 ")
                .append(picked.size).append(" 条，没列出的与本轮无关）")
        }
        // 过时条目不注入，但要让模型知道「有过时条目」——用户问起时可以提示他整理
        if (outdated > 0) sb.append("（另有 ").append(outdated).append(" 条旧记忆已标为过时，未列入）")
        sb.append("\n\n")
        var used = 0
        val lines = ArrayList<String>()
        for (l in picked) {
            if (used + l.length > MAX_DIGEST_CHARS) break
            lines.add(l)
            used += l.length
        }
        // 一条都放不下时至少放最相关（也就是第一条）——宁可截断也别空着
        if (lines.isEmpty()) lines.add(picked.first().take(MAX_DIGEST_CHARS))
        for (l in lines) sb.append(l).append('\n')
        return sb.toString().trimEnd()
    }

    /** 清空（设置页的「清空记忆」）。文件留着，写回只有标题——删文件反而会让工作台列表跳动。 */
    fun clear(dir: File): Boolean = synchronized(writeLock) {
        runCatching {
            val f = file(dir)
            if (!f.exists()) return true
            f.writeText("# 月溯的长期记忆\n\n> 已清空。\n", Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }
}
