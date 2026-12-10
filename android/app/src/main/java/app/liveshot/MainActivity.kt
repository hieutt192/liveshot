package app.liveshot

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val actionUsbPermission = "app.liveshot.USB_PERMISSION"
    private lateinit var usb: UsbManager
    private lateinit var camStatus: TextView
    private lateinit var eventInfo: TextView
    private lateinit var uploadInfo: TextView
    private lateinit var countInfo: TextView
    private lateinit var preview: ImageView
    private var worker: CameraWorker? = null
    private var permissionAsked = false
    private val processor = Executors.newSingleThreadExecutor()
    private var received = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                actionUsbPermission -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connectCamera()
                    else setCam("Bạn chưa cho phép LiveShot truy cập máy ảnh. Rút cáp ra cắm lại để hỏi lại.")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    stopWorker()
                    permissionAsked = false
                    setCam("Máy ảnh đã ngắt kết nối")
                }
            }
        }
    }

    // ------------------------------------------------------------------ vòng đời

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        setContentView(buildUi())

        val filter = IntentFilter()
        filter.addAction(actionUsbPermission)
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        Uploader.listener = { s -> runOnUiThread { uploadInfo.text = s } }
        Uploader.start(applicationContext)
        refreshEventInfo()
        if (Store.supabaseUrl(this).isEmpty()) showSettings()
    }

    override fun onResume() {
        super.onResume()
        connectCamera()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectCamera()
    }

    override fun onDestroy() {
        stopWorker()
        try { unregisterReceiver(usbReceiver) } catch (e: Exception) { /* bỏ qua */ }
        Uploader.listener = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ máy ảnh

    private fun findCamera(): UsbDevice? {
        val all = usb.deviceList.values
        return all.firstOrNull { it.vendorId == 0x054C }
            ?: all.firstOrNull { d -> (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == 6 } }
    }

    private fun connectCamera() {
        if (worker?.isAlive == true) return
        val dev = findCamera()
        if (dev == null) {
            setCam("Chưa thấy máy ảnh. Cắm a6500 vào điện thoại bằng cáp OTG (trên máy ảnh: USB Connection = PC Remote).")
            return
        }
        if (!usb.hasPermission(dev)) {
            if (permissionAsked) return
            permissionAsked = true
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(actionUsbPermission).setPackage(packageName), flags)
            usb.requestPermission(dev, pi)
            setCam("Đang xin quyền truy cập máy ảnh…")
            return
        }
        val w = CameraWorker(
            applicationContext, dev,
            { file, eventId -> onCameraFile(file, eventId) },
            { s -> setCam(s) }
        )
        worker = w
        w.start()
    }

    private fun stopWorker() {
        worker?.running = false
        worker = null
    }

    private fun onCameraFile(file: File, eventId: String) {
        runOnUiThread {
            received++
            countInfo.text = "📷 Đã nhận $received file từ máy ảnh trong phiên này"
        }
        val ext = file.extension.lowercase()
        if (ext != "jpg" && ext != "jpeg") return // file RAW chỉ lưu trên điện thoại
        if (eventId == Store.NO_EVENT) {
            setCam("⚠️ Chưa chọn sự kiện: ảnh chỉ lưu trên điện thoại, chưa gửi khách")
            return
        }
        val presetIdx = (Store.get(this, "preset").toIntOrNull() ?: 1).coerceIn(0, ImageProc.PRESETS.size - 1)
        val auto = Store.get(this, "auto") != "0"
        val appCtx = applicationContext
        processor.execute {
            try {
                val base = file.nameWithoutExtension
                val queue = Store.queueDir(appCtx)
                val tmp = File(queue, "${eventId}__${base}.tmp")
                ImageProc.process(file, tmp, ImageProc.PRESETS[presetIdx], auto)
                val dst = File(queue, "${eventId}__${base}.jpg")
                tmp.renameTo(dst)
                showPreview(dst)
                Uploader.kick()
            } catch (e: Exception) {
                setCam("Lỗi xử lý ảnh ${file.name}: ${e.message}")
            }
        }
    }

    private fun showPreview(f: File) {
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return
        runOnUiThread { preview.setImageBitmap(bmp) }
    }

    // ------------------------------------------------------------------ giao diện

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(size: Float, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.textSize = size
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        t.setPadding(0, dp(6), 0, dp(6))
        return t
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))

        val title = label(24f, true)
        title.text = "LiveShot"
        root.addView(title)

        camStatus = label(15f)
        root.addView(camStatus)
        eventInfo = label(16f, true)
        root.addView(eventInfo)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("➕ Sự kiện mới") { newEvent() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("📋 Chọn sự kiện") { pickEvent() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        root.addView(button("📱 Mã QR cho khách") { showQr() })
        root.addView(button("💌 Gửi link chọn ảnh cho dâu rể") { shareClientLink() })
        root.addView(button("📂 Xuất RAW ảnh dâu rể đã chọn") { exportRaw() })

        val presetLabel = label(14f)
        presetLabel.text = "Preset màu cho ảnh gửi khách:"
        root.addView(presetLabel)
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ImageProc.PRESETS.map { it.name })
        spinner.setSelection((Store.get(this, "preset").toIntOrNull() ?: 1).coerceIn(0, ImageProc.PRESETS.size - 1))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                Store.put(this@MainActivity, "preset" to position.toString())
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        root.addView(spinner)

        val auto = CheckBox(this)
        auto.text = "Tự cân sáng"
        auto.isChecked = Store.get(this, "auto") != "0"
        auto.setOnCheckedChangeListener { _, checked -> Store.put(this@MainActivity, "auto" to if (checked) "1" else "0") }
        root.addView(auto)

        uploadInfo = label(14f)
        root.addView(uploadInfo)
        countInfo = label(14f)
        root.addView(countInfo)

        preview = ImageView(this)
        preview.adjustViewBounds = true
        root.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        root.addView(button("⚙️ Cài đặt") { showSettings() })

        val scroll = ScrollView(this)
        scroll.addView(root)
        return scroll
    }

    private fun setCam(s: String) = runOnUiThread { camStatus.text = s }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun bg(task: () -> Unit) {
        Thread {
            try {
                task()
            } catch (e: Exception) {
                toast("Lỗi: ${e.message}")
            }
        }.start()
    }

    private fun refreshEventInfo() {
        val id = Store.eventId(this)
        eventInfo.text = if (id.isEmpty()) "Chưa chọn sự kiện" else "Sự kiện: ${Store.get(this, "event_name")}"
    }

    private fun saveEvent(o: JSONObject) {
        Store.put(
            this,
            "event_id" to o.getString("id"),
            "event_name" to o.getString("name"),
            "guest_token" to o.getString("guest_token"),
            "client_token" to o.getString("client_token")
        )
    }

    private fun requireEvent(): Boolean {
        if (Store.eventId(this).isEmpty()) {
            toast("Hãy tạo hoặc chọn sự kiện trước")
            return false
        }
        if (Store.webUrl(this).isEmpty()) {
            toast("Hãy nhập địa chỉ trang web (Web URL) trong Cài đặt")
            return false
        }
        return true
    }

    // ------------------------------------------------------------------ sự kiện

    private fun newEvent() {
        val input = EditText(this)
        input.hint = "vd: Cưới Minh & Lan 14/12"
        input.setSingleLine(true)
        AlertDialog.Builder(this)
            .setTitle("Sự kiện mới")
            .setView(input)
            .setPositiveButton("Tạo") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                bg {
                    val o = Supa.createEvent(this, name)
                    saveEvent(o)
                    runOnUiThread { refreshEventInfo() }
                    toast("Đã tạo sự kiện \"$name\". Ảnh chụp từ giờ sẽ vào sự kiện này.")
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun pickEvent() {
        bg {
            val arr = Supa.listEvents(this)
            if (arr.length() == 0) {
                toast("Chưa có sự kiện nào, hãy bấm Sự kiện mới")
                return@bg
            }
            val names = Array<CharSequence>(arr.length()) { arr.getJSONObject(it).getString("name") }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Chọn sự kiện")
                    .setItems(names) { _, which ->
                        saveEvent(arr.getJSONObject(which))
                        refreshEventInfo()
                    }
                    .show()
            }
        }
    }

    private fun qr(text: String, size: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val w = m.width
        val h = m.height
        val px = IntArray(w * h) { if (m.get(it % w, it / w)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND)
        send.type = "text/plain"
        send.putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, "Gửi link"))
    }

    private fun showQr() {
        if (!requireEvent()) return
        val link = Store.guestLink(this)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(16), dp(16), dp(8))
        val img = ImageView(this)
        img.setImageBitmap(qr(link, 800))
        img.adjustViewBounds = true
        box.addView(img)
        val hint = TextView(this)
        hint.text = "Quét để xem & tải ảnh\n$link"
        hint.gravity = Gravity.CENTER
        hint.setTextIsSelectable(true)
        box.addView(hint)
        AlertDialog.Builder(this)
            .setTitle(Store.get(this, "event_name"))
            .setView(box)
            .setPositiveButton("Chia sẻ link") { _, _ -> share(link) }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun shareClientLink() {
        if (!requireEvent()) return
        share("Chào hai bạn! Hãy vào link này để chọn những tấm ảnh muốn chỉnh sửa nhé: ${Store.clientLink(this)}")
    }

    // ------------------------------------------------------------------ xuất RAW

    private fun safeName(s: String): String =
        s.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifEmpty { "su-kien" }

    private fun newDownload(folder: String, name: String, mime: String): android.net.Uri {
        val cv = ContentValues()
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        return contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: throw IOException("Không tạo được file $name")
    }

    private fun exportRaw() {
        if (!requireEvent()) return
        val eventId = Store.eventId(this)
        val eventName = Store.get(this, "event_name")
        toast("Đang lấy danh sách ảnh đã chọn…")
        bg {
            val ev = Supa.getEvent(this, eventId)
            val picks = Supa.pickedPhotos(this, eventId)
            if (picks.isEmpty()) {
                toast("Dâu rể chưa chọn ảnh nào")
                return@bg
            }
            val all = Store.originalsDir(this, eventId).listFiles()?.toList() ?: emptyList()
            val folder = Environment.DIRECTORY_DOWNLOADS + "/LiveShot/" + safeName(eventName)
            var copied = 0
            val missing = ArrayList<String>()
            val notes = StringBuilder()
            for ((base, note) in picks) {
                if (note.isNotEmpty()) notes.append(base).append(": ").append(note).append('\n')
                val raws = all.filter { it.nameWithoutExtension.equals(base, ignoreCase = true) && it.extension.equals("arw", ignoreCase = true) }
                if (raws.isEmpty()) {
                    missing.add(base)
                    continue
                }
                for (raw in raws) {
                    val uri = newDownload(folder, raw.name, "image/x-sony-arw")
                    val out = contentResolver.openOutputStream(uri) ?: throw IOException("Không ghi được ${raw.name}")
                    out.use { o -> raw.inputStream().use { it.copyTo(o, 1 shl 20) } }
                    copied++
                }
            }
            val submitted = if (ev == null || ev.isNull("submitted_at")) "chưa bấm gửi" else ev.getString("submitted_at")
            val summary = StringBuilder()
                .append("Sự kiện: ").append(eventName).append('\n')
                .append("Số ảnh được chọn: ").append(picks.size).append('\n')
                .append("Dâu rể gửi lúc: ").append(submitted).append("\n\n")
                .append(picks.joinToString("\n") { it.first }).append("\n\n")
                .append("Ghi chú:\n").append(notes)
            if (missing.isNotEmpty()) summary.append("\nKhông tìm thấy RAW trên điện thoại: ").append(missing.joinToString(", "))
            val txt = newDownload(folder, "danh-sach-anh-chon.txt", "text/plain")
            contentResolver.openOutputStream(txt)?.use { it.write(summary.toString().toByteArray()) }

            val tail = if (missing.isEmpty()) "" else " (thiếu ${missing.size} file, xem danh-sach-anh-chon.txt)"
            toast("Đã chép $copied file RAW vào Download/LiveShot/${safeName(eventName)}$tail")
        }
    }

    // ------------------------------------------------------------------ cài đặt

    private fun showSettings() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(8), dp(20), 0)

        fun field(hint: String, key: String, password: Boolean = false): EditText {
            val e = EditText(this)
            e.hint = hint
            e.setSingleLine(true)
            if (password) {
                e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                e.setText(Store.get(this, key))
            }
            box.addView(e)
            return e
        }

        val url = field("Supabase URL (https://xxxx.supabase.co)", "supabase_url")
        val key = field("Supabase anon / publishable key", "anon_key")
        val web = field("Web URL (https://ten.github.io/liveshot)", "web_url")
        val email = field("Email đăng nhập", "email")
        val pass = field("Mật khẩu", "password", password = true)

        AlertDialog.Builder(this)
            .setTitle("Cài đặt")
            .setView(box)
            .setPositiveButton("Lưu & đăng nhập") { _, _ ->
                Store.put(
                    this,
                    "supabase_url" to url.text.toString().trim(),
                    "anon_key" to key.text.toString().trim(),
                    "web_url" to web.text.toString().trim(),
                    "email" to email.text.toString().trim()
                )
                val pw = pass.text.toString()
                if (pw.isEmpty()) {
                    toast("Đã lưu cài đặt")
                    return@setPositiveButton
                }
                bg {
                    Supa.login(this, email.text.toString().trim(), pw)
                    toast("✅ Đăng nhập thành công")
                    Uploader.kick()
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}
