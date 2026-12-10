package app.liveshot

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import kotlin.math.abs

/** Xem ảnh toàn màn hình: vuốt trái/phải để chuyển ảnh, chụm hai ngón để phóng to, chạm đúp để zoom, chạm một lần để đóng. */
class PhotoViewer(private val act: Activity, private val files: List<File>, private var index: Int) {

    companion object {
        /** Đọc ảnh thu nhỏ về cạnh dài ~[maxDim] px, đã xoay đúng chiều theo EXIF. */
        fun decode(f: File, maxDim: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, bounds)
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
            val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val o = try {
                ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (e: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val deg = when (o) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> return bmp
            }
            val m = Matrix().apply { postRotate(deg) }
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r !== bmp) bmp.recycle()
            return r
        }
    }

    private lateinit var img: ImageView
    private lateinit var counter: TextView
    private lateinit var dlg: Dialog
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    private fun applyTransform() {
        img.scaleX = scale
        img.scaleY = scale
        img.translationX = tx
        img.translationY = ty
    }

    private fun reset() {
        scale = 1f; tx = 0f; ty = 0f
        applyTransform()
    }

    private fun go(delta: Int) {
        val n = index + delta
        if (n < 0 || n >= files.size) return
        index = n
        reset()
        load()
    }

    private fun load() {
        val idx = index
        counter.text = "${idx + 1} / ${files.size}  ·  ${files[idx].name}"
        Thread {
            val bmp = decode(files[idx], 2048)
            act.runOnUiThread { if (idx == index && bmp != null) img.setImageBitmap(bmp) }
        }.start()
    }

    fun show() {
        if (files.isEmpty()) return
        dlg = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(act)
        root.setBackgroundColor(Color.BLACK)
        img = ImageView(act)
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        root.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        counter = TextView(act)
        counter.setTextColor(Color.WHITE)
        counter.textSize = 13f
        counter.setPadding(dp(16), dp(16), dp(16), dp(8))
        counter.setBackgroundColor(0x66000000)
        root.addView(counter, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        val sg = ScaleGestureDetector(act, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                scale = (scale * d.scaleFactor).coerceIn(1f, 5f)
                if (scale <= 1f) { tx = 0f; ty = 0f }
                applyTransform()
                return true
            }
        })
        val gd = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scale > 1.01f) reset() else { scale = 2.5f; applyTransform() }
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale > 1.01f) {
                    tx -= dx; ty -= dy
                    applyTransform()
                    return true
                }
                return false
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scale <= 1.01f && abs(vx) > abs(vy) && abs(vx) > 600f) {
                    go(if (vx < 0) 1 else -1)
                    return true
                }
                return false
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                dlg.dismiss()
                return true
            }
        })
        root.setOnTouchListener { _, ev ->
            sg.onTouchEvent(ev)
            if (!sg.isInProgress) gd.onTouchEvent(ev)
            true
        }
        dlg.setContentView(root)
        load()
        dlg.show()
    }
}
