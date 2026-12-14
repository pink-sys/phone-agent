package cn.wbphone.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Spannable
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.MotionEvent
import android.widget.TextView

/**
 * 正文链接「点得动」的唯一一套实现。
 *
 * 挂 span 只决定「长什么样」，能不能点还差一个 movement method——这是两处渲染
 * （聊天气泡 [ChatUi]、工作台阅读页 [ArtifactReader]）栽过的同一个坑：
 * 链接变蓝了，点上去什么都不发生。以前这份判定只写在聊天的流式渲染里，
 * 跑完换装成富渲染、或走阅读页时全漏了，于是「流式能点、跑完点不了」。
 *
 * 两个能力：
 * - [enable]：真的含可点 span 才挂 movement method，且挂的是「只有手指压住链接
 *   才接管触摸」的那个——系统 LinkMovementMethod 会把整个 TextView 的
 *   DOWN/MOVE/UP 全吃掉，气泡长按菜单（复制/分享/引用）跟着一起废；
 * - [open]：补 scheme 再交给浏览器。模型写的链接常是 `www.xx.com` 或裸域名，
 *   直接 ACTION_VIEW 会「没有应用可打开」，用户看到的就是点了没反应。
 */
object LinkTaps {

    /**
     * 有可点 span 才挂；返回是否挂上，方便调用方区分「本来没链接」和「漏挂」。
     * 无链接的 TextView 保持不设 movement method：普通点按、长按、选择原样走自己的手势。
     */
    fun enable(tv: TextView): Boolean {
        val s = tv.text as? Spanned ?: return false
        if (s.getSpans(0, s.length, ClickableSpan::class.java).isEmpty()) return false
        tv.movementMethod = OnlyInTouch()
        return true
    }

    /** 点正文里的链接：交给浏览器。没装浏览器或链接非法就弹个提示，别无声无息。 */
    fun open(ctx: Context, url: String) {
        val u = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(u))
            // 非 Activity 上下文（服务里的视图）起 Activity 不带 NEW_TASK 会抛异常
            if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            android.widget.Toast.makeText(ctx, "打不开这个链接", android.widget.Toast.LENGTH_SHORT)
                .show()
        }
    }

    /**
     * 只在手指真压住链接时接管触摸。
     *
     * 先做命中测试：压的不是链接就返回 false，事件原样落回 TextView 自己的手势——
     * 气泡长按菜单、阅读页的纵向滚动都不受影响（2026-11-19 加链接时差点踩的坑）。
     */
    private class OnlyInTouch : LinkMovementMethod() {
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            val layout = widget.layout ?: return false
            val x = event.x.toInt() + widget.scrollX - widget.totalPaddingLeft
            val y = event.y.toInt() + widget.scrollY - widget.totalPaddingTop
            if (x < 0 || y < 0 || x > layout.width || y > layout.height) return false
            val line = layout.getLineForVertical(y)
            val off = layout.getOffsetForHorizontal(line, x.toFloat())
            val hit = buffer.getSpans(off, off, ClickableSpan::class.java)
            return if (hit.isEmpty()) false else super.onTouchEvent(widget, buffer, event)
        }
    }
}
