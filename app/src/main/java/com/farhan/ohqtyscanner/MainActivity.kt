package com.farhan.ohqtyscanner

import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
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
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private val requestCode = 901
    private lateinit var info: TypewriterTextView
    private val bg     = Color.rgb(3, 10, 6)
    private val green  = Color.rgb(57, 255, 136)
    private val greenDim = Color.rgb(0, 190, 80)
    private val muted  = Color.rgb(140, 185, 158)
    private val cardBg = Color.rgb(8, 22, 14)
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor   = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = 0

        // ── Root container ────────────────────────────────────────────
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }

        // Matrix Rain background (subtle, low alpha)
        val rain = MatrixRainView(this).apply { alpha = 0.38f }
        root.addView(rain, FrameLayout.LayoutParams(-1, -1))

        // Scanline overlay (semi-transparent gradient)
        val scanOverlay = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(60, 0, 0, 0), Color.TRANSPARENT, Color.argb(80, 0, 0, 0))
            )
        }
        root.addView(scanOverlay, FrameLayout.LayoutParams(-1, -1))

        // ── Scroll content ────────────────────────────────────────────
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(48), dp(20), dp(32))
        }

        // ── Logo & Title ──────────────────────────────────────────────
        val logoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        // Hexagon icon
        val hexIcon = TextView(this).apply {
            text = "⬡"
            textSize = 36f
            setTextColor(green)
            gravity = Gravity.CENTER
            setShadowLayer(dp(16).toFloat(), 0f, 0f, green)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        logoRow.addView(hexIcon)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val title = GlitchTextView(this).apply {
            text = "SCANER AI"
            textSize = 30f
            setTextColor(green)
            gravity = Gravity.START
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(14).toFloat(), 0f, 0f, green)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        titleCol.addView(title)
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"
            textSize = 10f
            setTextColor(muted)
            letterSpacing = .18f
            setPadding(dp(2), dp(2), 0, 0)
        })
        logoRow.addView(titleCol)
        layout.addView(logoRow)

        // Version badge
        layout.addView(versionBadge())

        // Divider
        layout.addView(divider())

        // ── Status card ───────────────────────────────────────────────
        val statusCard = buildCard("SYSTEM INITIALIZATION") {
            info = TypewriterTextView(this@MainActivity).apply {
                textSize = 13.5f
                setTextColor(muted)
                setPadding(0, dp(10), 0, dp(4))
                setLineSpacing(0f, 1.4f)
            }
            addView(info)
            info.typeText("Siapkan izin untuk mengaktifkan floating scanner.")
        }
        layout.addView(statusCard)

        // spacing
        layout.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(16)) })

        // ── Action buttons card ───────────────────────────────────────
        val actCard = buildCard("KONTROL") {
            addView(actionButton("01", "IZINKAN FLOATING WINDOW", "Diperlukan untuk tampil overlay") {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else info.typeText("✓ Izin floating window sudah aktif.")
            })
            addView(actionButton("02", "AKTIFKAN ACCESSIBILITY", "Scroll & baca konten layar") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(actionButton("03", "AKTIFKAN SCREEN CAPTURE", "Izinkan tangkap layar") {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    info.typeText("⚠ Aktifkan izin floating window terlebih dahulu.")
                } else {
                    val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    startActivityForResult(mgr.createScreenCaptureIntent(), requestCode)
                }
            })
        }
        layout.addView(actCard)

        layout.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(12)) })

        // Stop button (standalone, red-tinted)
        layout.addView(stopButton("■  MATIKAN FLOATING SCANNER") {
            stopService(Intent(this@MainActivity, ScannerService::class.java))
            info.typeText("■ Floating scanner dimatikan.")
        })

        layout.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(28)) })

        // ── Footer ────────────────────────────────────────────────────
        layout.addView(footerView())

        scroll.addView(layout)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Entrance animation
        layout.alpha = 0f
        layout.translationY = dp(32).toFloat()
        layout.animate().alpha(1f).translationY(0f)
            .setDuration(600).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    // ── Build a styled card ───────────────────────────────────────────
    private fun buildCard(headerText: String, body: LinearLayout.() -> Unit): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(18))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        // Header row
        val hRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        hRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(16)).also { it.rightMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(green)
                cornerRadius = dp(2).toFloat()
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            // Pulse the bar
            ValueAnimator.ofFloat(0.4f, 1f).apply {
                duration = 1200; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                addUpdateListener { alpha = it.animatedValue as Float }
                start()
            }
        })
        hRow.addView(TextView(this).apply {
            text = headerText
            textSize = 11f
            setTextColor(green)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = .14f
        })
        card.addView(hRow)
        card.body()

        // Animated border drawable
        val grad = GradientDrawable().apply {
            setColor(cardBg)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.argb(100, 57, 255, 136))
        }
        card.background = grad
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                val alpha = (60 + f * 180).toInt()
                grad.setStroke(dp(1), Color.argb(alpha, 57, 255, 136))
            }
            start()
        }
        return card
    }

    // ── Action button ─────────────────────────────────────────────────
    private fun actionButton(num: String, label: String, sub: String, action: () -> Unit): LinearLayout {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            layoutParams = lp
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = GradientDrawable().apply {
                setColor(Color.rgb(10, 28, 18))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(60, 57, 255, 136))
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            isClickable = true
            isFocusable = true
        }
        // Number badge
        btn.addView(TextView(this).apply {
            text = num
            textSize = 11f
            setTextColor(Color.argb(200, 57, 255, 136))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        })
        // Labels
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(TextView(this).apply {
            text = label; textSize = 13f; setTextColor(green)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = sub; textSize = 10f; setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        })
        btn.addView(col)
        // Arrow
        btn.addView(TextView(this).apply {
            text = "›"; textSize = 20f; setTextColor(Color.argb(140, 57, 255, 136))
            gravity = Gravity.CENTER_VERTICAL
        })

        btn.setOnClickListener { action() }
        btn.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        return btn
    }

    // ── Stop button ───────────────────────────────────────────────────
    private fun stopButton(label: String, action: () -> Unit): LinearLayout {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, dp(50))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 8, 8))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(100, 220, 60, 60))
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            isClickable = true; isFocusable = true
        }
        btn.addView(TextView(this).apply {
            text = label; textSize = 12.5f
            setTextColor(Color.rgb(255, 90, 90))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        btn.setOnClickListener { action() }
        btn.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        return btn
    }

    // ── Version badge ─────────────────────────────────────────────────
    private fun versionBadge(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        }
        row.addView(TextView(this).apply {
            text = "V3.5  •  MATRIX EDITION"
            textSize = 10f
            setTextColor(Color.argb(180, 57, 255, 136))
            letterSpacing = .20f
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(40, 57, 255, 136))
                cornerRadius = dp(20).toFloat()
                setStroke(1, Color.argb(80, 57, 255, 136))
            }
        })
        return row
    }

    // ── Divider ───────────────────────────────────────────────────────
    private fun divider(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, 1).also {
            it.topMargin = dp(2); it.bottomMargin = dp(18)
        }
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.TRANSPARENT, Color.argb(100, 57, 255, 136), Color.TRANSPARENT)
        )
    }

    // ── Footer ────────────────────────────────────────────────────────
    private fun footerView(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), 1).also {
                it.gravity = Gravity.CENTER_HORIZONTAL; it.bottomMargin = dp(12)
            }
            background = GradientDrawable().apply { setColor(Color.argb(80, 57, 255, 136)) }
        })
        col.addView(TextView(this).apply {
            text = "DEVELOPER"
            textSize = 10f; setTextColor(muted); gravity = Gravity.CENTER; letterSpacing = .18f
        })
        col.addView(TextView(this).apply {
            text = "FARHAN KAUTSAR"
            textSize = 15f; setTextColor(green); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(dp(8).toFloat(), 0f, 0f, greenDim)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, dp(4), 0, dp(8))
        })
        col.addView(TextView(this).apply {
            text = "◈  PRIVATE TOOL  •  SCANER AI"
            textSize = 9f; setTextColor(Color.argb(100, 140, 185, 158)); gravity = Gravity.CENTER; letterSpacing = .12f
        })
        return col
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
            info.typeText("▶ Scanner aktif. Buka CloudSuite, tekan logo ◈, lalu pilih AUTO atau MANUAL.")
        }
    }
}
