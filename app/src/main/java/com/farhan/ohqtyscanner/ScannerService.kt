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
    private var bubble: TextView? = null
    private var panel: FloatingPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var menuContent: LinearLayout? = null
    private var menuOpen = false
    private var menuX = -1
    private var menuY = -1
    private var menuScale = 1f
    private var bubblePulse: ValueAnimator? = null
    private var status: TextView? = null
    private lateinit var wm: WindowManager
    private var pages = 0
    private var lastPage = ""
    private val maxPages = 120
    private val neon = Color.rgb(57, 255, 136)
    private val dark = Color.rgb(7, 18, 12)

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
            update("SCREEN CAPTURE AKTIF • pilih AUTO atau MANUAL")
        } catch (e: Exception) {
            update("CAPTURE GAGAL • ${e.message ?: "izinkan screen capture ulang"}")
        }
    }

    private fun showFloatingControls() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        if (bubble != null) return

        val bubbleParams = WindowManager.LayoutParams(
            dp(62), dp(62), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(12)
        }

        val newBubble = TextView(this).apply {
            text = "◈\nAI"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(currentAccent())
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(16).toFloat(), 0f, 0f, currentAccent())
            alpha = bubbleOpacity / 100f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(menuBackground())
                setStroke(dp(2), currentAccent())
            }
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            setOnClickListener { toggleMenu() }
            // Bisa dipindahkan agar tidak menutupi tombol pada halaman target.
            setOnTouchListener(object : android.view.View.OnTouchListener {
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var dragged = false
                override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            startX = bubbleParams.x
                            startY = bubbleParams.y
                            dragged = false
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) dragged = true
                            if (dragged) {
                                bubbleParams.x = (startX - dx).coerceAtLeast(0)
                                bubbleParams.y = startY + dy
                                try { wm.updateViewLayout(v, bubbleParams) } catch (_: Exception) {}
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            if (dragged) return true
                        }
                    }
                    return false
                }
            })
        }

        try {
            wm.addView(newBubble, bubbleParams)
            bubble = newBubble
            startBubblePulse(newBubble)
            buildMenu(type)
        } catch (e: Exception) {
            bubblePulse?.cancel()
            try { if (newBubble.isAttachedToWindow) wm.removeView(newBubble) } catch (_: Exception) {}
            try { panel?.let { if (it.isAttachedToWindow) wm.removeView(it) } } catch (_: Exception) {}
            bubble = null
            panel = null
            update("FLOATING GAGAL • ${e.message ?: "periksa izin tampil di atas aplikasi"}")
        }
    }

    private fun startBubblePulse(target: TextView) {
        bubblePulse?.cancel()
        val accent = currentAccent()
        bubblePulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                // Pulse scale
                val s = 1f + 0.08f * t
                target.scaleX = s
                target.scaleY = s
                // Glow intensifies
                val glowR = dp(8 + (20 * t).toInt()).toFloat()
                target.setShadowLayer(glowR, 0f, 0f, accent)
                // Border alpha breathing
                val strokeAlpha = (140 + (115 * t)).toInt().coerceIn(0, 255)
                target.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(menuBackground())
                    setStroke(dp(2), Color.argb(strokeAlpha,
                        Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
            }
            start()
        }
    }

    private fun buildMenu(type: Int) {
        val accent = currentAccent()
        val bgColor = menuBackground()
        val bgDark = Color.rgb(
            (Color.red(bgColor) * 0.6f).toInt(),
            (Color.green(bgColor) * 0.6f).toInt(),
            (Color.blue(bgColor) * 0.6f).toInt()
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
        }
        menuContent = content

        // ── Header bar ────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(12), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(0xFF, (Color.red(bgDark) * 1.3f).toInt().coerceAtMost(255),
                        (Color.green(bgDark) * 1.3f).toInt().coerceAtMost(255),
                        (Color.blue(bgDark) * 1.3f).toInt().coerceAtMost(255)),
                    Color.argb(0xFF, Color.red(bgDark), Color.green(bgDark), Color.blue(bgDark))
                )
            ).also {
                it.cornerRadii = floatArrayOf(dp(16).toFloat(), dp(16).toFloat(),
                    dp(16).toFloat(), dp(16).toFloat(), 0f, 0f, 0f, 0f)
            }
            setOnTouchListener(panelDragListener())
        }
        // Logo hex icon with glow
        header.addView(TextView(this).apply {
            text = "⬡"
            textSize = 20f
            setTextColor(accent)
            setShadowLayer(dp(12).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, 0, dp(10), 0)
            gravity = Gravity.CENTER_VERTICAL
        })
        // Title col
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titleCol.addView(GlitchTextView(this).apply {
            text = menuTitle
            textSize = 16f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(10).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
        })
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"
            textSize = 9f
            setTextColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
            letterSpacing = .14f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        // Drag grip dots - more visible
        header.addView(TextView(this).apply {
            text = "⠿"
            textSize = 18f
            setTextColor(Color.argb(130, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setPadding(dp(8), 0, dp(2), 0)
            gravity = Gravity.CENTER_VERTICAL
        })
        content.addView(header)

        // ── Thin accent divider ───────────────────────────────────────
        content.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT, accent, Color.TRANSPARENT))
        })

        // ── Buttons area ──────────────────────────────────────────────
        val btnArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.argb(0xF2, Color.red(bgColor), Color.green(bgColor), Color.blue(bgColor)))
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f,
                    dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
            }
        }

        btnArea.addView(menuButton("⚡", "OTOMATIS", "Scan halaman & hitung semua record", accent) {
            hideMenu(); autoScan()
        })
        btnArea.addView(menuButton("⌖", "MANUAL", "Kalkulator input manual", accent) {
            hideMenu(); showCalculator()
        })
        btnArea.addView(menuButton("◉", "RESET HASIL", "Kosongkan hasil scan", accent) {
            if (busy.get()) update("SCAN MASIH BERJALAN • reset ditolak")
            else {
                records.clear(); recordCounter = 0; pageFingerprints.clear()
                pages = 0; lastPage = ""
                update("HASIL DIRESET • 0 record • TOTAL 0.0")
            }
        })
        btnArea.addView(menuButton("⚙", "PENGATURAN", "Tema, ikon, nama menu", accent) { showSettings() })
        btnArea.addView(menuButton("✦", "CHAT AI", "Tanya & ngobrol dengan AI", accent) {
            hideMenu(); showChatAI()
        })

        // ── Status box with animated border ───────────────────────────
        val statusBg = GradientDrawable().apply {
            setColor(Color.argb(35, Color.red(accent), Color.green(accent), Color.blue(accent)))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
        }
        status = TextView(this).apply {
            text = "● SYSTEM READY  •  PILIH MODE SCAN"
            textSize = 10f
            setTextColor(Color.argb(210, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setPadding(dp(10), dp(10), dp(10), dp(8))
            background = statusBg
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) }
        }
        // Animate status border
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2000L; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                val a = (50 + (120 * t)).toInt()
                statusBg.setStroke(dp(1), Color.argb(a, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
            start()
        }
        btnArea.addView(status)

        // ── Divider before close ──────────────────────────────────────
        btnArea.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 1).also { it.topMargin = dp(12); it.bottomMargin = dp(2) }
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.TRANSPARENT))
        })

        // ── Close button (centered, cleaner) ──────────────────────────
        val closeBtn = TextView(this).apply {
            text = "✕  TUTUP MENU"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .10f
            setPadding(dp(10), dp(10), dp(10), dp(2))
            isClickable = true; isFocusable = true
            setOnClickListener { hideMenu() }
            setOnTouchListener { v, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> v.animate().alpha(0.5f).scaleX(0.95f).scaleY(0.95f).setDuration(60).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120).start()
                }
                false
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(2) }
        }
        btnArea.addView(closeBtn)
        content.addView(btnArea)

        val rain = MatrixRainView(this).apply {
            alpha = 0.4f
            setColor(accent)
        }
        val grip = TextView(this).apply {
            text = "◢"
            textSize = 14f
            gravity = Gravity.END or Gravity.BOTTOM
            setPadding(0, 0, dp(5), dp(2))
            setTextColor(accent)
            alpha = 0.7f
            setShadowLayer(dp(5).toFloat(), 0f, 0f, accent)
        }
        val newPanel = FloatingPanel(
            this, rain, content, grip, dp(292), dp(14).toFloat(), accent, menuScale
        ) { s, done -> onPanelScaled(s, done) }
        newPanel.visibility = View.GONE
        menuOpen = false

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (menuX >= 0) menuX else (dm.widthPixels - (dp(286) * menuScale).toInt() - dp(82)).coerceAtLeast(dp(8))
            y = if (menuY >= 0) menuY else (dm.heightPixels / 2 - dp(170)).coerceAtLeast(dp(24))
        }
        panelParams = params
        panel = newPanel
        wm.addView(newPanel, params)
        clampPanel(params, newPanel)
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

    private fun menuButton(icon: String, title: String, subtitle: String, accent: Int, action: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true; isFocusable = true
            val btnBg = GradientDrawable().apply {
                setColor(Color.argb(60, Color.red(menuButtonBackground()),
                    Color.green(menuButtonBackground()), Color.blue(menuButtonBackground())))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.argb(65, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent))),
                btnBg, null
            )
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            // Icon badge - larger, more prominent
            addView(TextView(this@ScannerService).apply {
                text = icon; textSize = 18f; setTextColor(accent)
                setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                setPadding(0, 0, dp(14), 0)
                gravity = Gravity.CENTER_VERTICAL
            })
            // Text column
            val col = LinearLayout(this@ScannerService).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            col.addView(TextView(this@ScannerService).apply {
                text = title; textSize = 14f; setTextColor(accent)
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                setShadowLayer(dp(4).toFloat(), 0f, 0f, accent)
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                letterSpacing = .02f
            })
            if (subtitle.isNotEmpty()) col.addView(TextView(this@ScannerService).apply {
                text = subtitle; textSize = 10f
                setTextColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setPadding(0, dp(3), 0, 0)
            })
            addView(col)
            // Arrow - more visible
            addView(TextView(this@ScannerService).apply {
                text = "›"; textSize = 22f
                setTextColor(Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, 0, 0)
            })
            setOnClickListener { action() }
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(60).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }
                false
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
        }

    private fun toggleMenu() {
        if (menuOpen) hideMenu() else showMenu()
    }

    private fun showMenu() {
        val p = panel ?: return
        menuOpen = true
        p.animate().cancel()
        p.visibility = View.VISIBLE
        // Setelah ukuran diketahui, pastikan menu tidak keluar layar.
        p.doOnNextLayout {
            val pp = panelParams
            if (pp != null) {
                clampPanel(pp, p)
                try { wm.updateViewLayout(p, pp) } catch (_: Exception) {}
            }
        }
        p.alpha = 0f
        p.scaleX = 0.88f
        p.scaleY = 0.88f
        p.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(260).setInterpolator(DecelerateInterpolator(1.6f)).start()
        // Item masuk satu per satu dari kiri.
        menuContent?.let { c ->
            for (i in 0 until c.childCount) {
                val v = c.getChildAt(i)
                v.animate().cancel()
                v.alpha = 0f
                v.translationX = -dp(28).toFloat()
                v.animate().alpha(1f).translationX(0f)
                    .setStartDelay(50L + i * 55L).setDuration(280)
                    .setInterpolator(DecelerateInterpolator(1.8f)).start()
            }
        }
        bubble?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun hideMenu() {
        val p = panel ?: return
        if (!menuOpen) return
        menuOpen = false
        p.animate().cancel()
        p.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(170)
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
        val accent = currentAccent()
        val bgColor = menuBackground()
        val bgDark = Color.rgb(
            (Color.red(bgColor) * 0.6f).toInt(),
            (Color.green(bgColor) * 0.6f).toInt(),
            (Color.blue(bgColor) * 0.6f).toInt()
        )
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        // State kalkulator
        var expression = ""
        var justEvaluated = false
        var calcScale = 1f
        val baseWidth = dp(300)

        // ── Root container (FloatingPanel-style) ─────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), accent)
            }
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
        }

        // ── Header: drag + judul + tombol resize ─────────────────────
        val displayExpr = TextView(this).apply {
            text = "0"
            textSize = 13f
            setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
            gravity = Gravity.END
            setSingleLine(true)
            setPadding(dp(16), 0, dp(16), 0)
        }
        val displayResult = TextView(this).apply {
            text = "0"
            textSize = 32f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            gravity = Gravity.END
            setSingleLine(true)
            setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
            setPadding(dp(16), 0, dp(16), dp(4))
        }

        fun updateDisplay() {
            displayExpr.text = if (expression.isEmpty()) "" else expression
            if (justEvaluated) return
            val preview = evaluateExpression(expression)
            if (preview != null && expression.isNotEmpty()) {
                val fmt = String.format(Locale.US, "%.6f", preview).trimEnd('0').trimEnd('.')
                displayResult.text = fmt
            } else if (expression.isEmpty()) {
                displayResult.text = "0"
            } else {
                displayResult.text = expression.takeLast(12)
            }
        }

        // Header bar (bisa drag)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(0xFF,
                        (Color.red(bgDark) * 1.4f).toInt().coerceAtMost(255),
                        (Color.green(bgDark) * 1.4f).toInt().coerceAtMost(255),
                        (Color.blue(bgDark) * 1.4f).toInt().coerceAtMost(255)),
                    bgDark
                )
            ).also {
                it.cornerRadii = floatArrayOf(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        header.addView(TextView(this).apply {
            text = "⬡"
            textSize = 16f
            setTextColor(accent)
            setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, 0, dp(8), 0)
        })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "KALKULATOR"
            textSize = 13f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            letterSpacing = .06f
        })
        titleCol.addView(TextView(this).apply {
            text = "SCANER AI  ·  MANUAL"
            textSize = 8.5f
            setTextColor(Color.argb(110, Color.red(accent), Color.green(accent), Color.blue(accent)))
            letterSpacing = .12f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        // Tombol resize kecil/besar
        val resizeBtn = TextView(this).apply {
            text = "⊡"
            textSize = 18f
            setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, 0, 0)
        }
        header.addView(resizeBtn)
        root.addView(header)

        // Divider
        root.addView(android.view.View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(accent, Color.argb(40, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.TRANSPARENT))
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        })

        // ── Display area ─────────────────────────────────────────────
        val displayArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(8), dp(10), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
        }
        displayArea.addView(displayExpr)
        displayArea.addView(displayResult)
        root.addView(displayArea)

        // Divider tipis
        root.addView(android.view.View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT,
                    Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.TRANSPARENT))
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        })

        // ── Tombol kalkulator ─────────────────────────────────────────
        fun calcBtn(label: String, type: Int): TextView {
            // type: 0=angka, 1=operator, 2=aksi khusus, 3=equals
            val bgAlpha = when(type) { 1 -> 50; 2 -> 35; 3 -> 80; else -> 20 }
            val textColor = when(type) {
                1 -> Color.argb(220, Color.red(accent), Color.green(accent), Color.blue(accent))
                2 -> Color.argb(180, Color.red(accent), Color.green(accent), Color.blue(accent))
                3 -> accent
                else -> Color.rgb(200, 220, 210)
            }
            val strokeAlpha = when(type) { 1 -> 70; 3 -> 120; else -> 35 }
            return TextView(this).apply {
                text = label
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(textColor)
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                if (type == 3) setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                background = GradientDrawable().apply {
                    setColor(Color.argb(bgAlpha, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.argb(strokeAlpha, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                setOnTouchListener { v, e ->
                    when (e.action) {
                        MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                    }
                    false
                }
            }
        }

        val buttonGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
        }

        // Layout tombol: [label, type]
        val rows = listOf(
            listOf("C" to 2, "( )" to 1, "%" to 1, "÷" to 1),
            listOf("7" to 0, "8" to 0, "9" to 0, "×" to 1),
            listOf("4" to 0, "5" to 0, "6" to 0, "−" to 1),
            listOf("1" to 0, "2" to 0, "3" to 0, "+" to 1),
            listOf("±" to 2, "0" to 0, "." to 0, "=" to 3)
        )

        for (row in rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(6) }
            }
            for ((label, btnType) in row) {
                val btn = calcBtn(label, btnType)
                btn.layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).also {
                    it.marginEnd = if (label == row.last().first) 0 else dp(6)
                }
                btn.setOnClickListener {
                    btn.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    when (label) {
                        "C" -> { expression = ""; justEvaluated = false; displayResult.text = "0" }
                        "=" -> {
                            val res = evaluateExpression(expression)
                            if (res != null) {
                                val fmt = String.format(Locale.US, "%.8f", res).trimEnd('0').trimEnd('.')
                                displayExpr.text = expression + " ="
                                displayResult.text = fmt
                                expression = fmt
                                justEvaluated = true
                            } else {
                                displayResult.text = "ERROR"
                            }
                            return@setOnClickListener
                        }
                        "÷" -> { if (justEvaluated) justEvaluated = false; expression += "/" }
                        "×" -> { if (justEvaluated) justEvaluated = false; expression += "*" }
                        "−" -> { if (justEvaluated) justEvaluated = false; expression += "-" }
                        "+" -> { if (justEvaluated) justEvaluated = false; expression += "+" }
                        "%" -> { if (justEvaluated) justEvaluated = false; expression += "%" }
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
            buttonGrid.addView(rowLayout)
        }
        root.addView(buttonGrid)

        // ── Tambah ke WindowManager ───────────────────────────────────
        val calcParams = WindowManager.LayoutParams(
            baseWidth, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try { wm.addView(root, calcParams) } catch (_: Exception) { return }

        // ── Efek pop up bounce saat muncul ───────────────────────────
        root.alpha = 0f
        root.scaleX = 0.72f
        root.scaleY = 0.72f
        root.animate()
            .alpha(1f)
            .scaleX(1.06f).scaleY(1.06f)
            .setDuration(180)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.4f))
            .withEndAction {
                root.animate()
                    .scaleX(0.97f).scaleY(0.97f)
                    .setDuration(80)
                    .withEndAction {
                        root.animate()
                            .scaleX(1f).scaleY(1f)
                            .setDuration(60)
                            .start()
                    }.start()
            }.start()

        // ── Drag header ───────────────────────────────────────────────
        header.setOnTouchListener(object : android.view.View.OnTouchListener {
            private var downX = 0f; private var downY = 0f
            private var startX = 0; private var startY = 0
            override fun onTouch(v: android.view.View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = calcParams.x; startY = calcParams.y; return true }
                    MotionEvent.ACTION_MOVE -> {
                        calcParams.x = startX + (e.rawX - downX).toInt()
                        calcParams.y = startY + (e.rawY - downY).toInt()
                        try { wm.updateViewLayout(root, calcParams) } catch (_: Exception) {}
                        return true
                    }
                }
                return false
            }
        })

        // ── Resize toggle kecil ↔ besar ───────────────────────────────
        resizeBtn.setOnClickListener {
            calcScale = if (calcScale == 1f) 1.3f else 1f
            calcParams.width = (baseWidth * calcScale).toInt()
            root.scaleX = calcScale
            root.scaleY = calcScale
            resizeBtn.text = if (calcScale == 1f) "⊡" else "⊟"
            try { wm.updateViewLayout(root, calcParams) } catch (_: Exception) {}
        }

        // ── Tombol tutup (swipe-down / hold C) — tambah X di header ──
        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, 0, 0)
            setOnClickListener {
                root.animate()
                    .alpha(0f)
                    .scaleX(0.78f).scaleY(0.78f)
                    .setDuration(160)
                    .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                    .withEndAction { try { wm.removeView(root) } catch (_: Exception) {} }
                    .start()
            }
        }
        header.addView(closeBtn)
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
        val accent = currentAccent()
        val bgColor = menuBackground()
        val bgDark = Color.rgb(
            (Color.red(bgColor) * 0.5f).toInt(),
            (Color.green(bgColor) * 0.5f).toInt(),
            (Color.blue(bgColor) * 0.5f).toInt()
        )

        // ── Root container ────────────────────────────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
        }

        // Header bar
        val headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(bgDark)
                setStroke(0, Color.TRANSPARENT)
                // bottom border line
            }
        }
        headerBar.addView(TextView(this).apply {
            text = "⚙"
            textSize = 22f
            setTextColor(accent)
            setShadowLayer(dp(10).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, 0, dp(12), 0)
        })
        headerBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@ScannerService).apply {
                text = "PENGATURAN"
                textSize = 16f; setTextColor(accent)
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                letterSpacing = .10f
            })
            addView(TextView(this@ScannerService).apply {
                text = "SCANER AI CONFIG"
                textSize = 9.5f; setTextColor(Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
                letterSpacing = .14f
            })
        })
        root.addView(headerBar)

        // Thin accent line under header
        root.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT, accent, Color.TRANSPARENT))
            alpha = 0.5f
        })

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }

        // ── Nama menu ─────────────────────────────────────────────────
        panel.addView(sectionLabel("NAMA MENU", accent))
        val titleInput = EditText(this).apply {
            setText(menuTitle)
            hint = "Nama menu"
            setSingleLine(true)
            textSize = 15f
            setTextColor(accent)
            setHintTextColor(Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(menuButtonBackground()); cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6); it.bottomMargin = dp(14) }
        }
        panel.addView(titleInput)

        // ── Opasitas ──────────────────────────────────────────────────
        val opacityLabel = TextView(this).apply {
            text = "OPASITAS ICON  •  $bubbleOpacity%"
            textSize = 10f; setTextColor(Color.argb(180, Color.red(accent), Color.green(accent), Color.blue(accent)))
            letterSpacing = .10f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        panel.addView(opacityLabel)
        val seek = SeekBar(this).apply {
            max = 100; progress = bubbleOpacity
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8); it.bottomMargin = dp(14) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    bubbleOpacity = value.coerceAtLeast(20)
                    opacityLabel.text = "OPASITAS ICON  •  $bubbleOpacity%"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        panel.addView(seek)

        // ── Tema ──────────────────────────────────────────────────────
        panel.addView(sectionLabel("TEMA WARNA", accent))
        val themes = listOf("● Matrix Hijau", "● Cyber Biru", "● Gelap Minimal", "● Neon Merah")
        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }
        val themeViews = themes.mapIndexed { idx, label ->
            val selected = idx == menuStyle
            val tv = TextView(this).apply {
                text = label; textSize = 13f
                setTextColor(if (selected) accent else Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
                typeface = if (selected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(if (selected) Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent)) else Color.TRANSPARENT)
                    cornerRadius = dp(8).toFloat()
                    if (selected) setStroke(dp(1), Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(4) }
            }
            themeRow.addView(tv); tv
        }
        var selectedTheme = menuStyle
        themeViews.forEachIndexed { idx, tv ->
            tv.setOnClickListener {
                selectedTheme = idx
                themeViews.forEachIndexed { i, v ->
                    val sel = i == selectedTheme
                    v.setTextColor(if (sel) accent else Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    v.typeface = if (sel) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    v.background = GradientDrawable().apply {
                        setColor(if (sel) Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent)) else Color.TRANSPARENT)
                        cornerRadius = dp(8).toFloat()
                        if (sel) setStroke(dp(1), Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    }
                }
            }
        }
        panel.addView(themeRow)
        root.addView(panel)

        // ── Thin line ─────────────────────────────────────────────────
        root.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also { it.leftMargin = dp(20); it.rightMargin = dp(20) }
            background = GradientDrawable().apply { setColor(Color.argb(40, Color.red(accent), Color.green(accent), Color.blue(accent))) }
        })

        // ── Action buttons ────────────────────────────────────────────
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(20), dp(14), dp(20), dp(18))
        }
        fun dialogBtn(label: String, colorInt: Int, action: AlertDialog.() -> Unit): TextView =
            TextView(this).apply {
                text = label; textSize = 12.5f; setTextColor(colorInt)
                typeface = android.graphics.Typeface.DEFAULT_BOLD; letterSpacing = .08f
                setPadding(dp(16), dp(10), dp(16), dp(10))
                isClickable = true; isFocusable = true
            }

        val btnReset = dialogBtn("RESET POSISI", Color.argb(180, Color.red(accent), Color.green(accent), Color.blue(accent))) {}
        val btnBatal = dialogBtn("BATAL", Color.argb(140, 200, 200, 200)) {}
        val btnSimpan = dialogBtn("SIMPAN", accent) {}

        btnRow.addView(btnReset)
        btnRow.addView(android.view.View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        btnRow.addView(btnBatal)
        btnRow.addView(btnSimpan)
        root.addView(btnRow)

        // ── Show dialog ───────────────────────────────────────────────
        val ctx2 = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val dialog = AlertDialog.Builder(ctx2).setView(root).create()

        btnReset.setOnClickListener {
            menuScale = 1f; menuX = -1; menuY = -1
            prefs.edit().remove("menu_x").remove("menu_y").remove("menu_scale").apply()
            dialog.dismiss(); rebuildMenu()
        }
        btnBatal.setOnClickListener { dialog.dismiss() }
        btnSimpan.setOnClickListener {
            menuTitle = titleInput.text.toString().trim().ifBlank { "SCANER AI" }
            menuStyle = selectedTheme
            prefs.edit().putString("menu_title", menuTitle)
                .putInt("bubble_opacity", bubbleOpacity)
                .putInt("menu_style", menuStyle).apply()
            bubble?.alpha = bubbleOpacity / 100f
            dialog.dismiss(); rebuildMenu()
        }

        val overlayType = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        dialog.window?.setType(overlayType)
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(bgColor); cornerRadius = dp(16).toFloat()
        })
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT)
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
    }

    private fun menuBackground(): Int = when (menuStyle) {
        1 -> Color.rgb(4, 13, 25)
        2 -> Color.rgb(15, 15, 18)
        3 -> Color.rgb(22, 4, 6)
        else -> Color.rgb(5, 16, 10)
    }
    private fun menuButtonBackground(): Int = when (menuStyle) {
        1 -> Color.rgb(5, 23, 42)
        2 -> Color.rgb(25, 25, 29)
        3 -> Color.rgb(38, 6, 10)
        else -> Color.rgb(3, 20, 12)
    }
    private fun currentAccent(): Int = when (menuStyle) {
        1 -> Color.rgb(65, 190, 255)
        2 -> Color.rgb(210, 210, 220)
        3 -> Color.rgb(255, 45, 70)
        else -> neon
    }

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
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
        }

        // Icon animasi berputar
        val spinIcon = TextView(this).apply {
            text = "◈"
            textSize = 36f
            gravity = Gravity.CENTER
            setTextColor(accent)
            setShadowLayer(dp(14).toFloat(), 0f, 0f, accent)
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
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
                    setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                })
            })
            totalBox.addView(TextView(this).apply {
                text = "◈"
                textSize = 28f
                setTextColor(Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            })
            container.addView(totalBox)
        }

        // Tombol TUTUP — hapus overlay dari WindowManager
        val params = WindowManager.LayoutParams(
            dp(300), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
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
        val accent   = currentAccent()
        val bgColor  = menuBackground()
        val bgDark   = Color.rgb(
            (Color.red(bgColor)   * 0.6f).toInt(),
            (Color.green(bgColor) * 0.6f).toInt(),
            (Color.blue(bgColor)  * 0.6f).toInt()
        )
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        // Riwayat pesan: list of JSONObject {role, content}
        val history = mutableListOf<JSONObject>()
        val API_KEY = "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"  // <-- ganti ini

        // ── Root panel ───────────────────────────────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), accent)
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        // ── Header (drag) ────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(0xFF,
                        (Color.red(bgDark)   * 1.4f).toInt().coerceAtMost(255),
                        (Color.green(bgDark) * 1.4f).toInt().coerceAtMost(255),
                        (Color.blue(bgDark)  * 1.4f).toInt().coerceAtMost(255)),
                    bgDark)
            ).also {
                it.cornerRadii = floatArrayOf(
                    dp(14).toFloat(), dp(14).toFloat(),
                    dp(14).toFloat(), dp(14).toFloat(),
                    0f, 0f, 0f, 0f)
            }
        }
        header.addView(TextView(this).apply {
            text = "✦"; textSize = 16f; setTextColor(accent)
            setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, 0, dp(8), 0)
        })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "CHAT AI"
            textSize = 13f; setTextColor(accent)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, 0f, accent)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            letterSpacing = .06f
        })
        titleCol.addView(TextView(this).apply {
            text = "SCANER AI  ·  GROK"
            textSize = 8.5f
            setTextColor(Color.argb(110, Color.red(accent), Color.green(accent), Color.blue(accent)))
            letterSpacing = .12f; setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        // Tombol tutup
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 15f; setTextColor(Color.argb(170, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setPadding(dp(10), 0, 0, 0)
        })
        root.addView(header)

        // ── Bubble chat area ─────────────────────────────────────────
        val chatBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setPadding(0, 0, 0, 0)
            isVerticalScrollBarEnabled = false
            addView(chatBox)
        }
        root.addView(scrollView)

        // Helper: tambah bubble pesan ke chatBox
        fun addBubble(text: String, isUser: Boolean) {
            handler.post {
                val bubbleBg = GradientDrawable().apply {
                    if (isUser) {
                        setColor(Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
                        cornerRadii = floatArrayOf(dp(12).toFloat(), dp(12).toFloat(), 0f, dp(12).toFloat(),
                            dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat())
                    } else {
                        setColor(Color.argb(40, Color.red(bgDark), Color.green(bgDark), Color.blue(bgDark)))
                        setStroke(dp(1), Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)))
                        cornerRadii = floatArrayOf(0f, dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(),
                            dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat())
                    }
                }
                val lp = LinearLayout.LayoutParams(-2, -2).apply {
                    topMargin = dp(6)
                    if (isUser) { gravity = Gravity.END; marginStart = dp(40) }
                    else        { gravity = Gravity.START; marginEnd = dp(40) }
                }
                chatBox.addView(TextView(this).apply {
                    this.text = text
                    textSize = 12f
                    setTextColor(if (isUser) accent else Color.argb(220, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    background = bubbleBg
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    layoutParams = lp
                    typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
                })
                scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        // Label typing
        var typingLabel: TextView? = null
        fun showTyping() { handler.post {
            typingLabel = TextView(this).apply {
                text = "● mengetik…"
                textSize = 10f
                setTextColor(Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)))
                typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.ITALIC)
                setPadding(dp(4), dp(4), 0, 0)
            }
            chatBox.addView(typingLabel)
            scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
        }}
        fun hideTyping() { handler.post { typingLabel?.let { chatBox.removeView(it) }; typingLabel = null } }

        // ── Input area ───────────────────────────────────────────────
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(10))
        }
        val inputField = EditText(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            hint = "Tulis pesan…"
            textSize = 12f
            setTextColor(accent)
            setHintTextColor(Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
            background = GradientDrawable().apply {
                setColor(Color.argb(40, Color.red(bgDark), Color.green(bgDark), Color.blue(bgDark)))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL)
            setTextIsSelectable(true)
            isSingleLine = false; maxLines = 3
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
        }
        inputRow.addView(inputField)

        val sendBtn = TextView(this).apply {
            text = "▶"; textSize = 18f; setTextColor(accent)
            setShadowLayer(dp(8).toFloat(), 0f, 0f, accent)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setPadding(dp(4), 0, 0, 0)
            isClickable = true; isFocusable = true
        }
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        // ── Fungsi kirim pesan ke Claude ─────────────────────────────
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
                        
                        .put("messages", messagesArr)
                        .toString()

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
                        val reply = JSONObject(respBody)
                            .getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .getString("content")
                        history.add(JSONObject().put("role", "assistant").put("content", reply))
                        addBubble(reply, isUser = false)
                    } else {
                        addBubble("⚠ Error ${resp.code}: $respBody", isUser = false)
                    }
                } catch (e: Exception) {
                    hideTyping()
                    addBubble("⚠ Gagal konek: ${e.message}", isUser = false)
                }
            }
        }

        sendBtn.setOnClickListener { sendMessage() }

        // ── Pasang ke WindowManager ──────────────────────────────────
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        var chatW = (screenWidth * 0.92).toInt()
        var chatH = (screenHeight * 0.75).toInt()
        val chatParams = WindowManager.LayoutParams(
            chatW, chatH, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.04).toInt()
            y = (screenHeight * 0.08).toInt()
        }

        // Aktifkan keyboard saat input disentuh
        val kbH = (screenHeight * 0.42).toInt()
        inputField.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                chatParams.flags = chatParams.flags and
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                chatParams.height = screenHeight - kbH - (screenHeight * 0.05).toInt()
                chatParams.y = (screenHeight * 0.01).toInt()
                try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
            } else {
                chatParams.flags = chatParams.flags or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                chatParams.height = chatH
                chatParams.y = (screenHeight * 0.08).toInt()
                try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
            }
        }

        // Header drag + double-tap toggle fullscreen
        var dxC = 0f; var dyC = 0f
        var lastTap = 0L
        var isFullscreen = false
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dxC = chatParams.x - e.rawX; dyC = chatParams.y - e.rawY
                    val now = System.currentTimeMillis()
                    if (now - lastTap < 300) {
                        isFullscreen = !isFullscreen
                        if (isFullscreen) {
                            chatParams.width = (screenWidth * 0.98).toInt()
                            chatParams.height = (screenHeight * 0.92).toInt()
                            chatParams.x = (screenWidth * 0.01).toInt()
                            chatParams.y = (screenHeight * 0.02).toInt()
                        } else {
                            chatParams.width = chatW
                            chatParams.height = chatH
                            chatParams.x = (screenWidth * 0.04).toInt()
                            chatParams.y = (screenHeight * 0.08).toInt()
                        }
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

        // Tombol tutup
        header.getChildAt(2).setOnClickListener {
            try { wm.removeView(root) } catch (_: Exception) {}
        }

        // Pesan sambutan
        addBubble("Halo! Saya Grok. Ada yang bisa saya bantu?", isUser = false)

        try { wm.addView(root, chatParams) } catch (e: Exception) {
            update("Gagal buka Chat AI: ${e.message}")
        }
    }

    private fun update(message: String) {
        handler.post {
            status?.text = "● $message"
        }
    }
    private fun rounded(color: Int, stroke: Int, width: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(13).toFloat(); setStroke(dp(width), stroke)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scope.cancel()
        bubblePulse?.cancel()
        try { bubble?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        display?.release(); reader?.close()
        projectionCallback?.let { callback -> try { projection?.unregisterCallback(callback) } catch (_: Exception) {} }
        projection?.stop()
        super.onDestroy()
    }
}
