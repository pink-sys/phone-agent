package cn.wbphone.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 拓展页用的轻量图片加载（搜菜谱封面/步骤图）。
 *
 * 项目原则是不引第三方库，这里手写最小可用集：
 * - 磁盘缓存：ext cache/img/<md5(url)>，应用卸载自动清，不占用户空间
 * - 内存 LRU：约 1/8 堆，滑动列表不重复解码
 * - 回调防串：加载完成时比对 ImageView 的 tag，视图已复用/换内容就丢弃
 * - 解码降采样：按目标像素宽算 inSampleSize，列表缩略图不解全尺寸
 *
 * 用法：`Img.load(iv, url, targetPx)`；页面关闭不用清理——tag 比对已经挡住了
 * 迟到的回调，下载线程最多多跑一次无害下载。
 */
object Img {

    private val main = Handler(Looper.getMainLooper())
    private val mem = object : android.util.LruCache<String, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceAtLeast(4 * 1024))) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    /** 给 ImageView 加载 URL 图；失败静默（缩略图缺一张不值得打扰）。 */
    fun load(iv: ImageView, url: String, targetPx: Int) {
        if (url.isBlank()) return
        iv.tag = url
        mem.get(url)?.let { b ->
            if (iv.tag == url) iv.setImageBitmap(b)
            return
        }
        // 先清旧图再异步取，避免闪现上一条目的封面
        iv.setImageBitmap(null)
        Thread {
            val bmp = fetch(url, targetPx) ?: return@Thread
            mem.put(url, bmp)
            main.post {
                // tag 变了 = 视图已经被绑到别的 URL，丢弃
                if (iv.tag == url) iv.setImageBitmap(bmp)
            }
        }.start()
    }

    /** 下载 + 解码；磁盘有缓存就不出网。 */
    private fun fetch(url: String, targetPx: Int): Bitmap? {
        val f = cacheFile(url)
        if (f.isFile) return decode(f, targetPx)
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true // 豆果封面有 301 到 https 的情况
            conn.inputStream.use { input ->
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                if (!tmp.renameTo(f)) {
                    f.delete(); tmp.renameTo(f)
                }
            }
            decode(f, targetPx)
        }.getOrNull()
    }

    private fun cacheFile(url: String): File {
        val md5 = MessageDigest.getInstance("MD5").digest(url.toByteArray())
        val name = md5.joinToString("") { "%02x".format(it) }
        return File(extCacheDir(), name)
    }

    private var cache: File? = null

    /** ext cache/img/（Workbench 或 AgentHost 初始化时调一次）。 */
    fun initCacheDir(dir: File) {
        cache = File(dir, "img").apply { mkdirs() }
    }

    private fun extCacheDir(): File =
        cache ?: File(System.getProperty("java.io.tmpdir") ?: ".", "img")

    /** 按目标宽降采样解码；解不出把坏缓存删掉，下次重新下载。 */
    private fun decode(f: File, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            f.delete(); return null
        }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(f.absolutePath, opts)
    }
}
