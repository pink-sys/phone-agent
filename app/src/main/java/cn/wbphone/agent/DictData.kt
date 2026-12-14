package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 「查词」卡的数据层：词条解析 + 本机词条缓存 + 发音地址拼装。
 *
 * 全部纯 JVM（只碰 org.json / java.io），桌面上就能测「服务端返回结构变了以后
 * 界面到底拿不拿得到释义」，不用真机试。接口形状是 2026-11 实测的：
 * `{found, entry:{word, phonetics{uk{text,audio},us{...}}, exam_tags[], definitions[{meaning}],
 * english_definitions[{part_of_speech,definition,examples[]}], word_forms[{name,value}],
 * phrases[{phrase,meaning}]}}`。
 */
data class WordEntry(
    val word: String,
    /** 音标（英/美），可能为空——没有就不画那一行。 */
    val phoneticUk: String,
    val phoneticUs: String,
    /** 考试标签（高中 / CET4 / IELTS…），取前几个当小标签。 */
    val tags: List<String>,
    /** 中文释义，形如「adj. 显著的，相当数量的」。 */
    val meanings: List<String>,
    /** 变形（比较级 / 过去式…）。 */
    val forms: List<Pair<String, String>>,
    /** 常见词组。 */
    val phrases: List<Pair<String, String>>,
    /** 英文例句（从 english_definitions 里捡几条，去重）。 */
    val examples: List<String>,
) {

    /** 封面 / toast 用的一句话释义。 */
    fun headline(): String = meanings.firstOrNull()?.takeIf { it.isNotBlank() } ?: "（暂无中文释义）"

    companion object {

        /** 把 lookup 工具返回的 body 解析成词条；`found=false` / 空 entry 返回 null。 */
        fun fromBody(body: JSONObject?): WordEntry? {
            if (body == null) return null
            if (body.has("found") && !body.optBoolean("found")) return null
            val entry = body.optJSONObject("entry") ?: body.optJSONObject("data") ?: body
            return fromJson(entry)
        }

        fun fromJson(o: JSONObject?): WordEntry? {
            if (o == null) return null
            val word = o.optString("word").trim()
            if (word.isEmpty()) return null

            val phonetics = o.optJSONObject("phonetics")
            val uk = phonetics?.optJSONObject("uk")?.optString("text").orEmpty()
            val us = phonetics?.optJSONObject("us")?.optString("text").orEmpty()

            val tags = mutableListOf<String>()
            o.optJSONArray("tags")?.let { arr -> tags += strList(arr) }
            o.optJSONArray("exam_tags")?.let { arr -> tags += strList(arr) }

            val meanings = mutableListOf<String>()
            o.optJSONArray("definitions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i)?.optString("meaning")
                        ?: arr.optJSONObject(i)?.optString("translation")
                        ?: arr.optString(i)
                    if (!s.isNullOrBlank()) meanings += s.trim()
                }
            }

            val forms = mutableListOf<Pair<String, String>>()
            o.optJSONArray("word_forms")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i) ?: continue
                    val name = f.optString("name")
                    val value = f.optString("value")
                    if (name.isNotEmpty() && value.isNotEmpty()) forms += name to value
                }
            }

            val phrases = mutableListOf<Pair<String, String>>()
            o.optJSONArray("phrases")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val text = p.optString("phrase")
                    val meaning = p.optString("meaning")
                    if (text.isNotEmpty()) phrases += text to meaning
                }
            }

            val examples = mutableListOf<String>()
            o.optJSONArray("english_definitions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    val ex = d.optJSONArray("examples") ?: continue
                    for (j in 0 until ex.length()) {
                        val s = ex.optString(j).trim()
                        if (s.isNotEmpty() && s !in examples) examples += s
                        if (examples.size >= 6) break
                    }
                    if (examples.size >= 6) break
                }
            }

            if (meanings.isEmpty() && forms.isEmpty() && phrases.isEmpty() && examples.isEmpty()) {
                // 只有词头、什么内容都没有：当没查到，界面走「换个词」而不是一张空卡
                return null
            }
            return WordEntry(word, uk, us, tags.distinct().take(5), meanings, forms, phrases, examples)
        }

        private fun strList(a: JSONArray): List<String> {
            val out = mutableListOf<String>()
            for (i in 0 until a.length()) {
                val s = a.optString(i).trim()
                if (s.isNotEmpty()) out += s
            }
            return out
        }
    }
}

/** 联想候选。 */
data class WordSuggestion(val word: String, val meaning: String)

