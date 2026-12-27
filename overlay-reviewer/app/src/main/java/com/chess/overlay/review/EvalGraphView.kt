package com.chess.overlay.review

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.exp
import kotlin.math.roundToInt

class EvalGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2026.toInt() }
    private val whiteAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD9E2D2.toInt()
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7FA650.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeJoin = Paint.Join.ROUND
    }
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x6688999E
        strokeWidth = 1.5f
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF48B85C.toInt()
        strokeWidth = 3.5f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var fractions: List<Float> = emptyList() // index 0 = startpos (0.5f), 1..N = after move i
    private var currentPly: Int = 0
    var onPlySelected: ((Int) -> Unit)? = null

    fun setMoves(moves: List<AnalyzedMove>, currentPly: Int) {
        val list = ArrayList<Float>(moves.size + 1)
        list.add(0.5f)
        for (m in moves) {
            val f = when {
                m.mateAfter == 0 -> if ((m.evalAfterCp ?: 0) >= 0) 1f else 0f
                m.mateAfter != null -> if (m.mateAfter > 0) 0.98f else 0.02f
                m.evalAfterCp != null -> (1.0 / (1.0 + exp(-0.004 * m.evalAfterCp.coerceIn(-1200, 1200)))).toFloat()
                else -> 0.5f
            }
            list.add(f.coerceIn(0f, 1f))
        }
        this.fractions = list
        this.currentPly = currentPly.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        invalidate()
    }

    fun setCurrentPly(ply: Int) {
        this.currentPly = ply.coerceIn(0, (fractions.size - 1).coerceAtLeast(0))
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (fractions.size <= 1) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val ratio = (event.x / width.toFloat()).coerceIn(0f, 1f)
                val ply = (ratio * (fractions.size - 1)).roundToInt()
                if (ply != currentPly) {
                    currentPly = ply
                    invalidate()
                    onPlySelected?.invoke(ply)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val midY = h / 2f

        if (fractions.size <= 1) {
            canvas.drawLine(0f, midY, w, midY, midPaint)
            return
        }

        val stepX = w / (fractions.size - 1).toFloat()
        val areaPath = Path().apply {
            moveTo(0f, h)
            for (i in fractions.indices) {
                val x = i * stepX
                val y = h * (1f - fractions[i])
                lineTo(x, y)
            }
            lineTo(w, h)
            close()
        }
        canvas.drawPath(areaPath, whiteAreaPaint)

        val linePath = Path().apply {
            for (i in fractions.indices) {
                val x = i * stepX
                val y = h * (1f - fractions[i])
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
        }
        canvas.drawPath(linePath, linePaint)

        canvas.drawLine(0f, midY, w, midY, midPaint)

        // Current move cursor
        val cx = currentPly * stepX
        val cy = h * (1f - fractions[currentPly])
        canvas.drawLine(cx, 0f, cx, h, cursorPaint)
        dotPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(cx, cy, 7f, dotPaint)
        dotPaint.color = 0xFF48B85C.toInt()
        canvas.drawCircle(cx, cy, 4.5f, dotPaint)
    }
}
