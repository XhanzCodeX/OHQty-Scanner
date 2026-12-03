package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.os.Handler
import android.os.Looper
import kotlin.random.Random

class MatrixRainView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val charSize = 13f * density

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 190, 75)
        textSize = charSize
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = charSize * 1.1f
        typeface = android.graphics.Typeface.MONOSPACE
        setShadowLayer(charSize * 0.8f, 0f, 0f, Color.rgb(57, 255, 136))
    }
    private val fadePaint = Paint().apply {
        color = Color.rgb(5, 12, 9)
        alpha = 55 // lebih tinggi = trail lebih pendek = lebih ringan
    }

    fun setColor(color: Int) { trailPaint.color = color }

    private val handler = Handler(Looper.getMainLooper())
    private var drops = FloatArray(0)
    private var speeds = FloatArray(0)
    private var columns = 0
    // Karakter lebih sedikit = lebih ringan di CPU
    private val glyphs = "01アイウエオカキクケコ<>[]{}|#@"

    // Scanline
    private var scanlineY = 0f
    private val scanlinePaint = Paint().apply {
        color = Color.rgb(57, 255, 136)
        alpha = 18
        strokeWidth = 2f * density
    }

    private val tick = object : Runnable {
        override fun run() {
            if (isShown) {
                scanlineY += 2.5f * density
                if (scanlineY > height) scanlineY = 0f
                invalidate()
            }
            handler.postDelayed(this, 65L) // 65ms = ~15fps, ringan
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val step = (charSize * 1.5f).toInt().coerceAtLeast(14)
        columns = (w / step).coerceAtLeast(1)
        drops = FloatArray(columns) { Random.nextInt(-h, 0).toFloat() }
        speeds = FloatArray(columns) { Random.nextFloat() * 1.4f + 0.5f }
        scanlineY = 0f
    }

    override fun onDraw(canvas: Canvas) {
        // Fade background for trail effect
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadePaint)

        val step = (charSize * 1.5f).toInt().coerceAtLeast(14)

        for (i in 0 until columns) {
            val x = i * step.toFloat()
            val y = drops[i]

            // Head char — bright white with glow
            if (y >= 0 && y < height) {
                canvas.drawText(
                    glyphs[Random.nextInt(glyphs.length)].toString(),
                    x, y, headPaint
                )
            }

            // Trail chars above head
            for (t in 1..8) {
                val ty = y - t * step
                if (ty < 0 || ty > height) continue
                trailPaint.alpha = ((115 - t * 13).coerceIn(10, 115))
                canvas.drawText(
                    glyphs[Random.nextInt(glyphs.length)].toString(),
                    x, ty, trailPaint
                )
            }

            drops[i] += step * speeds[i]
            if (drops[i] > height + Random.nextInt(80, 400)) {
                drops[i] = Random.nextInt(-height / 2, 0).toFloat()
                speeds[i] = Random.nextFloat() * 1.4f + 0.5f
            }
        }

        // Scanline sweep
        canvas.drawLine(0f, scanlineY, width.toFloat(), scanlineY, scanlinePaint)
        // second faint scanline
        scanlinePaint.alpha = 9
        canvas.drawLine(0f, scanlineY + 4 * density, width.toFloat(), scanlineY + 4 * density, scanlinePaint)
        scanlinePaint.alpha = 18
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }
}
