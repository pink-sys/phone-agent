package cn.wbphone.agent

import android.content.Context

/**
 * 联网搜索的两把 key：Tavily / Keenable。**用户在设置里自己填**，不再编进 APK。
 *
 * 为什么必须搬家：APK 里的字符串能被原样抠出来，key 编进 dex 就等于公开。
 * 之前公开仓库停更在 1.5.x，根子就在这里——一推送，key 就跟着进历史，
 * 谁都能拿去烧额度。现在包里没有任何真 key，仓库里也没有，填不填由用的人决定。
 *
 * 存法和自定义通道的 key 同一套：[Vault]，AES-256/GCM，密钥在 AndroidKeyStore 的 TEE 里。
 * 这里刻意不缓存在内存里（除了 Vault 自己的进程内缓存）——搜索是低频动作，
 * 每次读一下几十毫秒，换来的是「改完立刻生效」，不用重启进程。
 *
 * 什么都没填也不是不能用：走免 key 公共端点（3 秒上限、连续失败冷却 10 分钟，
 * 见 [SearchFallback]），再不行落到网页抓取链路。质量差一截，但搜索不会哑。
 */
object SearchKeys {

    const val TAVILY = "search-tavily"
    const val KEENABLE = "search-keenable"

    /** 界面上按这个顺序列，label/hint 只用于展示。 */
    data class Item(val id: String, val label: String, val hint: String, val site: String)

    val ALL: List<Item> = listOf(
        Item(TAVILY, "Tavily", "中文内容、国内新闻的主选", "https://app.tavily.com"),
        Item(KEENABLE, "Keenable", "英文资料、模型评测对比", "https://keenable.ai"),
    )

    fun byId(id: String): Item? = ALL.firstOrNull { it.id == id }

    /** 读 key。没填 / 解不开 / 只填了空白，一律返回空串（调用方按「没配」处理）。 */
    fun get(context: Context?, which: String): String {
        val c = context ?: return ""
        return Vault.get(c, which)?.trim().orEmpty()
    }

    fun has(context: Context?, which: String): Boolean = get(context, which).isNotEmpty()

    fun set(context: Context?, which: String, raw: String) {
        val c = context ?: return
        val v = clean(raw)
        if (v.isEmpty()) Vault.remove(c, which) else Vault.put(c, which, v)
    }

    fun clear(context: Context?, which: String) {
        context?.let { Vault.remove(it, which) }
    }

    /** 两家都没填 = 走免 key + 抓取链。设置页摘要和启动日志都用这个判断。 */
    fun configured(context: Context?): Boolean = ALL.any { has(context, it.id) }

    /**
     * 归一化用户粘进来的东西。
     *
     * 真机上见得最多的三种粘法：带引号、前面多一段 `Bearer `、前后带换行
     * （从网页/终端复制常见）。这些直接拿去发请求会 401，而报错信息只说
     * 「key 无效」，用户根本想不到是多了个引号。
     */
    fun clean(raw: String): String {
        var s = raw.trim().trim('"', '\'').trim()
        if (s.startsWith("Bearer ", ignoreCase = true)) s = s.substring(7).trim()
        // 只填一行的 key：中间有空白一定是粘错了（换行、空格），取第一段
        if (s.any { it == '\n' || it == '\r' }) s = s.lineSequence().firstOrNull()?.trim().orEmpty()
        return s
    }

    /**
     * 格式提示（不拦保存）。Tavily 的 key 一律以 `tvly-` 开头，
     * 贴错成别的平台 key 时至少让用户看见一句，而不是等搜索 401 再回来怀疑人生。
     */
    fun formatWarning(which: String, key: String): String? {
        val k = clean(key)
        if (k.isEmpty()) return null
        return when (which) {
            TAVILY -> if (!k.startsWith("tvly-"))
                "Tavily 的 key 一般以 tvly- 开头，确认没粘成别家的" else null
            KEENABLE -> if (!k.startsWith("keen_"))
                "Keenable 的 key 一般以 keen_ 开头，确认没粘错" else null
            else -> null
        }
    }

    /** 设置页那一行的摘要。 */
    fun summary(context: Context?): String {
        val filled = ALL.filter { has(context, it.id) }.map { it.label }
        return when {
            filled.isEmpty() -> "未填 · 免 key + 网页抓取"
            filled.size == ALL.size -> "已填 ${filled.joinToString(" / ")}"
            else -> "已填 ${filled.joinToString(" / ")} · 其余走免 key"
        }
    }
}
