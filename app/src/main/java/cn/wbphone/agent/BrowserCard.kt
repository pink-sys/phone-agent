package cn.wbphone.agent

/**
 * 浏览器状态卡的数据模型（纯 JVM）。
 *
 * 为什么单独抽出来：卡片的「状态词」是个状态机（运行中 / 已接管 / 已暂停 / 已结束），
 * 而它最容易错的地方恰恰是**切换页面的那一下**——切到聊天不许把任务当成停了。
 * 这段判定要是写在 ChatUi（引 Android）或 BrowserPage（引 WebView）里，就只能在真机上验；
 * 抽成纯 JVM 的 [Task] 之后，harness 能直接驱动「开任务 → 切页 → 暂停 → 继续」整条链路。
 *
 * 三条规矩：
 *
 * 1. **切页不改状态**。见 [Task.hide]：它什么都不做，这是故意的——「切到聊天」不是
 *    「切到后台」，暂停只由 App退后台 / 锁屏 / 用户点暂停三种情况触发。
 * 2. **一次只有一个任务**。[Task.start] 递增 id，旧卡凭 id 对不上就知道该转灰态，
 *    不靠时间戳也不靠 URL 比对（同一个站重开两次也该是新卡）。
 * 3. **状态只从引擎来**。快照由 BrowserPage 填，聊天 UI 只负责画，不碰 WebView。
 */
object BrowserCard {

    const val RUNNING = "运行中"
    const val TAKEN = "已接管"
    const val PAUSED = "已暂停"
    const val ENDED = "已结束"

    /** 地址栏一行放得下的字数。超了中间截断——域名和路径两头都是有用信息。 */
    const val URL_MAX = 56

    /**
     * 一张卡的全部内容。UI 拿到它就能画完，不需要再问引擎第二遍。
     *
     * [why] 是暂停原因（「App 退到后台」「你点了暂停」），卡上只给一行小字，
     * 用户扫一眼就知道是自己点的还是系统停的。
     */
    data class Snapshot(
        val taskId: Long = 0L,
        val session: String = "",
        val url: String = "",
        val title: String = "",
        val control: String = "agent",
        val paused: Boolean = false,
        val ended: Boolean = false,
        val why: String = "",
        val thumb: String = "",
        /** 这张卡是手机上的浏览器（`local`）还是服务器上的（[RelayCard.KIND]）。 */
        val kind: String = "local",
        /** 服务器任务的步数「3/7」；前台浏览器没有这个概念，空着。 */
        val steps: String = "",
    ) {
        /**
         * 状态词。顺序不能换：结束了就不该再显示「已暂停」——灰卡上写着「已暂停」，
         * 用户会一直等它自己恢复。接管优先于运行中：人在操作时 agent 是被挡住的。
         */
        val state: String
            get() = when {
                ended -> ENDED
                paused -> PAUSED
                control == "user" -> TAKEN
                else -> RUNNING
            }

        /** 标题行：页面标题优先，没有就退回域名。 */
        val headline: String
            get() = title.trim().ifEmpty { BrowserCard.hostOf(url).ifEmpty { "浏览器" } }

        /** 地址栏：域名和结尾都要看得见，中间截。 */
        val shortUrl: String get() = BrowserCard.clipUrl(url)

        /** 暂停时能不能点「继续」。已结束的卡不给继续，只能重新开。 */
        val canResume: Boolean get() = paused && !ended
    }

    /**
     * 当前这一次浏览器任务（可变状态机）。
     *
     * 和 [Snapshot] 分开：Snapshot 是交给 UI 的画片，Task 是引擎手里那份活的账。
     * 合在一起的话，UI 一直拿着可变引用，哪天顺手改一下就把引擎状态改了。
     */
    class Task {
        var id: Long = 0L
            private set
        var session: String = ""
            private set
        var url: String = ""
            private set
        var title: String = ""
            private set
        var control: String = "agent"
            private set
        var paused: Boolean = false
            private set
        var ended: Boolean = false
            private set
        var why: String = ""
            private set
        var thumb: String = ""
            private set

        /** 开一次新任务：id 递增，旧卡凭 id 就知道自己被顶掉了。 */
        fun start(session: String) {
            id += 1
            this.session = session
            url = ""
            title = ""
            control = "agent"
            paused = false
            ended = false
            why = ""
            thumb = ""
        }

        /**
         * 浏览器页被收起（切到聊天）。
         *
         * **故意什么都不做**。这里以前调的是 pause()，于是「切回聊天告诉它下一步」等于
         * 把任务亲手停掉——用户看到的就是页面冻住、聊天里也找不到回去的路。
         */
        fun hide() = Unit

        /** 页面到哪儿了。空值不覆盖——act 的返回值里经常没有标题。 */
        fun landed(url: String, title: String = "") {
            if (url.isNotEmpty()) this.url = url
            if (title.isNotEmpty()) this.title = title
        }

        fun takeControl(to: String) {
            control = to
        }

        /** 暂停。返回 true 表示这次真的变了——只有变化才该刷界面/提示，重复调用不重复刷。 */
        fun pause(reason: String): Boolean {
            if (paused) return false
            paused = true
            why = reason
            return true
        }

        fun resume(): Boolean {
            if (!paused) return false
            paused = false
            why = ""
            return true
        }

        /** 任务结束：卡片转灰态。已结束的任务不能再「继续」，只能重新开一次。 */
        fun end(): Boolean {
            if (ended) return false
            ended = true
            paused = true
            why = ""
            return true
        }

        fun shot(path: String) {
            thumb = path
        }

        fun snapshot(): Snapshot = Snapshot(id, session, url, title, control, paused, ended, why, thumb)
    }

    /**
     * `browser_open` 该怎么走。
     *
     * 用户说「打开 xxx」的时候，绝大多数情况意思是「把浏览器带到那个页面」，
     * 不是「关掉现在这个、重开一个」——所以默认是 [NAVIGATE]，在当前页导航过去
     * （单标签页、替换当前页），卡片不变、登录态不丢。
     *
     * 只有三种情况才算新开：用户明确说了「新开一个 / 重新打开」（[fresh]）、
     * 上一个任务已经结束（页面早被释放了）、或者压根没有活着的页面。
     * 换了会话也按新开算——旧会话的页面不该带进新会话。
     */
    enum class OpenMode { NEW, NAVIGATE }

    fun openMode(fresh: Boolean, ended: Boolean, pageAlive: Boolean, sameSession: Boolean): OpenMode =
        if (fresh || ended || !pageAlive || !sameSession) OpenMode.NEW else OpenMode.NAVIGATE

    /** 域名：去掉协议、www.、路径。没有域名（还没开页）就给空串，由调用方兜底。 */
    fun hostOf(url: String): String {
        val u = url.trim()
        if (u.isEmpty()) return ""
        val noScheme = u.substringAfter("://", u).substringBefore('/').substringBefore('?')
        return noScheme.removePrefix("www.")
    }

    /**
     * 一行地址：留头留尾，中间省略。
     *
     * 只截尾巴会把路径截掉——可路径往往才是「现在哪一步」，比如
     * `github.com/login/oauth/authorize` 和 `github.com` 是两件事。
     */
    fun clipUrl(url: String): String {
        val u = url.trim().substringAfter("://", url.trim())
        if (u.length <= URL_MAX) return u
        val head = u.take(URL_MAX * 2 / 3)
        val tail = u.takeLast(URL_MAX / 3 - 1)
        return head + "…" + tail
    }
}
