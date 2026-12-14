package cn.wbphone.agent

/**
 * 一条模型通道（Provider）。
 *
 * 之前 App 里只有一条路：WorkBuddy 的 `/v2/chat/completions` + 登录令牌。要让用户接自己的
 * OpenAI 兼容接口（天翼、DeepSeek、本机 ollama），差异其实只有四件事：**地址、路径、
 * 凭证放哪个头、模型清单与窗口**。全部收在这里，[CloudClient] 一行都不需要知道
 * 「这是谁的 key」——它只负责按给定方式发请求。
 *
 * 密钥不在这里。它由 [TokenSource] 在发请求那一刻现取，绝不进任何 data class：
 * 进了就会被 log、被序列化、被崩溃报告带走。这里只描述「怎么带凭证」。
 */
data class Provider(
    /** 稳定标识，进存储与日志。不能含 `/`——存储格式是 `providerId/modelId`。 */
    val id: String,
    /** 界面上显示的名字。 */
    val label: String,
    /** 根地址，可带结尾斜杠（[endpoint] 会归一）。 */
    val baseUrl: String,
    /** 请求路径。WorkBuddy 是 `/v2/chat/completions`，OpenAI 兼容网关多是 `/v1/chat/completions`。 */
    val path: String = DEFAULT_PATH,
    /** 凭证放哪儿。 */
    val auth: ProviderAuth = ProviderAuth.Bearer,
    /** 内置通道（WorkBuddy）。用户删不掉。 */
    val builtin: Boolean = false,
    /** 一句话说明，给设置页和选择列表用。 */
    val note: String = "",
    /** 这条通道下能选的模型。内置通道从 [ModelRegistry] 现取，这里留空。 */
    val models: List<ProviderModel> = emptyList(),
) {
    fun model(modelId: String): ProviderModel? = models.firstOrNull { it.id == modelId }

    /** 完整请求地址。baseUrl 的结尾斜杠和 path 的开头斜杠只留一个。 */
    fun endpoint(): String = baseUrl.trim().trimEnd('/') + "/" + path.trim().trimStart('/')

    /**
     * 用户填的地址能不能用来发请求。
     *
     * 只挡「根本发不出去」的：非 http(s)、空主机。不做联网校验——那是「测试连接」按钮的事，
     * 这里挡错了会让用户明明能用的地址存不进去。
     */
    fun addressLooksValid(): Boolean {
        val b = baseUrl.trim()
        if (!b.startsWith("http://") && !b.startsWith("https://")) return false
        val host = b.removePrefix("http://").removePrefix("https://").substringBefore('/')
        return host.isNotBlank() && !host.startsWith(":")
    }

    /**
     * 拉模型清单的路径（`GET {base}{这个}`）；推不出来返回 null。
     *
     * 只认「最后是 chat 或 chat/completions」这一种形状：`/v1/chat/completions` → `/v1/models`、
     * `/v2/chat/completions` → `/v2/models`、`/v1/chat` → `/v1/models`。
     *
     * 别的路径（`/api/generate`、自造网关的 `/chat`）结构不可猜。猜错的代价不是「多一次
     * 失败」——是把用户的 key 发去一个不存在的地址，回来一段 HTML 或者别人的 404，
     * 然后他以为 key 坏了。宁可在这里说「推不出来，手填」。
     */
    fun modelsPath(): String? {
        val p = "/" + path.trim().trim('/')
        val dir = when {
            p.endsWith("/chat/completions") -> p.removeSuffix("/chat/completions")
            p.endsWith("/chat") -> p.removeSuffix("/chat")
            else -> return null
        }
        return dir.trimEnd('/') + "/models"
    }

    fun modelsUrl(): String? = modelsPath()?.let { baseUrl.trim().trimEnd('/') + it }

    companion object {
        /** OpenAI 兼容接口的通用路径。用户不加 `/v1` 时按这个走。 */
        const val DEFAULT_PATH = "/v1/chat/completions"
    }
}

/**
 * 凭证放在哪个请求头。
 *
 * 只做「OpenAI 兼容 + 少数网关的私有头」这一档：真正换协议（Anthropic 的 messages、
 * Gemini 的 generateContent）不是改个头就行的——请求体和增量格式都不一样，
 * 硬塞进来只会让两边都半残。第一版只认能走同一套 SSE 解析的上游。
 */
sealed class ProviderAuth {
    /** `Authorization: Bearer <key>`。绝大多数网关。 */
    object Bearer : ProviderAuth()

