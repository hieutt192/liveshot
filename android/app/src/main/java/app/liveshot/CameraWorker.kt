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
    /** Báo lý do chưa có hình live view (kèm trạng thái máy). */
    @Volatile var onLiveDiag: ((String) -> Unit)? = null
    @Volatile private var lvStatus: Int? = null
    private var lastName = ""

    /** Gọi khi luồng kết thúc ngoài ý muốn (lỗi), để giao diện tự kết nối lại. */
    @Volatile var onEnded: (() -> Unit)? = null

    private var lastPoll = 0L
    private var lastLive = 0L
    private var liveFail = 0
    private var loggedProps = false
    private var liveActive = false
    private var loggedFrame = false

    /** Chạy một hàm gọi lại của giao diện; lỗi trong giao diện không được làm sập kết nối máy ảnh. */
    private fun safe(f: () -> Unit) {
        try { f() } catch (e: Exception) { AppLog.e("callback", "Lỗi trong hàm gọi lại của giao diện", e) }
    }

    override fun run() {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        var intf = device.getInterface(0)
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
                intf = device.getInterface(i)
                break
            }
        }
        val eps = (0 until intf.endpointCount).joinToString(", ") {
            val e = intf.getEndpoint(it)
            "ep%d(type=%d,dir=%d)".format(e.endpointNumber, e.type, e.direction)
        }
        AppLog.d("worker", "Thiết bị: vid=0x%04X pid=0x%04X tên=%s, class=%d, cổng: %s".format(
            device.vendorId, device.productId, device.productName ?: "?", intf.interfaceClass, eps))
        val conn = mgr.openDevice(device)
        if (conn == null) {
            AppLog.d("worker", "openDevice trả null")
            onStatus("Không mở được kết nối USB tới máy ảnh")
            return
        }
        var cam: PtpCamera? = null
        var died = false
        try {
            onStatus("Đang bắt tay với máy ảnh…")
            val c = PtpCamera(conn, intf)
            cam = c
            c.openSony()
            onStatus("✅ Đã kết nối ${device.productName ?: "máy ảnh Sony"}. Cứ chụp, ảnh sẽ tự về.")
            var errors = 0
            while (running) {
                try {
                    step(c)
                    errors = 0
                } catch (e: PtpException) {
                    // Lỗi USB thoáng qua: dọn đường truyền rồi thử lại, chỉ bỏ cuộc khi lỗi liên tục.
                    errors++
                    AppLog.e("worker", "Lỗi tạm thời #$errors", e)
                    if (errors >= 4) throw e
                    c.flush()
                    Thread.sleep(200)
                }
            }
        } catch (e: Exception) {
            AppLog.e("worker", "Luồng máy ảnh dừng", e)
            if (running) {
                died = true
                onStatus("⚠️ Mất kết nối máy ảnh (${e.javaClass.simpleName}: ${e.message}). Đang tự kết nối lại…")
            }
        } finally {
            if (cam != null) cam.close() else conn.close()
        }
        if (died) safe { onEnded?.invoke() }
    }

    /** Một vòng làm việc: chụp từ xa, đổi thông số, đọc sự kiện/thông số, nhận ảnh, lấy live view. */
    private fun step(c: PtpCamera) {
        var pending = false
        // Bật/tắt live view: khi bật lại thì khởi động lại luồng hình từ đầu.
        if (liveOn != liveActive) {
            liveActive = liveOn
            liveFail = 0
            lastLive = 0L
            loggedFrame = false
            AppLog.d("live", if (liveOn) "Bật live view" else "Tắt live view")
            if (liveOn) c.enableLiveView()
        }
        if (shootRequested) {
            shootRequested = false
            try {
                c.shoot()
                onStatus("📸 Đã bấm chụp, đang chờ ảnh về…")
            } catch (e: PtpException) {
                onStatus("⚠️ Không chụp được: ${e.message}")
                c.flush()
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
                c.flush()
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
                lvStatus = props[PtpCamera.DPC_SONY_LIVEVIEW_STATUS]?.cur
                if (!loggedProps) {
                    loggedProps = true
                    fun v(code: Int) = props[code]?.let { "cur=0x%X,cho phép=%d,ghi=%s".format(it.cur, it.allowed.size, it.writable) } ?: "không có"
                    AppLog.d("props", "Đọc được ${props.size} thuộc tính. Khẩu độ: ${v(PtpCamera.DPC_APERTURE)} | Tốc độ: ${v(PtpCamera.DPC_SONY_SHUTTER)} | ISO: ${v(PtpCamera.DPC_SONY_ISO)} | EV: ${v(PtpCamera.DPC_EXPOSURE_BIAS)} | Chế độ: ${v(PtpCamera.DPC_EXPOSURE_MODE)} | Ảnh chờ: ${v(PtpCamera.DPC_SONY_OBJECT_IN_MEMORY)} | LV: ${v(PtpCamera.DPC_SONY_LIVEVIEW_STATUS)}")
                }
                safe { onInfo?.invoke(props) }
                val n = props[PtpCamera.DPC_SONY_OBJECT_IN_MEMORY]?.cur
                if (n != null && n > 0x8000) pending = true
            }
        }
        if (pending) {
            drain(c)
        } else if (liveOn && now - lastLive > (if (liveFail > 0) 700 else 120)) {
            lastLive = now
            val frame = c.liveViewFrame()
            if (frame != null) {
                if (liveFail > 0 || !loggedFrame) AppLog.d("live", "Nhận được hình live view (${frame.size} byte)")
                loggedFrame = true
                liveFail = 0
                safe { onLive?.invoke(frame) }
            } else {
                liveFail++
                loggedFrame = false
                if (liveFail == 1 || liveFail % 10 == 0) AppLog.d("live", "Lần $liveFail chưa có hình: ${c.lastLiveInfo}")
                if (liveFail <= 3) Thread.sleep(250) // lỗi thoáng qua: cho máy ảnh thở một chút
                // Không bỏ cuộc: cứ thử lại chậm dần, báo lý do để người dùng biết cần chỉnh gì.
                if (liveFail == 1 || liveFail % 10 == 0) c.enableLiveView()
                // Chỉ báo khi lỗi kéo dài, tránh làm mất hình live view vì một lần trượt thoáng qua.
                if (liveFail == 3 || (liveFail > 3 && liveFail % 3 == 0)) {
                    val st = lvStatus?.let { " · trạng thái live view = $it" } ?: ""
                    safe { onLiveDiag?.invoke(c.lastLiveInfo + st) }
                }
            }
        } else if (!c.hasEventEndpoint && !liveOn) {
            Thread.sleep(150)
        }
    }

    private fun drain(cam: PtpCamera) {
        val handle = PtpCamera.SONY_CAPTURED_HANDLE
        for (i in 0 until 6) {
            val info = cam.getObjectInfo(handle)
            if (info == null) {
                AppLog.d("photo", "getObjectInfo trả null (chưa có ảnh mới?)")
                return
            }
            if (info.size <= 0L || info.name.isEmpty() || info.name == lastName) return
            AppLog.d("photo", "Nhận ${info.name} (${info.size} byte)")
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
            safe { onFile(f, eventId) }
            val left = cam.objectsInMemory()
            if (left != null && left <= 0x8000) return
        }
    }
}
