package com.farhan.ohqtyscanner

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.animation.ValueAnimator
import androidx.core.view.doOnNextLayout
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.view.MotionEvent
import android.content.pm.ServiceInfo
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import android.text.InputType
import android.view.ContextThemeWrapper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import android.widget.ScrollView
import android.text.method.ScrollingMovementMethod

class ScannerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val busy = AtomicBoolean(false)
    private data class ScannedRecord(val item: String, val qty: Double)
    // Key = auto-increment index (urutan baris ditemukan), value = record.
    // Tidak ada dedup antar-baris — setiap blok Ownr = 1 baris nyata.
    private val records = linkedMapOf<String, ScannedRecord>()
    private var recordCounter = 0
    // Dedup dilakukan di level HALAMAN: fingerprint teks per halaman.
    // Kalau halaman sudah pernah dibaca (fingerprint sama), seluruh halaman di-skip.
    private val pageFingerprints = mutableSetOf<String>()
    private val prefs by lazy { getSharedPreferences("scanner_ai_settings", MODE_PRIVATE) }
    private var menuTitle: String = "SCANER AI"
    private var bubbleOpacity: Int = 100
    private var menuStyle: Int = 0
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var bubble: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private val menuAnimItems = mutableListOf<View>()
    private var panel: FloatingPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var menuContent: LinearLayout? = null
    private var menuOpen = false
    private var menuX = -1
    private var menuY = -1
    private var menuScale = 1f
    private var status: TextView? = null
    private lateinit var wm: WindowManager
    private var pages = 0
    private var lastPage = ""
    private val maxPages = 120
    private val neon = Color.rgb(0, 232, 122)
    private val dark = Color.rgb(5, 12, 8)
    private val overlayFlags =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    companion object {
        /** True selama screen capture benar-benar berjalan (dipakai MainActivity untuk status izin). */
        @Volatile var captureActive = false
    }

    override fun onCreate() {
        super.onCreate()
        menuTitle = prefs.getString("menu_title", "SCANER AI") ?: "SCANER AI"
        bubbleOpacity = prefs.getInt("bubble_opacity", 100).coerceIn(20, 100)
        menuStyle = prefs.getInt("menu_style", 0).coerceIn(0, 3)
        menuX = prefs.getInt("menu_x", -1)
        menuY = prefs.getInt("menu_y", -1)
        menuScale = prefs.getFloat("menu_scale", 1f).coerceIn(FloatingPanel.MIN_SCALE, FloatingPanel.MAX_SCALE)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("projectionData", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra("projectionData")
        }

        // Jangan memulai foreground service bertipe mediaProjection tanpa
        // persetujuan Screen Capture yang baru diberikan pengguna.
        if (code != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotification()
        showFloatingControls()
        if (projection == null) startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun createNotification() {
        val channelId = "ohqty_scanner"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(channelId, "OHQty Scanner", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, channelId).setContentTitle("OHQty Scanner aktif")
                .setContentText("Tekan logo Q untuk memilih Auto Scan atau Manual Scan")
                .setSmallIcon(android.R.drawable.ic_menu_search).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setContentTitle("OHQty Scanner aktif")
                .setSmallIcon(android.R.drawable.ic_menu_search).build()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(77, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(77, notification)
        }
    }

    private fun startCapture(code: Int, data: Intent) {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
            // Android 14+ mewajibkan callback sebelum VirtualDisplay dibuat.
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    captureActive = false
                    handler.post {
                        update("SCREEN CAPTURE BERHENTI • aktifkan ulang dari aplikasi")
                        display?.release()
                        display = null
                        reader?.close()
                        reader = null
                        projection = null
                    }
                }
            }
            projection?.registerCallback(projectionCallback!!, handler)
            val dm = resources.displayMetrics
            reader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3)
            display = projection?.createVirtualDisplay("OHQtyCapture", dm.widthPixels, dm.heightPixels,
                dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler)
            captureActive = true
            update("SCREEN CAPTURE AKTIF • pilih OTOMATIS atau MANUAL")
        } catch (e: Exception) {
            update("CAPTURE GAGAL • ${e.message ?: "izinkan screen capture ulang"}")
        }
    }

    private fun showFloatingControls() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        if (bubble != null) return

        // Jendela 76dp: badan bubble 52dp + ruang untuk gelombang pulse.
        val bp = WindowManager.LayoutParams(
            dp(76), dp(76), type, overlayFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(2)
        }
        bubbleParams = bp

        val newBubble = BubbleView(this, currentPal()).apply {
            alpha = bubbleOpacity / 100f
            setOnClickListener { toggleMenu() }
            // Bisa dipindahkan; saat dilepas menempel ke tepi layar terdekat.
            setOnTouchListener(object : View.OnTouchListener {
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var dragged = false
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    val dm = resources.displayMetrics
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX; downY = event.rawY
                            startX = bp.x; startY = bp.y
                            dragged = false
                            v.animate().cancel()
                            v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90)
                                .setInterpolator(DecelerateInterpolator()).start()
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) dragged = true
                            if (dragged) {
                                val maxY = (dm.heightPixels / 2 - bp.height / 2).coerceAtLeast(0)
                                bp.x = (startX - dx).coerceIn(0, (dm.widthPixels - bp.width).coerceAtLeast(0))
                                bp.y = (startY + dy).coerceIn(-maxY, maxY)
                                try { wm.updateViewLayout(v, bp) } catch (_: Exception) {}
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(260)
                                .setInterpolator(OvershootInterpolator(2.2f)).start()
                            if (dragged) { snapBubbleToEdge(v); return true }
                        }
                    }
                    return false
                }
            })
        }

        try {
            wm.addView(newBubble, bp)
            bubble = newBubble
            buildMenu(type)
        } catch (e: Exception) {
            try { if (newBubble.isAttachedToWindow) wm.removeView(newBubble) } catch (_: Exception) {}
            try { panel?.let { if (it.isAttachedToWindow) wm.removeView(it) } } catch (_: Exception) {}
            bubble = null
            panel = null
            update("FLOATING GAGAL • ${e.message ?: "periksa izin tampil di atas aplikasi"}")
        }
    }

    /** Geser halus ke tepi kiri/kanan terdekat setelah bubble dilepas. */
    private fun snapBubbleToEdge(v: View) {
        val bp = bubbleParams ?: return
        val dm = resources.displayMetrics
        val centerFromRight = bp.x + bp.width / 2
        val toRight = centerFromRight < dm.widthPixels / 2
        val targetX = if (toRight) dp(2) else (dm.widthPixels - bp.width - dp(2)).coerceAtLeast(0)
        val sx = bp.x
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                val t = it.animatedValue as Float
                bp.x = (sx + (targetX - sx) * t).toInt()
                try { wm.updateViewLayout(v, bp) } catch (_: Exception) {}
            }
            start()
        }
    }

    private fun currentPal() = Ui.palette(menuStyle)

    private fun menuBaseWidth() =
        minOf(dp(300), resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(220))

    private fun buildMenu(type: Int) {
        val pal = currentPal()
        val accent = pal.accent
        val baseW = menuBaseWidth()
        val dm = resources.displayMetrics
        menuAnimItems.clear()

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        menuContent = content

        // ── Header (area drag) ────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(10), dp(12))
            setOnTouchListener(panelDragListener())
        }
        val logo = FrameLayout(this).apply {
            background = Ui.grad(
                intArrayOf(Ui.alpha(accent, 70), Ui.alpha(pal.accent2, 24)),
                GradientDrawable.Orientation.TL_BR, dp(12).toFloat(), Ui.alpha(accent, 120), dp(1)
            )
        }
        logo.addView(IconView(this, IconView.Icon.HEX, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(logo, LinearLayout.LayoutParams(dp(38), dp(38)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) }
        }
        titleCol.addView(TextView(this).apply {
            text = menuTitle; textSize = 15f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"; textSize = 9f
            setTextColor(Ui.alpha(accent, 175))
            letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(IconView(this, IconView.Icon.GRIP, Ui.alpha(pal.text, 95)),
            LinearLayout.LayoutParams(dp(22), dp(28)))
        content.addView(header)

        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 110), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body ──────────────────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }

        val primary = primaryButton("OTOMATIS", "Scan halaman & hitung record", pal) {
            hideMenu(); autoScan()
        }
        body.addView(primary, LinearLayout.LayoutParams(-1, -2))

        fun tileRow(left: View, right: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            addView(right, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(8) })
        }

        val row1 = tileRow(
            menuTile(IconView.Icon.CALC, "MANUAL", "Kalkulator", pal) { hideMenu(); showCalculator() },
            menuTile(IconView.Icon.SPARKLE, "CHAT AI", "Tanya & ngobrol", pal) { hideMenu(); showChatAI() }
        )
        val row2 = tileRow(
            menuTile(IconView.Icon.RESET, "RESET", "Kosongkan hasil", pal) {
                if (busy.get()) update("SCAN MASIH BERJALAN • reset ditolak")
                else {
                    records.clear(); recordCounter = 0; pageFingerprints.clear()
                    pages = 0; lastPage = ""
                    update("HASIL DIRESET • 0 record • TOTAL 0.0")
                }
            },
            menuTile(IconView.Icon.SLIDERS, "PENGATURAN", "Tema & ikon", pal) { showSettings() }
        )
        body.addView(row1)
        body.addView(row2)

        // ── Status pill ───────────────────────────────────────────────
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.rect(Ui.alpha(accent, 18), dp(12).toFloat(), Ui.alpha(accent, 50), dp(1))
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) }
        }
        statusRow.addView(PulseDot(this, accent),
            LinearLayout.LayoutParams(dp(14), dp(14)).also { it.marginEnd = dp(10) })
        status = TextView(this).apply {
            text = "SIAP • PILIH MODE SCAN"
            textSize = 10.5f
            setTextColor(Ui.alpha(pal.text, 215))
            typeface = android.graphics.Typeface.MONOSPACE
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(statusRow)

        // ── Tutup ─────────────────────────────────────────────────────
        val closeBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(12), dp(10), dp(6))
            isClickable = true; isFocusable = true
            pressable(0.94f)
            setOnClickListener { it.haptic(); hideMenu() }
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 130), 2.4f),
            LinearLayout.LayoutParams(dp(12), dp(12)).also { it.marginEnd = dp(8) })
        closeBtn.addView(TextView(this).apply {
            text = "TUTUP MENU"; textSize = 10.5f
            setTextColor(Ui.alpha(pal.text, 140))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .16f
        })
        body.addView(closeBtn, LinearLayout.LayoutParams(-1, -2))
        content.addView(body)

        menuAnimItems.addAll(listOf(header, primary, row1, row2, statusRow, closeBtn))

        // ── Panel ─────────────────────────────────────────────────────
        val rain = MatrixRainView(this).apply {
            alpha = 0.16f
            frameDelay = 90L
            setColor(accent)
        }
        val grip = IconView(this, IconView.Icon.RESIZE, Ui.alpha(accent, 170)).apply {
            setPadding(dp(12), dp(12), dp(5), dp(5))
        }
        val newPanel = FloatingPanel(
            this, rain, content, grip, baseW, dp(20).toFloat(), accent, pal.accent2, menuScale
        ) { s, done -> onPanelScaled(s, done) }
        newPanel.background = Ui.grad(
            intArrayOf(
                Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.55f), 244),
                Ui.alpha(pal.bgDeep, 246)
            ),
            GradientDrawable.Orientation.TOP_BOTTOM, 0f
        )
        newPanel.visibility = View.GONE
        menuOpen = false

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            overlayFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (menuX >= 0) menuX else (dm.widthPixels - (baseW * menuScale).toInt() - dp(90)).coerceAtLeast(dp(8))
            y = if (menuY >= 0) menuY else (dm.heightPixels / 2 - dp(170)).coerceAtLeast(dp(24))
        }
        panelParams = params
        panel = newPanel
        wm.addView(newPanel, params)
        clampPanel(params, newPanel)
    }

    /** Tombol utama (CTA) berwarna gradien penuh. */
    private fun primaryButton(title: String, subtitle: String, pal: Ui.Palette, action: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(12), dp(14))
            isClickable = true; isFocusable = true
            background = Ui.ripple(
                Ui.alpha(pal.onAccent, 60),
                Ui.grad(intArrayOf(pal.accent, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(16).toFloat()),
                dp(16).toFloat()
            )
            val chip = FrameLayout(this@ScannerService).apply {
                background = Ui.rect(Ui.alpha(pal.onAccent, 34), dp(12).toFloat())
            }
            chip.addView(IconView(this@ScannerService, IconView.Icon.BOLT, pal.onAccent),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            addView(chip, LinearLayout.LayoutParams(dp(38), dp(38)))
            val col = LinearLayout(this@ScannerService).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) }
            }
            col.addView(TextView(this@ScannerService).apply {
                text = title; textSize = 14.5f
                setTextColor(pal.onAccent)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                letterSpacing = .06f
            })
            col.addView(TextView(this@ScannerService).apply {
                text = subtitle; textSize = 10f
                setTextColor(Ui.alpha(pal.onAccent, 205))
                setPadding(0, dp(2), 0, 0)
            })
            addView(col)
            addView(IconView(this@ScannerService, IconView.Icon.CHEVRON, Ui.alpha(pal.onAccent, 215), 2.4f),
                LinearLayout.LayoutParams(dp(18), dp(18)))
            pressable(0.97f)
            setOnClickListener { it.haptic(); action() }
        }

    /** Kartu aksi kecil untuk grid 2 kolom. */
    private fun menuTile(
        icon: IconView.Icon, title: String, subtitle: String, pal: Ui.Palette, action: () -> Unit
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isClickable = true; isFocusable = true
        background = Ui.ripple(
            Ui.alpha(pal.accent, 70),
            Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 215), Ui.alpha(pal.surface, 215)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(pal.accent, 48), dp(1)
            ),
            dp(14).toFloat()
        )
        val chip = FrameLayout(this@ScannerService).apply {
            background = Ui.rect(Ui.alpha(pal.accent, 30), dp(10).toFloat())
        }
        chip.addView(IconView(this@ScannerService, icon, pal.accent),
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        addView(chip, LinearLayout.LayoutParams(dp(32), dp(32)))
        addView(TextView(this@ScannerService).apply {
            text = title; textSize = 12.5f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .05f
            setPadding(0, dp(10), 0, 0)
        })
        addView(TextView(this@ScannerService).apply {
            text = subtitle; textSize = 10f
            setTextColor(Ui.alpha(pal.text, 125))
            setPadding(0, dp(2), 0, 0)
        })
        pressable(0.95f)
        setOnClickListener { it.haptic(); action() }
    }

    /** Jaga agar menu tidak keluar layar (header selalu bisa dijangkau). */
    private fun clampPanel(p: WindowManager.LayoutParams, pn: FloatingPanel) {
        val dm = resources.displayMetrics
        val w = pn.scaledWidth()
        val h = pn.scaledHeight()
        p.x = p.x.coerceIn(0, maxOf(0, dm.widthPixels - w))
        p.y = p.y.coerceIn(0, maxOf(0, dm.heightPixels - h))
    }

    private fun onPanelScaled(s: Float, done: Boolean) {
        menuScale = s
        val p = panelParams ?: return
        val pn = panel ?: return
        clampPanel(p, pn)
        try { wm.updateViewLayout(pn, p) } catch (_: Exception) {}
        if (done) savePanelState()
    }

    private fun savePanelState() {
        val p = panelParams ?: return
        menuX = p.x
        menuY = p.y
        prefs.edit().putFloat("menu_scale", menuScale)
            .putInt("menu_x", p.x).putInt("menu_y", p.y).apply()
    }

    private fun panelDragListener() = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val p = panelParams ?: return false
            val pn = panel ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = p.x
                    startY = p.y
                    pn.dragging = true
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (event.rawX - downX).toInt()
                    p.y = startY + (event.rawY - downY).toInt()
                    clampPanel(p, pn)
                    try { wm.updateViewLayout(pn, p) } catch (_: Exception) {}
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pn.dragging = false
                    savePanelState()
                    return true
                }
            }
            return false
        }
    }

    /** Tombol baris sederhana (dipakai overlay hasil). Gaya mengikuti tema aktif. */
    private fun menuButton(icon: String, title: String, subtitle: String, accent: Int, action: () -> Unit): View {
        val pal = currentPal()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true; isFocusable = true
            background = Ui.ripple(
                Ui.alpha(accent, 70),
                Ui.grad(
                    intArrayOf(Ui.alpha(pal.surfaceHi, 215), Ui.alpha(pal.surface, 215)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 55), dp(1)
                ),
                dp(14).toFloat()
            )
            addView(TextView(this@ScannerService).apply {
                text = icon; textSize = 16f; setTextColor(accent)
                setPadding(0, 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
            })
            val col = LinearLayout(this@ScannerService).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            col.addView(TextView(this@ScannerService).apply {
                text = title; textSize = 13.5f; setTextColor(pal.text)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                letterSpacing = .05f
            })
            if (subtitle.isNotEmpty()) col.addView(TextView(this@ScannerService).apply {
                text = subtitle; textSize = 10f
                setTextColor(Ui.alpha(pal.text, 130))
                setPadding(0, dp(3), 0, 0)
            })
            addView(col)
            pressable(0.97f)
            setOnClickListener { it.haptic(); action() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
        }
    }

    private fun toggleMenu() {
        if (menuOpen) hideMenu() else showMenu()
    }

    private fun showMenu() {
        val p = panel ?: return
        menuOpen = true
        p.animate().cancel()
        p.alpha = 0f
        p.scaleX = 0.9f
        p.scaleY = 0.9f
        menuAnimItems.forEach { it.animate().cancel(); it.alpha = 0f }
        p.visibility = View.VISIBLE
        // Setelah ukuran diketahui: jaga di dalam layar, lalu mekar dari arah bubble.
        p.doOnNextLayout {
            val pp = panelParams
            if (pp != null) {
                clampPanel(pp, p)
                try { wm.updateViewLayout(p, pp) } catch (_: Exception) {}
            }
            val bp = bubbleParams
            val dm = resources.displayMetrics
            if (bp != null && pp != null) {
                p.pivotX = (dm.widthPixels - bp.x - bp.width / 2f - pp.x).coerceIn(0f, p.width.toFloat())
                p.pivotY = (dm.heightPixels / 2f + bp.y - pp.y).coerceIn(0f, p.height.toFloat())
            }
            if (!menuOpen) return@doOnNextLayout
            p.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
            // Item naik satu per satu.
            menuAnimItems.forEachIndexed { i, v ->
                v.translationY = dp(10).toFloat()
                v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(40L + i * 45L).setDuration(300)
                    .setInterpolator(DecelerateInterpolator(2f)).start()
            }
        }
        bubble?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun hideMenu() {
        val p = panel ?: return
        if (!menuOpen) return
        menuOpen = false
        p.animate().cancel()
        p.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(160)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                if (!menuOpen) {
                    p.visibility = View.GONE
                    p.alpha = 1f
                    p.scaleX = 1f
                    p.scaleY = 1f
                }
            }.start()
    }

    private fun showCalculator() {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        var expression = ""
        var justEvaluated = false
        val dm = resources.displayMetrics
        val baseW = minOf(dp(304), dm.widthPixels - dp(16)).coerceAtLeast(dp(220))

        // ── Root ────────────────────────────────────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.grad(
                intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 248), Ui.alpha(pal.bgDeep, 250)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(),
                Ui.alpha(accent, 90), dp(1)
            )
            elevation = dp(24).toFloat()
        }

        // ── Display ──────────────────────────────────────────────────
        val displayExpr = TextView(this).apply {
            text = ""; textSize = 12.5f; gravity = Gravity.END
            setTextColor(Ui.alpha(accent, 155))
            typeface = android.graphics.Typeface.MONOSPACE
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.START
        }
        val displayResult = TextView(this).apply {
            text = "0"; textSize = 34f; gravity = Gravity.END
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.START
        }

        fun updateDisplay() {
            displayExpr.text = expression
            if (justEvaluated) return
            val preview = evaluateExpression(expression)
            displayResult.text = when {
                preview != null && expression.isNotEmpty() ->
                    String.format(Locale.US, "%.8f", preview).trimEnd('0').trimEnd('.')
                expression.isEmpty() -> "0"
                else -> expression.takeLast(14)
            }
        }

        // ── Header (drag) ────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 230)),
                GradientDrawable.Orientation.TOP_BOTTOM,
                dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 32), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.CALC, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) }
        }
        titleCol.addView(TextView(this).apply {
            text = "KALKULATOR"; textSize = 14f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        titleCol.addView(TextView(this).apply {
            text = "MANUAL INPUT"; textSize = 9f
            setTextColor(Ui.alpha(accent, 170)); letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true
            pressable(0.90f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 180), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        root.addView(header)

        // Gradien divider
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 100), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Display area ─────────────────────────────────────────────
        val displayArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(20), dp(14), dp(20), dp(10))
            background = Ui.rect(Ui.alpha(accent, 10), 0f)
        }
        displayArea.addView(displayExpr, LinearLayout.LayoutParams(-1, -2))
        displayArea.addView(displayResult, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4) })
        root.addView(displayArea)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.rect(Ui.alpha(pal.text, 18), 0f)
        })

        // ── Tombol ───────────────────────────────────────────────────
        fun calcBtn(label: String, kind: Int): View {
            // kind: 0=angka, 1=operator, 2=fungsi, 3=equals
            val bg = when (kind) {
                1 -> Ui.rect(Ui.alpha(accent, 32), dp(14).toFloat(), Ui.alpha(accent, 50), dp(1))
                2 -> Ui.rect(Ui.alpha(pal.text, 14), dp(14).toFloat(), Ui.alpha(pal.text, 22), dp(1))
                3 -> Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.TL_BR, dp(14).toFloat())
                else -> Ui.rect(Ui.alpha(pal.surfaceHi, 200), dp(14).toFloat(), Ui.alpha(pal.text, 14), dp(1))
            }
            val textColor = when (kind) {
                3 -> pal.onAccent
                1 -> accent
                2 -> Ui.alpha(pal.text, 185)
                else -> pal.text
            }
            return TextView(this).apply {
                text = label; textSize = 19f; gravity = Gravity.CENTER
                setTextColor(textColor)
                typeface = when (kind) {
                    1, 3 -> android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    else -> android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                }
                background = Ui.ripple(Ui.alpha(if (kind == 3) pal.onAccent else accent, 55), bg, dp(14).toFloat())
                pressable(if (kind == 3) 0.95f else 0.93f)
            }
        }

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(14))
        }
        val rows = listOf(
            listOf("C" to 2, "( )" to 1, "%" to 1, "÷" to 1),
            listOf("7" to 0, "8" to 0, "9" to 0, "×" to 1),
            listOf("4" to 0, "5" to 0, "6" to 0, "−" to 1),
            listOf("1" to 0, "2" to 0, "3" to 0, "+" to 1),
            listOf("±" to 2, "0" to 0, "." to 0, "=" to 3)
        )
        for ((ri, row) in rows.withIndex()) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .also { if (ri > 0) it.topMargin = dp(7) }
            }
            for ((ci, pair) in row.withIndex()) {
                val (label, kind) = pair
                val btn = calcBtn(label, kind)
                btn.layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
                    .also { if (ci > 0) it.marginStart = dp(7) }
                btn.setOnClickListener {
                    btn.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    when (label) {
                        "C" -> { expression = ""; justEvaluated = false; displayResult.text = "0"; displayExpr.text = "" }
                        "=" -> {
                            val res = evaluateExpression(expression)
                            if (res != null) {
                                val fmt = String.format(Locale.US, "%.8f", res).trimEnd('0').trimEnd('.')
                                displayExpr.text = "$expression ="
                                displayResult.text = fmt
                                expression = fmt; justEvaluated = true
                            } else { displayResult.text = "ERROR" }
                            return@setOnClickListener
                        }
                        "÷" -> { if (justEvaluated) justEvaluated = false; expression += "/" }
                        "×" -> { if (justEvaluated) justEvaluated = false; expression += "*" }
                        "−" -> { if (justEvaluated) justEvaluated = false; expression += "-" }
                        "( )" -> {
                            if (justEvaluated) justEvaluated = false
                            val opens = expression.count { it == '(' }
                            val closes = expression.count { it == ')' }
                            expression += if (opens > closes) ")" else "("
                        }
                        "±" -> {
                            val num = evaluateExpression(expression)
                            if (num != null) {
                                expression = String.format(Locale.US, "%.8f", -num).trimEnd('0').trimEnd('.')
                                justEvaluated = false
                            }
                        }
                        else -> { if (justEvaluated) { expression = ""; justEvaluated = false }; expression += label }
                    }
                    updateDisplay()
                }
                rowLayout.addView(btn)
            }
            grid.addView(rowLayout)
        }
        root.addView(grid)

        // ── Window ───────────────────────────────────────────────────
        val calcParams = WindowManager.LayoutParams(
            baseW, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        try { wm.addView(root, calcParams) } catch (_: Exception) { return }

        // Pop-in animation
        root.alpha = 0f; root.scaleX = 0.82f; root.scaleY = 0.82f
        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(260).setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()

        // Drag header
        header.setOnTouchListener(object : View.OnTouchListener {
            private var dx = 0f; private var dy = 0f
            private var sx = 0; private var sy = 0
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = calcParams.x; sy = calcParams.y; return true }
                    MotionEvent.ACTION_MOVE -> {
                        calcParams.x = sx + (e.rawX - dx).toInt()
                        calcParams.y = sy + (e.rawY - dy).toInt()
                        try { wm.updateViewLayout(root, calcParams) } catch (_: Exception) {}
                        return true
                    }
                }
                return false
            }
        })
        closeBtn.setOnClickListener {
            root.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f).setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { try { wm.removeView(root) } catch (_: Exception) {} }.start()
        }
    }

    private fun evaluateExpression(expression: String): Double? {
        val source = expression.replace(" ", "").replace(',', '.')
        if (source.isBlank() || !source.matches(Regex("[0-9.+*/()\\\\-]+"))) return null
        return try {
            class Parser(private val s: String) {
                var i = 0
                fun parse(): Double {
                    val v = expr()
                    if (i != s.length || !v.isFinite()) throw IllegalArgumentException()
                    return v
                }
                private fun expr(): Double {
                    var v = term()
                    while (i < s.length && (s[i] == '+' || s[i] == '-')) {
                        val op = s[i++]; val r = term()
                        v = if (op == '+') v + r else v - r
                    }
                    return v
                }
                private fun term(): Double {
                    var v = factor()
                    while (i < s.length && (s[i] == '*' || s[i] == '/')) {
                        val op = s[i++]; val r = factor()
                        if (op == '/' && r == 0.0) throw IllegalArgumentException()
                        v = if (op == '*') v * r else v / r
                    }
                    return v
                }
                private fun factor(): Double {
                    if (i < s.length && (s[i] == '+' || s[i] == '-')) {
                        val sign = s[i++]
                        val n = factor()
                        return if (sign == '-') -n else n
                    }
                    if (i < s.length && s[i] == '(') {
                        i++; val v = expr()
                        if (i >= s.length || s[i++] != ')') throw IllegalArgumentException()
                        return v
                    }
                    val begin = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    if (begin == i) throw IllegalArgumentException()
                    return s.substring(begin, i).toDouble()
                }
            }
            Parser(source).parse()
        } catch (_: Exception) { null }
    }

    private fun showSettings() {
        val pal = currentPal()
        val accent = pal.accent
        val dm = resources.displayMetrics
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        // ── Overlay dim ───────────────────────────────────────────────
        val dim = View(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
        }
        val dimParams = WindowManager.LayoutParams(
            -1, -1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        // ── Root card ─────────────────────────────────────────────────
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.grad(
                intArrayOf(
                    Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.65f), 252),
                    Ui.alpha(pal.bgDeep, 254)
                ),
                GradientDrawable.Orientation.TOP_BOTTOM,
                dp(26).toFloat(), Ui.alpha(accent, 70), dp(1)
            )
            elevation = dp(32).toFloat()
        }
        val cardW = minOf((dm.widthPixels * 0.92f).toInt(), dp(420))
        val cardParams = WindowManager.LayoutParams(
            cardW, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        fun dismiss() {
            card.animate().alpha(0f).translationY(dp(24).toFloat()).scaleX(0.94f).scaleY(0.94f)
                .setDuration(200).setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction {
                    try { wm.removeView(card) } catch (_: Exception) {}
                    try { wm.removeView(dim) } catch (_: Exception) {}
                }.start()
            dim.animate().alpha(0f).setDuration(180).start()
        }

        // ── Header ────────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 215)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(26).toFloat()
            )
        }
        val iconTile = FrameLayout(this).apply {
            background = Ui.grad(
                intArrayOf(Ui.alpha(accent, 70), Ui.alpha(pal.accent2, 22)),
                GradientDrawable.Orientation.TL_BR, dp(14).toFloat(), Ui.alpha(accent, 110), dp(1)
            )
        }
        iconTile.addView(IconView(this, IconView.Icon.SLIDERS, accent, 2f),
            FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        header.addView(iconTile, LinearLayout.LayoutParams(dp(44), dp(44)))
        val hCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(14) }
        }
        hCol.addView(TextView(this).apply {
            text = "PENGATURAN"; textSize = 18f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        hCol.addView(TextView(this).apply {
            text = "SCANER AI CONFIG"; textSize = 9.5f
            setTextColor(Ui.alpha(accent, 175)); letterSpacing = .20f
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(hCol)
        val xBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 10), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
            setOnClickListener { it.haptic(); dismiss() }
        }
        xBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 170), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(xBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        card.addView(header)

        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 85), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body (scrollable) ────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(4))
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        // ── Nama menu ─────────────────────────────────────────────────
        body.addView(settingLabel("NAMA MENU", accent, pal))
        val titleInput = EditText(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            setText(menuTitle); hint = "Nama menu"; setSingleLine(true)
            textSize = 15f; setTextColor(pal.text)
            setHintTextColor(Ui.alpha(pal.text, 60))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 220), Ui.alpha(pal.surface, 210)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 65), dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10); it.bottomMargin = dp(22) }
        }
        body.addView(titleInput)

        // ── Opasitas ──────────────────────────────────────────────────
        val opLabel = TextView(this).apply {
            text = "OPASITAS BUBBLE"; textSize = 10f
            setTextColor(Ui.alpha(pal.text, 150))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .18f
        }
        val opVal = TextView(this).apply {
            text = "$bubbleOpacity%"; textSize = 12f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        val opRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        opRow.addView(opLabel, LinearLayout.LayoutParams(0, -2, 1f))
        opRow.addView(opVal)
        body.addView(settingLabel("OPASITAS BUBBLE", accent, pal))
        body.addView(opVal, LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(2) })

        val seek = SeekBar(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            max = 100; progress = bubbleOpacity
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10); it.bottomMargin = dp(22) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    bubbleOpacity = value.coerceAtLeast(20)
                    opVal.text = "$bubbleOpacity%"
                    bubble?.alpha = bubbleOpacity / 100f
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        body.addView(seek)

        // ── Tema ──────────────────────────────────────────────────────
        body.addView(settingLabel("TEMA WARNA", accent, pal))
        val themeNames  = listOf("Matrix Hijau", "Cyber Biru", "Gelap Minimal", "Neon Merah")
        val themeAccents = listOf(
            Color.rgb(0,232,122), Color.rgb(65,190,255), Color.rgb(214,214,224), Color.rgb(255,60,84)
        )
        var selectedTheme = menuStyle

        // 2×2 grid
        val themeGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12); it.bottomMargin = dp(6) }
        }
        val themeCards = mutableListOf<LinearLayout>()

        fun buildThemeCard(idx: Int): LinearLayout {
            val ta = themeAccents[idx]
            val isSel = idx == selectedTheme
            val tPal = Ui.palette(idx)
            val card2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = if (isSel)
                    Ui.grad(intArrayOf(Ui.alpha(ta, 55), Ui.alpha(ta, 18)),
                        GradientDrawable.Orientation.LEFT_RIGHT, dp(16).toFloat(), Ui.alpha(ta, 110), dp(1))
                else Ui.grad(
                    intArrayOf(Ui.alpha(tPal.surfaceHi, 200), Ui.alpha(tPal.surface, 190)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(16).toFloat(), Ui.alpha(ta, 30), dp(1))
                isClickable = true; isFocusable = true; pressable(0.97f)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            // color dot
            val dot = View(this).apply {
                background = Ui.rect(ta, dp(6).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).also { it.marginEnd = dp(12) }
            }
            card2.addView(dot)
            card2.addView(TextView(this).apply {
                text = themeNames[idx]; textSize = 13.5f
                setTextColor(if (isSel) ta else Ui.alpha(pal.text, 190))
                typeface = if (isSel)
                    android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                else android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            if (isSel) card2.addView(IconView(this, IconView.Icon.CHECK, ta, 2.6f),
                LinearLayout.LayoutParams(dp(16), dp(16)))
            return card2
        }

        for (i in 0..3) {
            val c = buildThemeCard(i)
            themeCards.add(c)
            themeGrid.addView(c, LinearLayout.LayoutParams(-1, -2).also { if (i > 0) it.topMargin = dp(8) })
        }

        // click handlers
        themeCards.forEachIndexed { idx, c ->
            c.setOnClickListener {
                it.haptic()
                selectedTheme = idx
                themeCards.forEachIndexed { i, old ->
                    themeGrid.removeViewAt(i)
                    val newCard = buildThemeCard(i)
                    themeCards[i] = newCard
                    themeGrid.addView(newCard, i, LinearLayout.LayoutParams(-1, -2)
                        .also { lp -> if (i > 0) lp.topMargin = dp(8) })
                    newCard.setOnClickListener { v ->
                        v.haptic(); selectedTheme = i
                        // rebuild all
                        for (j in 0..3) {
                            themeGrid.removeViewAt(0)
                            val nc = buildThemeCard(j)
                            themeCards[j] = nc
                            themeGrid.addView(nc, j, LinearLayout.LayoutParams(-1, -2)
                                .also { lp2 -> if (j > 0) lp2.topMargin = dp(8) })
                        }
                    }
                }
            }
        }
        body.addView(themeGrid)
        body.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(20))
        })

        // ── Action buttons ────────────────────────────────────────────
        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                .also { it.marginStart = dp(0); it.marginEnd = dp(0) }
            background = Ui.rect(Ui.alpha(pal.text, 15), 0f)
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }

        fun actionBtn(label: String, filled: Boolean = false, danger: Boolean = false): TextView =
            TextView(this).apply {
                text = label; textSize = 12.5f; gravity = Gravity.CENTER
                letterSpacing = .10f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                val col = if (danger) Color.rgb(255,92,110) else accent
                setTextColor(if (filled) pal.onAccent else Ui.alpha(pal.text, 180))
                background = when {
                    filled -> Ui.ripple(Ui.alpha(pal.onAccent, 55),
                        Ui.grad(intArrayOf(col, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(12).toFloat()),
                        dp(12).toFloat())
                    danger -> Ui.ripple(Ui.alpha(col, 55),
                        Ui.rect(Ui.alpha(col, 20), dp(12).toFloat(), Ui.alpha(col, 60), dp(1)),
                        dp(12).toFloat())
                    else -> Ui.ripple(Ui.alpha(pal.text, 40),
                        Ui.rect(Ui.alpha(pal.text, 12), dp(12).toFloat(), Ui.alpha(pal.text, 25), dp(1)),
                        dp(12).toFloat())
                }
                isClickable = true; isFocusable = true; pressable(0.95f)
            }

        val btnReset  = actionBtn("RESET", danger = true)
        val btnBatal  = actionBtn("BATAL")
        val btnSimpan = actionBtn("SIMPAN", filled = true)

        btnRow.addView(btnReset)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        btnRow.addView(btnBatal)
        btnRow.addView(btnSimpan, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dp(8) })
        card.addView(btnRow)

        // ── Wire up buttons ───────────────────────────────────────────
        btnReset.setOnClickListener {
            it.haptic()
            menuScale = 1f; menuX = -1; menuY = -1
            prefs.edit().remove("menu_x").remove("menu_y").remove("menu_scale").apply()
            dismiss(); rebuildMenu()
        }
        btnBatal.setOnClickListener { it.haptic(); dismiss() }
        btnSimpan.setOnClickListener {
            it.haptic()
            menuTitle = titleInput.text.toString().trim().ifBlank { "SCANER AI" }
            menuStyle = selectedTheme
            prefs.edit().putString("menu_title", menuTitle)
                .putInt("bubble_opacity", bubbleOpacity)
                .putInt("menu_style", menuStyle).apply()
            bubble?.alpha = bubbleOpacity / 100f
            dismiss(); rebuildMenu()
        }
        dim.setOnClickListener { dismiss() }

        // ── Show with animation ───────────────────────────────────────
        try {
            wm.addView(dim, dimParams)
            wm.addView(card, cardParams)
        } catch (_: Exception) { return }

        dim.alpha = 0f
        dim.animate().alpha(1f).setDuration(220).start()
        card.alpha = 0f; card.translationY = dp(32).toFloat(); card.scaleX = 0.92f; card.scaleY = 0.92f
        card.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(320).setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
    }

    private fun settingLabel(text: String, accent: Int, pal: Ui.Palette): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(2) }
        }
        row.addView(View(this).apply {
            background = Ui.grad(intArrayOf(accent, pal.accent2),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(2).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(12)).also { it.marginEnd = dp(10) }
        })
        row.addView(TextView(this).apply {
            this.text = text; textSize = 10f
            setTextColor(Ui.alpha(pal.text, 145))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .20f
        })
        return row
    }

    private fun sectionLabel(text: String, accent: Int) = TextView(this).apply {
        this.text = text; textSize = 10f
        setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
        typeface = android.graphics.Typeface.DEFAULT_BOLD; letterSpacing = .16f
        setPadding(0, 0, 0, dp(2))
    }

    private fun rebuildMenu() {
        val old = panel
        try { old?.let { wm.removeView(it) } } catch (_: Exception) {}
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        buildMenu(type)
        bubble?.applyPalette(currentPal())
    }

    private fun menuBackground(): Int = currentPal().bg
    private fun menuButtonBackground(): Int = currentPal().surface
    private fun currentAccent(): Int = currentPal().accent

    private var scanningOverlay: android.view.View? = null

    private fun showScanningOverlay() {
        val accent = currentAccent()
        val bgColor = menuBackground()
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), accent)
            }
        }

        // Icon animasi berputar
        val spinIcon = TextView(this).apply {
            text = "◈"
            textSize = 36f
            gravity = Gravity.CENTER
            setTextColor(accent)
            setShadowLayer(dp(14).toFloat(), 0f, 0f, accent)
            layoutParams = LinearLayout.LayoutParams(-2, -2).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = dp(12)
            }
        }
        root.addView(spinIcon)

        // Animasi putar icon
        val spinAnim = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { spinIcon.rotation = it.animatedValue as Float }
            start()
        }

        // Teks "SEDANG SCAN"
        root.addView(TextView(this).apply {
            text = "SEDANG SCAN"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
            letterSpacing = .10f
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(4) }
        })

        // Subtitle animasi dot
        val dotLabel = TextView(this).apply {
            text = "Memproses halaman..."
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
            letterSpacing = .08f
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(14) }
        }
        root.addView(dotLabel)

        // Animasi teks dot berkedip
        var dotCount = 0
        val dotAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                if (it.animatedFraction >= 0.99f) {
                    dotCount = (dotCount + 1) % 4
                    dotLabel.text = "Memproses halaman" + ".".repeat(dotCount)
                }
            }
            start()
        }

        // Progress bar tipis bergerak
        val progressBg = android.view.View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent)))
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(-1, dp(4))
        }
        val progressBar = android.view.View(this).apply {
            background = GradientDrawable().apply {
                setColor(accent)
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(4))
        }
        val progressWrap = android.widget.FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent)))
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(-1, dp(4))
            addView(progressBar)
        }
        root.addView(progressWrap)

        // Animasi progress bar maju mundur
        val progAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val frac = va.animatedValue as Float
                progressWrap.post {
                    val w = (progressWrap.width * frac).toInt()
                    progressBar.layoutParams = android.widget.FrameLayout.LayoutParams(w.coerceAtLeast(dp(20)), dp(4))
                    progressBar.requestLayout()
                }
            }
            start()
        }

        val params = WindowManager.LayoutParams(
            dp(220), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try { wm.addView(root, params) } catch (_: Exception) { return }
        scanningOverlay = root

        // Efek pop up bounce masuk
        root.alpha = 0f
        root.scaleX = 0.72f
        root.scaleY = 0.72f
        root.animate()
            .alpha(1f).scaleX(1.06f).scaleY(1.06f)
            .setDuration(180)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.4f))
            .withEndAction {
                root.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80)
                    .withEndAction { root.animate().scaleX(1f).scaleY(1f).setDuration(60).start() }
                    .start()
            }.start()

        // Simpan referensi animator agar bisa dihentikan
        root.tag = arrayOf(spinAnim, dotAnim, progAnim)
    }

    private fun hideScanningOverlay() {
        val root = scanningOverlay ?: return
        scanningOverlay = null
        // Hentikan semua animator
        (root.tag as? Array<*>)?.forEach { (it as? ValueAnimator)?.cancel() }
        handler.post {
            root.animate()
                .alpha(0f).scaleX(0.78f).scaleY(0.78f)
                .setDuration(160)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { try { wm.removeView(root) } catch (_: Exception) {} }
                .start()
        }
    }

    private fun autoScan() {
        if (!busy.compareAndSet(false, true)) {
            update("SCAN SEDANG BERJALAN • tunggu sampai selesai")
            return
        }
        records.clear()
        recordCounter = 0
        pageFingerprints.clear()
        pages = 0
        lastPage = ""
        handler.post { showScanningOverlay() }
        scope.launch {
            var unchangedCount = 0
            var stoppedReason = "Batas pengaman 120 langkah tercapai"
            var reachedEnd = false
            try {
                while (pages < maxPages) {
                    // Tunggu frame setelah perpindahan layar agar tidak membaca frame lama.
                    delay(350)
                    val text = captureAndRead()
                    if (text.isBlank() || !containsQtyLabel(text)) {
                        stoppedReason = "OHQty tidak terbaca pada tampilan ${pages + 1}"
                        break
                    }

                    val fingerprint = normalize(text)
                        .replace(Regex("(?i)record\\s+\\d+\\s+of\\s+\\d+"), "record")
                    val added = parseQty(text)
                    pages++
                    update("AUTO SCAN • langkah $pages • ${records.size} record unik • +$added baru")

                    if (fingerprint == lastPage) unchangedCount++ else unchangedCount = 0
                    lastPage = fingerprint

                    // Dua pembacaan berturut-turut yang identik menandakan scroll tidak
                    // mengubah konten atau sudah mencapai bagian paling bawah.
                    if (unchangedCount >= 2) {
                        reachedEnd = true
                        stoppedReason = "Akhir daftar terdeteksi (konten tidak berubah)"
                        break
                    }

                    val service = ScrollAccessibilityService.current
                    if (service == null) {
                        stoppedReason = "Accessibility terputus; aktifkan layanan OHQty Scanner"
                        break
                    }
                    val requested = service.scrollForward()
                    if (!requested) {
                        reachedEnd = true
                        stoppedReason = "Tidak ada area yang bisa di-scroll lagi"
                        break
                    }
                    // Beri waktu pada browser/aplikasi untuk merender record berikutnya.
                    delay(1600)
                }

                if (pages >= maxPages) stoppedReason = "Batas pengaman $maxPages langkah tercapai"
                if (records.isEmpty()) {
                    update("AUTO GAGAL • 0 record terbaca. Pastikan halaman berisi OHQty dan izin aktif.")
                } else {
                    val state = if (reachedEnd || pages >= maxPages) "AUTO SELESAI" else "AUTO BERHENTI"
                    update("$state • $pages langkah • ${records.size} record • TOTAL ${total()} • $stoppedReason")
                    showResults()
                }
            } catch (e: Exception) {
                update("AUTO GAGAL • ${e.message ?: "terjadi kesalahan"}")
            } finally {
                hideScanningOverlay()
                busy.set(false)
            }
        }
    }

    private suspend fun captureAndRead(): String {
        // Dahulukan teks Accessibility: lebih akurat untuk tabel/list HTML di Chrome/WebView.
        val accessible = ScrollAccessibilityService.current?.readActiveWindowText().orEmpty()
        if (accessible.isNotBlank() && containsQtyLabel(accessible)) return accessible

        // Fallback OCR. ImageReader kadang belum memiliki frame pada percobaan pertama.
        val image = withContext(Dispatchers.IO) {
            var frame: android.media.Image? = null
            repeat(8) {
                if (frame == null) {
                    frame = try { reader?.acquireLatestImage() } catch (_: Exception) { null }
                    if (frame == null) delay(250)
                }
            }
            frame
        } ?: return accessible

        val bitmap = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * image.width
            val padded = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
            Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
        } finally {
            image.close()
        }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val ocr = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().text
            if (containsQtyLabel(ocr)) ocr else accessible.ifBlank { ocr }
        } finally {
            bitmap.recycle()
            recognizer.close()
        }
    }

    private fun containsQtyLabel(text: String) =
        Regex("(?i)OH\\s*Q(?:ty|t[yv])").containsMatchIn(text)

    private fun parseQty(text: String): Int {
        val normalized = text.replace('\r', '\n')
            .replace(Regex("[\\t ]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()
        if (normalized.isBlank()) return 0

        // ── DEDUP LEVEL HALAMAN ──────────────────────────────────────────────────
        // Fingerprint = hash dari seluruh teks halaman ini (strip angka "Record X of Y"
        // agar nomor record tidak mempengaruhi fingerprint saat konten sama).
        val pageText = normalized.replace(Regex("(?i)record\\s+\\d+\\s+of\\s+\\d+"), "record")
        val fingerprint = pageText.hashCode().toString()
        if (!pageFingerprints.add(fingerprint)) return 0  // halaman ini sudah pernah diproses

        // ── PARSE BARIS ──────────────────────────────────────────────────────────
        // Setiap blok Ownr = 1 baris nyata. Tidak ada dedup antar-baris dalam halaman.
        // CloudSuite bisa punya baris identik (Avail+OHQty sama) = memang data berbeda.
        val ownerRegex = Regex("(?i)\\bownr\\s*[:=]?\\s*([a-z0-9._-]+)")
        val itemRegex  = Regex("(?i)\\bitem\\s*[:=]?\\s*([a-z0-9][a-z0-9._/:-]*)")
        val locRegex   = Regex("(?i)\\bloc\\s*[:=]?\\s*([a-z0-9._-]+)")
        val ohqtyRegex = Regex("(?i)OH\\s*Q(?:ty|t[yv])\\s*[:=]?\\s*([0-9]+(?:[.,][0-9]+)?)")

        val blocks = normalized.split(Regex("(?i)(?=\\bownr\\b)")).filter { it.isNotBlank() }

        var added = 0
        for (block in blocks) {
            val owner = ownerRegex.find(block)?.groupValues?.get(1)?.uppercase(Locale.US) ?: continue
            val item  = itemRegex.find(block)?.groupValues?.get(1)?.trim()?.uppercase(Locale.US) ?: continue
            val loc   = locRegex.find(block)?.groupValues?.get(1)?.uppercase(Locale.US).orEmpty()

            // Cari OHQty di blok ini dulu; fallback ke 4 baris sebelum blok
            val ohqtyStr = ohqtyRegex.find(block)?.groupValues?.get(1) ?: run {
                val blockStart = normalized.indexOf(block)
                if (blockStart <= 0) return@run null
                val preceding = normalized.substring(0, blockStart)
                val recentLines = preceding.lines().takeLast(4).joinToString("\n")
                ohqtyRegex.find(recentLines)?.groupValues?.get(1)
            }
            val qty = ohqtyStr?.replace(',', '.')?.toDoubleOrNull() ?: continue

            // Simpan dengan counter unik — tidak ada dedup antar-baris
            val key = "${recordCounter++}"
            records[key] = ScannedRecord(item, qty)
            added++
        }
        return added
    }
    private fun normalize(text: String) = text.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()
    private fun total() = String.format(Locale.US, "%.1f", records.values.sumOf { it.qty })
    private fun itemTotals(): Map<String, Double> = records.values
        .groupBy { it.item }
        .mapValues { (_, rows) -> rows.sumOf { it.qty } }
    private fun resultSummary(): String {
        val lines = itemTotals().toSortedMap().map { (item, qty) ->
            "$item = ${String.format(Locale.US, "%.1f", qty)}"
        }
        return (lines + "TOTAL KESELURUHAN = ${total()}").joinToString("\n")
    }
    private fun showResults() {
        val summary = resultSummary()
        handler.post {
            showResultOverlay(summary)
        }
    }

    private fun showResultOverlay(summary: String) {
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(menuBackground(), currentAccent(), 2)
        }

        // ── Header Opsi A: icon box kiri + teks vertikal kanan ──────────
        val accent = currentAccent()
        val bgColor = menuBackground()
        val iconBox = TextView(this).apply {
            text = "◈"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(accent)
            setShadowLayer(dp(10).toFloat(), 0f, 0f, accent)
            background = GradientDrawable().apply {
                setColor(Color.argb(40, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setStroke(dp(1), Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
                // border hanya sisi kanan (efek separator)
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        textCol.addView(GlitchTextView(this).apply {
            text = "HASIL SCAN • PER ITEM"
            textSize = 13.5f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
            letterSpacing = .04f
        })
        textCol.addView(TextView(this).apply {
            text = "SCANER AI  ·  IQ02 INQUIRY RESULT"
            textSize = 9f
            setTextColor(Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)))
            letterSpacing = .10f
            setPadding(0, dp(3), 0, 0)
        })
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(0xFF,
                        (Color.red(bgColor) * 1.6f).toInt().coerceAtMost(255),
                        (Color.green(bgColor) * 1.6f).toInt().coerceAtMost(255),
                        (Color.blue(bgColor) * 1.6f).toInt().coerceAtMost(255)),
                    bgColor
                )
            ).also {
                it.cornerRadii = floatArrayOf(
                    dp(11).toFloat(), dp(11).toFloat(),
                    dp(11).toFloat(), dp(11).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        headerRow.addView(iconBox)
        headerRow.addView(textCol)
        container.addView(headerRow)

        // Garis pemisah tipis di bawah header
        container.addView(android.view.View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(accent, Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.TRANSPARENT)
            )
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also { it.bottomMargin = dp(10) }
        })

        // ── Parse summary jadi baris item + total ───────────────────
        val lines = summary.trim().split("\n")
        val itemLines = lines.filter { !it.contains("TOTAL KESELURUHAN", ignoreCase = true) }
        val totalLine = lines.firstOrNull { it.contains("TOTAL KESELURUHAN", ignoreCase = true) }

        // Label section
        val sectionLabel = TextView(this).apply {
            text = "RINCIAN PER ITEM"
            textSize = 9f
            setTextColor(Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .18f
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(6) }
        }

        // Item list di dalam ScrollView
        val itemListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (line in itemLines) {
            if (line.isBlank()) continue
            val parts = line.trim().split("=")
            val itemName = parts.getOrNull(0)?.trim() ?: continue
            val itemQty = parts.getOrNull(1)?.trim() ?: ""

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), Color.argb(45, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(5) }
            }
            // Dot indikator
            row.addView(android.view.View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
                layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).also {
                    it.marginEnd = dp(10)
                    it.gravity = Gravity.CENTER_VERTICAL
                }
            })
            // Nama item
            row.addView(TextView(this).apply {
                text = itemName
                textSize = 12f
                setTextColor(Color.rgb(180, 220, 194))
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            // Tanda =
            row.addView(TextView(this).apply {
                text = "="
                textSize = 11f
                setTextColor(Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setPadding(dp(6), 0, dp(6), 0)
            })
            // Qty
            row.addView(TextView(this).apply {
                text = itemQty
                textSize = 13f
                setTextColor(accent)
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                setShadowLayer(dp(4).toFloat(), 0f, 0f, accent)
                gravity = Gravity.END
            })
            itemListLayout.addView(row)
        }

        val scroll = android.widget.ScrollView(this).apply {
            addView(itemListLayout)
        }

        container.addView(sectionLabel)
        container.addView(scroll, LinearLayout.LayoutParams(-1, dp(220)))

        // ── Total box ────────────────────────────────────────────────
        if (totalLine != null) {
            val totalQty = totalLine.split("=").getOrNull(1)?.trim() ?: ""
            container.addView(android.view.View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.TRANSPARENT,
                        Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)),
                        Color.TRANSPARENT)
                )
                layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also {
                    it.topMargin = dp(8); it.bottomMargin = dp(8)
                }
            })
            val totalBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) }
            }
            totalBox.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(TextView(this@ScannerService).apply {
                    text = "TOTAL KESELURUHAN"
                    textSize = 9f
                    setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                    letterSpacing = .12f
                })
                addView(TextView(this@ScannerService).apply {
                    text = totalQty
                    textSize = 24f
                    setTextColor(accent)
                    typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                    setShadowLayer(dp(10).toFloat(), 0f, 0f, accent)
                })
            })
            totalBox.addView(TextView(this).apply {
                text = "◈"
                textSize = 28f
                setTextColor(Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
            })
            container.addView(totalBox)
        }

        // Tombol TUTUP — hapus overlay dari WindowManager
        val params = WindowManager.LayoutParams(
            dp(300), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try { wm.addView(container, params) } catch (_: Exception) { return }

        container.addView(menuButton("✕", "TUTUP HASIL", "", currentAccent()) {
            try { wm.removeView(container) } catch (_: Exception) {}
        })
    }
    // ══════════════════════════════════════════════════════════════════
    //  CHAT AI — floating window chat dengan Claude (Anthropic API)
    // ══════════════════════════════════════════════════════════════════
    private fun showChatAI() {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val history = mutableListOf<JSONObject>()
        val API_KEY = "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"

        val dm = resources.displayMetrics
        var chatW = (dm.widthPixels * 0.92).toInt()
        var chatH = (dm.heightPixels * 0.76).toInt()

        // ── Root ────────────────────────────────────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.grad(
                intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.55f), 248), Ui.alpha(pal.bgDeep, 250)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(),
                Ui.alpha(accent, 85), dp(1)
            )
            elevation = dp(24).toFloat()
        }

        // ── Header ───────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 235), Ui.alpha(pal.surface, 220)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 32), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.SPARKLE, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) }
        }
        titleCol.addView(TextView(this).apply {
            text = "CHAT AI"; textSize = 14f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        titleCol.addView(TextView(this).apply {
            text = "SCANER AI  ·  GROK"; textSize = 9f
            setTextColor(Ui.alpha(accent, 170)); letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.90f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 180), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        root.addView(header)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 90), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Chat area ────────────────────────────────────────────────
        val chatBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chatBox)
        }
        root.addView(scrollView)

        fun addBubble(text: String, isUser: Boolean) {
            handler.post {
                val bubbleBg = if (isUser)
                    Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.TL_BR,
                        dp(16).toFloat(), 0, 0).also {
                        it.cornerRadii = floatArrayOf(dp(16).toFloat(), dp(16).toFloat(),
                            dp(4).toFloat(), dp(16).toFloat(),
                            dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
                    }
                else
                    Ui.rect(Ui.alpha(pal.surfaceHi, 215), dp(16).toFloat(), Ui.alpha(accent, 45), dp(1)).also {
                        it.cornerRadii = floatArrayOf(dp(4).toFloat(), dp(16).toFloat(),
                            dp(16).toFloat(), dp(16).toFloat(),
                            dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
                    }

                val lp = LinearLayout.LayoutParams(-2, -2).apply {
                    topMargin = dp(8)
                    if (isUser) { gravity = Gravity.END; marginStart = dp(48) }
                    else { gravity = Gravity.START; marginEnd = dp(48) }
                }
                val bubble = TextView(this).apply {
                    this.text = text; textSize = 13f
                    setTextColor(if (isUser) pal.onAccent else pal.text)
                    background = bubbleBg
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = lp
                    setLineSpacing(0f, 1.35f)
                    alpha = 0f; translationY = dp(8).toFloat()
                }
                chatBox.addView(bubble)
                bubble.animate().alpha(1f).translationY(0f).setDuration(220)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
                scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        var typingLabel: TextView? = null
        fun showTyping() { handler.post {
            typingLabel = TextView(this).apply {
                text = "mengetik…"; textSize = 11f
                setTextColor(Ui.alpha(accent, 130))
                setPadding(dp(4), dp(6), 0, 0)
            }
            chatBox.addView(typingLabel)
            scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
        }}
        fun hideTyping() { handler.post { typingLabel?.let { chatBox.removeView(it) }; typingLabel = null } }

        // ── Input area ───────────────────────────────────────────────
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(12))
            background = Ui.rect(Ui.alpha(pal.bgDeep, 220), 0f)
        }
        val inputField = EditText(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            hint = "Tulis pesan…"; textSize = 13.5f
            setTextColor(pal.text)
            setHintTextColor(Ui.alpha(pal.text, 60))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 215), Ui.alpha(pal.surface, 210)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(16).toFloat(), Ui.alpha(accent, 60), dp(1)
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isSingleLine = false; maxLines = 3
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
        }
        inputRow.addView(inputField)

        val sendBox = FrameLayout(this).apply {
            background = Ui.grad(intArrayOf(accent, pal.accent2),
                GradientDrawable.Orientation.TL_BR, dp(14).toFloat())
            isClickable = true; isFocusable = true; pressable(0.92f)
        }
        sendBox.addView(IconView(this, IconView.Icon.CHEVRON, pal.onAccent, 2.6f),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        inputRow.addView(sendBox, LinearLayout.LayoutParams(dp(44), dp(44)))
        root.addView(inputRow)

        fun sendMessage() {
            val userText = inputField.text.toString().trim()
            if (userText.isEmpty()) return
            inputField.text.clear()
            addBubble(userText, isUser = true)
            history.add(JSONObject().put("role", "user").put("content", userText))
            showTyping()
            scope.launch(Dispatchers.IO) {
                try {
                    val messagesArr = JSONArray()
                    history.forEach { messagesArr.put(it) }
                    val body = JSONObject()
                        .put("model", "openai/gpt-oss-20b")
                        .put("max_tokens", 1024)
                        .put("messages", messagesArr).toString()
                    val client = OkHttpClient()
                    val req = Request.Builder()
                        .url("https://api.groq.com/openai/v1/chat/completions")
                        .addHeader("Authorization", "Bearer ${API_KEY}")
                        .addHeader("content-type", "application/json")
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build()
                    val resp = client.newCall(req).execute()
                    val respBody = resp.body?.string() ?: ""
                    hideTyping()
                    if (resp.isSuccessful) {
                        val reply = JSONObject(respBody).getJSONArray("choices")
                            .getJSONObject(0).getJSONObject("message").getString("content")
                        history.add(JSONObject().put("role", "assistant").put("content", reply))
                        addBubble(reply, isUser = false)
                    } else { addBubble("⚠ Error ${resp.code}: $respBody", isUser = false) }
                } catch (e: Exception) {
                    hideTyping()
                    addBubble("⚠ Gagal konek: ${e.message}", isUser = false)
                }
            }
        }
        sendBox.setOnClickListener { sendMessage() }

        // ── Window ───────────────────────────────────────────────────
        val chatParams = WindowManager.LayoutParams(
            chatW, chatH, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels * 0.04).toInt()
            y = (dm.heightPixels * 0.08).toInt()
        }

        val kbH = (dm.heightPixels * 0.42).toInt()
        inputField.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                chatParams.flags = chatParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                chatParams.height = dm.heightPixels - kbH - (dm.heightPixels * 0.05).toInt()
                chatParams.y = (dm.heightPixels * 0.01).toInt()
            } else {
                chatParams.flags = chatParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                chatParams.height = chatH
                chatParams.y = (dm.heightPixels * 0.08).toInt()
            }
            try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
        }

        // Drag header
        var dxC = 0f; var dyC = 0f; var lastTap = 0L; var isFullscreen = false
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dxC = chatParams.x - e.rawX; dyC = chatParams.y - e.rawY
                    val now = System.currentTimeMillis()
                    if (now - lastTap < 300) {
                        isFullscreen = !isFullscreen
                        chatParams.width = if (isFullscreen) (dm.widthPixels * 0.98).toInt() else chatW
                        chatParams.height = if (isFullscreen) (dm.heightPixels * 0.92).toInt() else chatH
                        chatParams.x = if (isFullscreen) (dm.widthPixels * 0.01).toInt() else (dm.widthPixels * 0.04).toInt()
                        chatParams.y = if (isFullscreen) (dm.heightPixels * 0.02).toInt() else (dm.heightPixels * 0.08).toInt()
                        try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
                    }
                    lastTap = now
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isFullscreen) {
                        chatParams.x = (e.rawX + dxC).toInt()
                        chatParams.y = (e.rawY + dyC).toInt()
                        try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
                    }
                }
            }
            true
        }
        closeBtn.setOnClickListener {
            root.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(170)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { try { wm.removeView(root) } catch (_: Exception) {} }.start()
        }

        addBubble("Halo! Saya Grok. Ada yang bisa saya bantu?", isUser = false)

        try { wm.addView(root, chatParams) } catch (e: Exception) {
            update("Gagal buka Chat AI: ${e.message}")
        }
    }

    private fun update(message: String) {
        handler.post {
            status?.let {
                it.text = message
                it.animate().cancel()
                it.alpha = 0.35f
                it.animate().alpha(1f).setDuration(240).start()
            }
        }
    }
    private fun rounded(color: Int, stroke: Int, width: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(13).toFloat(); setStroke(dp(width), stroke)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        captureActive = false
        scope.cancel()
        try { bubble?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        display?.release(); reader?.close()
        projectionCallback?.let { callback -> try { projection?.unregisterCallback(callback) } catch (_: Exception) {} }
        projection?.stop()
        super.onDestroy()
    }
}
