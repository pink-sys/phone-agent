package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 搜菜谱卡的数据层（纯 JVM 可测，UI 在 [RecipeCardPage]）。
 *
 * 接口形状是 2026-11-26 实调原样（uapis，豆果美食数据源）：
 * - 搜索 get_food_recipe：{keyword, count, items:[{id,title,cover}]}——没有 limit
 *   参数，20 条固定，客户端想少显示自己截；封面是 http:// 明文（清单已开 cleartext）。
 * - 详情 get_food_recipe_detail：{id,title,cover,description,category,rating,
 *   ingredients:["番茄 3个",...], steps:[{step,text,image}]}。
 *
 * 搜索和详情都落本机缓存（同关键词/同 id 命中就不耗额度），形状原则同每日单词/
 * 查词：**存服务端原始 body，读时重走解析**，不自造第二套存储字段。
 */
object Recipes {

    /** 搜索结果里的一条（封面 URL 可能为空——旧数据见过没有图的）。 */
    class Summary(val id: String, val title: String, val cover: String)

    /** 菜谱详情。步骤的 image 可能为空（少数步骤没配图）。 */
    class Detail(
        val id: String,
        val title: String,
        val cover: String,
        val description: String,
        val category: String,
        val rating: String,
        val ingredients: List<String>,
        val steps: List<Pair<Int, Pair<String, String>>>, // (序号, (文字, 配图URL))
    ) {
        /** 评分展示：服务端给 "5.0"，有的菜谱没分（空串），显示时兜底。 */
        fun ratingText(): String = if (rating.isBlank()) "" else "评分 $rating"
    }

    /** 搜索：拿 items 列表；空结果返回空表（不是 null，null 留给形状不对）。 */
    fun summaries(body: JSONObject): List<Summary>? {
        val items = body.optJSONArray("items") ?: return null
        val out = ArrayList<Summary>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            out.add(Summary(id, o.optString("title"), o.optString("cover")))
        }
        return out
    }

    /** 详情：id 或标题缺失当形状不对返回 null。 */
    fun detail(body: JSONObject): Detail? {
        val id = body.optString("id").ifBlank { return null }
        val title = body.optString("title").ifBlank { return null }
        val steps = ArrayList<Pair<Int, Pair<String, String>>>()
        val arr = body.optJSONArray("steps")
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            steps.add(o.optInt("step", i + 1) to
                (o.optString("text") to o.optString("image")))
        }
        return Detail(
            id = id,
            title = title,
            cover = body.optString("cover"),
            description = body.optString("description"),
            category = body.optString("category"),
            rating = body.optString("rating"),
            ingredients = body.optJSONArray("ingredients")?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
            } ?: emptyList(),
            steps = steps,
        )
    }

    /** 搜索参数：只要关键词（服务端没有 limit，条数客户端截）。 */
    fun searchArgs(keyword: String): JSONObject =
        JSONObject().put("keyword", keyword.trim().take(64))

    fun detailArgs(id: String): JSONObject = JSONObject().put("id", id)
}

/**
 * 菜谱本机缓存（extensions/recipe/）：
 * - search.json：关键词 → 原始搜索 body（7 天过期，最多记 20 个关键词）
 * - detail.json：id → 原始详情 body（30 天过期，最多 50 份）
 * 全局锁 + 临时文件改名，同 [ExtensionStore] 口径。
 */
class RecipeBook(private val root: File) {

    private val dir get() = File(root, "extensions/recipe")
    private val searchFile get() = File(dir, "search.json")
    private val detailFile get() = File(dir, "detail.json")

    private fun read(f: File): JSONObject = runCatching {
        if (!f.isFile) JSONObject()
        JSONObject(f.readText())
    }.getOrDefault(JSONObject())

    private fun write(f: File, o: JSONObject) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    private fun key(s: String) = s.trim().lowercase()

    // ---- 搜索缓存 ----

    fun cachedSearch(
        keyword: String,
        maxAgeMs: Long = SEARCH_TTL_MS,
        now: Long = System.currentTimeMillis(),
    ): List<Recipes.Summary>? = synchronized(LOCK) {
        val rec = read(searchFile).optJSONObject(key(keyword)) ?: return null
        if (ExtensionStore.isStale(rec.optLong("updatedAt"), maxAgeMs, now)) return null
        Recipes.summaries(rec.optJSONObject("body") ?: return null)
    }

    fun saveSearch(keyword: String, body: JSONObject, now: Long = System.currentTimeMillis()) {
        synchronized(LOCK) {
            val all = read(searchFile)
            all.put(key(keyword), JSONObject()
                .put("keyword", keyword.trim())
                .put("updatedAt", now)
                .put("body", body))
            // 超 20 个关键词把最旧的挤掉
            if (all.length() > KEEP_SEARCHES) {
                all.keys().asSequence().toList()
                    .sortedBy { all.optJSONObject(it)?.optLong("updatedAt") ?: 0L }
                    .take(all.length() - KEEP_SEARCHES)
                    .forEach { all.remove(it) }
            }
            write(searchFile, all)
        }
    }

    // ---- 详情缓存 ----

    fun cachedDetail(
        id: String,
        maxAgeMs: Long = DETAIL_TTL_MS,
        now: Long = System.currentTimeMillis(),
    ): Recipes.Detail? = synchronized(LOCK) {
        val rec = read(detailFile).optJSONObject(id) ?: return null
        if (ExtensionStore.isStale(rec.optLong("updatedAt"), maxAgeMs, now)) return null
        Recipes.detail(rec.optJSONObject("body") ?: return null)
    }

    fun saveDetail(body: JSONObject, now: Long = System.currentTimeMillis()): Recipes.Detail? =
        synchronized(LOCK) {
            val d = Recipes.detail(body) ?: return null
            val all = read(detailFile)
            all.put(d.id, JSONObject().put("updatedAt", now).put("body", body))
            if (all.length() > KEEP_DETAILS) {
                all.keys().asSequence().toList()
                    .sortedBy { all.optJSONObject(it)?.optLong("updatedAt") ?: 0L }
                    .take(all.length() - KEEP_DETAILS)
                    .forEach { all.remove(it) }
            }
            write(detailFile, all)
            d
        }

    /** 最近搜过的关键词（新的在前），空闲态给可点的 chips。 */
    fun recentKeywords(limit: Int = 8): List<String> = synchronized(LOCK) {
        val all = read(searchFile)
        all.keys().asSequence()
            .sortedByDescending { all.optJSONObject(it)?.optLong("updatedAt") ?: 0L }
            .map { all.optJSONObject(it)?.optString("keyword").orEmpty() }
            .filter { it.isNotBlank() }
            .take(limit)
            .toList()
    }

    companion object {
        private val LOCK = Any()
        val SEARCH_TTL_MS = 7L * 24 * 60 * 60 * 1000
        val DETAIL_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val KEEP_SEARCHES = 20
        const val KEEP_DETAILS = 50
    }
}
