package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 拓展页的数据层（一期只有「每日单词」这一张卡在跑，结构按六张卡共用设计）。
 *
 * 分工：
 *  - 缓存：每张卡一个子目录、一份 JSON，带 updatedAt；过期就重拉，拉失败时旧缓存照用。
 *  - 生词本：每日单词和（以后的）查词共用 words/progress.json，一个词一条状态。
 *  - 落盘：沿用 ScheduledTaskStore 的「全局锁 + 临时文件改名」——半截 JSON 会让整张卡变空，
 *    直接覆盖写在进程被杀时就是半截文件。
 *
 * 纯 JVM（只依赖 org.json + java.io），桌面 harness 可以完整测读写与过期规则。
 */
data class DailyWord(
    val word: String,
    val phonetic: String,
    val translation: String,
    val definition: String,
    val example: String,
    val exampleZh: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("word", word)
        .put("phonetic", phonetic)
        .put("translation", translation)
        .put("definition", definition)
        .put("example", example)
        .put("exampleZh", exampleZh)

    companion object {
        /** 解析 uapis `get_daily_word` 的 body：{"date":…,"words":[{word,phonetic,translation,definition,examples:[{text,translation}]}]}。 */
        fun fromBody(body: JSONObject?): DailyWord? {
            val arr = body?.optJSONArray("words") ?: return null
            val w = arr.optJSONObject(0) ?: return null
            val word = w.optString("word").trim()
            if (word.isEmpty()) return null
            val ex = w.optJSONArray("examples")?.optJSONObject(0)
            return DailyWord(
                word = word,
                phonetic = w.optString("phonetic"),
                translation = w.optString("translation").replace(";", "；"),
                definition = w.optString("definition"),
                example = ex?.optString("text") ?: "",
                exampleZh = ex?.optString("translation") ?: "",
            )
        }

        fun fromJson(o: JSONObject?): DailyWord? {
            val src = o ?: return null
            val word = src.optString("word").orEmpty()
            if (word.isEmpty()) return null
            return DailyWord(
                word = word,
                phonetic = src.optString("phonetic"),
                translation = src.optString("translation"),
                definition = src.optString("definition"),
                example = src.optString("example"),
                exampleZh = src.optString("exampleZh"),
            )
        }
    }
}

/**
 * 天气卡数据（uapis `get_misc_weather`，带 extended + forecast）。
 *
 * 字段没有就留空串——界面按「空就不画那一行」处理，不硬凑「--」占位。
 * 温度统一在这里格式化成字符串（11.7 / 5 而不是 11.699999），UI 不做数字判断。
 */
data class WeatherInfo(
    val city: String,
    val weather: String,
    val temp: String,
    val tempMax: String,
    val tempMin: String,
    val feelsLike: String,
    val humidity: String,
    val wind: String,
    val aqi: String,
    val aqiCategory: String,
    val visibility: String,
    val pressure: String,
    val reportTime: String,
    val days: List<WeatherDay>,
) {
    /** 封面一行：「杭州 12° 晴」。 */
    fun headline(): String = listOf(city, if (temp.isEmpty()) "" else "$temp°", weather)
        .filter { it.isNotEmpty() }.joinToString(" ")

    companion object {
        private val WEEK_SHORT = mapOf(
            "星期一" to "周一", "星期二" to "周二", "星期三" to "周三",
            "星期四" to "周四", "星期五" to "周五", "星期六" to "周六", "星期日" to "周日",
            "星期天" to "周日",
        )

        private fun num(o: JSONObject, key: String): String {
            if (!o.has(key) || o.isNull(key)) return ""
            val d = o.optDouble(key, Double.NaN)
            if (d.isNaN()) return o.optString(key)
            return if (d == Math.floor(d) && !d.isInfinite()) d.toInt().toString()
            else String.format(Locale.US, "%.1f", d)
        }

        fun fromBody(body: JSONObject?): WeatherInfo? {
            val o = body ?: return null
            val city = o.optString("city").ifEmpty { o.optString("province") }
            val weather = o.optString("weather")
            if (city.isEmpty() && weather.isEmpty()) return null
            val arr = o.optJSONArray("forecast")
            val days = ArrayList<WeatherDay>()
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), 5)) {
                    val d = arr.optJSONObject(i) ?: continue
                    val week = d.optString("week").ifEmpty { d.optString("date") }
                    val label = when (i) {
                        0 -> "今天"
                        1 -> "明天"
                        2 -> "后天"
                        else -> WEEK_SHORT[week] ?: week
                    }
                    days.add(WeatherDay(
                        label = label,
                        max = num(d, "temp_max"),
                        min = num(d, "temp_min"),
                        day = d.optString("weather_day").ifEmpty { d.optString("weather_night") },
                        night = d.optString("weather_night"),
                    ))
                }
            }
            return WeatherInfo(
                city = city,
                weather = weather,
                temp = num(o, "temperature"),
                tempMax = num(o, "temp_max"),
                tempMin = num(o, "temp_min"),
                feelsLike = num(o, "feels_like"),
                humidity = num(o, "humidity"),
                wind = listOf(o.optString("wind_direction"), o.optString("wind_power"))
                    .filter { it.isNotEmpty() }.joinToString(" "),
                aqi = num(o, "aqi"),
                aqiCategory = o.optString("aqi_category"),
                visibility = num(o, "visibility"),
                pressure = num(o, "pressure"),
                reportTime = o.optString("report_time"),
                days = days,
            )
        }
    }
}