    /** 自定义头名（`api-key`、`x-api-key` 之类），值不加 Bearer 前缀。 */
    data class Header(val name: String) : ProviderAuth()

    /** 不带凭证。本机 ollama / LM Studio。 */
    object None : ProviderAuth()

    /** 日志/界面里描述「怎么带」，绝不打印值。 */
    fun describe(): String = when (this) {
        Bearer -> "Authorization: Bearer"
        is Header -> "$name: ●●●●"
        None -> "不带凭证"
    }
}

/**
 * 自定义通道下的一个模型。
 *
 * 只有三件必须知道的事：发给上游的 id、窗口多大、看不看得懂图。
 * 少一个都出事——窗口不知道就没法算压缩阈值（见 [CompactionPolicy]），
 * 视觉不知道就会把图发给一个注定 400 的模型。
 */
data class ProviderModel(
    /** 请求体里 `model` 字段的值，原样发给上游。 */
    val id: String,
    /** 显示名，空则用 id。 */
    val label: String = "",
    val note: String = "",
    /** 上下文窗口（token）。用来算压缩阈值，填小了会压得太勤，填大了会撞 400。 */
    val contextTokens: Int = DEFAULT_CONTEXT,
    /** 能不能读图。false 时图片只落盘、不往这个模型发。 */
    val vision: Boolean = true,
) {
    /**
     * 显示名。没填就用 id，但去掉厂商前缀——`deepseek-ai/DeepSeek-V3` 在界面上
     * 写成 `DeepSeek-V3` 就够了，整串塞进胶囊会被截断，也读不出重点。
     */
    fun display(): String = label.ifBlank { id.substringAfterLast('/') }

    companion object {
        /**
         * 用户没填窗口时的保守值。
         *
         * 128K 是现在主流开源/商用模型的常见档位；填大了会把压缩阈值顶到上限（96,000 字），
         * 一旦真实窗口更小，每轮都会先吃一次 400 再由 L2 硬截断兜底——慢，但不至于崩。
         * 反过来填小只是压得勤一点。两害相权，宁小勿大，所以不取 1M。
         */
        const val DEFAULT_CONTEXT = 128_000
    }
}

/**
 * 「这次请求到底发给谁」的完整答案。
 *
 * 一个选择 = 通道 + 模型。拆开存会出「换了通道还用旧模型名」这类错配，
 * 所以存储值就是一个字符串 `providerId/modelId`，[ResolvedModel] 是它的解析结果。
 *
 * 同样不含密钥——[TokenSource] 在发请求时现取。
 */
data class ResolvedModel(
    val providerId: String,
    val providerLabel: String,
    val baseUrl: String,
    val path: String,
    val auth: ProviderAuth?,
    /** 发给上游的 model 字段。 */
    val modelId: String,
    val label: String,
    val credit: String = "",
    val note: String = "",
    val contextTokens: Int = ProviderModel.DEFAULT_CONTEXT,
    val vision: Boolean = true,
    /** 是不是内置 WorkBuddy 通道。计费、错误文案、网关行为都按它分叉。 */
    val builtin: Boolean = true,
) {
    fun endpoint(): String = baseUrl.trim().trimEnd('/') + "/" + path.trim().trimStart('/')

    /** 存储值。 */
    fun key(): String = Providers.encode(providerId, modelId)

    /**
     * 一行摘要。内置写「Hy4 flash · x0.00」——倍率原样显示，不翻成「免费」：
     * 活动一停服务端就改这个数，界面写死的「免费」不会跟着变（见 [ModelRegistry.Option.summary]）。
     * 自定义通道写「天翼 · Xing4.1」，不写倍率——那边没有倍率这回事。
     */
    fun summary(): String {
        val name = if (builtin) label else "$providerLabel · $label"
        return if (credit.isEmpty()) name else "$name · $credit"
    }

    /** 顶栏胶囊上的短标签。默认通道不加前缀，加了会截断（宽度只有屏宽 42%）。 */
    fun pill(): String = if (builtin) summary() else "$providerLabel·$label"
}

/**
 * 通道清单与选择解析。
 *
 * 纯 JVM：迁移（老值没有 `/`）、认不出落默认、通道被删后回落——这些最容易写错的判断
 * 全部在 harness 里钉死，不用真机点。
 */
object Providers {

    /** 内置通道 id。存储值里它永远存在，删不掉。 */
    const val WORKBUDDY = "workbuddy"