/** 联想结果（一次查询的整包，带 query 方便丢弃过期回调）。 */
data class WordSuggest(val query: String, val items: List<WordSuggestion>) {
    companion object {
        /** `{query, count, suggestions:[{word,meaning}]}`。 */
        fun fromBody(body: JSONObject?): WordSuggest? {
            if (body == null) return null
            val q = body.optString("query").trim()
            val arr = body.optJSONArray("suggestions") ?: body.optJSONArray("items") ?: return null
            val items = mutableListOf<WordSuggestion>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val w = o.optString("word").trim()
                if (w.isEmpty()) continue
                items += WordSuggestion(w, o.optString("meaning").ifEmpty { o.optString("translation") })
            }
            return WordSuggest(q, items)
        }
    }
}

/** 「查词」卡的本机缓存 + 发音地址。 */
class DictBook(private val root: File) {

    companion object {
        private val LOCK = Any()

        /** 词条释义几乎不变，缓存放长（30 天），断网也能翻最近查过的词。 */
        const val WORD_TTL_MS = 30L * 24 * 60 * 60 * 1000

        /** 最多留 200 个词条，超了按最久没查的丢。 */
        const val KEEP_WORDS = 200

        /** uapis 的发音是二进制流，走 REST 最省事（MCP 文字通道会丢音频）。accent: uk / us。 */
        fun audioUrl(word: String, accent: String = "uk"): String =
            "https://uapis.cn/api/v1/dictionary/audio?accent=" +
                (if (accent == "us") "us" else "uk") + "&word=" +
                java.net.URLEncoder.encode(word.trim(), "UTF-8")

        fun key(word: String) = word.trim().lowercase(Locale.US)
    }

    private val file: File get() = File(File(root, "extensions"), "dict/cache.json")

    private fun read(): JSONObject {
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
    }

    private fun write(o: JSONObject) {
        file.parentFile?.mkdirs()
        val body = o.toString()
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching { tmp.writeText(body, Charsets.UTF_8) }
        if (!tmp.renameTo(file)) {
            runCatching { file.writeText(body, Charsets.UTF_8) }
            tmp.delete()
        }
    }

    private fun wordsLocked(): JSONObject = read().optJSONObject("words") ?: JSONObject()

    /** 命中缓存且没过期才返回；过期就当没有（重新查一次，顺手刷新）。 */
    fun cachedWord(
        word: String,
        maxAgeMs: Long = WORD_TTL_MS,
        now: Long = System.currentTimeMillis(),
    ): WordEntry? = synchronized(LOCK) {
        val rec = wordsLocked().optJSONObject(key(word)) ?: return null
        val at = rec.optLong("updatedAt")
        if (ExtensionStore.isStale(at, maxAgeMs, now)) return null
        // 存的是服务端原始 body，读的时候重新走一遍解析——不要自己造第二套
        // 存储形状（存取字段一不对称，释义/音标就在缓存回读时悄悄丢掉）
        WordEntry.fromBody(rec.optJSONObject("body"))
    }

    /** 落缓存（存原始 body，同词覆盖），顺手把超过 200 条里最旧的清掉。 */
    fun saveWord(body: JSONObject, now: Long = System.currentTimeMillis()): WordEntry? =
        synchronized(LOCK) {
            val entry = WordEntry.fromBody(body) ?: return null
            val all = JSONObject(wordsLocked().toString())
            all.put(key(entry.word), JSONObject()
                .put("updatedAt", now)
                .put("body", body))
            if (all.length() > KEEP_WORDS) {
                val sorted = all.keys().asSequence()
                    .sortedBy { all.optJSONObject(it)?.optLong("updatedAt") ?: 0L }
                sorted.take(all.length() - KEEP_WORDS).forEach { all.remove(it) }
            }
            write(JSONObject().put("words", all))
            entry
        }

    /** 最近查过的词（新的在前），空闲态给几个可点的词。 */
    fun recentWords(limit: Int = 8): List<String> = synchronized(LOCK) {
        val all = wordsLocked()
        all.keys().asSequence()
            .sortedByDescending { all.optJSONObject(it)?.optLong("updatedAt") ?: 0L }
            .take(limit)
            .map {
                all.optJSONObject(it)?.optJSONObject("body")
                    ?.optJSONObject("entry")?.optString("word").orEmpty().ifEmpty { it }
            }
            .filter { it.isNotBlank() }
            .toList()
    }

    fun knownCount(): Int = synchronized(LOCK) { wordsLocked().length() }
}