/** 未来某天：今天/明天/后天 + 最高最低 + 天气。 */
data class WeatherDay(val label: String, val max: String, val min: String, val day: String, val night: String)

/** 热榜一条：名次、标题、热度（有些平台不给，空串）、原文链接。 */
data class HotItem(val rank: Int, val title: String, val hot: String, val url: String)

/** 某平台的热榜（uapis `get_misc_hotboard`）。 */
data class HotBoard(val type: String, val updatedAt: Long, val items: List<HotItem>) {
    fun headline(): String = items.firstOrNull()?.title.orEmpty()

    companion object {
        /** update_time 是 UTC 的 ISO 串（2026-11-26T08:27:24.389Z），转成本地时间方便显示「几点更新」。 */
        private fun parseIso(s: String): Long {
            if (s.isEmpty()) return 0L
            val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
            for (p in patterns) {
                val f = SimpleDateFormat(p, Locale.US)
                f.timeZone = TimeZone.getTimeZone("UTC")
                val t = runCatching { f.parse(s)?.time ?: 0L }.getOrDefault(0L)
                if (t > 0) return t
            }
            return 0L
        }

        fun fromBody(body: JSONObject?, type: String = ""): HotBoard? {
            val o = body ?: return null
            val arr = o.optJSONArray("list") ?: return null
            val items = ArrayList<HotItem>(arr.length())
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val title = it.optString("title").trim()
                if (title.isEmpty()) continue
                items.add(HotItem(
                    rank = it.optInt("index", i + 1),
                    title = title,
                    hot = it.optString("hot_value").trim(),
                    url = it.optString("url").trim(),
                ))
            }
            if (items.isEmpty()) return null
            return HotBoard(
                type = o.optString("type").ifEmpty { type },
                updatedAt = parseIso(o.optString("update_time")),
                items = items,
            )
        }
    }
}

/** 卡片调工具失败时的人话错误（[CardTool.unwrap] 抛，界面接住显示）。 */
class CardToolError(val code: String, override val message: String) : Exception(message)

/**
 * 把 `McpClient.callTool` / `Workbench.callMcpForCard` 的返回拆成服务端 body。
 *
 * 那两层返回的是**给模型看的信封**：`{"ok":true,"text":"<服务端原始 JSON 文本>"}`。
 * 卡片要的是里面的 body，还得把三种失败翻成人话——解析这段的代码放在纯 JVM 层，
 * 桌面能测「工具报错时界面拿到的是哪一句话」，不用真机试。
 */
object CardTool {

