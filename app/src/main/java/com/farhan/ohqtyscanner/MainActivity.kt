package com.farhan.ohqtyscanner

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private val requestCode = 901
    private lateinit var info: TypewriterTextView
    private val handler = Handler(Looper.getMainLooper())

    // ── Design tokens ─────────────────────────────────────────────────
    private val BG       = Color.rgb(4,   10,  7)
    private val BG2      = Color.rgb(8,   18, 12)
    private val BG3      = Color.rgb(12,  26, 17)
    private val CARD     = Color.rgb(10,  22, 15)
    private val ACCENT   = Color.rgb(0,  232, 122)
    private val ACCENT2  = Color.rgb(0,  180,  90)
    private val MUTED    = Color.argb(130, 0, 232, 122)
    private val TEXT     = Color.rgb(210, 242, 224)
    private val TEXT2    = Color.argb(130, 210, 242, 224)
    private val RED      = Color.rgb(255,  70,  90)
    private val RED_BG   = Color.argb(22,  255,  70,  90)
    private val BORDER   = Color.argb(35,  0, 232, 122)
    private val BORDER_HI = Color.argb(80, 0, 232, 122)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor     = BG
        window.navigationBarColor = BG
        window.decorView.systemUiVisibility = 0

        val root = FrameLayout(this).apply { setBackgroundColor(BG) }

        // Matrix rain background — subtle
        val rain = MatrixRainView(this).apply { alpha = 0.12f }
        root.addView(rain, FrameLayout.LayoutParams(-1, -1))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(56), dp(20), dp(48))
        }

        // ── Hero ──────────────────────────────────────────────────────
        layout.addView(buildHero())
        layout.addView(spacer(dp(20)))

        // ── Status card ───────────────────────────────────────────────
        layout.addView(sectionLabel("SYSTEM STATUS"))
        layout.addView(spacer(dp(8)))
        layout.addView(buildStatusCard())
        layout.addView(spacer(dp(24)))

        // ── Permissions ───────────────────────────────────────────────
        layout.addView(sectionLabel("IZIN DIPERLUKAN"))
        layout.addView(spacer(dp(8)))
        layout.addView(buildPermissionsCard())
        layout.addView(spacer(dp(20)))

        // ── Stop button ───────────────────────────────────────────────
        layout.addView(buildStopButton())
        layout.addView(spacer(dp(36)))

        // ── Footer ────────────────────────────────────────────────────
        layout.addView(buildFooter())

        scroll.addView(layout)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Entrance animation
        layout.alpha = 0f
        layout.translationY = dp(20).toFloat()
        layout.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(480)
            .setInterpolator(DecelerateInterpolator(2.2f))
            .start()
    }

    // ── Hero section ──────────────────────────────────────────────────
    private fun buildHero(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Icon + title row
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Hex icon box
        val iconBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            background = GradientDrawable().apply {
                setColor(Color.argb(28, 0, 232, 122))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), BORDER_HI)
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        val hexTv = TextView(this).apply {
            text = "⬡"
            textSize = 24f
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
            setShadowLayer(dp(10).toFloat(), 0f, 0f, Color.argb(90, 0, 232, 122))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        iconBox.addView(hexTv, FrameLayout.LayoutParams(-1, -1))

        // Animate icon glow
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                hexTv.setShadowLayer(dp(8 + (10 * f).toInt()).toFloat(), 0f, 0f,
                    Color.argb((60 + (80 * f)).toInt(), 0, 232, 122))
            }
            start()
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        val glitchTitle = GlitchTextView(this).apply {
            text = "SCANER AI"
            textSize = 28f
            setTextColor(ACCENT)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(12).toFloat(), 0f, 0f, Color.argb(70, 0, 232, 122))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        titleCol.addView(glitchTitle)
        titleCol.addView(spacer(dp(4)))
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"
            textSize = 10f
            setTextColor(MUTED)
            letterSpacing = .20f
        })

        row.addView(iconBox)
        row.addView(titleCol)
        col.addView(row)
        col.addView(spacer(dp(14)))

        // Version pill — centered
        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        pillRow.addView(TextView(this).apply {
            text = "V3.5 — MATRIX EDITION"
            textSize = 9f
            setTextColor(MUTED)
            letterSpacing = .22f
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(22, 0, 232, 122))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), BORDER)
            }
        })
        col.addView(pillRow)

        return col
    }

    // ── Status card ───────────────────────────────────────────────────
    private fun buildStatusCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        val cardBg = GradientDrawable().apply {
            colors = intArrayOf(
                Color.argb(30, 0, 232, 122),
                Color.argb(10, 0, 232, 122)
            )
            orientation = GradientDrawable.Orientation.TL_BR
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), BORDER)
        }
        card.background = cardBg

        // Animate border
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                cardBg.setStroke(dp(1), Color.argb((20 + (55 * f)).toInt(), 0, 232, 122))
            }
            start()
        }

        // Pulsing dot
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).also {
                it.rightMargin = dp(14)
                it.topMargin = dp(2)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ACCENT)
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                val f = it.animatedValue as Float
                dot.alpha = 0.45f + 0.55f * f
                val s = 0.75f + 0.25f * f
                dot.scaleX = s; dot.scaleY = s
            }
            start()
        }

        info = TypewriterTextView(this).apply {
            textSize = 12f
            setTextColor(TEXT2)
            setLineSpacing(0f, 1.6f)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        info.typeText("Siapkan izin untuk mengaktifkan floating scanner.")

        card.addView(dot)
        card.addView(info)
        return card
    }

    // ── Permissions card ──────────────────────────────────────────────
    private fun buildPermissionsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(CARD)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), BORDER)
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        card.addView(permItem("01", "FLOATING WINDOW",
            "Diperlukan untuk tampil overlay") {
            if (!Settings.canDrawOverlays(this))
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            else info.typeText("✓ Izin floating window sudah aktif.")
        })

        card.addView(dividerLine())

        card.addView(permItem("02", "ACCESSIBILITY",
            "Scroll & baca konten layar") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        card.addView(dividerLine())

        card.addView(permItem("03", "SCREEN CAPTURE",
            "Izinkan tangkap layar") {
            if (!Settings.canDrawOverlays(this))
                info.typeText("⚠ Aktifkan floating window terlebih dahulu.")
            else {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mgr.createScreenCaptureIntent(), requestCode)
            }
        })

        return card
    }

    // ── Single permission item ─────────────────────────────────────────
    private fun permItem(num: String, label: String, sub: String, action: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true; isFocusable = true
        }

        // Number badge
        val badge = TextView(this).apply {
            text = num
            textSize = 9f
            setTextColor(MUTED)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setPadding(0, 0, dp(14), 0)
            letterSpacing = .06f
        }

        // Text col
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(ACCENT)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .04f
        })
        col.addView(spacer(dp(3)))
        col.addView(TextView(this).apply {
            text = sub
            textSize = 10f
            setTextColor(TEXT2)
        })

        // Arrow
        val arrow = TextView(this).apply {
            text = "›"
            textSize = 22f
            setTextColor(Color.argb(70, 0, 232, 122))
            gravity = Gravity.CENTER_VERTICAL
        }

        row.addView(badge)
        row.addView(col)
        row.addView(arrow)

        row.setOnClickListener { action() }
        row.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.75f).setDuration(60).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start()
            }
            false
        }
        return row
    }

    // ── Thin divider inside card ───────────────────────────────────────
    private fun dividerLine(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also {
            it.marginStart = dp(0); it.marginEnd = dp(0)
        }
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.TRANSPARENT, BORDER_HI, Color.TRANSPARENT)
        )
    }

    // ── Stop button ───────────────────────────────────────────────────
    private fun buildStopButton(): View {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, dp(54))
            background = GradientDrawable().apply {
                setColor(RED_BG)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(55, 255, 70, 90))
            }
            isClickable = true; isFocusable = true
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        val stopDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).also {
                it.rightMargin = dp(12)
            }
            background = GradientDrawable().apply {
                setColor(RED); cornerRadius = dp(2).toFloat()
            }
        }
        btn.addView(stopDot)

        btn.addView(TextView(this).apply {
            text = "MATIKAN SCANNER"
            textSize = 12f
            setTextColor(RED)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .10f
            gravity = Gravity.CENTER
        })

        btn.setOnClickListener {
            stopService(Intent(this, ScannerService::class.java))
            info.typeText("■ Floating scanner dimatikan.")
        }
        btn.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.96f).scaleY(0.96f).alpha(0.80f).setDuration(70).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(130).start()
            }
            false
        }
        return btn
    }

    // ── Footer ────────────────────────────────────────────────────────
    private fun buildFooter(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        // Divider
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(1)).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = dp(16)
            }
            background = GradientDrawable().apply {
                setColor(Color.argb(55, 0, 232, 122))
            }
        })
        col.addView(TextView(this).apply {
            text = "DEVELOPER"
            textSize = 9f
            setTextColor(TEXT2)
            gravity = Gravity.CENTER
            letterSpacing = .22f
        })
        col.addView(spacer(dp(6)))
        col.addView(TextView(this).apply {
            text = "FARHAN KAUTSAR"
            textSize = 15f
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(dp(10).toFloat(), 0f, 0f, Color.argb(55, 0, 232, 122))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        })
        col.addView(spacer(dp(8)))
        col.addView(TextView(this).apply {
            text = "◈  PRIVATE TOOL  ·  SCANER AI"
            textSize = 9f
            setTextColor(Color.argb(60, 0, 232, 122))
            gravity = Gravity.CENTER
            letterSpacing = .14f
        })
        return col
    }

    // ── Section label ─────────────────────────────────────────────────
    private fun sectionLabel(text: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Accent bar
        row.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(13)).also { it.rightMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(ACCENT); cornerRadius = dp(2).toFloat()
            }
        })
        row.addView(TextView(this).apply {
            this.text = text
            textSize = 9f
            setTextColor(MUTED)
            letterSpacing = .22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        return row
    }

    private fun spacer(h: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, h)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Deprecated("Compatibility callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == this.requestCode && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, ScannerService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("projectionData", data)
            }
            startForegroundService(svc)
            info.typeText("▶ Scanner aktif. Buka CloudSuite, tekan bubble ◈, lalu pilih AUTO atau MANUAL.")
        }
    }
}
