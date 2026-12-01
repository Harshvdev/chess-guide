package com.chess.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.View

class BoardHighlightView(context: Context) : View(context) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
    }

    private val fromRectF = RectF()
    private val toRectF = RectF()
    private var hasHighlight = false
    private var alphaRatio = 1f

    val isShowing: Boolean
        get() = hasHighlight && visibility == VISIBLE

    private var dismissAnimator: ValueAnimator? = null

    var onDismissListener: (() -> Unit)? = null

    init {
        setBackgroundColor(0) // Transparent
    }

    fun showHighlight(
        fromBounds: Rect,
        toBounds: Rect,
        isBestMove: Boolean
    ) {
        dismissAnimator?.cancel()
        dismissAnimator = null
        alphaRatio = 1f

        if (isBestMove) {
            // Bright vibrant green outline for best move / hint
            strokePaint.color = 0xFF00E676.toInt()
        } else {
            // Bright vibrant gold outline for recommended alternative
            strokePaint.color = 0xFFFFC107.toInt()
        }

        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val vx = loc[0]
        val vy = loc[1]

        Log.i("BoardHighlightView", "showOutline: viewLoc=($vx, $vy), from=$fromBounds, to=$toBounds, isBest=$isBestMove")

        fromRectF.set(
            (fromBounds.left - vx).toFloat(),
            (fromBounds.top - vy).toFloat(),
            (fromBounds.right - vx).toFloat(),
            (fromBounds.bottom - vy).toFloat()
        )
        toRectF.set(
            (toBounds.left - vx).toFloat(),
            (toBounds.top - vy).toFloat(),
            (toBounds.right - vx).toFloat(),
            (toBounds.bottom - vy).toFloat()
        )

        hasHighlight = true
        visibility = VISIBLE
        invalidate()
    }

    fun dismissImmediate() {
        hasHighlight = false
        dismissAnimator?.cancel()
        dismissAnimator = null
        visibility = GONE
        alphaRatio = 1f
        fromRectF.setEmpty()
        toRectF.setEmpty()
    }

    fun dismiss() {
        if (!hasHighlight && visibility != VISIBLE) return

        hasHighlight = false
        dismissAnimator?.cancel()
        dismissAnimator = ValueAnimator.ofFloat(alphaRatio, 0f).apply {
            duration = 150
            addUpdateListener { anim ->
                alphaRatio = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    visibility = GONE
                    alphaRatio = 1f
                    fromRectF.setEmpty()
                    toRectF.setEmpty()
                    onDismissListener?.invoke()
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasHighlight || alphaRatio <= 0f) return

        val originalStrokeAlpha = (strokePaint.color ushr 24)
        strokePaint.alpha = (originalStrokeAlpha * alphaRatio).toInt()

        val cornerRadius = 18f

        if (!fromRectF.isEmpty) {
            canvas.drawRoundRect(fromRectF, cornerRadius, cornerRadius, strokePaint)
        }

        if (!toRectF.isEmpty) {
            canvas.drawRoundRect(toRectF, cornerRadius, cornerRadius, strokePaint)
        }
    }
}
