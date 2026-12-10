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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import android.widget.Switch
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
                    AppLog.d("app", "Nhận sự kiện rút cáp USB")
                    setCam("Máy ảnh đã ngắt kết nối")
                    showLiveHint("Chưa kết nối máy ảnh")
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

        AppLog.d("app", "LiveShot v0.1 · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
        Uploader.listener = { s -> AppLog.d("upload", s); runOnUiThread { uploadInfo.text = s } }
        Uploader.start(applicationContext)
        refreshEventInfo()
        refreshReview()
        if (Store.supabaseUrl(this).isEmpty()) showSettings()
    }

    override fun onResume() {
        super.onResume()
        AppLog.d("app", "onResume")
        resumed = true
        connectCamera()
        syncLive()
    }

    override fun onPause() {
        AppLog.d("app", "onPause")
        resumed = false
        syncLive()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectCamera()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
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
        w.onLive = { bytes ->
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inMutable = true })
            if (bmp != null) {
                if (histEnabled) histView.compute(bmp)
                if (zebraOn) applyZebra(bmp)
                runOnUiThread {
                    liveImg.setImageBitmap(bmp)
                    liveHint.visibility = View.GONE
                    if (histEnabled) {
                        histView.visibility = View.VISIBLE
                        histView.invalidate()
                    }
                }
            }
        }
        w.onInfo = { m -> runOnUiThread { showInfo(m) } }
        w.onEnded = {
            runOnUiThread {
                AppLog.d("app", "Luồng máy ảnh kết thúc ngoài ý muốn; lần thử lại #${reconnects + 1}")
                if (worker === w) worker = null
                if (resumed && reconnects < 5) {
                    reconnects++
                    uiHandler.postDelayed({ connectCamera() }, 2000)
                }
            }
        }
        w.onLiveDiag = { d ->
            showLiveHint("Chưa có hình live view\n$d\n\nHãy kiểm tra:\n• Máy ở chế độ chụp ảnh (không phải quay phim hoặc xem lại)\n• USB Connection = PC Remote\n• Mắt ngắm / màn hình máy đang sáng")
        }
        w.onLiveStopped = {
            runOnUiThread { liveSwitch.isChecked = false }
            showLiveHint("Máy ảnh chưa trả hình live view")
        }
        worker = w
        syncLive()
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
        val auto = Store.get(this, "auto") != "0"
        val review = Store.get(this, "review") == "1"
        val appCtx = applicationContext
        processor.execute {
            try {
                val preset = Presets.selected(appCtx)
                val base = file.nameWithoutExtension
                val outDir = if (review) Store.holdDir(appCtx) else Store.queueDir(appCtx)
                val tmp = File(outDir, "${eventId}__${base}.tmp")
                ImageProc.process(file, tmp, preset, auto)
                val dst = File(outDir, "${eventId}__${base}.jpg")
                tmp.renameTo(dst)
                if (review) {
                    refreshReview()
                } else {
                    showPreview(dst)
                    Uploader.kick()
                }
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
        b.setOnClickListener { onClick() }
        return b
    }

    private fun LinearLayout.addButton(b: Button, topDp: Int = 10, weight: Float = 0f) {
        val lp = if (weight > 0f) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
        else LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(topDp)
        addView(b, lp)
    }

    private lateinit var camDot: View
    private lateinit var liveImg: ImageView
    private lateinit var liveHint: TextView
    private lateinit var liveSwitch: Switch
    private lateinit var histView: HistogramView
    private lateinit var gridOverlay: GridOverlay
    private lateinit var infoMode: TextView
    private lateinit var shotStatus: TextView
    private var reconnects = 0
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val infoViews = HashMap<Int, TextView>()
    private var latestProps: Map<Int, SonyProps.Prop> = emptyMap()
    private var zebraOn = false
    private lateinit var presetSpinner: Spinner
    private lateinit var reviewCard: LinearLayout
    private lateinit var reviewImg: ImageView
    private lateinit var reviewCount: TextView
    private var gridFiles: List<File> = emptyList()
    private var histEnabled = true
    private var liveEnabled = true
    private var resumed = false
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

    private fun chip(text: String, onClick: (TextView) -> Unit): TextView {
        val t = label(12f, true, col(R.color.muted))
        t.text = text
        t.gravity = Gravity.CENTER
        t.setPadding(dp(14), dp(8), dp(14), dp(8))
        t.background = shape(col(R.color.field), 16, col(R.color.line))
        t.setOnClickListener { onClick(t) }
        return t
    }

    private fun setChip(t: TextView, on: Boolean) {
        t.background = shape(if (on) col(R.color.primary) else col(R.color.field), 16, if (on) col(R.color.primary) else col(R.color.line))
        t.setTextColor(if (on) Color.WHITE else col(R.color.muted))
    }

    private fun infoCell(code: Int?): TextView {
        val t = label(13f, true, Color.WHITE)
        t.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(2), dp(9), dp(2), dp(9))
        t.text = "--"
        if (code != null) {
            infoViews[code] = t
            t.setOnClickListener { pickProp(code) }
        }
        return t
    }

    /** Màn hình xem trực tiếp như trên máy ảnh + thông số (chạm để đổi) + nút chụp. */
    private fun buildLiveCard(): View {
        val c = card()
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val cap = caption("Live view")
        cap.setPadding(0, 0, 0, 0)
        top.addView(cap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        liveSwitch = Switch(this)
        liveSwitch.isChecked = liveEnabled
        liveSwitch.setOnCheckedChangeListener { _, on ->
            liveEnabled = on
            syncLive()
            val w = worker
            when {
                !on -> showLiveHint("Live view đang tắt")
                w == null || !w.isAlive -> showLiveHint("Chưa kết nối máy ảnh")
                else -> showLiveHint("Đang bật live view…")
            }
        }
        val histSwitch = Switch(this)
        histSwitch.text = "Histogram  "
        histSwitch.textSize = 12f
        histSwitch.setTextColor(col(R.color.muted))
        histSwitch.isChecked = histEnabled
        histSwitch.setOnCheckedChangeListener { _, on ->
            histEnabled = on
            histView.visibility = if (on && liveImg.drawable != null) View.VISIBLE else View.INVISIBLE
        }
        top.addView(histSwitch)
        liveSwitch.text = "Live  "
        liveSwitch.textSize = 12f
        liveSwitch.setTextColor(col(R.color.muted))
        top.addView(liveSwitch)
        c.addView(top)

        val w = resources.displayMetrics.widthPixels - dp(32 + 32)
        val box = FrameLayout(this)
        box.background = shape(0xFF000000.toInt(), 14)
        box.clipToOutline = true
        box.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
            }
        }
        liveImg = ImageView(this)
        liveImg.scaleType = ImageView.ScaleType.FIT_CENTER
        box.addView(liveImg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        gridOverlay = GridOverlay(this)
        box.addView(gridOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        liveHint = label(13f, false, col(R.color.muted))
        liveHint.gravity = Gravity.CENTER
        liveHint.text = "Chưa kết nối máy ảnh"
        box.addView(liveHint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Thanh thông số: chạm vào từng ô để đổi giá trị
        infoViews.clear()
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(0x99000000.toInt())
        infoMode = infoCell(null)
        infoMode.visibility = View.GONE
        bar.addView(infoMode, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.6f))
        for (code in listOf(PtpCamera.DPC_APERTURE, PtpCamera.DPC_SONY_SHUTTER, PtpCamera.DPC_SONY_ISO, PtpCamera.DPC_EXPOSURE_BIAS)) {
            bar.addView(infoCell(code), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        box.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        histView = HistogramView(this)
        histView.visibility = View.INVISIBLE
        box.addView(histView, FrameLayout.LayoutParams(dp(132), dp(64), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(8)
            bottomMargin = dp(44)
        })
        c.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, w * 2 / 3).apply { topMargin = dp(10) })

        val hint = label(11f, false, col(R.color.muted))
        hint.text = "Chạm vào khẩu độ, tốc độ, ISO hoặc EV để đổi (thử nghiệm)."
        hint.setPadding(0, dp(6), 0, 0)
        c.addView(hint)

        // Công cụ hỗ trợ: zebra + lưới
        val tools = LinearLayout(this)
        tools.orientation = LinearLayout.HORIZONTAL
        val zebraChip = chip("Zebra") { t -> zebraOn = !zebraOn; setChip(t, zebraOn) }
        setChip(zebraChip, zebraOn)
        val gridChip = chip("Lưới: Tắt") { t ->
            gridOverlay.mode = (gridOverlay.mode + 1) % GridOverlay.MODES.size
            t.text = "Lưới: " + GridOverlay.MODES[gridOverlay.mode]
            setChip(t, gridOverlay.mode != 0)
        }
        setChip(gridChip, false)
        tools.addView(zebraChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        tools.addView(gridChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        c.addView(tools, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        val zh = label(11f, false, col(R.color.muted))
        zh.text = "Zebra: sọc đỏ = vùng cháy sáng, xanh dương = vùng tối bệt."
        zh.setPadding(0, dp(6), 0, 0)
        c.addView(zh)

        // Nút chụp tròn
        val shutter = TextView(this)
        shutter.gravity = Gravity.CENTER
        shutter.text = "CHỤP"
        shutter.textSize = 12f
        shutter.setTextColor(Color.WHITE)
        shutter.setTypeface(shutter.typeface, Typeface.BOLD)
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(col(R.color.accent))
            setStroke(dp(4), Color.WHITE)
        }
        shutter.background = RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), ring, null)
        shutter.setOnClickListener { pressShutter() }
        c.addView(shutter, LinearLayout.LayoutParams(dp(76), dp(76)).apply {
            topMargin = dp(14)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        shotStatus = label(12f, false, col(R.color.muted))
        shotStatus.gravity = Gravity.CENTER
        shotStatus.text = camStatus.text
        shotStatus.setPadding(0, dp(10), 0, 0)
        c.addView(shotStatus)
        return c
    }

    /** Preset màu (có import), tự cân sáng và chế độ duyệt ảnh trước khi gửi. */
    private fun buildPresetCard(): View {
        val c = card()
        c.addView(caption("Ảnh gửi khách"))
        val l = label(13f, false, col(R.color.muted))
        l.text = "Preset màu"
        c.addView(l)
        presetSpinner = Spinner(this)
        presetSpinner.background = shape(col(R.color.field), 12, col(R.color.line))
        presetSpinner.setPadding(dp(8), 0, dp(8), 0)
        c.addView(presetSpinner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(6) })
        refreshPresetSpinner(null)
        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val list = Presets.all(this@MainActivity)
                if (position in list.indices) Presets.select(this@MainActivity, list[position].name)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addButton(button("📥 Import (.cube / .json)", Kind.TONAL) { pickPresetFile() }, 8, 2f)
        row.addButton(button("🗑 Xoá", Kind.OUTLINE) { deleteSelectedPreset() }, 8, 1f)
        (row.getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        c.addView(row)

        val auto = CheckBox(this)
        auto.text = "Tự cân sáng"
        auto.setTextColor(col(R.color.text))
        auto.isChecked = Store.get(this, "auto") != "0"
        auto.setOnCheckedChangeListener { _, checked -> Store.put(this@MainActivity, "auto" to if (checked) "1" else "0") }
        c.addView(auto, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        val review = CheckBox(this)
        review.text = "Duyệt ảnh trước khi gửi khách"
        review.setTextColor(col(R.color.text))
        review.isChecked = Store.get(this, "review") == "1"
        review.setOnCheckedChangeListener { _, checked -> Store.put(this@MainActivity, "review" to if (checked) "1" else "0") }
        c.addView(review)
        return c
    }

    private fun refreshPresetSpinner(selectName: String?) {
        val list = Presets.all(this)
        presetSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.name })
        val name = selectName ?: Presets.selected(this).name
        presetSpinner.setSelection(list.indexOfFirst { it.name == name }.coerceAtLeast(0))
        Presets.select(this, list.getOrElse(list.indexOfFirst { it.name == name }.coerceAtLeast(0)) { list[1] }.name)
    }

    private val reqPreset = 4711

    private fun pickPresetFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, reqPreset)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != reqPreset || resultCode != RESULT_OK) return
        bg {
            var name = "preset"
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && i >= 0) name = c.getString(i)
            }
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("Không đọc được file")
            val n = Presets.import(this, name, bytes)
            runOnUiThread { refreshPresetSpinner(n) }
            toast("✅ Đã import preset \"$n\"")
        }
    }

    private fun deleteSelectedPreset() {
        val p = Presets.selected(this)
        if (p.file == null) {
            toast("Preset có sẵn không xoá được")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Xoá preset \"${p.name}\"?")
            .setPositiveButton("Xoá") { _, _ ->
                Presets.delete(this, p)
                Presets.select(this, ImageProc.PRESETS[1].name)
                refreshPresetSpinner(ImageProc.PRESETS[1].name)
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    // ------------------------------------------------------------------ duyệt ảnh trước khi gửi

    private fun buildReviewCard(): View {
        val c = card()
        reviewCard = c
        c.visibility = View.GONE
        reviewCount = caption("Chờ duyệt")
        c.addView(reviewCount)
        reviewImg = ImageView(this)
        reviewImg.adjustViewBounds = true
        reviewImg.scaleType = ImageView.ScaleType.CENTER_CROP
        reviewImg.clipToOutline = true
        reviewImg.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
            }
        }
        c.addView(reviewImg, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addButton(button("✅ Gửi", Kind.PRIMARY) { reviewApprove(false) }, 12, 1f)
        row.addButton(button("🗑 Bỏ", Kind.OUTLINE) { reviewReject() }, 12, 1f)
        (row.getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        c.addView(row)
        c.addButton(button("Gửi tất cả", Kind.TONAL) { reviewApprove(true) }, 8)
        val note = label(11f, false, col(R.color.muted))
        note.text = "“Bỏ” chỉ loại ảnh khỏi album khách; ảnh gốc vẫn còn trên điện thoại."
        note.setPadding(0, dp(8), 0, 0)
        c.addView(note)
        return c
    }

    private fun holdList(): List<File> =
        (Store.holdDir(this).listFiles()?.toList() ?: emptyList())
            .filter { it.name.endsWith(".jpg") }
            .sortedBy { it.lastModified() }

    private fun refreshReview() {
        val list = holdList()
        runOnUiThread {
            if (list.isEmpty()) {
                reviewCard.visibility = View.GONE
                return@runOnUiThread
            }
            reviewCard.visibility = View.VISIBLE
            reviewCount.text = "CHỜ DUYỆT: ${list.size} ẢNH"
        }
        val first = list.firstOrNull() ?: return
        Thread {
            val bmp = PhotoViewer.decode(first, 1280)
            runOnUiThread { if (bmp != null) reviewImg.setImageBitmap(bmp) }
        }.start()
    }

    private fun reviewApprove(all: Boolean) {
        val list = holdList()
        if (list.isEmpty()) return
        val queue = Store.queueDir(this)
        for (f in if (all) list else list.take(1)) f.renameTo(File(queue, f.name))
        Uploader.kick()
        refreshReview()
    }

    private fun reviewReject() {
        holdList().firstOrNull()?.delete()
        refreshReview()
    }

    /** Vẽ sọc đỏ lên vùng cháy sáng và tô xanh vùng tối bệt trên khung live view. */
    private fun applyZebra(b: Bitmap) {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = px[row + x]
                val l = (299 * ((p shr 16) and 0xff) + 587 * ((p shr 8) and 0xff) + 114 * (p and 0xff)) / 1000
                if (l >= 240) {
                    if (((x + y) / 5) % 2 == 0) px[row + x] = 0xFFFF2D55.toInt()
                } else if (l <= 6) {
                    px[row + x] = 0xFF0A84FF.toInt()
                }
            }
        }
        b.setPixels(px, 0, w, 0, 0, w, h)
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("LiveShot log", AppLog.dump()))
        toast("Đã copy log. Hãy dán vào tin nhắn để gửi.")
    }

    private fun showLog() {
        val text = AppLog.dump().ifEmpty { "(log trống)" }
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 10f
        tv.typeface = Typeface.MONOSPACE
        tv.setTextColor(col(R.color.text))
        tv.setTextIsSelectable(true)
        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
        val sv = ScrollView(this)
        sv.addView(tv)
        val box = LinearLayout(this)
        box.addView(sv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.6).toInt()))
        AlertDialog.Builder(this)
            .setTitle("Nhật ký")
            .setView(box)
            .setPositiveButton("Copy") { _, _ -> copyLog() }
            .setNeutralButton("Chia sẻ") { _, _ -> share(AppLog.dump()) }
            .setNegativeButton("Đóng", null)
            .show()
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showLiveHint(text: String) = runOnUiThread {
        liveHint.text = text
        liveHint.visibility = View.VISIBLE
        liveImg.setImageDrawable(null)
        histView.visibility = View.INVISIBLE
    }

    /** Live view chỉ chạy khi: bật công tắc + đang ở tab Chụp + app đang mở. */
    private fun syncLive() {
        worker?.liveOn = liveEnabled && currentTab == 1 && resumed
    }

    private fun pressShutter() {
        val w = worker
        if (w == null || !w.isAlive) {
            toast("Chưa kết nối máy ảnh")
            return
        }
        if (Store.eventId(this).isEmpty()) toast("Chưa chọn sự kiện: ảnh sẽ chỉ lưu trên điện thoại")
        w.shootRequested = true
    }

    private fun fmtShutter(v: Int): String {
        if (v == 0) return "--"
        if (v == -1) return "BULB"
        val num = v ushr 16
        val den = v and 0xFFFF
        if (den == 0) return "--"
        return if (num == 1) "1/$den" else if (den == 1) "$num\"" else "%.1f\"".format(num.toDouble() / den)
    }

    private fun fmtProp(code: Int, v: Int): String = when (code) {
        PtpCamera.DPC_APERTURE -> if ((v and 0xFFFF) > 0) "F%.1f".format((v and 0xFFFF) / 100.0) else "--"
        PtpCamera.DPC_SONY_SHUTTER -> fmtShutter(v)
        PtpCamera.DPC_SONY_ISO -> { val x = v and 0xFFFFFF; if (x == 0xFFFFFF) "ISO AUTO" else "ISO $x" }
        PtpCamera.DPC_EXPOSURE_BIAS -> "EV %+.1f".format((v and 0xFFFF).toShort() / 1000.0)
        else -> v.toString()
    }

    private fun propTitle(code: Int): String = when (code) {
        PtpCamera.DPC_APERTURE -> "Khẩu độ"
        PtpCamera.DPC_SONY_SHUTTER -> "Tốc độ màn trập"
        PtpCamera.DPC_SONY_ISO -> "ISO"
        PtpCamera.DPC_EXPOSURE_BIAS -> "Bù sáng (EV)"
        else -> "Thông số"
    }

    private fun showInfo(m: Map<Int, SonyProps.Prop>) {
        latestProps = m
        val mode = when ((m[PtpCamera.DPC_EXPOSURE_MODE]?.cur ?: 0) and 0xFFFF) { 1 -> "M"; 2 -> "P"; 3 -> "A"; 4 -> "S"; else -> "" }
        infoMode.text = mode
        infoMode.visibility = if (mode.isEmpty()) View.GONE else View.VISIBLE
        for ((code, tv) in infoViews) {
            tv.text = m[code]?.let { fmtProp(code, it.cur) } ?: "--"
        }
    }

    /** Chạm vào một ô thông số: hiện danh sách giá trị máy ảnh cho phép để chọn. */
    private fun pickProp(code: Int) {
        val pr = latestProps[code]
        val w = worker
        if (w == null || !w.isAlive || pr == null || pr.allowed.isEmpty()) {
            toast("Chưa đổi được thông số này. Hãy kiểm tra đã kết nối máy ảnh và núm chế độ (M/A/S/P) cho phép chỉnh.")
            return
        }
        val items = Array<CharSequence>(pr.allowed.size) { fmtProp(code, pr.allowed[it]) }
        val cur = pr.allowed.indexOf(pr.cur)
        AlertDialog.Builder(this)
            .setTitle(propTitle(code))
            .setSingleChoiceItems(items, cur) { d, which ->
                w.requestSet(code, pr.allowed[which], pr.type)
                d.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .show()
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
        shoot.addView(buildReviewCard(), cardParams())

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

        // ================= Trang 2: CHỤP (live view + nút chụp) =================
        val capture = LinearLayout(this)
        capture.orientation = LinearLayout.VERTICAL
        capture.addView(header("Chụp", "Live view & điều khiển máy ảnh"))
        capture.addView(buildLiveCard(), cardParams())
        capture.addView(buildPresetCard(), cardParams())
        pages.add(page(capture))

        // ================= Trang 3: ẢNH =================
        val photos = LinearLayout(this)
        photos.orientation = LinearLayout.VERTICAL
        photos.addView(header("Ảnh", "Chia sẻ & chọn ảnh"))

        val actCard = card()
        actCard.addView(caption("Chia sẻ & xuất ảnh"))
        actCard.addButton(button("📱 Mã QR cho khách", Kind.PRIMARY) { showQr() }, 0)
        actCard.addButton(button("💌 Gửi link chọn ảnh") { shareClientLink() })
        actCard.addButton(button("📂 Xuất RAW ảnh đã chọn") { exportRaw() })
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

        // ================= Trang 4: CÀI ĐẶT =================
        val set = LinearLayout(this)
        set.orientation = LinearLayout.VERTICAL
        set.addView(header("Cài đặt", "Tài khoản & máy chủ"))

        val accCard = card()
        accCard.addView(caption("Kết nối"))
        val accHint = label(13f, false, col(R.color.muted))
        accHint.text = "Supabase URL, khoá API, Web URL, email và mật khẩu đăng nhập."
        accCard.addView(accHint)
        accCard.addButton(button("🔑 Cài đặt tài khoản & máy chủ", Kind.PRIMARY) { showSettings() }, 12)
        set.addView(accCard, cardParams())

        val logCard = card()
        logCard.addView(caption("Nhật ký (log)"))
        val logHint = label(13f, false, col(R.color.muted))
        logHint.text = "Khi có lỗi, bấm Copy rồi dán gửi cho người hỗ trợ để kiểm tra."
        logCard.addView(logHint)
        val logRow = LinearLayout(this)
        logRow.orientation = LinearLayout.HORIZONTAL
        logRow.addButton(button("📜 Xem log") { showLog() }, 12, 1f)
        logRow.addButton(button("📋 Copy", Kind.PRIMARY) { copyLog() }, 12, 1f)
        logRow.addButton(button("🗑", Kind.OUTLINE) { AppLog.clear(); toast("Đã xoá log") }, 12, 0.5f)
        (logRow.getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        (logRow.getChildAt(2).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        logCard.addView(logRow)
        set.addView(logCard, cardParams())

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
        val names = listOf("🏠" to "Trang chủ", "📸" to "Chụp", "🖼️" to "Ảnh", "⚙️" to "Cài đặt")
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
        AppLog.d("app", "Chuyển tab $i")
        currentTab = i
        pages.forEachIndexed { idx, v -> v.visibility = if (idx == i) View.VISIBLE else View.GONE }
        tabTexts.forEachIndexed { idx, t ->
            t.setTextColor(if (idx == i) col(R.color.primary_soft) else col(R.color.muted))
            tabIcons[idx].alpha = if (idx == i) 1f else 0.55f
        }
        if (i == 2) loadGrid()
        if (::liveSwitch.isInitialized) syncLive()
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
                val bmp = PhotoViewer.decode(f, size * 2)
                if (bmp == null) null else f to bmp
            }
            runOnUiThread {
                gridFiles = thumbs.map { it.first }
                grid.removeAllViews()
                gridEmpty.visibility = if (thumbs.isEmpty()) View.VISIBLE else View.GONE
                thumbs.forEachIndexed { index, (f, bmp) ->
                    val iv = ImageView(this)
                    iv.setImageBitmap(bmp)
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    iv.clipToOutline = true
                    iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                        }
                    }
                    iv.setOnClickListener { PhotoViewer(this, gridFiles, index).show() }
                    val lp = GridLayout.LayoutParams()
                    lp.width = size
                    lp.height = size
                    lp.setMargins(dp(2), dp(2), dp(2), dp(2))
                    grid.addView(iv, lp)
                }
            }
        }.start()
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
        AppLog.d("status", s)
        camStatus.text = s
        if (::shotStatus.isInitialized) shotStatus.text = s
        if (s.startsWith("✅ Đã kết nối")) reconnects = 0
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
                AppLog.e("bg", "Lỗi tác vụ nền", e)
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
        if (currentTab == 2) loadGrid()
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
        input.hint = "vd: Chụp chân dung Minh 14/12"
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
        share("Chào bạn! Hãy vào link này để chọn những tấm ảnh muốn chỉnh sửa nhé: ${Store.clientLink(this)}")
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
                toast("Chưa có ảnh nào được chọn")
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
                .append("Gửi lúc: ").append(submitted).append("\n\n")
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

