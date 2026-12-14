package cn.wbphone.agent

/**
 * 没填 key 时的免 key 兜底口径：什么时候该试、失败几次该停多久。
 *
 * 为什么要有「守卫」而不是「失败就永久关掉」：免 key 端点是公共入口，限流是常态
 * （429 过一会儿就恢复）。一次失败就永久禁用，等于把唯一一条免费路子废掉；
 * 可每次都先去撞一次限流，用户感受又是「搜索每次先卡三秒」。
 * 折中是：连续失败 3 次 → 停 10 分钟 → 到点自动再试，成功一次立刻清零。
 *
 * 纯 JVM（不碰 Android、不碰网络），所以 harness 能把「三次失败 / 冷却中 / 到期恢复」
 * 这几条边界用假时钟直接喂进去，而不是等真机上撞了限流才发现判错了。
 */
class KeylessGuard(
    private val failLimit: Int = SearchFallback.FAIL_LIMIT,
    private val cooldownMs: Long = SearchFallback.COOLDOWN_MS,
) {
    /** 连续失败次数。成功一次清零——「连续」是字面意思。 */
    private var streak = 0

    /** 冷却到什么时候（0 = 没在冷却）。 */
    private var blockedUntil = 0L

    /** 上一次失败的原因，写进 fallbacks：让用户和模型都知道「为什么这次没走免 key」。 */
    var lastReason: String = ""
        private set

    fun allowed(now: Long): Boolean = now >= blockedUntil

    /** 还要冷却多久（毫秒，0 = 没在冷却）。fallbacks 里换算成分钟给人看。 */
    fun remaining(now: Long): Long = (blockedUntil - now).coerceAtLeast(0)

    fun streak(): Int = streak

    fun onSuccess() {
        streak = 0
        blockedUntil = 0L
        lastReason = ""
    }

    /**
     * 记一次失败。[now] 由调用方给（真机是系统时钟，harness 是假时钟）。
     *
     * 冷却期内不该调它——真在冷却就不会发请求。这里顺手挡一下是防御：
     * 万一有别的路径在冷却期发了请求又失败，不能让计时一直往后推，变成永远不解封。
     */
    fun onFailure(now: Long, reason: String = "") {
        lastReason = reason
        if (now < blockedUntil) return
        streak += 1
        if (streak >= failLimit) {
            blockedUntil = now + cooldownMs
            streak = 0
        }
    }
}

/** 免 key 兜底的常量与说法。改口径只改这里。 */
object SearchFallback {

    /** 连续失败几次才冷却。1 次太急（偶发超时很常见），5 次太钝（前 5 次都白等 3 秒）。 */
    const val FAIL_LIMIT = 3

    /** 冷却时长。10 分钟是限流窗口的量级：短了等于没停，长了等于放弃这条路。 */
    const val COOLDOWN_MS = 10 * 60_000L

    /**
     * 免 key 单次的时间上限。
     *
     * 3 秒不是拍脑袋：免 key 端点是公共入口，慢了就是让用户在等一次注定失败的请求，
     * 而后面还有抓取链路可用。超时即算失败，直接交给下面那层，不让整个搜索卡在这里。
     */
    const val KEYLESS_TIMEOUT_MS = 3_000

    /** 冷却剩余时间的说法（「约 7 分钟」），fallbacks 里给人看。 */
    fun cooldownLabel(remainingMs: Long): String {
        val mins = ((remainingMs + 59_999) / 60_000).coerceAtLeast(1)
        return "约 $mins 分钟"
    }
}