    fun unwrap(raw: String, tool: String = "工具"): JSONObject {
        val env = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw CardToolError("BAD_RESULT", "$tool 的返回不是 JSON")
        if (!env.optBoolean("ok", true)) {
            // 服务端把上游错误原样塞进 text（{code,message,hint}）——直接摆出来是一坨 JSON，
            // 所以先往信封、再往 text 里的 JSON 找 code / message 两样东西。
            val inner = runCatching { JSONObject(env.optString("text")) }.getOrNull()
            val code = env.optString("code")
                .ifEmpty { inner?.optString("code").orEmpty() }
                .ifEmpty { inner?.optString("error").orEmpty() }
                .ifEmpty { "TOOL_ERROR" }
            val msg = env.optString("error")
                .ifEmpty { inner?.optString("message").orEmpty() }
                .ifEmpty { inner?.optString("error").orEmpty() }
                .ifEmpty { env.optString("text") }
                .ifEmpty { "$tool 调用失败" }
            throw CardToolError(code, msg)
        }
        val text = env.optString("text").trim()
        if (text.isEmpty()) throw CardToolError("EMPTY", "$tool 没有返回内容")
        return runCatching { JSONObject(text) }.getOrElse {
            throw CardToolError("BAD_RESULT", "$tool 返回的内容看不懂：" + text.take(80))
        }
    }
}

/**
 * 拓展页数据层。所有公开方法内部串行（同一把全局锁），因为详情页、列表页、
 * 后台加载线程可能同时读写同一份文件——实例级锁拦不住跨实例交错。
 */
class ExtensionStore(private val root: File) {

