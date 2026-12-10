package app.liveshot

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** Lưu cài đặt và đường dẫn thư mục. */
object Store {
    const val NO_EVENT = "chua-chon-su-kien"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("liveshot", Context.MODE_PRIVATE)

    fun get(ctx: Context, key: String): String = prefs(ctx).getString(key, "") ?: ""

    fun put(ctx: Context, vararg kv: Pair<String, String>) {
        val e = prefs(ctx).edit()
        for ((k, v) in kv) e.putString(k, v)
        e.apply()
    }

    fun supabaseUrl(ctx: Context) = get(ctx, "supabase_url").trim().trimEnd('/')
    fun webUrl(ctx: Context) = get(ctx, "web_url").trim().trimEnd('/')
    fun eventId(ctx: Context) = get(ctx, "event_id")

    fun guestLink(ctx: Context) = "${webUrl(ctx)}/g.html?t=${get(ctx, "guest_token")}"
    fun clientLink(ctx: Context) = "${webUrl(ctx)}/pick.html?t=${get(ctx, "client_token")}"

    /** Ảnh gốc (JPG + ARW) của từng sự kiện. Nằm trong Android/data/app.liveshot/files/events/... */
    fun originalsDir(ctx: Context, eventId: String): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "events/$eventId").apply { mkdirs() }
    }

    /** Ảnh đã xử lý đang chờ người chụp duyệt trước khi gửi khách. */
    fun holdDir(ctx: Context): File = File(ctx.filesDir, "hold").apply { mkdirs() }

    /** Hàng chờ ảnh đã xử lý, chưa gửi lên mạng (giữ lại kể cả khi tắt app). */
    fun queueDir(ctx: Context): File = File(ctx.filesDir, "queue").apply { mkdirs() }
}