    val BUILTIN = Provider(
        id = WORKBUDDY,
        label = "WorkBuddy",
        baseUrl = Config.BASE_URL,
        path = Config.REQUEST_PATH,
        builtin = true,
        note = "默认通道，登录账号即可用，按倍率计费",
    )

    /** 内置 + 用户自定义。内置永远排第一，自定义里同 id 的一律丢弃（不能覆盖内置）。 */
    fun all(custom: List<Provider> = emptyList()): List<Provider> {
        val seen = HashSet<String>()
        seen.add(WORKBUDDY)
        val out = ArrayList<Provider>()
        out.add(BUILTIN)
        for (p in custom) {
            val id = p.id.trim()
            if (id.isEmpty() || id == WORKBUDDY) continue
            if (!seen.add(id)) continue
            out.add(p.copy(id = id, label = p.label.ifBlank { id }))
        }
        return out
    }

    fun find(providerId: String?, custom: List<Provider> = emptyList()): Provider? {
        val id = (providerId ?: "").trim()
        if (id.isEmpty()) return null
        return all(custom).firstOrNull { it.id == id }
    }

    fun encode(providerId: String, modelId: String): String =
        "${providerId.trim()}/${modelId.trim()}"

    /**
     * 拆存储值。
     *
     * 老版本存的是裸 model id（`hy4flash-free`），没有 `/`——必须当成 WorkBuddy 的模型，
     * 不然升级后所有人都会掉回默认模型。所以判据不是「有没有 `/`」，而是
     * **`/` 前面那段是不是一个已知的通道 id**：
     * 自定义模型的 id 常常自带斜杠（`deepseek-ai/DeepSeek-V3`），光看有没有 `/` 会切错。
     */
    fun decode(stored: String?, knownIds: Set<String>): Pair<String, String> {
        val s = (stored ?: "").trim()
        if (s.isEmpty()) return WORKBUDDY to ModelRegistry.DEFAULT_ID
        val i = s.indexOf('/')
        if (i > 0) {
            val head = s.substring(0, i)
            val tail = s.substring(i + 1).trim()
            if (head in knownIds && tail.isNotEmpty()) return head to tail
        }
        return WORKBUDDY to s
    }

    /** 解析存储值。通道或模型认不出来就整体落回默认——绝不把野字符串发出去。 */
    fun resolve(stored: String?, custom: List<Provider> = emptyList()): ResolvedModel {
        val ids = all(custom).map { it.id }.toSet()
        val (pid, mid) = decode(stored, ids)
        return build(pid, mid, custom)
    }

    fun build(providerId: String, modelId: String, custom: List<Provider> = emptyList()): ResolvedModel {
        val p = find(providerId, custom)
        // 通道被删了：不能拿一个空地址硬发。整体回落默认，界面下一次刷新就会显示默认模型。
        if (p == null) return builtin(ModelRegistry.resolve(null))
        if (p.builtin) return builtin(ModelRegistry.resolve(modelId))
        val m = p.model(modelId)
            // 模型被删了同理：落回默认通道的默认模型，别把旧模型名发给一条新通道
            ?: return builtin(ModelRegistry.resolve(null))
        return ResolvedModel(
            providerId = p.id,
            providerLabel = p.label,
            baseUrl = p.baseUrl,
            path = p.path,
            auth = p.auth,
            modelId = m.id,
            label = m.display(),
            credit = "",
            note = m.note,
            contextTokens = m.contextTokens,
            vision = m.vision,
            builtin = false,
        )
    }

    private fun builtin(o: ModelRegistry.Option): ResolvedModel = ResolvedModel(
        providerId = WORKBUDDY,
        providerLabel = BUILTIN.label,
        baseUrl = BUILTIN.baseUrl,
        path = BUILTIN.path,
        auth = BUILTIN.auth,
        modelId = o.id,
        label = o.label,
        credit = o.credit,
        note = o.note,
        contextTokens = o.contextTokens,
        vision = o.vision,
        builtin = true,
    )

    /** 某条通道下能选的模型。内置走 [ModelRegistry]，自定义走 `provider.models`。 */
    fun options(providerId: String, custom: List<Provider> = emptyList()): List<ResolvedModel> {
        val p = find(providerId, custom) ?: return emptyList()
        return if (p.builtin) ModelRegistry.OPTIONS.map { builtin(it) }
        else p.models.map { m ->
            ResolvedModel(
                providerId = p.id,
                providerLabel = p.label,
                baseUrl = p.baseUrl,
                path = p.path,
                auth = p.auth,
                modelId = m.id,
                label = m.display(),
                credit = "",
                note = m.note,
                contextTokens = m.contextTokens,
                vision = m.vision,
                builtin = false,
            )
        }
    }

