package app.liveshot

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Nhật ký hoạt động của app (giữ trong bộ nhớ, tối đa [MAX] dòng) để người dùng xem và copy khi cần chẩn đoán. */
object AppLog {
    private const val MAX = 800
    private val lines = ArrayDeque<String>()
    private var lastKey = ""
    private var repeat = 0

    @Synchronized
    fun d(tag: String, msg: String) {
        val key = "$tag|$msg"
        if (key == lastKey && lines.isNotEmpty()) {
            repeat++
            lines.removeLast()
            lines.addLast(format(tag, msg) + "  (lặp ×${repeat + 1})")
            return
        }
        lastKey = key
        repeat = 0
        lines.addLast(format(tag, msg))
        while (lines.size > MAX) lines.removeFirst()
        android.util.Log.d("LiveShot", "[$tag] $msg")
    }

    /** Ghi lỗi kèm vài dòng đầu của stack trace. */
    @Synchronized
    fun e(tag: String, msg: String, t: Throwable) {
        val stack = t.stackTrace.take(6).joinToString("\n      ") { "at $it" }
        d(tag, "$msg — ${t.javaClass.simpleName}: ${t.message}\n      $stack")
    }

    private fun format(tag: String, msg: String): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + " [$tag] " + msg

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        lastKey = ""
        repeat = 0
    }
}
