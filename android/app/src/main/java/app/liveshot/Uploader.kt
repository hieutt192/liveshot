package app.liveshot

import android.content.Context
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Gửi ảnh trong hàng chờ lên Supabase. Mất mạng thì giữ ảnh lại và thử lại sau,
 * nên không bao giờ mất ảnh của khách.
 */
object Uploader {
    @Volatile var listener: ((String) -> Unit)? = null
    private val signal = Semaphore(0)
    private var started = false
    @Volatile private var sent = 0

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        started = true
        Thread({ loop(ctx.applicationContext) }, "uploader").start()
    }

    fun kick() = signal.release()

    private fun report(s: String) {
        listener?.invoke(s)
    }

    private fun waitFor(seconds: Long) {
        signal.tryAcquire(seconds, TimeUnit.SECONDS)
        signal.drainPermits()
    }

    private fun loop(ctx: Context) {
        while (true) {
            val files = (Store.queueDir(ctx).listFiles()?.toList() ?: emptyList())
                .filter { it.name.endsWith(".jpg") }
                .sortedBy { it.lastModified() }
            if (files.isEmpty()) {
                report(if (sent > 0) "☁️ Đã gửi $sent ảnh lên cho khách" else "☁️ Hàng chờ trống")
                waitFor(15)
                continue
            }
            var failed = false
            for ((i, f) in files.withIndex()) {
                val eventId = f.name.substringBefore("__")
                val base = f.name.substringAfter("__").removeSuffix(".jpg")
                report("☁️ Đang gửi $base (còn ${files.size - i} ảnh chờ)")
                try {
                    Supa.uploadPhoto(ctx, eventId, base, f)
                    f.delete()
                    sent++
                } catch (e: Exception) {
                    report("⏳ Chưa gửi được (${files.size - i} ảnh chờ): ${e.message}. Sẽ tự thử lại…")
                    failed = true
                    break
                }
            }
            if (failed) waitFor(8)
        }
    }
}