    companion object {
        private val LOCK = Any()

        /** 每日单词按自然日缓存；历史文件留最近 7 天供「前几天学过什么」用。 */
        const val WORD_CACHE_KEEP_DAYS = 7

        /** 天气 1 小时、热榜 30 分钟——热榜变得快，缓存设长了打开全是旧闻。 */
        const val WEATHER_TTL_MS = 60 * 60 * 1000L
        const val HOTBOARD_TTL_MS = 30 * 60 * 1000L

        /** 热榜可切平台（uapis type 枚举里挑常用的六个，其余用户在聊天里问就行）。 */
        val HOTBOARD_PLATFORMS = listOf("weibo", "zhihu", "bilibili", "douyin", "baidu", "ithome")

        fun platformName(type: String): String = when (type) {
            "weibo" -> "微博"
            "zhihu" -> "知乎"
            "bilibili" -> "B站"
            "douyin" -> "抖音"
            "baidu" -> "百度"
            "ithome" -> "IT之家"
            else -> type
        }

        /** 词库选项（uapis get_daily_word 的 category 枚举）。 */
        val WORD_CATEGORIES = listOf("cet4", "cet6", "ielts", "toefl", "all")

        fun dateKey(now: Long = System.currentTimeMillis()): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))

        fun isStale(updatedAt: Long, ttlMs: Long, now: Long = System.currentTimeMillis()): Boolean =
            updatedAt <= 0L || now - updatedAt > ttlMs
    }

    private val extDir: File get() = File(root, "extensions")

    private fun file(rel: String): File = File(extDir, rel)

    private fun read(f: File): JSONObject? {
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun write(f: File, o: JSONObject) {
        f.parentFile?.mkdirs()
        val body = o.toString()
        val tmp = File(f.parentFile, f.name + ".tmp")
        runCatching { tmp.writeText(body, Charsets.UTF_8) }
        if (!tmp.renameTo(f)) {
            // 极个别文件系统 rename 不跨句柄：退回直接覆盖，比丢掉整张卡强
            runCatching { f.writeText(body, Charsets.UTF_8) }
            tmp.delete()
        }
    }

    // ------------------------------------------------------------ 每日单词

    /** 词库（卡片设置）。没设过按 cet4——四级是最常见的默认，不是「全部词库」。 */
    fun wordCategory(): String = synchronized(LOCK) {
        read(file("words/settings.json"))?.optString("category")?.takeIf { it in WORD_CATEGORIES } ?: "cet4"
    }

    fun setWordCategory(category: String): Boolean = synchronized(LOCK) {
        if (category !in WORD_CATEGORIES) return false
        write(file("words/settings.json"), JSONObject().put("category", category))
        true
    }

    /** 读某天的缓存。词库换了就不算命中——同一个日期不同词库是两个词，不能混用。 */
    fun cachedDailyWord(category: String, day: String = dateKey()): DailyWord? = synchronized(LOCK) {
        val o = read(file("words/cache-$day.json")) ?: return null
        if (o.optString("category") != category) return null
        DailyWord.fromBody(o.optJSONObject("body"))
    }

    fun cacheUpdatedAt(day: String = dateKey()): Long = synchronized(LOCK) {
        read(file("words/cache-$day.json"))?.optLong("updatedAt") ?: 0L
    }

    fun saveDailyWord(body: JSONObject, category: String, day: String = dateKey()) = synchronized(LOCK) {
        write(
            file("words/cache-$day.json"),
            JSONObject()
                .put("updatedAt", System.currentTimeMillis())
                .put("category", category)
                .put("body", body),
        )
        Unit
    }

    /** 卡片封面摘要：今天的词 + 生词本数量。没有缓存时返回 null（显示宣传语）。 */
    fun dailyWordHeadline(): String? = synchronized(LOCK) {
        val o = read(file("words/cache-" + dateKey() + ".json")) ?: return null
        val w = DailyWord.fromBody(o.optJSONObject("body")) ?: return null
        val n = wordsLocked().length()
        if (n > 0) "${w.word} · 生词本 $n" else w.word
    }

    /**
     * 清理旧缓存：只留最近 [keep] 天的文件，今天的永远留。
     * 打开拓展页时顺手调一次——一天一个文件，一年也就 365 个，但不清理迟早要手工删。
     */
    fun cleanWordCaches(keep: Int = WORD_CACHE_KEEP_DAYS): Int = synchronized(LOCK) {
        val dir = file("words")
        val all = dir.listFiles { f ->
            f.isFile && f.name.startsWith("cache-") && f.name.endsWith(".json")
        } ?: return 0
        val today = dateKey()
        val pat = Regex("^cache-(\\d{4}-\\d{2}-\\d{2})\\.json$")
        val dated = all.mapNotNull { f -> pat.find(f.name)?.groupValues?.get(1)?.let { it to f } }
            .sortedByDescending { it.first }
        var removed = 0
        for ((i, pair) in dated.withIndex()) {
            if (i < keep || pair.first == today) continue
            if (pair.second.delete()) removed++
        }
        removed
    }

    // ------------------------------------------------------------ 生词本

    private fun wordsLocked(): JSONObject =
        read(file("words/progress.json"))?.optJSONObject("words") ?: JSONObject()

    fun words(): JSONObject = synchronized(LOCK) { wordsLocked() }

    fun wordCount(): Int = synchronized(LOCK) { wordsLocked().length() }

    fun isMastered(word: String): Boolean = synchronized(LOCK) {
        wordsLocked().optJSONObject(key(word))?.optString("status") == "mastered"
    }

    /** 查过的词自动进生词本（状态「在学」）；已是「已掌握」的不降级。返回是否新加。 */
    fun learn(word: String, translation: String = ""): Boolean = synchronized(LOCK) {
        val k = key(word)
        if (k.isEmpty()) return false
        val all = JSONObject(wordsLocked().toString())
        val old = all.optJSONObject(k)
        if (old != null) {
            if (old.optString("status") == "mastered") return false
            old.put("seenAt", System.currentTimeMillis())
            if (translation.isNotEmpty()) old.put("translation", translation)
            write(file("words/progress.json"), JSONObject().put("words", all))
            return false
        }
        all.put(k, JSONObject()
            .put("word", word.trim())
            .put("status", "learning")
            .put("translation", translation)
            .put("addedAt", System.currentTimeMillis())
            .put("seenAt", System.currentTimeMillis()))
        write(file("words/progress.json"), JSONObject().put("words", all))
        true
    }

    /** 点「已学会」。返回 true = 这次确实记了一笔（同一天重复点不重复记）。 */
    fun master(word: String): Boolean = synchronized(LOCK) {
        val k = key(word)
        if (k.isEmpty()) return false
        val all = JSONObject(wordsLocked().toString())
        val old = all.optJSONObject(k)
        val today = dateKey()
        if (old != null && old.optString("status") == "mastered" && old.optString("masteredOn") == today) {
            return false
        }
        val rec = old ?: JSONObject().put("word", word.trim()).put("addedAt", System.currentTimeMillis())
        rec.put("status", "mastered")
            .put("masteredAt", System.currentTimeMillis())
            .put("masteredOn", today)
        all.put(k, rec)
        write(file("words/progress.json"), JSONObject().put("words", all))
        true
    }

    /** 生词本里的词条（给「查词」卡和复习用；现在详情页只读数量）。 */
    fun learnedWords(): List<String> = synchronized(LOCK) {
        val all = wordsLocked()
        all.keys().asSequence().sorted().toList()
    }

    /** 生词本词条的完整记录（生词本页用）。 */
    data class VocabEntry(
        val word: String,
        val mastered: Boolean,
        val translation: String,
        val addedAt: Long,
    )

    /** 生词本全部词条：在学的在前，同组内按加入时间倒序（新收的先看）。 */
    fun vocabEntries(): List<VocabEntry> = synchronized(LOCK) {
        val all = wordsLocked()
        all.keys().asSequence().mapNotNull { k ->
            all.optJSONObject(k)?.let {
                VocabEntry(
                    word = it.optString("word", k),
                    mastered = it.optString("status") == "mastered",
                    translation = it.optString("translation"),
                    addedAt = it.optLong("addedAt", 0L),
                )
            }
        }.toList().sortedWith(
            compareBy<VocabEntry> { it.mastered } // 在学(false)排前，已掌握垫底
                .thenByDescending { it.addedAt }
        )
    }

    /** 移出生词本（整条删除，含已掌握的）。 */
    fun removeWord(word: String): Boolean = synchronized(LOCK) {
        val k = key(word)
        if (k.isEmpty() || !wordsLocked().has(k)) return false
        val all = JSONObject(wordsLocked().toString())
        all.remove(k)
        write(file("words/progress.json"), JSONObject().put("words", all))
        true
    }

    // ------------------------------------------------------------ 天气

    /** 城市（设置里输一次存起来）。空串 = 还没设过，详情页先要城市再请求。 */
    fun weatherCity(): String = synchronized(LOCK) {
        read(file("weather/settings.json"))?.optString("city")?.trim().orEmpty()
    }

    fun setWeatherCity(city: String): Boolean = synchronized(LOCK) {
        val c = city.trim()
        if (c.isEmpty()) return false
        write(file("weather/settings.json"), JSONObject().put("city", c))
        true
    }

    /**
     * 读天气缓存。城市换了不算命中（换城市还显示老城市的数据是明显的错），
     * 超过 [maxAgeMs] 算过期——调用方决定过期时是先显示旧数据再刷新，还是直接转圈。
     */
    fun cachedWeather(city: String, maxAgeMs: Long = WEATHER_TTL_MS): WeatherInfo? = synchronized(LOCK) {
        val o = read(file("weather/cache.json")) ?: return null
        if (o.optString("city") != city) return null
        if (isStale(o.optLong("updatedAt"), maxAgeMs)) return null
        WeatherInfo.fromBody(o.optJSONObject("body"))
    }

    /** 不看过期、只要求城市对得上——断网时还能把上一次的天气摆出来。 */
    fun lastWeather(city: String): WeatherInfo? = synchronized(LOCK) {
        val o = read(file("weather/cache.json")) ?: return null
        if (o.optString("city") != city) return null
        WeatherInfo.fromBody(o.optJSONObject("body"))
    }

    fun weatherUpdatedAt(): Long = synchronized(LOCK) {
        read(file("weather/cache.json"))?.optLong("updatedAt") ?: 0L
    }

    fun saveWeather(body: JSONObject, city: String) = synchronized(LOCK) {
        write(
            file("weather/cache.json"),
            JSONObject()
                .put("updatedAt", System.currentTimeMillis())
                .put("city", city)
                .put("body", body),
        )
        Unit
    }

    /** 封面摘要：没缓存就 null（显示卡片自带的宣传语）。 */
    fun weatherHeadline(): String? = synchronized(LOCK) {
        val city = weatherCity()
        if (city.isEmpty()) return null
        lastWeather(city)?.headline()
    }

    // ------------------------------------------------------------ 热榜

    /**
     * 热榜缓存按平台分开存在同一份文件里：`{"boards":{"weibo":{updatedAt,type,body}}}`。
     * 切回看过的平台能立刻出内容，不用再等一次网络。
     */
    private fun hotRoot(): JSONObject = read(file("hotboard/cache.json")) ?: JSONObject()

    fun cachedHotboard(type: String, maxAgeMs: Long = HOTBOARD_TTL_MS): HotBoard? = synchronized(LOCK) {
        val one = hotRoot().optJSONObject("boards")?.optJSONObject(type) ?: return null
        if (isStale(one.optLong("updatedAt"), maxAgeMs)) return null
        HotBoard.fromBody(one.optJSONObject("body"), type)
    }

    fun saveHotboard(body: JSONObject, type: String) = synchronized(LOCK) {
        val root = hotRoot()
        val boards = root.optJSONObject("boards") ?: JSONObject().also { root.put("boards", it) }
        boards.put(type, JSONObject()
            .put("updatedAt", System.currentTimeMillis())
            .put("type", type)
            .put("body", body))
        write(file("hotboard/cache.json"), root)
        Unit
    }

    fun hotboardUpdatedAt(type: String): Long = synchronized(LOCK) {
        hotRoot().optJSONObject("boards")?.optJSONObject(type)?.optLong("updatedAt") ?: 0L
    }

    /** 上次看的平台：切回来还是那个榜单，不用每次重选。 */
    fun hotboardPlatform(): String = synchronized(LOCK) {
        read(file("hotboard/settings.json"))?.optString("type")
            ?.takeIf { it in HOTBOARD_PLATFORMS } ?: "weibo"
    }

    fun setHotboardPlatform(type: String): Boolean = synchronized(LOCK) {
        if (type !in HOTBOARD_PLATFORMS) return false
        write(file("hotboard/settings.json"), JSONObject().put("type", type))
        true
    }

    /** 封面摘要：默认平台的第一条；一个都没缓存过就 null。 */
    fun hotboardHeadline(): String? = synchronized(LOCK) {
        val boards = hotRoot().optJSONObject("boards") ?: return null
        val type = HOTBOARD_PLATFORMS.firstOrNull { boards.has(it) } ?: return null
        val b = HotBoard.fromBody(boards.optJSONObject(type)?.optJSONObject("body"), type) ?: return null
        "${platformName(type)} · ${b.headline()}"
    }

    private fun key(word: String) = word.trim().lowercase(Locale.US)
}