/** Biểu đồ histogram nhỏ vẽ đè lên live view. Chạm vào để đổi giữa Sáng (luma) và RGB. */
class HistogramView(ctx: Context) : View(ctx) {
    companion object { const val BINS = 64 }

    private var luma = IntArray(BINS)
    private var r = IntArray(BINS)
    private var g = IntArray(BINS)
    private var b = IntArray(BINS)
    private var rgbMode = false
    private val bg = Paint().apply { color = 0x88000000.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); textSize = 22f }

    init {
        setOnClickListener { rgbMode = !rgbMode; invalidate() }
    }

    /** Tính histogram từ ảnh live view (lấy mẫu thu nhỏ cho nhẹ). */
    fun compute(bmp: Bitmap) {
        val small = Bitmap.createScaledBitmap(bmp, 128, 72, false)
        val px = IntArray(128 * 72)
        small.getPixels(px, 0, 128, 0, 0, 128, 72)
        if (small !== bmp) small.recycle()
        val l = IntArray(BINS); val rr = IntArray(BINS); val gg = IntArray(BINS); val bb = IntArray(BINS)
        for (p in px) {
            val R = (p shr 16) and 0xff; val G = (p shr 8) and 0xff; val B = p and 0xff
            rr[R * BINS / 256]++; gg[G * BINS / 256]++; bb[B * BINS / 256]++
            l[((0.299 * R + 0.587 * G + 0.114 * B).toInt().coerceIn(0, 255)) * BINS / 256]++
        }
        luma = l; r = rr; g = gg; b = bb
    }

    private fun drawBins(c: Canvas, bins: IntArray, color: Int, peak: Float, w: Float, h: Float) {
        fill.color = color
        val bw = w / BINS
        for (i in 0 until BINS) {
            val v = (bins[i] / peak).coerceAtMost(1f)
            if (v > 0f) c.drawRect(i * bw, h - v * (h - 4f), (i + 1) * bw, h, fill)
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, 10f, 10f, bg)
        fun peakOf(a: IntArray) = (a.drop(1).dropLast(1).maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        if (rgbMode) {
            val pk = maxOf(peakOf(r), peakOf(g), peakOf(b))
            drawBins(c, r, 0x88FF3B30.toInt(), pk, w, h)
            drawBins(c, g, 0x8834C759.toInt(), pk, w, h)
            drawBins(c, b, 0x880A84FF.toInt(), pk, w, h)
        } else {
            drawBins(c, luma, 0xCCFFFFFF.toInt(), peakOf(luma), w, h)
        }
        c.drawText(if (rgbMode) "RGB" else "Y", 8f, 22f, label)
    }
}

/** Lưới bố cục vẽ đè lên live view. */
class GridOverlay(ctx: Context) : View(ctx) {
    companion object { val MODES = listOf("Tắt", "1/3", "1/3 + chéo", "Tâm") }

    var mode = 0
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        strokeWidth = 2f
    }

    override fun onDraw(c: Canvas) {
        if (mode == 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (mode == 3) {
            c.drawLine(w / 2, 0f, w / 2, h, p)
            c.drawLine(0f, h / 2, w, h / 2, p)
            return
        }
        for (i in 1..2) {
            c.drawLine(w * i / 3, 0f, w * i / 3, h, p)
            c.drawLine(0f, h * i / 3, w, h * i / 3, p)
        }
        if (mode == 2) {
            c.drawLine(0f, 0f, w, h, p)
            c.drawLine(w, 0f, 0f, h, p)
        }
    }
}
