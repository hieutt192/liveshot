package app.liveshot

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Luồng chạy nền: giữ kết nối với máy ảnh, mỗi khi người chụp bấm máy
 * thì kéo file (JPG + ARW) về thư mục sự kiện trên điện thoại.
 */
class CameraWorker(
    private val ctx: Context,
    private val device: UsbDevice,
    private val onFile: (File, String) -> Unit,
    private val onStatus: (String) -> Unit
) : Thread("camera") {

    @Volatile var running = true
    /** Bật để liên tục lấy hình live view gửi về giao diện. */
    @Volatile var liveOn = false
    /** Đặt true để bấm chụp từ xa. */
    @Volatile var shootRequested = false
    @Volatile var onLive: ((ByteArray) -> Unit)? = null
    @Volatile var onInfo: ((Map<Int, SonyProps.Prop>) -> Unit)? = null
    private val setQueue = java.util.concurrent.ConcurrentLinkedQueue<Triple<Int, Int, Int>>()

    /** Xếp lệnh đổi thông số (mã thuộc tính, giá trị, kiểu dữ liệu) để luồng máy ảnh gửi đi. */
    fun requestSet(prop: Int, value: Int, type: Int) {
        setQueue.add(Triple(prop, value, type))
    }
    @Volatile var onLiveStopped: (() -> Unit)? = null
    private var lastName = ""

    override fun run() {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        var intf = device.getInterface(0)
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
                intf = device.getInterface(i)
                break
            }
        }
        val conn = mgr.openDevice(device)
        if (conn == null) {
            onStatus("Không mở được kết nối USB tới máy ảnh")
            return
        }
        var cam: PtpCamera? = null
        try {
            onStatus("Đang bắt tay với máy ảnh…")
            val c = PtpCamera(conn, intf)
            cam = c
            c.openSony()
            onStatus("✅ Đã kết nối ${device.productName ?: "máy ảnh Sony"}. Cứ chụp, ảnh sẽ tự về.")
            var lastPoll = 0L
            var lastLive = 0L
            var liveFail = 0
            while (running) {
                var pending = false
                if (shootRequested) {
                    shootRequested = false
                    try {
                        c.shoot()
                        onStatus("📸 Đã bấm chụp, đang chờ ảnh về…")
                    } catch (e: PtpException) {
                        onStatus("⚠️ Không chụp được: ${e.message}")
                    }
                }
                while (true) {
                    val t = setQueue.poll() ?: break
                    try {
                        c.setProp(t.first, t.second, t.third)
                        onStatus("✅ Đã gửi lệnh đổi thông số")
                        lastPoll = 0L // đọc lại thông số ngay
                    } catch (e: PtpException) {
                        onStatus("⚠️ Không đổi được thông số: ${e.message}")
                    }
                }
                val ev = c.pollEvent(if (liveOn) 10 else 150)
                if (ev != null && (ev.code == PtpCamera.EC_SONY_OBJECT_ADDED || ev.code == PtpCamera.EC_OBJECT_ADDED)) {
                    pending = true
                }
                val now = System.currentTimeMillis()
                if (!pending && now - lastPoll > 600) {
                    lastPoll = now
                    val props = c.readProps()
                    if (props != null) {
                        onInfo?.invoke(props)
                        val n = props[PtpCamera.DPC_SONY_OBJECT_IN_MEMORY]?.cur
                        if (n != null && n > 0x8000) pending = true
                    }
                }
                if (pending) {
                    drain(c)
                } else if (liveOn && now - lastLive > 80) {
                    lastLive = now
                    val frame = try { c.liveViewFrame() } catch (e: PtpException) { null }
                    if (frame != null) {
                        liveFail = 0
                        onLive?.invoke(frame)
                    } else if (++liveFail >= 5) {
                        liveFail = 0
                        liveOn = false
                        onStatus("⚠️ Máy ảnh chưa trả hình live view. Hãy để máy ở chế độ chụp ảnh (không phải xem lại / menu).")
                        onLiveStopped?.invoke()
                    }
                } else if (!c.hasEventEndpoint && !liveOn) {
                    Thread.sleep(150)
                }
            }
        } catch (e: Exception) {
            if (running) onStatus("⚠️ Mất kết nối máy ảnh: ${e.message}. Hãy rút cáp ra cắm lại.")
        } finally {
            if (cam != null) cam.close() else conn.close()
        }
    }

    private fun drain(cam: PtpCamera) {
        val handle = PtpCamera.SONY_CAPTURED_HANDLE
        for (i in 0 until 6) {
            val info = cam.getObjectInfo(handle) ?: return
            if (info.size <= 0L || info.name.isEmpty() || info.name == lastName) return
            val eventId = Store.eventId(ctx).ifEmpty { Store.NO_EVENT }
            val f = File(Store.originalsDir(ctx, eventId), info.name)
            onStatus("⬇️ Đang nhận ${info.name}…")
            val ok = BufferedOutputStream(FileOutputStream(f), 1 shl 20).use { cam.getObject(handle, it) }
            if (!ok) {
                f.delete()
                return
            }
            lastName = info.name
            onStatus("✅ Đã nhận ${info.name}")
            onFile(f, eventId)
            val left = cam.objectsInMemory()
            if (left != null && left <= 0x8000) return
        }
    }
}
