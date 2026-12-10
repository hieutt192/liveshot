package app.liveshot

import android.content.Context
import org.json.JSONObject
import java.io.File

/** LUT 3D đọc từ file .cube. [data] xếp theo thứ tự R chạy nhanh nhất, rồi G, rồi B. */
class Lut(val size: Int, val data: FloatArray)

/** Preset có sẵn + preset người dùng import (.cube hoặc .json). */
object Presets {
    private const val MAX_BYTES = 20 * 1024 * 1024
    private val cache = HashMap<String, ImageProc.Preset>()

    private fun dir(ctx: Context) = File(ctx.filesDir, "presets").apply { mkdirs() }

    fun custom(ctx: Context): List<ImageProc.Preset> =
        (dir(ctx).listFiles()?.toList() ?: emptyList())
            .sortedBy { it.name.lowercase() }
            .mapNotNull { load(it) }

    fun all(ctx: Context): List<ImageProc.Preset> = ImageProc.PRESETS + custom(ctx)

    /** Preset đang chọn; nếu chưa chọn thì dùng "Tự nhiên". */
    fun selected(ctx: Context): ImageProc.Preset {
        val list = all(ctx)
        val name = Store.get(ctx, "preset_name")
        list.firstOrNull { it.name == name }?.let { return it }
        val idx = Store.get(ctx, "preset").toIntOrNull()
        if (name.isEmpty() && idx != null && idx in ImageProc.PRESETS.indices) return ImageProc.PRESETS[idx]
        return ImageProc.PRESETS[1]
    }

    fun select(ctx: Context, name: String) = Store.put(ctx, "preset_name" to name)

    private fun load(f: File): ImageProc.Preset? {
        val key = f.name + "#" + f.lastModified()
        cache[key]?.let { return it }
        return try {
            val text = f.readText()
            val p = if (f.extension.equals("cube", true)) {
                val (name, lut) = parseCube(text, f.nameWithoutExtension)
                ImageProc.Preset(name, 0f, 1f, 1f, 0f, lut, f.name)
            } else {
                parseJson(text, f.nameWithoutExtension, f.name)
            }
            val named = if (ImageProc.PRESETS.any { it.name == p.name })
                ImageProc.Preset(p.name + " (import)", p.exposure, p.contrast, p.saturation, p.warmth, p.lut, p.file)
            else p
            cache[key] = named
            named
        } catch (e: Exception) {
            null
        }
    }

    /** Nhập một file preset. Trả về tên preset đã lưu. Ném lỗi nếu file không hợp lệ. */
    fun import(ctx: Context, displayName: String, bytes: ByteArray): String {
        if (bytes.size > MAX_BYTES) throw IllegalArgumentException("File quá lớn (tối đa 20 MB)")
        val text = bytes.toString(Charsets.UTF_8)
        val base = displayName.substringBeforeLast('.').ifBlank { "preset" }
        val isCube = displayName.endsWith(".cube", true) || text.contains("LUT_3D_SIZE")
        val isJson = !isCube && (displayName.endsWith(".json", true) || text.trimStart().startsWith("{"))
        if (!isCube && !isJson) throw IllegalArgumentException("Chỉ hỗ trợ file .cube (LUT 3D) hoặc .json")

        val safe = base.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifEmpty { "preset" }
        val fileName = safe + if (isCube) ".cube" else ".json"
        // Kiểm tra hợp lệ xong mới ghi file
        if (isCube) parseCube(text, base) else parseJson(text, base, fileName)
        val out = File(dir(ctx), fileName)
        out.writeBytes(bytes)
        return load(out)?.name ?: base
    }

    fun delete(ctx: Context, p: ImageProc.Preset): Boolean {
        val f = p.file ?: return false
        return File(dir(ctx), f).delete()
    }

    private fun parseJson(text: String, fallback: String, file: String): ImageProc.Preset {
        val o = JSONObject(text)
        val name = o.optString("name", fallback).ifBlank { fallback }
        return ImageProc.Preset(
            name,
            o.optDouble("exposure", 0.0).toFloat().coerceIn(-1f, 1f),
            o.optDouble("contrast", 1.0).toFloat().coerceIn(0.5f, 2f),
            o.optDouble("saturation", 1.0).toFloat().coerceIn(0f, 2f),
            o.optDouble("warmth", 0.0).toFloat().coerceIn(-0.3f, 0.3f),
            null,
            file
        )
    }

    fun parseCube(text: String, fallback: String): Pair<String, Lut> {
        var size = 0
        var title: String? = null
        var vals = FloatArray(0)
        var count = 0
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            if (t[0].isLetter()) {
                when {
                    t.startsWith("TITLE") -> title = t.substringAfter("TITLE").trim().trim('"')
                    t.startsWith("LUT_3D_SIZE") -> {
                        size = t.split(Regex("\\s+"))[1].toInt()
                        if (size < 2 || size > 65) throw IllegalArgumentException("Kích thước LUT không hợp lệ: $size")
                        vals = FloatArray(size * size * size * 3)
                    }
                    t.startsWith("LUT_1D_SIZE") -> throw IllegalArgumentException("Chỉ hỗ trợ LUT 3D (LUT_3D_SIZE)")
                }
                continue
            }
            if (size == 0) throw IllegalArgumentException("File .cube thiếu dòng LUT_3D_SIZE")
            val p = t.split(Regex("\\s+"))
            if (p.size < 3) continue
            if (count + 3 > vals.size) throw IllegalArgumentException("File .cube thừa dữ liệu")
            vals[count++] = p[0].toFloat()
            vals[count++] = p[1].toFloat()
            vals[count++] = p[2].toFloat()
        }
        if (size == 0 || count != vals.size) throw IllegalArgumentException("File .cube thiếu hoặc sai dữ liệu")
        val name = title?.takeIf { it.isNotBlank() } ?: fallback
        return name to Lut(size, vals)
    }
}
