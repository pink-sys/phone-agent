package cn.wbphone.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 定时任务的落盘。照 SessionStore 的路子（一个 JSON 文件装全部任务），
 * 但写入走「临时文件 + rename」原子覆盖——半截 JSON 会让所有任务消失，
 * 会话文件那个非原子覆盖的老毛病不能再带进新表（2026-11-21 定时任务设计 · 落地版）。
 *
 * 不碰 Android API，JVM 上可完整测试。
 */
class ScheduledTaskStore(private val file: File) {

    companion object {
        /** 锁必须是全局的：闹钟铃、执行服务、UI、开机恢复各自 new 实例来读写，
         *  实例级锁拦不住跨实例的 read-modify-write 交错（外部复盘修正）。 */
        private val LOCK = Any()
    }

    private fun rmw(block: (Snapshot) -> Snapshot) = synchronized(LOCK) { write(block(read())) }

    fun all(): List<ScheduledTask> = synchronized(LOCK) { read().tasks }

    fun get(id: String): ScheduledTask? = synchronized(LOCK) { read().tasks.firstOrNull { it.id == id } }

    /** 新建或整体替换。 */
    fun upsert(task: ScheduledTask) = rmw { cur -> cur.copy(tasks = cur.tasks.filter { it.id != task.id } + task) }

    /** 删除任务本体和它的运行记录——UI 的删除文案承诺「运行记录清空」，别留孤儿 history 文件。 */
    fun delete(id: String) = synchronized(LOCK) {
        val cur = read()
        write(cur.copy(tasks = cur.tasks.filter { it.id != id }))
        historyFile(id).delete()
    }

    /** 只刷新下次运行时间（开机/到点重排闹钟用，不动运行记录）。 */
    fun setNext(id: String, nextRunAt: Long) = rmw { cur ->
        cur.copy(tasks = cur.tasks.map { if (it.id == id) it.copy(nextRunAt = nextRunAt) else it })
    }

    /** 更新运行状态与下次时间（只动这几个字段，别把用户改的任务名顺手抹掉）。 */
    fun markRun(id: String, status: RunStatus, note: String, nextRunAt: Long, enabled: Boolean) =
        rmw { cur ->
            cur.copy(tasks = cur.tasks.map {
                if (it.id == id) it.copy(
                    lastRunAt = System.currentTimeMillis(),
                    lastStatus = status,
                    lastNote = note,
                    nextRunAt = nextRunAt,
                    enabled = enabled,
                    runCount = it.runCount + 1,
                ) else it
            })
        }

    /** 任务的运行记录（滚动窗口），与任务本体分文件存，避免主表无限膨胀。 */
    fun appendHistory(id: String, status: RunStatus, note: String) {
        synchronized(LOCK) {
            val f = historyFile(id)
            val arr = runCatching {
                if (f.exists()) JSONArray(f.readText()) else JSONArray()
            }.getOrDefault(JSONArray())
            val entry = JSONObject()
                .put("at", System.currentTimeMillis())
                .put("status", status.name)
                .put("note", note.take(200))
            // 最近 20 条：新的在头部
            val out = JSONArray().put(entry)
            for (i in 0 until minOf(arr.length(), 19)) out.put(arr.optJSONObject(i))
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(out.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(out.toString())
                tmp.delete()
            }
        }
    }

    fun history(id: String): List<Triple<Long, RunStatus, String>> = synchronized(LOCK) {
        val f = historyFile(id)
        val arr = runCatching { if (f.exists()) JSONArray(f.readText()) else JSONArray() }
            .getOrDefault(JSONArray())
        val out = ArrayList<Triple<Long, RunStatus, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val st = runCatching { RunStatus.valueOf(o.optString("status")) }.getOrNull() ?: continue
            out.add(Triple(o.optLong("at"), st, o.optString("note")))
        }
        out
    }

    private fun historyFile(id: String) = File(file.parentFile, "task-" + id + "-history.json")

    private data class Snapshot(val tasks: List<ScheduledTask>, val bad: Boolean)

    private fun read(): Snapshot {
        if (!file.exists()) return Snapshot(emptyList(), false)
        val tasks = runCatching {
            val o = JSONObject(file.readText())
            val arr = o.optJSONArray("tasks") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { ScheduledTask.fromJson(it) }
            }
        }.getOrDefault(emptyList())
        return Snapshot(tasks, false)
    }

    private fun write(s: Snapshot) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        for (t in s.tasks) arr.put(t.toJson())
        val body = JSONObject().put("tasks", arr).toString()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(body)
        if (!tmp.renameTo(file)) {
            // 极个别文件系统 rename 不跨句柄：退回直接覆盖，比丢任务强
            file.writeText(body)
            tmp.delete()
        }
    }
}
