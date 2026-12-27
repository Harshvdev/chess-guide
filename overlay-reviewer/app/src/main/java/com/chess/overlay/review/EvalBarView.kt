package com.chess.overlay.review

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.exp

class EvalBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFECEAD8.toInt() }
    private val blackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF232B30.toInt() }
    private val midLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5588999E
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private var displayedWhiteFraction = 0.5f
    private var flipped = false
    private var labelText = "0.0"
    private var animator: ValueAnimator? = null

    fun setEval(cpWhite: Int?, mateWhite: Int?, flipped: Boolean, resultHint: String? = null) {
        this.flipped = flipped
        val targetFraction: Float = when {
            mateWhite == 0 -> if ((cpWhite ?: 0) >= 0) 1f else 0f
            mateWhite != null -> if (mateWhite > 0) 0.96f else 0.04f
            cpWhite != null -> {
                val clamped = cpWhite.coerceIn(-1200, 1200)
                (1.0 / (1.0 + exp(-0.0038 * clamped))).toFloat().coerceIn(0.04f, 0.96f)
            }
            else -> 0.5f
        }

        labelText = when {
            mateWhite == 0 && resultHint != null -> resultHint
            mateWhite == 0 -> if ((cpWhite ?: 0) >= 0) "1-0" else "0-1"
            mateWhite != null -> "M${abs(mateWhite)}"
            cpWhite != null -> {
                val pawns = cpWhite / 100.0
                if (abs(pawns) >= 10) "%.0f".format(abs(pawns)) else "%.1f".format(abs(pawns))
            }
            else -> "0.0"
        }

        animator?.cancel()
        animator = ValueAnimator.ofFloat(displayedWhiteFraction, targetFraction).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                displayedWhiteFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, blackPaint)

        val whiteHeight = h * displayedWhiteFraction
        if (flipped) {
            // White at top when board is flipped
            canvas.drawRect(0f, 0f, w, whiteHeight, whitePaint)
        } else {
            // White at bottom (default)
            canvas.drawRect(0f, h - whiteHeight, w, h, whitePaint)
        }

        // Subtle halfway tick
        canvas.drawLine(0f, h / 2f, w, h / 2f, midLinePaint)

        // Draw eval text on the winning side's end
        textPaint.textSize = (w * 0.34f).coerceIn(10f, 28f)
        val whiteWinning = displayedWhiteFraction >= 0.5f
        val drawAtBottom = if (flipped) !whiteWinning else whiteWinning
        val y = if (drawAtBottom) h - 10f else textPaint.textSize + 8f
        textPaint.color = if (whiteWinning) 0xFF232B30.toInt() else 0xFFECEAD8.toInt()
        canvas.drawText(labelText, w / 2f, y, textPaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