/**
 * 卡片注册表（一期：六张卡的名字都在，只有「每日单词」是活的）。
 *
 * 加一张卡 = 往 [all] 加一行 + 写一个详情模板；不动 MainActivity、不动底栏。
 * `live=false` 的卡在列表里是灰的「即将上线」，不进详情页——不留一个点了没反应的入口。
 */
object ExtCards {

    /** 卡片的工具绑定：服务名 + 服务端原始工具名（不能只存工具名，同名工具要分得清）。 */
    data class Binding(val server: String, val tool: String)

    data class Spec(
        val id: String,
        val title: String,
        val desc: String,
        val live: Boolean,
        val binding: Binding? = null,
    )

    /** 「每日单词」卡用的 uapis 工具。 */
    val DAILY_WORD = Binding("uapis", "get_daily_word")

    /** 天气 / 热榜。 */
    val WEATHER = Binding("uapis", "get_misc_weather")
    val HOTBOARD = Binding("uapis", "get_misc_hotboard")

    /** 查包裹：识别快递公司 + 查物流，两个工具配合用。 */
    val PARCEL_DETECT = Binding("uapis", "get_misc_tracking_detect")
    val PARCEL_QUERY = Binding("uapis", "get_misc_tracking_query")

    /** 搜菜谱：搜索拿列表（封面+id），详情拿图文步骤。 */
    val RECIPE_SEARCH = Binding("uapis", "get_food_recipe")
    val RECIPE_DETAIL = Binding("uapis", "get_food_recipe_detail")