    /**
     * 两个存储值指的是不是同一个模型。
     *
     * 专门用来比 `effortRejectedFor`：老值存裸 id、新值存 `providerId/modelId`，
     * 直接字符串相等会把「同一个模型」判成不同，于是每轮都白打一次注定失败的请求。
     */
    fun sameSelection(a: String?, b: String?, custom: List<Provider> = emptyList()): Boolean {
        val x = resolve(a, custom)
        val y = resolve(b, custom)
        return x.providerId == y.providerId && x.modelId == y.modelId
    }

    /** 自定义通道的 id 能不能用：非空、无 `/`、不撞内置名。 */
    fun validId(id: String, custom: List<Provider> = emptyList()): Boolean {
        val s = id.trim()
        if (s.isEmpty() || s.contains('/')) return false
        if (s == WORKBUDDY) return false
        return all(custom).none { it.id == s }
    }
}

/**
 * `GET {base}/models` 的响应解析。
 *
 * 放纯 JVM 的原因和 [ProviderLines] 一样：这里全是「上游给的东西不一定长成你以为的样子」
 * 的判断——空 data、HTML 错误页、`id: null`、`XingChenAGI/Xing4.1-Preview` 这种带斜杠的 id、
 * 401 的报错体。每一条都比正常路径更容易写错，而错了的表现都是「拉取按钮没反应」。
 *
 * 状态码一起传进来而不是在外面判：401 和「不是 JSON」给用户的建议完全不同
 * （前者换 key，后者改地址或手填），分开判就得在两处维护同一套话术。
 */
object ModelCatalog {

    sealed class Result {
        /** 拉到了。空列表也是成功——「对方说没有」和「请求没成」是两件事。 */
        data class Ok(val models: List<ProviderModel>) : Result()

        /** 拉失败。message 可以直接显示给人看。 */
        data class Fail(val message: String) : Result()
    }

    /** 防御性上限：正常网关几十个，给 2000 是防一份被代理塞了整站目录的响应。 */
    private const val MAX_MODELS = 2_000

    /** 报错时回显的字节数。整段 HTML 塞进对话框只会把关键那句挤出屏幕。 */
    private const val SNIPPET = 120

    fun parse(httpCode: Int, body: String): Result {
        if (httpCode == 401 || httpCode == 403) {
            return Result.Fail("这条通道不认这把 Key（HTTP $httpCode）。换一把再试，也可以直接手填模型名。")
        }
        if (httpCode !in 200..299) {
            return Result.Fail("对方回了 HTTP $httpCode：${snippet(body)}。可以先手填模型名继续用。")
        }
        val text = body.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return Result.Fail("对方回了个空响应，没给清单。")
        if (!text.startsWith("{")) {
            return Result.Fail("对方回的不是 JSON（像网页或网关提示页）：${snippet(text)}")
        }
        val root = runCatching { org.json.JSONObject(text) }.getOrNull()
            ?: return Result.Fail("返回的不是合法 JSON：${snippet(text)}")
        // 绝大多数是 data[]；少数网关把清单直接放 models[]，顺手认一下，不额外收钱
        val arr = root.optJSONArray("data") ?: root.optJSONArray("models")
            ?: return Result.Fail("返回里没有 data 数组——这个地址可能不是 OpenAI 兼容的 /models。")

        val out = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_MODELS) break
            val o = arr.optJSONObject(i) ?: continue
            // 不能直接 optString：Android 的 org.json 把显式 null 读成字符串 "null"
            // （1.7.85 那批「正文全是 null」就是同一个坑），那样清单里会多出一条叫 null 的模型
            val id = text(o, "id").ifEmpty { text(o, "name") }.trim()
            if (id.isEmpty() || !seen.add(id)) continue
            out.add(
                ProviderModel(
                    id = id,
                    label = text(o, "name").trim(),
                    note = text(o, "descriptionZh").trim().ifEmpty { text(o, "description").trim() },
                )
            )
        }
        return Result.Ok(out)
    }

    /**
     * 拉取结果 + 已经手填的清单 → 新清单。
     *
     * 两条规矩都是从「别把用户已经配好的东西弄丢」来的：
     *  1. 同一个 id 的窗口标注（`|64K`）与视觉开关**沿用旧的**——服务端的 /models 只回 id，
     *     拿它覆盖等于每次拉一次就把手填的窗口抹回 128K，压缩阈值跟着错；
     *  2. 手填了、但这次服务端没列出来的 id 原样保留。它们可能是别名、私有部署的模型名，
     *     或者这条网关的 /models 只返回一部分。拉取是「补全」，不是「以服务端为准重写」。
     */
    fun merge(
        picked: List<ProviderModel>,
        current: List<ProviderModel>,
        listed: Collection<String>,
    ): List<ProviderModel> {
        val old = current.associateBy { it.id }
        val listedIds = listed.toHashSet()
        val out = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        for (p in picked) {
            if (!seen.add(p.id)) continue
            val had = old[p.id]
            out.add(
                if (had == null) p
                else p.copy(
                    contextTokens = had.contextTokens,
                    vision = had.vision,
                    label = p.label.ifBlank { had.label },
                    note = p.note.ifBlank { had.note },
                )
            )
        }
        for (c in current) {
            if (c.id in seen || c.id in listedIds) continue
            out.add(c)
        }
        return out
    }

    private fun text(o: org.json.JSONObject, key: String): String =
        if (o.isNull(key)) "" else o.optString(key)

    private fun snippet(body: String): String {
        val s = body.replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return "（没有内容）"
        return if (s.length <= SNIPPET) s else s.take(SNIPPET) + "…"
    }
}

