package com.chess.overlay.review

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

class EvalBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F2EF.toInt() }
    private val blackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D3B38.toInt() }
    private val midLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55888888
        strokeWidth = 1f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8.5f, resources.displayMetrics)
    }

    private val clipPath = Path()
    private val rectF = RectF()

    private var displayedWhiteFraction = 0.5f
    private var flipped = false
    private var labelText = "0.0"
    private var animator: ValueAnimator? = null

    fun setEval(
        cpWhite: Int?,
        mateWhite: Int?,
        flipped: Boolean,
        resultHint: String? = null,
        animate: Boolean = true
    ) {
        this.flipped = flipped
        val targetFraction = EvalFormatter.whiteWinFraction(cpWhite, mateWhite)
        labelText = EvalFormatter.formatBarLabel(cpWhite, mateWhite, resultHint)
        contentDescription = "Evaluation ${EvalFormatter.formatSigned(cpWhite, mateWhite)}"

        animator?.cancel()
        if (!animate || abs(displayedWhiteFraction - targetFraction) < 0.002f) {
            displayedWhiteFraction = targetFraction
            invalidate()
            return
        }

        animator = ValueAnimator.ofFloat(displayedWhiteFraction, targetFraction).apply {
            duration = 220L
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

        val r = 2f * density
        rectF.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rectF, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(rectF, blackPaint)

        val whiteHeight = h * displayedWhiteFraction
        if (flipped) {
            canvas.drawRect(0f, 0f, w, whiteHeight, whitePaint)
        } else {
            canvas.drawRect(0f, h - whiteHeight, w, h, whitePaint)
        }

        canvas.drawLine(0f, h / 2f, w, h / 2f, midLinePaint)

        val whiteWinning = displayedWhiteFraction >= 0.5f
        val drawAtBottom = if (flipped) !whiteWinning else whiteWinning
        val pad = 4f * density
        val fm = textPaint.fontMetrics
        val y = if (drawAtBottom) h - pad - fm.descent else pad - fm.ascent
        textPaint.color = if (whiteWinning) 0xFF1A1A1A.toInt() else 0xFFF2F2EF.toInt()
        canvas.drawText(labelText, w / 2f, y, textPaint)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
