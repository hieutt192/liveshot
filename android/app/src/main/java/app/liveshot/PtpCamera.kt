package app.liveshot

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpException(msg: String) : Exception(msg)

/**
 * Nói chuyện với máy ảnh qua giao thức PTP (USB Still Image class),
 * kèm phần mở rộng của Sony dùng ở chế độ "PC Remote" (giống gphoto2 / Imaging Edge).
 */
class PtpCamera(private val conn: UsbDeviceConnection, private val intf: UsbInterface) {

    class Response(val code: Int, val params: IntArray)
    class Event(val code: Int, val params: IntArray)
    class ObjInfo(val format: Int, val size: Long, val name: String)

    companion object {
        const val OK = 0x2001
        const val SESSION_ALREADY_OPEN = 0x201E

        const val OC_OPEN_SESSION = 0x1002
        const val OC_CLOSE_SESSION = 0x1003
        const val OC_GET_OBJECT_INFO = 0x1008
        const val OC_GET_OBJECT = 0x1009

        const val OC_SONY_SDIO_CONNECT = 0x9201
        const val OC_SONY_GET_EXT_DEVICE_INFO = 0x9202
        const val OC_SET_DEVICE_PROP_VALUE = 0x1016
        const val OC_SONY_SET_CONTROL_A = 0x9205
        const val OC_SONY_SET_CONTROL_B = 0x9207
        const val OC_SONY_GET_ALL_DEVICE_PROP_DATA = 0x9209

        // Nút chụp từ xa của Sony: S1 = lấy nét (nửa nút), S2 = chụp. Giá trị 2 = nhấn, 1 = nhả.
        /** Trạng thái live view (thường = 1 khi máy sẵn sàng trả hình). */
        const val DPC_SONY_LIVEVIEW_STATUS = 0xD221

        const val DPC_SONY_S1 = 0xD2C1
        const val DPC_SONY_S2 = 0xD2C2

        // Thông số hiển thị
        const val DPC_APERTURE = 0x5007
        const val DPC_EXPOSURE_MODE = 0x500E
        const val DPC_EXPOSURE_BIAS = 0x5010
        const val DPC_SONY_SHUTTER = 0xD20D
        const val DPC_SONY_ISO = 0xD21E

        /** Handle "live view" đặc biệt của Sony. */
        val SONY_LIVEVIEW_HANDLE: Int = 0xFFFFC002L.toInt()

        const val EC_OBJECT_ADDED = 0x4002
        const val EC_SONY_OBJECT_ADDED = 0xC201

        const val DPC_SONY_OBJECT_IN_MEMORY = 0xD215

        /** Handle "ảnh vừa chụp" đặc biệt của Sony. */
        val SONY_CAPTURED_HANDLE: Int = 0xFFFFC001L.toInt()
    }

    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint
    private val epEvent: UsbEndpoint?
    private var transactionId = 0
    private val lock = Any()
    private val buf = ByteArray(512 * 1024)
    private val eventBuf = ByteArray(64)

    val hasEventEndpoint: Boolean get() = epEvent != null