/**
 * 自定义通道里的模型清单，用多行文本编辑。
 *
 * 为什么是文本而不是「一条条加」的表单：用户从别处抄模型名时，手上就是一份列表
 * （`deepseek-chat`、`deepseek-reasoner`…）。让他一行行点「添加模型」、一个个粘贴，
 * 比直接贴一整段麻烦得多。代价是要解析，而解析最容易在两处写错：
 * 窗口单位和重复 id——所以放在纯 JVM 里，边界直接喂给 harness。
 *
 * 格式：一行一个，`id` 或 `id|窗口K`；`#` 开头是注释；空行忽略。
 * 重复 id 保留第一次（后面的静默丢掉，否则选择器里会出现两个同名项，选了也不知道是哪个）。
 */
object ProviderLines {

    fun parse(text: String): List<ProviderModel> {
        val out = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        for (raw in text.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val bar = line.indexOf('|')
            val id = (if (bar >= 0) line.substring(0, bar) else line).trim()
            if (id.isEmpty() || !seen.add(id)) continue
            val wRaw = if (bar >= 0) line.substring(bar + 1).trim() else ""
            // 「128K」「128k」「128000」都收：用户不会知道我们内部按 token 还是按 K 存
            val window = when {
                wRaw.isEmpty() -> ProviderModel.DEFAULT_CONTEXT
                else -> {
                    val k = wRaw.uppercase().removeSuffix("K").toIntOrNull()
                    when {
                        k == null || k <= 0 -> ProviderModel.DEFAULT_CONTEXT
                        wRaw.uppercase().endsWith("K") -> k * 1000
                        // 小于 10000 的纯数字按「K」理解：用户写 128 显然指 128K
                        k < 10_000 -> k * 1000
                        else -> k
                    }
                }
            }
            out.add(ProviderModel(id = id, contextTokens = window))
        }
        return out
    }

    /** 反向：把清单写回可编辑的文本（窗口是默认值时不写，免得整页都是 `|128`）。 */
    fun format(models: List<ProviderModel>): String = models.joinToString("\n") { m ->
        if (m.contextTokens == ProviderModel.DEFAULT_CONTEXT) m.id
        else m.id + "|" + (m.contextTokens / 1000) + "K"
    }
}

/**
 * 日志里的密钥脱敏。
 *
 * 放在纯 JVM 里而不是 [Vault]：Vault 引 AndroidKeyStore，编不进 harness；
 * 而这里恰恰是最该被钉死的——key 泄漏最常见的路径不是存储，是**上游把请求头
 * 原样回显在 400 错误体里**，然后被原样打进日志、被用户复制出来发给别人。
 *
 * 两条规则：形如 `sk-…` 的 key、`Bearer <长串>`。宁可能误伤一点，
 * 也不能漏——日志里出现一串真 key 的代价和出现一串 `***` 完全不对等。
 */
object KeyScrub {

    fun scrub(text: String): String {
        var s = KEY_LIKE.replace(text) { m -> mask(m.value) }
        s = KEEN_LIKE.replace(s) { m -> mask(m.value) }
        s = BEARER_LIKE.replace(s) { m -> "Bearer " + mask(m.groupValues[1]) }
        return s
    }

