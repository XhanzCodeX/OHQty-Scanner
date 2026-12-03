package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView
import android.os.Handler
import android.os.Looper
import kotlin.random.Random

class GlitchTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextView(context, attrs) {

    private val handler = Handler(Looper.getMainLooper())
    private var glitching = false
    private var glitchPhase = 0
    private val glitchChars = "!@#\$%^&*<>[]{}|/\\~`"
    private var originalText = ""
    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 30, 60) }
    private val cyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 220, 255) }
    private var chromaOffsetX = 0f

    // Pulse glow animation
    private var glowAlpha = 0f
    private var glowGrowing = true
    private val glowRunnable = object : Runnable {
        override fun run() {
            if (glowGrowing) {
                glowAlpha += 0.06f
                if (glowAlpha >= 1f) glowGrowing = false
            } else {
                glowAlpha -= 0.04f
                if (glowAlpha <= 0f) glowGrowing = true
            }
            invalidate()
            handler.postDelayed(this, 40L)
        }
    }

    private val glitch = object : Runnable {
        override fun run() {
            originalText = text.toString()
            glitching = true
            glitchPhase = 0
            runGlitchSequence()
            val nextDelay = Random.nextLong(600L, 1400L)
            handler.postDelayed(this, nextDelay)
        }
    }

    private fun runGlitchSequence() {
        if (glitchPhase >= 5) {
            // restore
            text = originalText
            translationX = 0f
            chromaOffsetX = 0f
            alpha = 1f
            glitching = false
            invalidate()
            return
        }
        val offset = Random.nextInt(-5, 6) * resources.displayMetrics.density
        translationX = offset
        chromaOffsetX = Random.nextInt(-4, 5).toFloat()
        alpha = if (Random.nextBoolean()) 0.7f else 1f

        // Corrupt random chars
        if (Random.nextBoolean() && originalText.isNotEmpty()) {
            val corrupted = originalText.toCharArray()
            val idx = Random.nextInt(corrupted.size)
            corrupted[idx] = glitchChars[Random.nextInt(glitchChars.length)]
            text = String(corrupted)
        }

        glitchPhase++
        invalidate()
        handler.postDelayed({ runGlitchSequence() }, Random.nextLong(40L, 90L))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        originalText = text.toString()
        handler.removeCallbacks(glitch)
        handler.postDelayed(glitch, 1200L)
        handler.post(glowRunnable)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(glitch)
        handler.removeCallbacks(glowRunnable)
        super.onDetachedFromWindow()
    }
}
