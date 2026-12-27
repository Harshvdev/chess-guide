package com.chess.overlay.review

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

class EvalGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF21201D.toInt() }
    private val whiteAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFEAE8E0.toInt()
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF81B64C.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66807E7A
        strokeWidth = dp(1f)
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF81B64C.toInt()
        strokeWidth = dp(2f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF21201D.toInt()
        strokeWidth = dp(1f)
    }
    private val tooltipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEE1A1917.toInt()
        style = Paint.Style.FILL
    }
    private val tooltipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
    }

    private var fractions: List<Float> = emptyList()
    private var movesRef: List<AnalyzedMove> = emptyList()
    private var currentPly: Int = 0
    private var isScrubbing = false
    private val clipPath = Path()
    private val rectF = RectF()
    private val areaPath = Path()
    private val linePath = Path()

    var onPlySelected: ((Int) -> Unit)? = null
    var onPlyCommitted: ((Int) -> Unit)? = null

    fun setMoves(moves: List<AnalyzedMove>, currentPly: Int) {
        this.movesRef = moves
        val list = ArrayList<Float>(moves.size + 1)
        list.add(0.5f)
        for (m in moves) {
            list.add(EvalFormatter.whiteWinFraction(m.evalAfterCp, m.mateAfter))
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
                isScrubbing = true
                val ratio = (event.x / width.toFloat()).coerceIn(0f, 1f)
                val ply = (ratio * (fractions.size - 1)).roundToInt()
                if (ply != currentPly) {
                    currentPly = ply
                    onPlySelected?.invoke(ply)
                }
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_UP -> {
                isScrubbing = false
                invalidate()
                onPlyCommitted?.invoke(currentPly)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val corner = dp(10f)
        rectF.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rectF, corner, corner, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(rectF, bgPaint)
        val midY = h / 2f

        if (fractions.size <= 1) {
            canvas.drawLine(0f, midY, w, midY, midPaint)
            canvas.restore()
            return
        }

        val stepX = w / (fractions.size - 1).toFloat()
        areaPath.reset()
        areaPath.moveTo(0f, h)
        linePath.reset()
        for (i in fractions.indices) {
            val x = i * stepX
            val y = h * (1f - fractions[i])
            areaPath.lineTo(x, y)
            if (i == 0) linePath.moveTo(x, y) else linePath.lineTo(x, y)
        }
        areaPath.lineTo(w, h)
        areaPath.close()

        canvas.drawPath(areaPath, whiteAreaPaint)
        canvas.drawPath(linePath, linePaint)
        canvas.drawLine(0f, midY, w, midY, midPaint)

        // Draw subtle dots for key moments (Brilliant, Great, Mistake, Miss, Blunder)
        for (m in movesRef) {
            val showDot = when (m.classification) {
                MoveClassification.BRILLIANT,
                MoveClassification.GREAT,
                MoveClassification.MISTAKE,
                MoveClassification.MISS,
                MoveClassification.BLUNDER -> true
                else -> false
            }
            if (!showDot) continue
            val idx = m.ply.coerceIn(0, fractions.size - 1)
            val dx = idx * stepX
            val dy = h * (1f - fractions[idx])
            dotPaint.color = m.classification.badgeColor
            val r = dp(3.2f)
            canvas.drawCircle(dx, dy, r, dotPaint)
            canvas.drawCircle(dx, dy, r, dotStrokePaint)
        }

        // Current ply cursor
        val cx = currentPly * stepX
        val cy = h * (1f - fractions[currentPly])
        canvas.drawLine(cx, 0f, cx, h, cursorPaint)
        dotPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(cx, cy, dp(5f), dotPaint)
        dotPaint.color = 0xFF81B64C.toInt()
        canvas.drawCircle(cx, cy, dp(3f), dotPaint)

        // Eval tooltip when scrubbing
        if (isScrubbing) {
            val label = if (currentPly == 0) {
                "Start · 0.00"
            } else {
                val mv = movesRef.getOrNull(currentPly - 1)
                if (mv != null) {
                    val pfx = "${mv.moveNumber}${if (mv.isWhite) "." else "…"}"
                    "$pfx ${mv.san} · ${EvalFormatter.formatSigned(mv.evalAfterCp, mv.mateAfter)}"
                } else "0.00"
            }
            val tw = tooltipTextPaint.measureText(label) + dp(14f)
            val th = dp(20f)
            val tx = (cx - tw / 2f).coerceIn(dp(4f), w - tw - dp(4f))
            val ty = dp(4f)
            rectF.set(tx, ty, tx + tw, ty + th)
            canvas.drawRoundRect(rectF, dp(6f), dp(6f), tooltipBgPaint)
            val fm = tooltipTextPaint.fontMetrics
            val baseline = rectF.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, rectF.centerX(), baseline, tooltipTextPaint)
        }

        canvas.restore()
    }
}
