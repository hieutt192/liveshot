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
        const val OC_SONY_GET_ALL_DEVICE_PROP_DATA = 0x9209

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
    }

    // ------------------------------------------------------------------ low level

    private fun writeAll(data: ByteArray) {
        var off = 0
        while (off < data.size) {
            val n = conn.bulkTransfer(epOut, data, off, minOf(16384, data.size - off), 5000)
            if (n < 0) throw PtpException("Lỗi gửi lệnh qua USB")
            off += n
        }
    }

    private fun readPacket(timeoutMs: Int = 15000): Int {
        var n: Int
        var tries = 0
        do {
            n = conn.bulkTransfer(epIn, buf, buf.size, timeoutMs)
            tries++
        } while (n == 0 && tries < 4) // bỏ qua gói rỗng (ZLP)
        if (n < 0) throw PtpException("Máy ảnh không phản hồi")
        return n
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
    fun call(code: Int, params: IntArray = IntArray(0), sink: OutputStream? = null): Response =
        synchronized(lock) { callLocked(code, params, sink) }

    private fun callLocked(code: Int, params: IntArray, sink: OutputStream?): Response {
        sendCommand(code, params)
        while (true) {
            var n = readPacket()
            if (n < 12) throw PtpException("Gói tin từ máy ảnh quá ngắn")
            val hb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val len = hb.getInt(0).toLong() and 0xffffffffL
            val type = hb.getShort(4).toInt() and 0xffff
            if (type == 2) { // data block
                var remaining = len - 12
                val firstTake = minOf((n - 12).toLong(), remaining).toInt()
                sink?.write(buf, 12, firstTake)
                remaining -= firstTake
                while (remaining > 0) {
                    n = readPacket()
                    val take = minOf(n.toLong(), remaining).toInt()
                    sink?.write(buf, 0, take)
                    remaining -= take
                }
                continue
            }
            if (type == 3) { // response block
                val rc = hb.getShort(6).toInt() and 0xffff
                val np = ((minOf(len, n.toLong()) - 12) / 4).toInt().coerceIn(0, 5)
                val ps = IntArray(np) { hb.getInt(12 + 4 * it) }
                return Response(rc, ps)
            }
            // loại gói khác: bỏ qua
        }
        throw PtpException("unreachable")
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
        var r = call(OC_OPEN_SESSION, intArrayOf(1))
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