    /**
     * 查词：联想 + 查词条两个工具。注意联想工具的参数名必须是 `q`——
     * 实测传 `word` 会被服务端回「q 不能为空」（schema 里写的「也兼容 word」不成立）。
     */
    val DICT_SUGGEST = Binding("uapis", "get_dictionary_suggest")
    val DICT_LOOKUP = Binding("uapis", "get_dictionary_lookup")

    val all: List<Spec> = listOf(
        Spec("word", "每日单词", "每天一个词，攒成你自己的生词本", true, DAILY_WORD),
        Spec("weather", "天气", "城市存一次，打开就看", true, WEATHER),
        Spec("hotboard", "热榜", "微博 / 知乎 / B 站，一网打尽", true, HOTBOARD),
        Spec("parcel", "查包裹", "运单号一贴，物流攒成在途列表", true, PARCEL_QUERY),
        Spec("dict", "查词", "边输边联想，查过自动进生词本", true, DICT_LOOKUP),
        Spec("recipe", "搜菜谱", "想吃什么搜什么，图文步骤教程", true, RECIPE_SEARCH),
    )

    /** 联想参数：只认 q（见上），limit 收在 8 条——够选，少打接口。 */
    fun suggestArgs(prefix: String): JSONObject = JSONObject()
        .put("q", prefix.trim())
        .put("limit", 8)

