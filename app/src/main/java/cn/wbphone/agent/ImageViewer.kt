package cn.wbphone.agent

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 聊天里那张截图的全屏查看器：点开能放大看清、能存进相册。
 *
 * 为什么要有它（2026-11-23 用户反馈）：截图作为内联图片发进对话后，用户只能看到
 * 一条 190dp 高的缩略图，点不开也存不了——「看到了，但拿不到」。产物卡那条路
 * （AgentLoop.onArtifact）只认工作台里登记过的文件路径，而截图是内存里的位图、
 * 没有路径，所以单独做这个查看器，直接从 Bitmap 出发：
 *   · 双指缩放（以手指焦点为中心），双击在「适应屏幕 / 2.5 倍」之间切换
 *   · 右上角「保存」写进相册 Pictures/月溯（Android 10+ 走 MediaStore，免存储权限）
 *
 * 不引第三方库（项目是 aapt2+kotlinc 手工管线，没有 Gradle 依赖系统），
 * 缩放/拖拽用 framework 的 Matrix + 手势检测器自己实现，够用。
 */
object ImageViewer {

    /** 点开一张内存里的图。name 只用于标题和保存文件名。 */
    fun open(act: Activity, bitmap: Bitmap, title: String = "截图") {
        val dlg = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(act).apply { setBackgroundColor(Color.BLACK) }

        val img = ImageView(act).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.MATRIX
        }
        root.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val matrix = Matrix()

        // 适应屏幕居中（图片和屏宽高比不同时上下/左右留黑，不裁切）
        fun fit() {
            val vw = img.width.toFloat()
            val vh = img.height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val s = minOf(vw / bitmap.width, vh / bitmap.height)
            matrix.reset()
            matrix.postScale(s, s)
            matrix.postTranslate((vw - bitmap.width * s) / 2f, (vh - bitmap.height * s) / 2f)
            img.imageMatrix = matrix
        }

        val scaleDetector = ScaleGestureDetector(act,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cur = scaleOf(matrix)
                    if (cur <= 0f) return false
                    // 上限 8 倍：再大也看不清像素，只会拖成一片糊
                    val next = (cur * detector.scaleFactor).coerceIn(1f, 8f)
                    val step = next / cur
                    matrix.postScale(step, step, detector.focusX, detector.focusY)
                    clamp(matrix, img, bitmap)
                    img.imageMatrix = matrix
                    return true
                }
            })

        val gesture = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                // 只在放大后允许拖动——1 倍时整张图都在屏里，拖动没有意义
                if (scaleOf(matrix) <= 1.005f) return false
                matrix.postTranslate(-dx, -dy)
                clamp(matrix, img, bitmap)
                img.imageMatrix = matrix
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scaleOf(matrix) > 1.05f) {
                    fit()
                } else {
                    val cur = scaleOf(matrix).coerceAtLeast(0.01f)
                    val step = 2.5f / cur
                    matrix.postScale(step, step, e.x, e.y)
                    clamp(matrix, img, bitmap)
                    img.imageMatrix = matrix
                }
                return true
            }
        })

        img.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            gesture.onTouchEvent(ev)
            true
        }

        // ---- 顶栏：← 关闭 | 标题 | 保存 ----
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(act, 12), dp(act, 42), dp(act, 12), dp(act, 10))
            setBackgroundColor(0x66000000)
        }
        val closeBtn = pill(act, "←")
        closeBtn.setOnClickListener { dlg.dismiss() }
        bar.addView(closeBtn)
        bar.addView(Ui.text(act, title, 14f, Color.WHITE, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(act, 12)
            marginEnd = dp(act, 12)
        })
        val saveBtn = pill(act, "保存到相册")
        saveBtn.setOnClickListener {
            saveBtn.isEnabled = false
            saveBtn.text = "保存中…"
            Thread {
                val msg = save(act, bitmap, title)
                act.runOnUiThread {
                    Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
                    saveBtn.isEnabled = true
                    saveBtn.text = if (msg.startsWith("已保存")) "已保存 ✓" else "保存到相册"
                }
            }.start()
        }
        bar.addView(saveBtn)
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP))

        // 底部操作提示：第一次用的人不知道能缩放
        root.addView(Ui.text(act, "双指缩放 · 双击放大 · 拖动查看", 12f, 0x99FFFFFF.toInt(), false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(act, 8), 0, dp(act, 28))
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM))

        dlg.setContentView(root)
        dlg.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        dlg.show()
        img.post { fit() }
    }

    // ------------------------------------------------------------ 保存

    /**
     * 存进系统相册。Android 10+ 走 MediaStore 的 RELATIVE_PATH，**不需要存储权限**；
     * 更老的系统（本项目 minSdk 26）没有那个字段，只能写公共 Pictures 目录——
     * 那需要 WRITE_EXTERNAL_STORAGE，失败就如实报出来，不假装成功。
     */
    private fun save(act: Activity, bitmap: Bitmap, title: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "月溯-$stamp.png"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/月溯")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = act.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return "保存失败：系统没有返回相册写入地址"
                resolver.openOutputStream(uri)?.use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                } ?: return "保存失败：打不开相册写入流"
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                "已保存到相册：Pictures/月溯/$name"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "月溯",
                )
                if (!dir.exists() && !dir.mkdirs()) return "保存失败：建不了目录 ${dir.absolutePath}"
                val f = File(dir, name)
                FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                "已保存到：${f.absolutePath}"
            }
        } catch (e: Exception) {
            "保存失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    // ------------------------------------------------------------ 小工具

    /** 矩阵里的实际缩放倍数（旋转为 0，取第一列向量的长度即可）。 */
    private fun scaleOf(m: Matrix): Float {
        val v = FloatArray(9)
        m.getValues(v)
        return kotlin.math.hypot(v[0], v[1])
    }

    /** 防止把图拖出屏幕：小于视口时居中，大于视口时贴边停住。 */
    private fun clamp(m: Matrix, view: View, bitmap: Bitmap) {
        val r = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        m.mapRect(r)
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        var dx = 0f
        var dy = 0f
        if (r.width() <= vw) {
            dx = (vw - r.width()) / 2f - r.left
        } else {
            if (r.left > 0f) dx = -r.left
            if (r.right < vw) dx = vw - r.right
        }
        if (r.height() <= vh) {
            dy = (vh - r.height()) / 2f - r.top
        } else {
            if (r.top > 0f) dy = -r.top
            if (r.bottom < vh) dy = vh - r.bottom
        }
        if (dx != 0f || dy != 0f) m.postTranslate(dx, dy)
    }

    /** 顶栏按钮：半透明胶囊，和 ArtifactReader 顶栏的 ← / ↗ 同款观感。 */
    private fun pill(act: Activity, label: String): TextView =
        Ui.text(act, label, 13f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(act, 14), dp(act, 8), dp(act, 14), dp(act, 8))
            background = Ui.solid(act, 0x33FFFFFF, dp(act, 18))
            isClickable = true
        }

    private fun dp(act: Activity, value: Int): Int = Ui.dp(act, value)
}