    init {
        var i: UsbEndpoint? = null
        var o: UsbEndpoint? = null
        var e: UsbEndpoint? = null
        for (k in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(k)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) i = ep
            else if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) o = ep
            else if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) e = ep
        }
        epIn = i ?: throw PtpException("Không tìm thấy cổng dữ liệu vào (bulk IN)")
        epOut = o ?: throw PtpException("Không tìm thấy cổng dữ liệu ra (bulk OUT)")
        epEvent = e
        if (!conn.claimInterface(intf, true)) throw PtpException("Không chiếm được cổng USB của máy ảnh")
        // Phiên trước có thể để lại cổng ở trạng thái treo
        clearHalt(epIn)
        clearHalt(epOut)
    }

    // ------------------------------------------------------------------ low level

    private fun writeAll(data: ByteArray) {
        var off = 0
        while (off < data.size) {
            val n = conn.bulkTransfer(epOut, data, off, minOf(16384, data.size - off), 5000)
            if (n < 0) {
                AppLog.d("usb", "Ghi lệnh xuống máy ảnh lỗi (bulk OUT trả $n)")
                clearHalt(epOut)
                throw PtpException("Lỗi gửi lệnh qua USB")
            }
            off += n
        }
    }

    private fun readPacket(timeoutMs: Int = 15000): Int {
        var n: Int
        var tries = 0
        val t0 = System.currentTimeMillis()
        do {
            n = conn.bulkTransfer(epIn, buf, buf.size, timeoutMs)
            tries++
        } while (n == 0 && tries < 4) // bỏ qua gói rỗng (ZLP)
        if (n < 0) {
            val took = System.currentTimeMillis() - t0
            AppLog.d("usb", "Đọc từ máy ảnh lỗi sau ${took}ms (giới hạn ${timeoutMs}ms)" +
                if (took < timeoutMs / 2) " — lỗi tức thì, nhiều khả năng cổng bị STALL" else " — hết giờ chờ")
            // Cổng USB có thể đang bị STALL: gỡ trạng thái treo để các lệnh sau còn chạy được.
            clearHalt(epIn)
            throw PtpException("Máy ảnh không phản hồi")
        }
        return n
    }

    /** Gỡ trạng thái treo (STALL/halt) của một cổng USB. */
    private fun clearHalt(ep: UsbEndpoint) {
        try {
            // CLEAR_FEATURE(ENDPOINT_HALT) gửi tới cổng
            val r = conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
            AppLog.d("usb", "Clear halt ep%d → %d".format(ep.endpointNumber, r))
        } catch (e: Exception) {
            AppLog.e("usb", "Clear halt lỗi", e)
        }
    }

    /** Yêu cầu reset thiết bị theo chuẩn PTP (Still Image class). */
    private fun deviceReset() {
        try {
            val r = conn.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 2000)
            AppLog.d("usb", "PTP device reset → $r")
        } catch (e: Exception) {
            AppLog.e("usb", "Device reset lỗi", e)
        }
    }

    private fun sendCommand(code: Int, params: IntArray) {
        transactionId++
        val len = 12 + 4 * params.size
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(len)
        b.putShort(1) // command block
        b.putShort(code.toShort())
        b.putInt(transactionId)
        for (p in params) b.putInt(p)
        writeAll(b.array())
    }

    /** Gửi một lệnh PTP; nếu có pha dữ liệu thì ghi vào [sink]. */
    fun call(code: Int, params: IntArray = IntArray(0), sink: OutputStream? = null, outData: ByteArray? = null, timeoutMs: Int = 15000): Response =
        synchronized(lock) { callLocked(code, params, sink, outData, timeoutMs) }

    private fun callLocked(code: Int, params: IntArray, sink: OutputStream?, outData: ByteArray?, timeoutMs: Int): Response {
        sendCommand(code, params)
        if (outData != null) { // pha dữ liệu gửi đi (host -> máy ảnh)
            val len = 12 + outData.size
            val d = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            d.putInt(len)
            d.putShort(2) // data block
            d.putShort(code.toShort())
            d.putInt(transactionId)
            d.put(outData)
            writeAll(d.array())
        }
        while (true) {
            var n = readPacket(timeoutMs)
            if (n < 12) throw PtpException("Gói tin từ máy ảnh quá ngắn")
            val hb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val len = hb.getInt(0).toLong() and 0xffffffffL
            val type = hb.getShort(4).toInt() and 0xffff
            // Gói còn sót từ lệnh trước (mã giao dịch nhỏ hơn hiện tại) thì đọc bỏ, không để lệch nhịp.
            val tid = hb.getInt(8)
            val stale = tid != 0 && (tid.toLong() and 0xffffffffL) < (transactionId.toLong() and 0xffffffffL)
            if (type == 2) { // data block
                if (stale) AppLog.d("ptp", "Bỏ gói dữ liệu cũ (tid=$tid, hiện tại=$transactionId)")
                val out = if (stale) null else sink
                var remaining = len - 12
                val firstTake = minOf((n - 12).toLong(), remaining).toInt()
                out?.write(buf, 12, firstTake)
                remaining -= firstTake
                while (remaining > 0) {
                    n = readPacket(timeoutMs)
                    val take = minOf(n.toLong(), remaining).toInt()
                    out?.write(buf, 0, take)
                    remaining -= take
                }
                continue
            }
            if (type == 3) { // response block
                if (stale) {
                    AppLog.d("ptp", "Bỏ gói phản hồi cũ (tid=$tid, hiện tại=$transactionId)")
                    continue
                }
                val rc = hb.getShort(6).toInt() and 0xffff
                if (rc != OK) AppLog.d("ptp", "Lệnh 0x%04X trả mã 0x%04X".format(code, rc))
                val np = ((minOf(len, n.toLong()) - 12) / 4).toInt().coerceIn(0, 5)
                val ps = IntArray(np) { hb.getInt(12 + 4 * it) }
                return Response(rc, ps)
            }
            // loại gói khác: bỏ qua
        }
        throw PtpException("unreachable")
    }

    /** Đọc bỏ mọi dữ liệu còn kẹt trên đường USB (dùng sau khi một lệnh bị lỗi) để các lệnh sau không bị lệch. */
    fun flush() {
        synchronized(lock) {
            var i = 0
            while (i < 64) {
                val n = conn.bulkTransfer(epIn, buf, buf.size, 60)
                if (n <= 0) break
                i++
            }
            if (i > 0) AppLog.d("usb", "Đã dọn $i gói dữ liệu còn kẹt")
        }
    }

    /** Đọc sự kiện từ cổng interrupt (null nếu không có gì trong [timeoutMs]). */
    fun pollEvent(timeoutMs: Int): Event? {
        val ep = epEvent ?: return null
        val n = conn.bulkTransfer(ep, eventBuf, eventBuf.size, timeoutMs)
        if (n < 12) return null
        val b = ByteBuffer.wrap(eventBuf).order(ByteOrder.LITTLE_ENDIAN)
        val code = b.getShort(6).toInt() and 0xffff
        val np = ((n - 12) / 4).coerceIn(0, 3)
        return Event(code, IntArray(np) { b.getInt(12 + 4 * it) })
    }

    // ------------------------------------------------------------------ Sony

    fun openSony() {
        var r = try {
            call(OC_OPEN_SESSION, intArrayOf(1))
        } catch (e: PtpException) {
            // Máy đang kẹt từ phiên trước: reset rồi thử lại một lần
            AppLog.d("ptp", "Mở phiên lần đầu lỗi (${e.message}), thử reset thiết bị")
            deviceReset()
            Thread.sleep(800)
            clearHalt(epIn)
            clearHalt(epOut)
            call(OC_OPEN_SESSION, intArrayOf(1))
        }
        if (r.code == SESSION_ALREADY_OPEN) {
            call(OC_CLOSE_SESSION)
            r = call(OC_OPEN_SESSION, intArrayOf(1))
        }
        if (r.code != OK && r.code != SESSION_ALREADY_OPEN) {
            throw PtpException("Mở phiên PTP lỗi 0x%04X. Máy ảnh đã để USB Connection = PC Remote chưa?".format(r.code))
        }
        // Bắt tay kiểu Sony (giống Imaging Edge Remote / gphoto2)
        val scratch = ByteArrayOutputStream()
        call(OC_SONY_SDIO_CONNECT, intArrayOf(1, 0, 0), scratch)
        call(OC_SONY_SDIO_CONNECT, intArrayOf(2, 0, 0), scratch)
        call(OC_SONY_GET_EXT_DEVICE_INFO, intArrayOf(0xC8), scratch)
        call(OC_SONY_SDIO_CONNECT, intArrayOf(3, 0, 0), scratch)
    }

    /** Số ảnh đang chờ trong bộ nhớ máy; > 0x8000 nghĩa là có ảnh mới. null nếu không đọc được. */
    fun objectsInMemory(): Int? {
        val out = ByteArrayOutputStream()
        val r = try {
            call(OC_SONY_GET_ALL_DEVICE_PROP_DATA, IntArray(0), out)
        } catch (e: PtpException) {
            throw e
        }
        if (r.code != OK) return null
        return try {
            SonyProps.find(out.toByteArray(), DPC_SONY_OBJECT_IN_MEMORY)
        } catch (e: Exception) {
            null
        }
    }

    /** Đọc toàn bộ thuộc tính hiện tại (ISO, khẩu độ, tốc độ, số ảnh chờ…) kèm danh sách giá trị cho phép. */
    fun readProps(): Map<Int, SonyProps.Prop>? {
        val out = ByteArrayOutputStream()
        val r = call(OC_SONY_GET_ALL_DEVICE_PROP_DATA, IntArray(0), out)
        if (r.code != OK) return null
        val bytes = out.toByteArray()
        val m = HashMap<Int, SonyProps.Prop>(SonyProps.parseFull(bytes))
        // Phòng hờ: luôn có số ảnh chờ trong bộ nhớ máy, kể cả khi parse đầy đủ bị lệch.
        if (!m.containsKey(DPC_SONY_OBJECT_IN_MEMORY)) {
            val n = try { SonyProps.find(bytes, DPC_SONY_OBJECT_IN_MEMORY) } catch (e: Exception) { null }
            if (n != null) m[DPC_SONY_OBJECT_IN_MEMORY] = SonyProps.Prop(6, false, n, emptyList())
        }
        return m
    }

    /** Đổi một thông số của máy ảnh (ISO, khẩu độ, tốc độ, EV…). */
    fun setProp(prop: Int, value: Int, type: Int) {
        val sz = when (type) { 1, 2 -> 1; 3, 4 -> 2; else -> 4 }
        val bb = ByteBuffer.allocate(sz).order(ByteOrder.LITTLE_ENDIAN)
        when (sz) { 1 -> bb.put(value.toByte()); 2 -> bb.putShort(value.toShort()); else -> bb.putInt(value) }
        val data = bb.array()
        val r = call(OC_SONY_SET_CONTROL_A, intArrayOf(prop), null, data)
        if (r.code == OK) return
        val r2 = call(OC_SET_DEVICE_PROP_VALUE, intArrayOf(prop), null, data)
        if (r2.code != OK) throw PtpException("Máy ảnh từ chối đổi thông số (0x%04X / 0x%04X)".format(r.code, r2.code))
    }

    private fun setControlU16(prop: Int, value: Int) {
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array()
        val r = call(OC_SONY_SET_CONTROL_B, intArrayOf(prop), null, data)
        if (r.code != OK) throw PtpException("Lệnh điều khiển 0x%04X lỗi 0x%04X".format(prop, r.code))
    }

    /** Bấm nút chụp từ xa: nửa nút (lấy nét) rồi nhấn hết. */
    fun shoot() {
        setControlU16(DPC_SONY_S1, 2)
        try {
            Thread.sleep(700)
            setControlU16(DPC_SONY_S2, 2)
            Thread.sleep(120)
            setControlU16(DPC_SONY_S2, 1)
        } finally {
            setControlU16(DPC_SONY_S1, 1)
        }
    }

    /** Lý do lần lấy live view gần nhất không có hình (để hiển thị cho người dùng). */
    @Volatile var lastLiveInfo: String = ""

    /** Thử bật live view (một số đời máy cần). Lỗi thì bỏ qua. */
    fun enableLiveView() {
        try { setProp(DPC_SONY_LIVEVIEW_STATUS, 1, 2) } catch (e: Exception) { /* bỏ qua */ }
    }

    /** Lấy một khung hình live view (JPEG). null nếu máy chưa trả hình; lý do nằm ở [lastLiveInfo]. */
    fun liveViewFrame(): ByteArray? {
        val out = ByteArrayOutputStream(160 * 1024)
        val r = try {
            call(OC_GET_OBJECT, intArrayOf(SONY_LIVEVIEW_HANDLE), out, null, 2500)
        } catch (e: PtpException) {
            lastLiveInfo = "Lỗi USB: ${e.message}"
            flush()
            return null
        }
        if (r.code != OK) {
            lastLiveInfo = "Máy trả mã lỗi 0x%04X".format(r.code)
            return null
        }
        val d = out.toByteArray()
        var start = -1
        for (i in 0 until d.size - 2) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte() && d[i + 2] == 0xFF.toByte()) { start = i; break }
        }
        if (start < 0) {
            lastLiveInfo = if (d.size < 64) "Máy trả ${d.size} byte, chưa có hình" else "Nhận ${d.size} byte nhưng không thấy ảnh JPEG"
            return null
        }
        var end = d.size
        for (i in d.size - 2 downTo start + 2) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD9.toByte()) { end = i + 2; break }
        }
        lastLiveInfo = ""
        return d.copyOfRange(start, end)
    }

    fun getObjectInfo(handle: Int): ObjInfo? {
        val out = ByteArrayOutputStream()
        val r = call(OC_GET_OBJECT_INFO, intArrayOf(handle), out)
        if (r.code != OK) return null
        val d = out.toByteArray()
        if (d.size < 53) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val fmt = b.getShort(4).toInt() and 0xffff
        val size = b.getInt(8).toLong() and 0xffffffffL
        val nChars = d[52].toInt() and 0xff
        val sb = StringBuilder()
        for (k in 0 until nChars) {
            val at = 53 + 2 * k
            if (at + 1 >= d.size) break
            val c = (b.getShort(at).toInt() and 0xffff).toChar()
            if (c.code == 0) break
            sb.append(c)
        }
        return ObjInfo(fmt, size, sb.toString())
    }

    fun getObject(handle: Int, sink: OutputStream): Boolean =
        call(OC_GET_OBJECT, intArrayOf(handle), sink).code == OK

    fun close() {
        try { call(OC_CLOSE_SESSION) } catch (e: Exception) { /* bỏ qua */ }
        try { conn.releaseInterface(intf) } catch (e: Exception) { /* bỏ qua */ }
        conn.close()
    }
}

