package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.os.Handler
import android.os.Looper
import kotlin.random.Random

class MatrixRainView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val charSize = 12f * density

    private var accentColor = Color.rgb(0, 232, 122)

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 180, 90)
        textSize = charSize
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 232, 122)
        textSize = charSize * 1.05f
        typeface = android.graphics.Typeface.MONOSPACE
        setShadowLayer(charSize * 0.6f, 0f, 0f, Color.argb(100, 0, 232, 122))
    }
    private val fadePaint = Paint().apply {
        color = Color.rgb(5, 12, 8)
        alpha = 60
    }

    fun setColor(color: Int) {
        accentColor = color
        trailPaint.color = Color.argb(180,
            (Color.red(color) * 0.7f).toInt(),
            (Color.green(color) * 0.7f).toInt(),
            (Color.blue(color) * 0.7f).toInt())
        headPaint.color = color
        headPaint.setShadowLayer(charSize * 0.6f, 0f, 0f, Color.argb(80, Color.red(color), Color.green(color), Color.blue(color)))
        fadePaint.color = Color.rgb(5, 12, 8)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var drops = FloatArray(0)
    private var speeds = FloatArray(0)
    private var columns = 0
    private val glyphs = "01アイウエオカキクケコ<>|#@{}"

    private val tick = object : Runnable {
        override fun run() {
            if (isShown) invalidate()
            handler.postDelayed(this, 70L)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val step = (charSize * 1.6f).toInt().coerceAtLeast(14)
        columns = (w / step).coerceAtLeast(1)
        drops  = FloatArray(columns) { Random.nextInt(-h, 0).toFloat() }
        speeds = FloatArray(columns) { Random.nextFloat() * 1.2f + 0.4f }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadePaint)
        val step = (charSize * 1.6f).toInt().coerceAtLeast(14)
        for (i in 0 until columns) {
            val x = i * step.toFloat(); val y = drops[i]
            if (y >= 0 && y < height)
                canvas.drawText(glyphs[Random.nextInt(glyphs.length)].toString(), x, y, headPaint)
            for (t in 1..7) {
                val ty = y - t * step
                if (ty < 0 || ty > height) continue
                trailPaint.alpha = ((100 - t * 13).coerceIn(8, 100))
                canvas.drawText(glyphs[Random.nextInt(glyphs.length)].toString(), x, ty, trailPaint)
            }
            drops[i] += step * speeds[i]
            if (drops[i] > height + Random.nextInt(60, 300)) {
                drops[i] = Random.nextInt(-height / 2, 0).toFloat()
                speeds[i] = Random.nextFloat() * 1.2f + 0.4f
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); handler.post(tick) }
    override fun onDetachedFromWindow() { handler.removeCallbacks(tick); super.onDetachedFromWindow() }
}
