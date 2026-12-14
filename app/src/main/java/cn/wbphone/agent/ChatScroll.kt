package cn.wbphone.agent

/**
 * 聊天列表的「还贴着底吗」判定（纯 JVM）。
 *
 * 为什么要单独抽出来：这条判定决定两件互相打架的事——新内容来了要不要跟着滚，
 * 以及用户往上翻的时候能不能真的停住。它错起来没有任何报错，只表现为
 * 「想翻上去看一眼浏览器卡，下一次思考更新又被拽回底部」，只有真机连点十几轮才看得出来。
 * 抽成纯函数之后，harness 能直接把「内容高 / 已滚距离 / 可见高」喂进去验边界。
 *
 * 规矩只有一条：**用户翻上去了就别动他**。所以调用方只在这个函数说「是」的时候才滚，
 * 没在底部就什么都不做，另给一个「回到底部」的按钮让他自己回来。
 */
object ChatScroll {

    /**
     * 距底不到这个距离（dp）就算「还贴着底」。
     *
     * 200dp 不是拍的：一条思考小结、一行工具 chip、一张小卡都在这个量级以内，
     * 阈值比它们大，才不会因为「刚好加了半屏内容」就误判成「用户翻上去了」；
     * 比一屏小，翻上去半屏就真的算翻上去了。
     */
    const val SLACK_DP = 200

    /**
     * 内容高 [contentH]、已滚距离 [scrollY]、可见高 [viewH]，阈值 [slackPx]（像素）。
     *
     * 内容不够一屏时永远算贴底——这个时候根本没有可滚的余地，
     * 不这么判的话新会话会很早冒出一个没用的「回到底部」。
     */
    fun atBottom(contentH: Int, scrollY: Int, viewH: Int, slackPx: Int): Boolean {
        if (viewH <= 0) return true
        if (contentH <= viewH) return true
        return contentH - (scrollY + viewH) <= slackPx
    }
}