/** Đọc bộ thuộc tính trả về từ lệnh Sony 0x9209 để lấy một giá trị. */
object SonyProps {
    private fun size(type: Int): Int = when (type) {
        1, 2 -> 1
        3, 4 -> 2
        5, 6 -> 4
        7, 8 -> 8
        9, 10 -> 16
        else -> -1
    }

    private fun skipValue(b: ByteBuffer, d: ByteArray, off: Int, type: Int): Int {
        if (type == 0xFFFF) { // chuỗi PTP
            val n = d[off].toInt() and 0xff
            return off + 1 + 2 * n
        }
        if ((type and 0x4000) != 0) { // mảng
            val n = b.getInt(off)
            val s = size(type and 0xff)
            if (s < 0 || n < 0) throw IllegalStateException("bad array type $type")
            return off + 4 + n * s
        }
        val s = size(type)
        if (s < 0) throw IllegalStateException("bad type $type")
        return off + s
    }

    private fun readInt(b: ByteBuffer, off: Int, type: Int): Int = when (size(type)) {
        1 -> b.get(off).toInt() and 0xff
        2 -> b.getShort(off).toInt() and 0xffff
        4 -> b.getInt(off)
        else -> 0
    }

    class Prop(val type: Int, val writable: Boolean, val cur: Int, val allowed: List<Int>)

