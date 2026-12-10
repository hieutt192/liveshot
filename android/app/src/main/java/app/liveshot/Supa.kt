package app.liveshot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Gọi Supabase qua REST (không cần thư viện ngoài). */
object Supa {
    private class HttpResult(val code: Int, val body: String)

    private fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray? = null): HttpResult {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 60000
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return HttpResult(code, text)
        } finally {
            c.disconnect()
        }
    }

    private fun check(r: HttpResult): String {
        if (r.code !in 200..299) throw IOException("HTTP ${r.code}: ${r.body.take(200)}")
        return r.body
    }

    private fun base(ctx: Context): String {
        val u = Store.supabaseUrl(ctx)
        if (u.isEmpty()) throw IOException("Chưa nhập Supabase URL trong Cài đặt")
        return u
    }

    private fun key(ctx: Context) = Store.get(ctx, "anon_key").trim()

    private fun saveSession(ctx: Context, j: JSONObject) {
        val exp = System.currentTimeMillis() / 1000 + j.optLong("expires_in", 3600)
        Store.put(
            ctx,
            "access" to j.getString("access_token"),
            "refresh" to j.getString("refresh_token"),
            "expires_at" to exp.toString()
        )
    }

    fun login(ctx: Context, email: String, password: String) {
        val body = JSONObject().put("email", email).put("password", password).toString().toByteArray()
        val r = request(
            "POST", "${base(ctx)}/auth/v1/token?grant_type=password",
            mapOf("apikey" to key(ctx), "Content-Type" to "application/json"), body
        )
        saveSession(ctx, JSONObject(check(r)))
    }

    @Synchronized
    private fun token(ctx: Context): String {
        val access = Store.get(ctx, "access")
        if (access.isEmpty()) throw IOException("Chưa đăng nhập (vào Cài đặt)")
        val exp = Store.get(ctx, "expires_at").toLongOrNull() ?: 0L
        if (System.currentTimeMillis() / 1000 < exp - 120) return access
        val body = JSONObject().put("refresh_token", Store.get(ctx, "refresh")).toString().toByteArray()
        val r = request(
            "POST", "${base(ctx)}/auth/v1/token?grant_type=refresh_token",
            mapOf("apikey" to key(ctx), "Content-Type" to "application/json"), body
        )
        saveSession(ctx, JSONObject(check(r)))
        return Store.get(ctx, "access")
    }

    private fun authHeaders(ctx: Context, json: Boolean = true): MutableMap<String, String> {
        val h = mutableMapOf("apikey" to key(ctx), "Authorization" to "Bearer ${token(ctx)}")
        if (json) h["Content-Type"] = "application/json"
        return h
    }

    fun createEvent(ctx: Context, name: String): JSONObject {
        val h = authHeaders(ctx)
        h["Prefer"] = "return=representation"
        val r = request("POST", "${base(ctx)}/rest/v1/events", h, JSONObject().put("name", name).toString().toByteArray())
        return JSONArray(check(r)).getJSONObject(0)
    }

    fun listEvents(ctx: Context): JSONArray =
        JSONArray(check(request("GET", "${base(ctx)}/rest/v1/events?select=*&order=created_at.desc&limit=50", authHeaders(ctx, false))))

    fun getEvent(ctx: Context, id: String): JSONObject? =
        JSONArray(check(request("GET", "${base(ctx)}/rest/v1/events?select=*&id=eq.$id", authHeaders(ctx, false)))).optJSONObject(0)

    fun uploadPhoto(ctx: Context, eventId: String, baseName: String, file: File) {
        val path = "$eventId/$baseName.jpg"
        val h = authHeaders(ctx, false)
        h["Content-Type"] = "image/jpeg"
        h["x-upsert"] = "true"
        check(request("POST", "${base(ctx)}/storage/v1/object/photos/$path", h, file.readBytes()))

        val h2 = authHeaders(ctx)
        h2["Prefer"] = "resolution=merge-duplicates,return=minimal"
        val row = JSONObject().put("event_id", eventId).put("file_name", baseName).put("path", path)
        check(request("POST", "${base(ctx)}/rest/v1/photos?on_conflict=event_id,file_name", h2, row.toString().toByteArray()))
    }

    /** Danh sách (tên file, ghi chú) các ảnh dâu rể đã thả tim. */
    fun pickedPhotos(ctx: Context, eventId: String): List<Pair<String, String>> {
        val arr = JSONArray(check(request(
            "GET",
            "${base(ctx)}/rest/v1/photos?select=file_name,note&event_id=eq.$eventId&hearted=is.true&order=file_name",
            authHeaders(ctx, false)
        )))
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val note = if (o.isNull("note")) "" else o.getString("note")
            out.add(o.getString("file_name") to note)
        }
        return out
    }
}