    /** 查词参数：只要 word，lang/engine 用默认。 */
    fun lookupArgs(word: String): JSONObject = JSONObject()
        .put("word", word.trim())

    fun byId(id: String): Spec? = all.firstOrNull { it.id == id }

    /**
     * 拓展页实际展示的卡序：用户排过的在前（未知 id 忽略），没排过的活卡
     * 按注册表序跟在后面，灰卡（[Spec.live]=false）永远垫底——「即将上线」
     * 没有排序价值。关掉的卡直接不出现（数据保留，开关一拨就回来）。
     */
    fun ordered(order: List<String>, off: Set<String>): List<Spec> {
        val pinned = order.mapNotNull { byId(it) }
            .filter { it.live && it.id !in off }
            .distinctBy { it.id }
        val rest = all.filter { it.live && it.id !in off && it.id !in order }
        val gray = all.filter { !it.live }
        return pinned + rest + gray
    }

    /** 卡片调工具时的 JSON 参数（每日单词：词库 + 带例句 + 一个词）。 */
    fun dailyWordArgs(category: String): JSONObject = JSONObject()
        .put("category", if (category in ExtensionStore.WORD_CATEGORIES) category else "cet4")
        .put("example", true)
        .put("phonetic", true)
        .put("count", 1)

    /** 天气参数：只要今天 + 未来几天 + 体感/空气质量这些扩展字段，逐小时和分钟级用不上。 */
    fun weatherArgs(city: String): JSONObject = JSONObject()
        .put("city", city)
        .put("extended", true)
        .put("forecast", true)
        .put("lang", "zh")

    /** 热榜参数：只要平台。limit 只对搜索模式生效，条数由客户端自己截。 */
    fun hotboardArgs(type: String): JSONObject = JSONObject()
        .put("type", if (type in ExtensionStore.HOTBOARD_PLATFORMS) type else "weibo")

    /** 识别快递公司：只给单号。 */
    fun parcelDetectArgs(no: String): JSONObject = JSONObject()
        .put("tracking_number", ParcelBook.normalize(no))

    /**
     * 查物流：单号 + 已知公司编码（给了能少一次识别、也更快）。
     * `refresh` 不传——uapis 的 refresh 是「强制回源」，额度紧张时没必要每次都强制。
     */
    fun parcelQueryArgs(no: String, carrierCode: String): JSONObject = JSONObject()
        .put("tracking_number", ParcelBook.normalize(no))
        .apply { if (carrierCode.isNotEmpty()) put("carrier_code", carrierCode) }

    /** 菜谱搜索：只要关键词（服务端没有 limit，条数客户端自己截）。 */
    fun recipeSearchArgs(keyword: String): JSONObject =
        JSONObject().put("keyword", keyword.trim().take(64))

    fun recipeDetailArgs(id: String): JSONObject = JSONObject().put("id", id)
}