    /** Đọc mọi thuộc tính dạng số. Nếu gặp dữ liệu lạ giữa chừng thì trả về phần đã đọc được. */
    fun parseFull(d: ByteArray): Map<Int, Prop> {
        val res = HashMap<Int, Prop>()
        if (d.size < 8) return res
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var off = 8
        try {
            while (off + 6 <= d.size) {
                val code = b.getShort(off).toInt() and 0xffff
                val type = b.getShort(off + 2).toInt() and 0xffff
                val writable = (d[off + 4].toInt() and 0xff) == 1
                off += 6
                off = skipValue(b, d, off, type) // mặc định
                val scalar = type != 0xFFFF && (type and 0x4000) == 0 && size(type) in 1..4
                val cur = if (scalar) readInt(b, off, type) else 0
                off = skipValue(b, d, off, type) // hiện tại
                val form = d[off].toInt() and 0xff
                off += 1
                val allowed = ArrayList<Int>()
                if (form == 1) {
                    repeat(3) { off = skipValue(b, d, off, type) }
                } else if (form == 2) {
                    val n = b.getShort(off).toInt() and 0xffff
                    off += 2
                    repeat(n) {
                        if (scalar) allowed.add(readInt(b, off, type))
                        off = skipValue(b, d, off, type)
                    }
                }
                if (scalar) res[code] = Prop(type, writable, cur, allowed)
            }
        } catch (e: Exception) {
            // giữ phần đã đọc được
        }
        return res
    }

    fun find(d: ByteArray, wanted: Int): Int? {
        if (d.size < 8) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var off = 8 // bỏ qua số lượng thuộc tính (uint64)
        while (off + 6 <= d.size) {
            val code = b.getShort(off).toInt() and 0xffff
            val type = b.getShort(off + 2).toInt() and 0xffff
            off += 6 // code, type, getset, isEnabled
            off = skipValue(b, d, off, type) // factory default
            if (code == wanted) return readInt(b, off, type)
            off = skipValue(b, d, off, type) // current value
            val form = d[off].toInt() and 0xff
            off += 1
            if (form == 1) { // range: min, max, step
                repeat(3) { off = skipValue(b, d, off, type) }
            } else if (form == 2) { // enumeration
                val n = b.getShort(off).toInt() and 0xffff
                off += 2
                repeat(n) { off = skipValue(b, d, off, type) }
            }
        }
        return null
    }
}
