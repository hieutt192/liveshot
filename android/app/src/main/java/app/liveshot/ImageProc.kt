package app.liveshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import java.io.File
import java.io.FileOutputStream

/** Thu nhỏ ảnh về 2048px, xoay đúng chiều và áp preset màu trước khi gửi khách. */
object ImageProc {
    class Preset(
        val name: String,
        val exposure: Float,
        val contrast: Float,
        val saturation: Float,
        val warmth: Float,
        val lut: Lut? = null,
        /** Tên file nếu là preset do người dùng import (null = preset có sẵn). */
        val file: String? = null
    )

    val PRESETS = listOf(
        Preset("Không chỉnh", 0f, 1f, 1f, 0f),
        Preset("Tự nhiên", 0.04f, 1.05f, 1.05f, 0.02f),
        Preset("Sáng trong", 0.12f, 1.0f, 1.0f, -0.02f),
        Preset("Ấm áp", 0.06f, 1.05f, 1.1f, 0.07f),
        Preset("Đen trắng", 0.04f, 1.15f, 0f, 0f)
    )

    fun process(src: File, dst: File, preset: Preset, autoExposure: Boolean, maxEdge: Int = 2048) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        if (bounds.outWidth <= 0) throw IllegalArgumentException("Không đọc được ảnh ${src.name}")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(src.path, opts)
            ?: throw IllegalArgumentException("Không giải mã được ${src.name}")

        val orientation = try {
            ExifInterface(src.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val m = Matrix()
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(decoded.width, decoded.height))
        m.postScale(scale, scale)
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        val sized = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        if (sized !== decoded) decoded.recycle()

        val gain = if (autoExposure) autoGain(sized) else 1f
        val out = Bitmap.createBitmap(sized.width, sized.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        paint.colorFilter = ColorMatrixColorFilter(colorMatrix(preset, gain))
        Canvas(out).drawBitmap(sized, 0f, 0f, paint)
        sized.recycle()
        preset.lut?.let { applyLut(out, it) }
        FileOutputStream(dst).use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        out.recycle()
    }

    /** Áp LUT 3D (nội suy tam tuyến) lên ảnh. */
    private fun applyLut(bmp: Bitmap, lut: Lut) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val n = lut.size
        val d = lut.data
        val sc = (n - 1) / 255f
        val dr = 3
        val dg = 3 * n
        val db = 3 * n * n
        for (i in px.indices) {
            val p = px[i]
            val r = ((p shr 16) and 0xff) * sc
            val g = ((p shr 8) and 0xff) * sc
            val b = (p and 0xff) * sc
            val r0 = minOf(r.toInt(), n - 2)
            val g0 = minOf(g.toInt(), n - 2)
            val b0 = minOf(b.toInt(), n - 2)
            val fr = r - r0
            val fg = g - g0
            val fb = b - b0
            val base = ((b0 * n + g0) * n + r0) * 3
            var o0 = 0f
            var o1 = 0f
            var o2 = 0f
            for (c in 0..2) {
                val c000 = d[base + c]
                val c100 = d[base + dr + c]
                val c010 = d[base + dg + c]
                val c110 = d[base + dr + dg + c]
                val c001 = d[base + db + c]
                val c101 = d[base + db + dr + c]
                val c011 = d[base + db + dg + c]
                val c111 = d[base + db + dg + dr + c]
                val x00 = c000 + (c100 - c000) * fr
                val x10 = c010 + (c110 - c010) * fr
                val x01 = c001 + (c101 - c001) * fr
                val x11 = c011 + (c111 - c011) * fr
                val y0 = x00 + (x10 - x00) * fg
                val y1 = x01 + (x11 - x01) * fg
                val v = y0 + (y1 - y0) * fb
                when (c) { 0 -> o0 = v; 1 -> o1 = v; else -> o2 = v }
            }
            val ro = (o0 * 255f + 0.5f).toInt().coerceIn(0, 255)
            val go = (o1 * 255f + 0.5f).toInt().coerceIn(0, 255)
            val bo = (o2 * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (p and (0xff shl 24)) or (ro shl 16) or (go shl 8) or bo
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    private fun colorMatrix(p: Preset, gain: Float): ColorMatrix {
        val cm = ColorMatrix()
        cm.setSaturation(p.saturation)
        val e = (1f + p.exposure) * gain
        val c = p.contrast
        val t = (1f - c) * 128f
        val adjust = ColorMatrix(
            floatArrayOf(
                c * e * (1f + p.warmth), 0f, 0f, 0f, t,
                0f, c * e, 0f, 0f, t,
                0f, 0f, c * e * (1f - p.warmth), 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cm.postConcat(adjust)
        return cm
    }

    /** Cân sáng tự động đơn giản: kéo độ sáng trung bình về khoảng 46%. */
    private fun autoGain(b: Bitmap): Float {
        val small = Bitmap.createScaledBitmap(b, 64, 64, true)
        val px = IntArray(64 * 64)
        small.getPixels(px, 0, 64, 0, 0, 64, 64)
        if (small !== b) small.recycle()
        var sum = 0.0
        for (p in px) {
            sum += 0.299 * ((p shr 16) and 0xff) + 0.587 * ((p shr 8) and 0xff) + 0.114 * (p and 0xff)
        }
        val mean = (sum / px.size / 255.0).toFloat()
        if (mean < 0.02f) return 1f
        return (0.46f / mean).coerceIn(0.85f, 1.35f)
    }
}
