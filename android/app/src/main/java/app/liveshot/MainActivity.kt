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
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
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
import android.widget.FrameLayout
import android.widget.GridLayout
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
            countInfo.text = "Đã nhận $received file từ máy ảnh trong phiên này"
            refreshStats()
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
        runOnUiThread {
            preview.setImageBitmap(bmp)
            preview.visibility = View.VISIBLE
            emptyHint.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------ giao diện

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun col(id: Int) = resources.getColor(id, theme)

    private fun shape(fill: Int, radiusDp: Int, strokeColor: Int = 0, oval: Boolean = false): GradientDrawable {
        val g = GradientDrawable()
        g.shape = if (oval) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
        g.setColor(fill)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor)
        return g
    }

    private fun label(size: Float, bold: Boolean = false, color: Int = col(R.color.text)): TextView {
        val t = TextView(this)
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun caption(text: String, color: Int = col(R.color.muted)): TextView {
        val t = label(11f, true, color)
        t.text = text.uppercase()
        t.letterSpacing = 0.1f
        t.setPadding(0, 0, 0, dp(8))
        return t
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(dp(16), dp(16), dp(16), dp(16))
        c.background = shape(col(R.color.card), 20, col(R.color.line))
        return c
    }

    private fun cardParams(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14)
        return lp
    }

    private enum class Kind { PRIMARY, TONAL, OUTLINE, WHITE, GLASS }

    private fun button(text: String, kind: Kind = Kind.TONAL, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 15f
        b.stateListAnimator = null
        b.minHeight = dp(50)
        b.minimumHeight = dp(50)
        b.setPadding(dp(14), 0, dp(14), 0)
        val (fill, fg, stroke) = when (kind) {
            Kind.PRIMARY -> Triple(col(R.color.primary), Color.WHITE, 0)
            Kind.TONAL -> Triple(0xFF1F2847.toInt(), col(R.color.primary_soft), 0)
            Kind.OUTLINE -> Triple(Color.TRANSPARENT, col(R.color.text), col(R.color.line))
            Kind.WHITE -> Triple(Color.WHITE, 0xFF3B2F9E.toInt(), 0)
            Kind.GLASS -> Triple(0x33FFFFFF, Color.WHITE, 0)
        }
        b.setTextColor(fg)
        b.setTypeface(b.typeface, Typeface.BOLD)
        b.background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(fill, 14, stroke), shape(Color.WHITE, 14))
        return b
    }

    private fun LinearLayout.addButton(b: Button, topDp: Int = 10, weight: Float = 0f) {
        val lp = if (weight > 0f) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
        else LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(topDp)
        addView(b, lp)
    }

    private lateinit var camDot: View
    private lateinit var heroStat: TextView
    private lateinit var emptyHint: TextView
    private lateinit var grid: GridLayout
    private lateinit var gridEmpty: TextView
    private val pages = ArrayList<View>()
    private val tabIcons = ArrayList<TextView>()
    private val tabTexts = ArrayList<TextView>()

    private fun page(content: LinearLayout): ScrollView {
        content.setPadding(dp(16), dp(8), dp(16), dp(24))
        val sv = ScrollView(this)
        sv.isFillViewport = true
        sv.addView(content)
        return sv
    }

    private fun header(titleText: String, subText: String): View {
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(0, dp(8), 0, dp(4))
        val logo = ImageView(this)
        logo.setImageResource(R.drawable.logo_badge)
        header.addView(logo, LinearLayout.LayoutParams(dp(44), dp(44)))
        val titles = LinearLayout(this)
        titles.orientation = LinearLayout.VERTICAL
        titles.setPadding(dp(12), 0, 0, 0)
        val title = label(22f, true)
        title.text = titleText
        val sub = label(12f, false, col(R.color.muted))
        sub.text = subText
        titles.addView(title)
        titles.addView(sub)
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return header
    }

    private fun buildUi(): View {
        pages.clear(); tabIcons.clear(); tabTexts.clear()

        // ================= Trang 1: CHỤP =================
        val shoot = LinearLayout(this)
        shoot.orientation = LinearLayout.VERTICAL
        shoot.addView(header("LiveShot", "Giao ảnh sự kiện tức thì"))

        val hero = LinearLayout(this)
        hero.orientation = LinearLayout.VERTICAL
        hero.setPadding(dp(18), dp(18), dp(18), dp(18))
        hero.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF4F46E5.toInt(), 0xFF7C3AED.toInt(), 0xFFDB2777.toInt())
        ).apply { cornerRadius = dp(24).toFloat() }
        hero.addView(caption("Sự kiện đang chụp", 0xCCFFFFFF.toInt()))
        eventInfo = label(24f, true, Color.WHITE)
        hero.addView(eventInfo)
        heroStat = label(13f, false, 0xCCFFFFFF.toInt())
        heroStat.setPadding(0, dp(2), 0, 0)
        hero.addView(heroStat)
        hero.addButton(button("📱  Mã QR cho khách", Kind.WHITE) { showQr() }, 16)
        val heroRow = LinearLayout(this)
        heroRow.orientation = LinearLayout.HORIZONTAL
        heroRow.addButton(button("📋 Đổi sự kiện", Kind.GLASS) { pickEvent() }, 8, 1f)
        heroRow.addButton(button("➕ Tạo mới", Kind.GLASS) { newEvent() }, 8, 1f)
        (heroRow.getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        hero.addView(heroRow)
        shoot.addView(hero, cardParams())

        val camCard = card()
        camCard.addView(caption("Máy ảnh"))
        val camRow = LinearLayout(this)
        camRow.orientation = LinearLayout.HORIZONTAL
        camRow.gravity = Gravity.CENTER_VERTICAL
        camDot = View(this)
        camDot.background = shape(col(R.color.warn), 0, oval = true)
        camRow.addView(camDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) })
        camStatus = label(14f)
        camRow.addView(camStatus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        camCard.addView(camRow)
        shoot.addView(camCard, cardParams())

        val liveCard = card()
        liveCard.addView(caption("Ảnh mới nhất"))
        preview = ImageView(this)
        preview.adjustViewBounds = true
        preview.scaleType = ImageView.ScaleType.CENTER_CROP
        preview.clipToOutline = true
        preview.visibility = View.GONE
        preview.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
            }
        }
        emptyHint = label(14f, false, col(R.color.muted))
        emptyHint.text = "Chưa có ảnh nào.\nCắm máy ảnh và bấm chụp, ảnh sẽ hiện ở đây 📷"
        emptyHint.gravity = Gravity.CENTER
        emptyHint.setPadding(0, dp(24), 0, dp(24))
        liveCard.addView(emptyHint)
        liveCard.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        uploadInfo = label(13f, false, col(R.color.primary_soft))
        uploadInfo.setPadding(0, dp(10), 0, 0)
        countInfo = label(12f, false, col(R.color.muted))
        liveCard.addView(uploadInfo)
        liveCard.addView(countInfo)
        shoot.addView(liveCard, cardParams())
        pages.add(page(shoot))

        // ================= Trang 2: ẢNH =================
        val photos = LinearLayout(this)
        photos.orientation = LinearLayout.VERTICAL
        photos.addView(header("Ảnh", "Chia sẻ & chọn ảnh"))

        val actCard = card()
        actCard.addView(caption("Chia sẻ & xuất ảnh"))
        actCard.addButton(button("📱 Mã QR cho khách", Kind.PRIMARY) { showQr() }, 0)
        actCard.addButton(button("💌 Gửi link chọn ảnh cho dâu rể") { shareClientLink() })
        actCard.addButton(button("📂 Xuất RAW ảnh dâu rể đã chọn") { exportRaw() })
        photos.addView(actCard, cardParams())

        val gridCard = card()
        gridCard.addView(caption("Ảnh đã chụp trong sự kiện"))
        gridEmpty = label(14f, false, col(R.color.muted))
        gridEmpty.text = "Chưa có ảnh"
        gridEmpty.gravity = Gravity.CENTER
        gridEmpty.setPadding(0, dp(20), 0, dp(20))
        gridCard.addView(gridEmpty)
        grid = GridLayout(this)
        grid.columnCount = 3
        gridCard.addView(grid)
        photos.addView(gridCard, cardParams())
        pages.add(page(photos))

        // ================= Trang 3: CÀI ĐẶT =================
        val set = LinearLayout(this)
        set.orientation = LinearLayout.VERTICAL
        set.addView(header("Cài đặt", "Tuỳ chỉnh ảnh & kết nối"))

        val optCard = card()
        optCard.addView(caption("Ảnh gửi khách"))
        val presetLabel = label(13f, false, col(R.color.muted))
        presetLabel.text = "Preset màu"
        optCard.addView(presetLabel)
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ImageProc.PRESETS.map { it.name })
        spinner.setSelection((Store.get(this, "preset").toIntOrNull() ?: 1).coerceIn(0, ImageProc.PRESETS.size - 1))
        spinner.background = shape(col(R.color.field), 12, col(R.color.line))
        spinner.setPadding(dp(8), 0, dp(8), 0)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                Store.put(this@MainActivity, "preset" to position.toString())
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        optCard.addView(spinner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(6) })
        val auto = CheckBox(this)
        auto.text = "Tự cân sáng"
        auto.setTextColor(col(R.color.text))
        auto.isChecked = Store.get(this, "auto") != "0"
        auto.setOnCheckedChangeListener { _, checked -> Store.put(this@MainActivity, "auto" to if (checked) "1" else "0") }
        optCard.addView(auto, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        set.addView(optCard, cardParams())

        val accCard = card()
        accCard.addView(caption("Kết nối"))
        val accHint = label(13f, false, col(R.color.muted))
        accHint.text = "Supabase URL, khoá API, Web URL, email và mật khẩu đăng nhập."
        accCard.addView(accHint)
        accCard.addButton(button("🔑 Cài đặt tài khoản & máy chủ", Kind.PRIMARY) { showSettings() }, 12)
        set.addView(accCard, cardParams())

        val about = label(12f, false, col(R.color.muted))
        about.text = "LiveShot v0.1"
        about.gravity = Gravity.CENTER
        about.setPadding(0, dp(20), 0, 0)
        set.addView(about)
        pages.add(page(set))

        // ================= Khung + thanh điều hướng dưới =================
        val frame = FrameLayout(this)
        for (pg in pages) frame.addView(pg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val nav = LinearLayout(this)
        nav.orientation = LinearLayout.HORIZONTAL
        nav.setBackgroundColor(col(R.color.card))
        val names = listOf("📸" to "Chụp", "🖼️" to "Ảnh", "⚙️" to "Cài đặt")
        names.forEachIndexed { i, (icon, name) ->
            val tab = LinearLayout(this)
            tab.orientation = LinearLayout.VERTICAL
            tab.gravity = Gravity.CENTER
            tab.setPadding(0, dp(8), 0, dp(8))
            tab.background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), null, shape(Color.WHITE, 0))
            val ic = TextView(this)
            ic.text = icon
            ic.textSize = 20f
            ic.gravity = Gravity.CENTER
            val tx = label(11f, true, col(R.color.muted))
            tx.text = name
            tx.gravity = Gravity.CENTER
            tab.addView(ic)
            tab.addView(tx)
            tab.setOnClickListener { selectTab(i) }
            tabIcons.add(ic)
            tabTexts.add(tx)
            nav.addView(tab, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        val line = View(this)
        line.setBackgroundColor(col(R.color.line))

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(nav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        selectTab(0)
        return root
    }

    private var currentTab = 0

    private fun selectTab(i: Int) {
        currentTab = i
        pages.forEachIndexed { idx, v -> v.visibility = if (idx == i) View.VISIBLE else View.GONE }
        tabTexts.forEachIndexed { idx, t ->
            t.setTextColor(if (idx == i) col(R.color.primary_soft) else col(R.color.muted))
            tabIcons[idx].alpha = if (idx == i) 1f else 0.55f
        }
        if (i == 1) loadGrid()
    }

    /** Lưới ảnh đã chụp (JPG gốc trên điện thoại) của sự kiện hiện tại. */
    private fun loadGrid() {
        val id = Store.eventId(this)
        val size = (resources.displayMetrics.widthPixels - dp(32 + 32 + 12)) / 3
        Thread {
            val files = if (id.isEmpty()) emptyList() else
                (Store.originalsDir(this, id).listFiles()?.toList() ?: emptyList())
                    .filter { it.extension.lowercase() == "jpg" || it.extension.lowercase() == "jpeg" }
                    .sortedByDescending { it.lastModified() }
                    .take(60)
            val thumbs = files.mapNotNull { f ->
                val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, b)
                if (b.outWidth <= 0) return@mapNotNull null
                var sample = 1
                while (b.outWidth / (sample * 2) >= size * 2) sample *= 2
                val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
                if (bmp == null) null else f to bmp
            }
            runOnUiThread {
                grid.removeAllViews()
                gridEmpty.visibility = if (thumbs.isEmpty()) View.VISIBLE else View.GONE
                for ((f, bmp) in thumbs) {
                    val iv = ImageView(this)
                    iv.setImageBitmap(bmp)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.clipToOutline = true
                    iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                        }
                    }
                    iv.setOnClickListener { showFull(f) }
                    val lp = GridLayout.LayoutParams()
                    lp.width = size
                    lp.height = size
                    lp.setMargins(dp(2), dp(2), dp(2), dp(2))
                    grid.addView(iv, lp)
                }
            }
        }.start()
    }

    private fun showFull(f: File) {
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 }) ?: return
        val iv = ImageView(this)
        iv.setImageBitmap(bmp)
        iv.adjustViewBounds = true
        AlertDialog.Builder(this).setView(iv).setPositiveButton("Đóng", null).show()
    }

    private fun refreshStats() {
        val id = Store.eventId(this)
        if (id.isEmpty()) {
            heroStat.text = "Bấm “Tạo mới” hoặc “Đổi sự kiện” để bắt đầu"
            return
        }
        val n = Store.originalsDir(this, id).listFiles()
            ?.count { it.extension.lowercase() == "jpg" || it.extension.lowercase() == "jpeg" } ?: 0
        heroStat.text = "📷 $n ảnh đã chụp"
    }

    private fun setCam(s: String) = runOnUiThread {
        camStatus.text = s
        val c = when {
            s.startsWith("✅") -> R.color.ok
            s.startsWith("⚠️") || s.contains("Lỗi") || s.contains("ngắt") || s.contains("chưa cho phép") -> R.color.bad
            else -> R.color.warn
        }
        camDot.background = shape(col(c), 0, oval = true)
    }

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
        if (id.isEmpty()) {
            eventInfo.text = "Chưa chọn sự kiện"
        } else {
            eventInfo.text = Store.get(this, "event_name")
        }
        refreshStats()
        if (currentTab == 1) loadGrid()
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