    private fun mask(v: String): String =
        if (v.length <= 8) "●●●●" else v.take(3) + "***" + v.takeLast(4)

    // tvly- 是 Tavily 的 key 形态：搜索改成本机自填以后，它和 sk- 一样属于「绝不能进日志」
    private val KEY_LIKE = Regex("""\b(?:sk|ak|key|pk|tvly)-[A-Za-z0-9_\-]{12,}""")

    // Keenable 的 key 是 keen_ 前缀 + 一长串十六进制，不带连字符，得单独一条
    private val KEEN_LIKE = Regex("""\bkeen_[A-Za-z0-9_]{16,}""")
    private val BEARER_LIKE = Regex("""Bearer\s+([A-Za-z0-9_\-\.]{20,})""")
}

/**
 * 自定义通道的本地编码（JSON）。
 *
 * 放纯 JVM 是因为「存进去再读出来必须一样」这件事最容易被手滑写坏：漏一个字段，
 * 用户配好的窗口大小、视觉能力就悄悄丢了，表现是「压缩阈值忽然不对」「图发出去 400」，
 * 没人会想到是序列化少写了一行。harness 里往返一遍就能钉死。
 *
 * **绝不包含密钥**：key 走 [Vault]（Keystore 加密），这里只有「这条通道长什么样」。
 */
object ProviderCodec {

    fun toJson(list: List<Provider>): String {
        val arr = org.json.JSONArray()
        for (p in list) {
            val o = org.json.JSONObject()
                .put("id", p.id)
                .put("label", p.label)
                .put("baseUrl", p.baseUrl)
                .put("path", p.path)
                .put("auth", encodeAuth(p.auth))
                .put("note", p.note)
            val ms = org.json.JSONArray()
            for (m in p.models) {
                ms.put(
                    org.json.JSONObject()
                        .put("id", m.id)
                        .put("label", m.label)
                        .put("note", m.note)
                        .put("contextTokens", m.contextTokens)
                        .put("vision", m.vision)
                )
            }
            o.put("models", ms)
            arr.put(o)
        }
        return arr.toString()
    }

    /** 读坏数据不抛：跳过坏条目、缺字段用默认值，最坏返回空表。宁可少一条通道，别让设置页崩。 */
    fun fromJson(raw: String?): List<Provider> {
        val s = (raw ?: "").trim()
        if (s.isEmpty()) return emptyList()
        val arr = runCatching { org.json.JSONArray(s) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Provider>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val base = o.optString("baseUrl").trim()
            if (id.isEmpty() || base.isEmpty()) continue
            val models = ArrayList<ProviderModel>()
            val ms = o.optJSONArray("models")
            if (ms != null) for (j in 0 until ms.length()) {
                val m = ms.optJSONObject(j) ?: continue
                val mid = m.optString("id").trim()
                if (mid.isEmpty()) continue
                models.add(
                    ProviderModel(
                        id = mid,
                        label = m.optString("label"),
                        note = m.optString("note"),
                        contextTokens = m.optInt(
                            "contextTokens", ProviderModel.DEFAULT_CONTEXT
                        ).takeIf { it > 0 } ?: ProviderModel.DEFAULT_CONTEXT,
                        // optBoolean 的默认值要显式给：字段缺失时是「能看图」，
                        // 和 ProviderModel 的默认一致，不会因为老数据缺字段突然禁图
                        vision = m.optBoolean("vision", true),
                    )
                )
            }
            out.add(
                Provider(
                    id = id,
                    label = o.optString("label").ifBlank { id },
                    baseUrl = base,
                    path = o.optString("path").ifBlank { Provider.DEFAULT_PATH },
                    auth = decodeAuth(o.optString("auth")),
                    note = o.optString("note"),
                    models = models,
                )
            )
        }
        return out
    }

    fun encodeAuth(a: ProviderAuth): String = when (a) {
        ProviderAuth.Bearer -> "bearer"
        ProviderAuth.None -> "none"
        is ProviderAuth.Header -> "header:" + a.name
    }

    fun decodeAuth(s: String?): ProviderAuth {
        val v = (s ?: "").trim()
        if (v == "none") return ProviderAuth.None
        if (v.startsWith("header:")) {
            val name = v.removePrefix("header:").trim()
            if (name.isNotEmpty()) return ProviderAuth.Header(name)
        }
        return ProviderAuth.Bearer
    }
}

