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

    // Design tokens
    private val BG       = Color.rgb(5,  12,  8)
    private val BG2      = Color.rgb(10, 22, 14)
    private val BG3      = Color.rgb(15, 32, 20)
    private val CARD     = Color.rgb(12, 26, 18)
    private val ACCENT   = Color.rgb(0,  232, 122)
    private val ACCENT2  = Color.rgb(0,  180,  90)
    private val MUTED    = Color.argb(140, 0, 232, 122)
    private val TEXT     = Color.rgb(212, 245, 226)
    private val TEXT2    = Color.argb(140, 212, 245, 226)
    private val RED      = Color.rgb(255, 69, 89)
    private val RED_BG   = Color.argb(26, 255, 69, 89)
    private val BORDER   = Color.argb(38, 0, 232, 122)
    private val BORDER2  = Color.argb(20, 0, 232, 122)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor   = BG
        window.navigationBarColor = BG
        window.decorView.systemUiVisibility = 0

        val root = FrameLayout(this).apply { setBackgroundColor(BG) }

        // Grid overlay background effect
        val rain = MatrixRainView(this).apply { alpha = 0.18f }
        root.addView(rain, FrameLayout.LayoutParams(-1, -1))

        // Scroll content
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(52), dp(20), dp(40))
        }

        // ── Hero ─────────────────────────────────────────────────────
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        // Hex icon box
        val hexBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = GradientDrawable().apply {
                setColor(Color.argb(30, 0, 232, 122))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), BORDER)
            }
        }
        val hexTv = TextView(this).apply {
            text = "⬡"; textSize = 22f
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
        }
        hexBox.addView(hexTv, FrameLayout.LayoutParams(-1, -1))
        heroRow.addView(hexBox)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titleCol.addView(GlitchTextView(this).apply {
            text = "SCANER AI"; textSize = 26f
            setTextColor(ACCENT)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(10).toFloat(), 0f, 0f, Color.argb(80, 0, 232, 122))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        })
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"; textSize = 10f
            setTextColor(TEXT2); letterSpacing = .18f
            setPadding(dp(2), dp(3), 0, 0)
        })
        heroRow.addView(titleCol)
        layout.addView(heroRow)

        // Version pill
        layout.addView(versionPill())
        layout.addView(spacer(dp(4)))

        // ── Status card ───────────────────────────────────────────────
        layout.addView(sectionLabel("SYSTEM STATUS"))
        val statusCard = buildCard(statusStyle = true) {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, 0)
            }
            // Pulsing dot
            val dot = View(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).also {
                    it.rightMargin = dp(12)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ACCENT)
                }
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1800; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    val f = it.animatedValue as Float
                    dot.alpha = 0.5f + 0.5f * f
                    dot.scaleX = 0.8f + 0.2f * f; dot.scaleY = dot.scaleX
                }
                start()
            }
            row.addView(dot)
            info = TypewriterTextView(this@MainActivity).apply {
                textSize = 12f; setTextColor(TEXT2)
                setLineSpacing(0f, 1.5f)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            info.typeText("Siapkan izin untuk mengaktifkan floating scanner.")
            row.addView(info)
            addView(row)
        }
        layout.addView(statusCard)
        layout.addView(spacer(dp(16)))

        // ── Permissions card ──────────────────────────────────────────
        layout.addView(sectionLabel("IZIN DIPERLUKAN"))
        val permCard = buildCard(statusStyle = false) {
            addView(permButton("01", "FLOATING WINDOW", "Diperlukan untuk tampil overlay") {
                if (!Settings.canDrawOverlays(this@MainActivity))
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                else info.typeText("✓ Izin floating window sudah aktif.")
            })
            addView(permButton("02", "ACCESSIBILITY", "Scroll & baca konten layar") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(permButton("03", "SCREEN CAPTURE", "Izinkan tangkap layar") {
                if (!Settings.canDrawOverlays(this@MainActivity))
                    info.typeText("⚠ Aktifkan floating window terlebih dahulu.")
                else {
                    val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    startActivityForResult(mgr.createScreenCaptureIntent(), requestCode)
                }
            })
        }
        layout.addView(permCard)
        layout.addView(spacer(dp(12)))

        // ── Stop button ───────────────────────────────────────────────
        layout.addView(stopButton())
        layout.addView(spacer(dp(28)))

        // ── Footer ────────────────────────────────────────────────────
        layout.addView(footerView())

        scroll.addView(layout)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Entrance animation
        layout.alpha = 0f; layout.translationY = dp(24).toFloat()
        layout.animate().alpha(1f).translationY(0f)
            .setDuration(500).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    // ── Styled card ───────────────────────────────────────────────────
    private fun buildCard(statusStyle: Boolean, body: LinearLayout.() -> Unit): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }
        val bg = GradientDrawable().apply {
            if (statusStyle)
                colors = intArrayOf(Color.argb(20, 0, 232, 122), CARD)
            else
                setColor(CARD)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), BORDER2)
        }
        card.background = bg

        // Top accent line animation
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                bg.setStroke(dp(1), Color.argb((20 + (60 * f)).toInt(), 0, 232, 122))
            }
            start()
        }
        card.body()
        return card
    }

    // ── Permission button ─────────────────────────────────────────────
    private fun permButton(num: String, label: String, sub: String, action: () -> Unit): LinearLayout {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = GradientDrawable().apply {
                setColor(BG3); cornerRadius = dp(10).toFloat(); setStroke(dp(1), BORDER2)
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            isClickable = true; isFocusable = true
        }
        btn.addView(TextView(this).apply {
            text = num; textSize = 10f
            setTextColor(Color.argb(100, 0, 232, 122))
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        })
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(TextView(this).apply {
            text = label; textSize = 12f; setTextColor(ACCENT)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .04f
        })
        col.addView(TextView(this).apply {
            text = sub; textSize = 10f; setTextColor(TEXT2); setPadding(0, dp(2), 0, 0)
        })
        btn.addView(col)
        btn.addView(TextView(this).apply {
            text = "›"; textSize = 20f; setTextColor(Color.argb(80, 0, 232, 122))
            gravity = Gravity.CENTER_VERTICAL
        })
        btn.setOnClickListener { action() }
        btn.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(60).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        return btn
    }

    // ── Stop button ───────────────────────────────────────────────────
    private fun stopButton(): LinearLayout {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, dp(52))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(RED_BG); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.argb(60, 255, 69, 89))
            }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            isClickable = true; isFocusable = true
        }
        // Square stop icon
        val stopIcon = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).also { it.rightMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(RED); cornerRadius = dp(2).toFloat()
            }
        }
        btn.addView(stopIcon)
        btn.addView(TextView(this).apply {
            text = "MATIKAN SCANNER"; textSize = 12f
            setTextColor(RED)
            typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            letterSpacing = .08f
            gravity = Gravity.CENTER
        })
        btn.setOnClickListener {
            stopService(Intent(this, ScannerService::class.java))
            info.typeText("■ Floating scanner dimatikan.")
        }
        btn.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(60).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        return btn
    }

    // ── Version pill ──────────────────────────────────────────────────
    private fun versionPill(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        }
        row.addView(TextView(this).apply {
            text = "V3.5 — MATRIX EDITION"; textSize = 9f
            setTextColor(MUTED); letterSpacing = .20f
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.argb(25, 0, 232, 122))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), BORDER)
            }
        })
        return row
    }

    // ── Section label ─────────────────────────────────────────────────
    private fun sectionLabel(text: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) }
        }
        row.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(12)).also { it.rightMargin = dp(8) }
            background = GradientDrawable().apply { setColor(ACCENT); cornerRadius = dp(2).toFloat() }
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        })
        row.addView(TextView(this).apply {
            this.text = text; textSize = 9f; setTextColor(MUTED)
            letterSpacing = .20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        return row
    }

    // ── Footer ────────────────────────────────────────────────────────
    private fun footerView(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        // Short divider
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(1)).also {
                it.gravity = Gravity.CENTER_HORIZONTAL; it.bottomMargin = dp(14)
            }
            background = GradientDrawable().apply { setColor(Color.argb(60, 0, 232, 122)) }
        })
        col.addView(TextView(this).apply {
            text = "DEVELOPER"; textSize = 9f
            setTextColor(TEXT2); gravity = Gravity.CENTER; letterSpacing = .20f
        })
        col.addView(TextView(this).apply {
            text = "FARHAN KAUTSAR"; textSize = 15f
            setTextColor(ACCENT); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(dp(8).toFloat(), 0f, 0f, Color.argb(60, 0, 232, 122))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setPadding(0, dp(5), 0, dp(8))
        })
        col.addView(TextView(this).apply {
            text = "◈  PRIVATE TOOL  ·  SCANER AI"; textSize = 9f
            setTextColor(Color.argb(70, 0, 232, 122)); gravity = Gravity.CENTER; letterSpacing = .12f
        })
        return col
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
