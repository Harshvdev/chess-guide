package com.chess.overlay.review

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ReviewBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // Warm sage-cream & slate-teal palette (familiar yet distinct from Chess.com)
    private val lightSquarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFECEAD8.toInt() }
    private val darkSquarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF5E8084.toInt() }
    private val lastMoveLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88E2D269.toInt() }
    private val lastMoveDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88D0C050.toInt() }

    private val coordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDC48B85C.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDC48B85C.toInt()
        style = Paint.Style.FILL
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xEEFFFFFF.toInt()
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private var board: Map<String, Char> = emptyMap()
    private var flipped: Boolean = false
    private var lastMoveFrom: String? = null
    private var lastMoveTo: String? = null
    private var bestMoveFrom: String? = null
    private var bestMoveTo: String? = null
    private var classification: MoveClassification? = null

    private val tempRect = RectF()

    fun setState(
        board: Map<String, Char>,
        flipped: Boolean,
        lastMoveFrom: String? = null,
        lastMoveTo: String? = null,
        bestMoveFrom: String? = null,
        bestMoveTo: String? = null,
        classification: MoveClassification? = null
    ) {
        this.board = board
        this.flipped = flipped
        this.lastMoveFrom = lastMoveFrom
        this.lastMoveTo = lastMoveTo
        this.bestMoveFrom = bestMoveFrom
        this.bestMoveTo = bestMoveTo
        this.classification = classification
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (h > 0 && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            minOf(w, h)
        } else {
            w
        }
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = width.coerceAtMost(height).toFloat()
        if (size <= 0f) return
        val sq = size / 8f

        coordPaint.textSize = sq * 0.21f

        // 1. Draw squares + last-move highlight + coordinates
        for (row in 0..7) {
            for (col in 0..7) {
                val fileIdx = if (flipped) 7 - col else col
                val rankIdx = if (flipped) row else 7 - row
                val isLight = (fileIdx + rankIdx) % 2 == 1
                val left = col * sq
                val top = row * sq

                canvas.drawRect(left, top, left + sq, top + sq, if (isLight) lightSquarePaint else darkSquarePaint)

                val sqName = "${'a' + fileIdx}${'1' + rankIdx}"
                if (sqName == lastMoveFrom || sqName == lastMoveTo) {
                    canvas.drawRect(
                        left,
                        top,
                        left + sq,
                        top + sq,
                        if (isLight) lastMoveLightPaint else lastMoveDarkPaint
                    )
                }

                // Rank label on left column
                if (col == 0) {
                    coordPaint.color = if (isLight) darkSquarePaint.color else lightSquarePaint.color
                    canvas.drawText(
                        "${'1' + rankIdx}",
                        left + sq * 0.08f,
                        top + sq * 0.25f,
                        coordPaint
                    )
                }
                // File label on bottom row
                if (row == 7) {
                    coordPaint.color = if (isLight) darkSquarePaint.color else lightSquarePaint.color
                    val fChar = "${'a' + fileIdx}"
                    val tw = coordPaint.measureText(fChar)
                    canvas.drawText(
                        fChar,
                        left + sq - tw - sq * 0.08f,
                        top + sq - sq * 0.09f,
                        coordPaint
                    )
                }
            }
        }

        // 2. Draw pieces
        for ((sqName, piece) in board) {
            if (sqName.length != 2) continue
            val rect = squareRect(sqName, sq)
            ReviewPieceRenderer.drawPiece(canvas, piece, rect)
        }

        // 3. Draw green best-move arrow
        val bf = bestMoveFrom
        val bt = bestMoveTo
        if (bf != null && bt != null && bf.length == 2 && bt.length == 2 && bf != bt) {
            drawArrow(canvas, bf, bt, sq)
        }

        // 4. Draw original rounded-square classification badge on destination square
        val cls = classification
        val dst = lastMoveTo
        if (cls != null && dst != null && dst.length == 2) {
            drawClassificationBadge(canvas, dst, cls, sq)
        }
    }

    private fun squareRect(sqName: String, sq: Float): RectF {
        val fileIdx = sqName[0] - 'a'
        val rankIdx = sqName[1] - '1'
        val col = if (flipped) 7 - fileIdx else fileIdx
        val row = if (flipped) rankIdx else 7 - rankIdx
        val left = col * sq
        val top = row * sq
        return RectF(left, top, left + sq, top + sq)
    }

    private fun drawArrow(canvas: Canvas, from: String, to: String, sq: Float) {
        val fr = squareRect(from, sq)
        val tr = squareRect(to, sq)
        val sx = fr.centerX()
        val sy = fr.centerY()
        val ex = tr.centerX()
        val ey = tr.centerY()

        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble()).toFloat()
        val headLen = sq * 0.36f
        val headHalfW = sq * 0.22f
        val shaftEndX = ex - cos(angle) * (headLen * 0.72f)
        val shaftEndY = ey - sin(angle) * (headLen * 0.72f)

        arrowPaint.strokeWidth = sq * 0.145f
        canvas.drawLine(sx, sy, shaftEndX, shaftEndY, arrowPaint)

        val head = Path().apply {
            moveTo(ex, ey)
            lineTo(
                ex - cos(angle) * headLen - sin(angle) * headHalfW,
                ey - sin(angle) * headLen + cos(angle) * headHalfW
            )
            lineTo(
                ex - cos(angle) * headLen + sin(angle) * headHalfW,
                ey - sin(angle) * headLen - cos(angle) * headHalfW
            )
            close()
        }
        canvas.drawPath(head, arrowHeadPaint)
    }

    private fun drawClassificationBadge(
        canvas: Canvas,
        sqName: String,
        cls: MoveClassification,
        sq: Float
    ) {
        val r = squareRect(sqName, sq)
        val badgeSize = sq * 0.44f
        val cx = (r.right - badgeSize * 0.18f).coerceAtMost(width - badgeSize * 0.56f)
        val cy = (r.top + badgeSize * 0.18f).coerceAtLeast(badgeSize * 0.56f)
        val half = badgeSize / 2f

        tempRect.set(cx - half, cy - half, cx + half, cy + half)
        val corner = badgeSize * 0.30f

        badgeBgPaint.color = cls.badgeColor
        badgeStrokePaint.strokeWidth = (sq * 0.032f).coerceAtLeast(1.5f)
        canvas.drawRoundRect(tempRect, corner, corner, badgeBgPaint)
        canvas.drawRoundRect(tempRect, corner, corner, badgeStrokePaint)

        badgeTextPaint.color = cls.textColor
        badgeTextPaint.textSize = if (cls.symbol.length >= 2) badgeSize * 0.50f else badgeSize * 0.58f
        val fm = badgeTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(cls.symbol, cx, baseline, badgeTextPaint)
    }
}
