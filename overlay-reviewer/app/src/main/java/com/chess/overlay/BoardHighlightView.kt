package com.chess.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD10151C.toInt()
        style = Paint.Style.FILL
    }

    private val labelBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * context.resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val fromRectF = RectF()
    private val toRectF = RectF()
    private val boardRectF = RectF()
    private val labelRectF = RectF()
    private var labelText: String? = null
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
        isBestMove: Boolean,
        isBookMove: Boolean = false,
        isOutOfBook: Boolean = false,
        label: String? = null,
        boardBounds: Rect? = null
    ) {
        dismissAnimator?.cancel()
        dismissAnimator = null
        alphaRatio = 1f

        val outlineColor = when {
            isBookMove -> 0xFF00B0FF.toInt()     // Cyan/blue for opening book moves
            isBestMove -> 0xFF00E676.toInt()     // Bright green for best move / hint
            else -> 0xFFFFC107.toInt()           // Amber/gold for alternative
        }
        strokePaint.color = outlineColor
        labelBorderPaint.color = if (isOutOfBook) 0xFFFFB300.toInt() else outlineColor
        labelText = label?.takeIf { it.isNotBlank() }

        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val vx = loc[0]
        val vy = loc[1]

        Log.i("BoardHighlightView", "showOutline: from=$fromBounds, to=$toBounds, isBest=$isBestMove, isBook=$isBookMove, label=$labelText")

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
        if (boardBounds != null) {
            boardRectF.set(
                (boardBounds.left - vx).toFloat(),
                (boardBounds.top - vy).toFloat(),
                (boardBounds.right - vx).toFloat(),
                (boardBounds.bottom - vy).toFloat()
            )
        } else {
            boardRectF.setEmpty()
        }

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
        boardRectF.setEmpty()
        labelText = null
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
                    boardRectF.setEmpty()
                    labelText = null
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

        val txt = labelText
        if (!txt.isNullOrEmpty() && !boardRectF.isEmpty) {
            val density = resources.displayMetrics.density
            val padH = 14f * density
            val padV = 7f * density
            val textW = labelTextPaint.measureText(txt)
            val fm = labelTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val pillW = (textW + padH * 2f).coerceAtMost(boardRectF.width())
            val pillH = textH + padV * 2f
            val cx = boardRectF.centerX()

            // Place pill just above the board, or below if too close to the top of screen
            val margin = 10f * density
            val topY = if (boardRectF.top - pillH - margin >= 24f * density) {
                boardRectF.top - pillH - margin
            } else {
                boardRectF.bottom + margin
            }

            labelRectF.set(cx - pillW / 2f, topY, cx + pillW / 2f, topY + pillH)
            labelBgPaint.alpha = (0xDD * alphaRatio).toInt()
            labelBorderPaint.alpha = (0xFF * alphaRatio).toInt()
            labelTextPaint.alpha = (0xFF * alphaRatio).toInt()

            val pillRadius = pillH / 2f
            canvas.drawRoundRect(labelRectF, pillRadius, pillRadius, labelBgPaint)
            canvas.drawRoundRect(labelRectF, pillRadius, pillRadius, labelBorderPaint)

            val baseline = labelRectF.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(txt, cx, baseline, labelTextPaint)
        }
    }
}
