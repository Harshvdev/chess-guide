package com.chess.overlay.review

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import com.chess.overlay.R
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ReviewBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // Classic green & cream board palette
    private val lightSquarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEEED2.toInt() }
    private val darkSquarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF769656.toInt() }
    private val lastMoveLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99F6F669.toInt() }
    private val lastMoveDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99BACB2B.toInt() }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8833A1FD.toInt() }
    private val targetDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.FILL
    }
    private val targetRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.STROKE
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val coordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD848B85C.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD848B85C.toInt()
        style = Paint.Style.FILL
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x55000000
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xF0FFFFFF.toInt()
    }

    private val pieceDrawables = HashMap<Char, Drawable?>()
    private val clsDrawables = HashMap<MoveClassification, Drawable?>()

    private var board: Map<String, Char> = emptyMap()
    private var flipped: Boolean = false
    private var lastMoveFrom: String? = null
    private var lastMoveTo: String? = null
    private var bestMoveFrom: String? = null
    private var bestMoveTo: String? = null
    private var classification: MoveClassification? = null
    private var checkSquare: String? = null
    private var selectedSquare: String? = null
    private var legalTargets: Set<String> = emptySet()
    private var interactiveEnabled: Boolean = false

    // Cached check gradient state to avoid per-frame allocation
    private var cachedCheckSq: String? = null
    private var cachedCheckSize: Float = -1f
    private var cachedCheckShader: RadialGradient? = null

    // Piece slide animation state
    private var animPiece: Char? = null
    private var animFrom: String? = null
    private var animTo: String? = null
    private var animProgress: Float = 1f
    private var moveAnimator: ValueAnimator? = null

    private val tempRect = RectF()
    private val arrowPath = Path()
    private val headPath = Path()

    var onSquareTapped: ((String) -> Unit)? = null

    private fun getPieceDrawable(piece: Char): Drawable? {
        return pieceDrawables.getOrPut(piece) {
            val resId = when (piece) {
                'P' -> R.drawable.ic_piece_wp
                'N' -> R.drawable.ic_piece_wn
                'B' -> R.drawable.ic_piece_wb
                'R' -> R.drawable.ic_piece_wr
                'Q' -> R.drawable.ic_piece_wq
                'K' -> R.drawable.ic_piece_wk
                'p' -> R.drawable.ic_piece_bp
                'n' -> R.drawable.ic_piece_bn
                'b' -> R.drawable.ic_piece_bb
                'r' -> R.drawable.ic_piece_br
                'q' -> R.drawable.ic_piece_bq
                'k' -> R.drawable.ic_piece_bk
                else -> 0
            }
            if (resId != 0) ContextCompat.getDrawable(context, resId)?.mutate() else null
        }
    }

    private fun getClsDrawable(cls: MoveClassification): Drawable? {
        return clsDrawables.getOrPut(cls) {
            ContextCompat.getDrawable(context, cls.iconRes)?.mutate()
        }
    }

    fun setState(
        board: Map<String, Char>,
        flipped: Boolean,
        lastMoveFrom: String? = null,
        lastMoveTo: String? = null,
        bestMoveFrom: String? = null,
        bestMoveTo: String? = null,
        classification: MoveClassification? = null,
        checkSquare: String? = null,
        selectedSquare: String? = null,
        legalTargets: Set<String> = emptySet(),
        interactiveEnabled: Boolean = false,
        animateMove: Boolean = false,
        animateDurationMs: Long = 160L
    ) {
        this.board = board
        this.flipped = flipped
        this.lastMoveFrom = lastMoveFrom
        this.lastMoveTo = lastMoveTo
        this.bestMoveFrom = bestMoveFrom
        this.bestMoveTo = bestMoveTo
        this.classification = classification
        this.checkSquare = checkSquare
        this.selectedSquare = selectedSquare
        this.legalTargets = legalTargets
        this.interactiveEnabled = interactiveEnabled

        moveAnimator?.cancel()
        val movedPiece = lastMoveTo?.let { board[it] }
        if (animateMove && movedPiece != null && lastMoveFrom != null && lastMoveFrom != lastMoveTo) {
            animPiece = movedPiece
            animFrom = lastMoveFrom
            animTo = lastMoveTo
            animProgress = 0f
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = animateDurationMs.coerceIn(60L, 400L)
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    animProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            animPiece = null
            animFrom = null
            animTo = null
            animProgress = 1f
            invalidate()
        }
    }

    /**
     * Updates classification badge and best-move arrow in place without re-animating the piece.
     */
    fun updateLiveEvaluationOverlay(
        classification: MoveClassification?,
        bestMoveFrom: String?,
        bestMoveTo: String?
    ) {
        this.classification = classification
        this.bestMoveFrom = bestMoveFrom
        this.bestMoveTo = bestMoveTo
        invalidate()
    }

    fun setInteractiveSelection(selected: String?, targets: Set<String>) {
        this.selectedSquare = selected
        this.legalTargets = targets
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactiveEnabled) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val size = width.coerceAtMost(height).toFloat()
            if (size <= 0f) return false
            val sq = size / 8f
            val col = (event.x / sq).toInt().coerceIn(0, 7)
            val row = (event.y / sq).toInt().coerceIn(0, 7)
            val fileIdx = if (flipped) 7 - col else col
            val rankIdx = if (flipped) row else 7 - row
            val sqName = "${'a' + fileIdx}${'1' + rankIdx}"
            onSquareTapped?.invoke(sqName)
            performClick()
            return true
        }
        return event.actionMasked == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = width.coerceAtMost(height).toFloat()
        if (size <= 0f) return
        val sq = size / 8f
        coordPaint.textSize = sq * 0.20f

        // 1. Squares, highlights, check glow, coordinates
        for (row in 0..7) {
            for (col in 0..7) {
                val fileIdx = if (flipped) 7 - col else col
                val rankIdx = if (flipped) row else 7 - row
                val isLight = (fileIdx + rankIdx) % 2 == 1
                val left = col * sq
                val top = row * sq
                val sqName = "${'a' + fileIdx}${'1' + rankIdx}"

                canvas.drawRect(left, top, left + sq, top + sq, if (isLight) lightSquarePaint else darkSquarePaint)

                if (sqName == lastMoveFrom || sqName == lastMoveTo) {
                    val clsHighlight = classification?.highlightColor
                    if (clsHighlight != null) {
                        lastMoveLightPaint.color = clsHighlight
                        canvas.drawRect(left, top, left + sq, top + sq, lastMoveLightPaint)
                    } else {
                        lastMoveLightPaint.color = 0x99F6F669.toInt()
                        canvas.drawRect(left, top, left + sq, top + sq, if (isLight) lastMoveLightPaint else lastMoveDarkPaint)
                    }
                }
                if (sqName == selectedSquare) {
                    canvas.drawRect(left, top, left + sq, top + sq, selectedPaint)
                }
                if (sqName == checkSquare) {
                    if (cachedCheckSq != sqName || cachedCheckSize != sq || cachedCheckShader == null) {
                        cachedCheckSq = sqName
                        cachedCheckSize = sq
                        cachedCheckShader = RadialGradient(
                            left + sq / 2f, top + sq / 2f, sq * 0.56f,
                            intArrayOf(0xEEFF2B2B.toInt(), 0xAAFF0000.toInt(), 0x00FF0000),
                            floatArrayOf(0f, 0.55f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    checkPaint.shader = cachedCheckShader
                    canvas.drawRect(left, top, left + sq, top + sq, checkPaint)
                }

                // Rank label on left edge
                if (col == 0) {
                    coordPaint.color = if (isLight) darkSquarePaint.color else lightSquarePaint.color
                    canvas.drawText("${'1' + rankIdx}", left + sq * 0.08f, top + sq * 0.24f, coordPaint)
                }
                // File label on bottom edge
                if (row == 7) {
                    coordPaint.color = if (isLight) darkSquarePaint.color else lightSquarePaint.color
                    val fChar = "${'a' + fileIdx}"
                    val tw = coordPaint.measureText(fChar)
                    canvas.drawText(fChar, left + sq - tw - sq * 0.08f, top + sq - sq * 0.08f, coordPaint)
                }
            }
        }

        // 2. Legal move indicators (for Retry / Analysis modes)
        if (legalTargets.isNotEmpty()) {
            targetRingPaint.strokeWidth = sq * 0.08f
            for (target in legalTargets) {
                if (target.length != 2) continue
                val tr = squareRect(target, sq)
                if (board.containsKey(target)) {
                    canvas.drawCircle(tr.centerX(), tr.centerY(), sq * 0.42f, targetRingPaint)
                } else {
                    canvas.drawCircle(tr.centerX(), tr.centerY(), sq * 0.16f, targetDotPaint)
                }
            }
        }

        // 3. Draw Lichess cburnett vector pieces
        val activeAnimTo = if (animProgress < 1f) animTo else null
        for ((sqName, piece) in board) {
            if (sqName.length != 2 || sqName == activeAnimTo) continue
            val r = squareRect(sqName, sq)
            drawPieceDrawable(canvas, piece, r)
        }
        // Draw sliding animated piece on top
        val ap = animPiece
        val af = animFrom
        val at = animTo
        if (ap != null && af != null && at != null && af.length == 2 && at.length == 2 && animProgress < 1f) {
            val fr = squareRect(af, sq)
            val tr = squareRect(at, sq)
            val left = fr.left + (tr.left - fr.left) * animProgress
            val top = fr.top + (tr.top - fr.top) * animProgress
            tempRect.set(left, top, left + sq, top + sq)
            drawPieceDrawable(canvas, ap, tempRect)
        }

        // 4. Draw green best-move arrow (bent L-arrow for knight moves)
        val bf = bestMoveFrom
        val bt = bestMoveTo
        if (bf != null && bt != null && bf.length == 2 && bt.length == 2 && bf != bt) {
            drawArrow(canvas, bf, bt, sq)
        }

        // 5. Draw crisp classification badge on destination square (always visible on top)
        val cls = classification
        val dst = lastMoveTo
        if (cls != null && dst != null && dst.length == 2 && animProgress >= 0.85f) {
            drawClassificationBadge(canvas, dst, cls, sq)
        }
    }

    private fun drawPieceDrawable(canvas: Canvas, piece: Char, rect: RectF) {
        val d = getPieceDrawable(piece) ?: return
        val pad = rect.width() * 0.04f
        d.setBounds(
            (rect.left + pad).toInt(),
            (rect.top + pad).toInt(),
            (rect.right - pad).toInt(),
            (rect.bottom - pad).toInt()
        )
        d.draw(canvas)
    }

    private fun squareRect(sqName: String, sq: Float): RectF {
        if (sqName.length != 2) return RectF()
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

        val df = abs((to[0] - 'a') - (from[0] - 'a'))
        val dr = abs((to[1] - '1') - (from[1] - '1'))
        val isKnight = (df == 2 && dr == 1) || (df == 1 && dr == 2)

        val headLen = sq * 0.34f
        val headHalfW = sq * 0.21f
        arrowPaint.strokeWidth = sq * 0.13f

        if (isKnight) {
            val bendX: Float
            val bendY: Float
            if (df == 2) {
                bendX = ex
                bendY = sy
            } else {
                bendX = sx
                bendY = ey
            }
            val angle = atan2((ey - bendY).toDouble(), (ex - bendX).toDouble()).toFloat()
            val shaftEndX = ex - cos(angle) * (headLen * 0.72f)
            val shaftEndY = ey - sin(angle) * (headLen * 0.72f)

            arrowPath.reset()
            arrowPath.moveTo(sx, sy)
            arrowPath.lineTo(bendX, bendY)
            arrowPath.lineTo(shaftEndX, shaftEndY)
            canvas.drawPath(arrowPath, arrowPaint)
            drawArrowHead(canvas, ex, ey, angle, headLen, headHalfW)
        } else {
            val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble()).toFloat()
            val shaftEndX = ex - cos(angle) * (headLen * 0.72f)
            val shaftEndY = ey - sin(angle) * (headLen * 0.72f)
            canvas.drawLine(sx, sy, shaftEndX, shaftEndY, arrowPaint)
            drawArrowHead(canvas, ex, ey, angle, headLen, headHalfW)
        }
    }

    private fun drawArrowHead(
        canvas: Canvas,
        ex: Float,
        ey: Float,
        angle: Float,
        headLen: Float,
        headHalfW: Float
    ) {
        headPath.reset()
        headPath.moveTo(ex, ey)
        headPath.lineTo(
            ex - cos(angle) * headLen - sin(angle) * headHalfW,
            ey - sin(angle) * headLen + cos(angle) * headHalfW
        )
        headPath.lineTo(
            ex - cos(angle) * headLen + sin(angle) * headHalfW,
            ey - sin(angle) * headLen - cos(angle) * headHalfW
        )
        headPath.close()
        canvas.drawPath(headPath, arrowHeadPaint)
    }

    private fun drawClassificationBadge(
        canvas: Canvas,
        sqName: String,
        cls: MoveClassification,
        sq: Float
    ) {
        val r = squareRect(sqName, sq)
        val badgeSize = sq * 0.42f
        val half = badgeSize / 2f
        val cx = (r.right - badgeSize * 0.16f).coerceIn(half + 2f, width - half - 2f)
        val cy = (r.top + badgeSize * 0.16f).coerceIn(half + 2f, height - half - 2f)

        badgeBgPaint.color = cls.badgeColor
        badgeStrokePaint.strokeWidth = (sq * 0.03f).coerceAtLeast(1.5f)
        val shadowOffset = (sq * 0.035f).coerceAtLeast(1.5f)
        canvas.drawCircle(cx, cy + shadowOffset, half, badgeShadowPaint)
        canvas.drawCircle(cx, cy, half, badgeBgPaint)
        canvas.drawCircle(cx, cy, half, badgeStrokePaint)

        val d = getClsDrawable(cls) ?: return
        val iconPad = badgeSize * 0.22f
        d.setBounds(
            (cx - half + iconPad).toInt(),
            (cy - half + iconPad).toInt(),
            (cx + half - iconPad).toInt(),
            (cy + half - iconPad).toInt()
        )
        d.draw(canvas)
    }

    override fun onDetachedFromWindow() {
        moveAnimator?.cancel()
        super.onDetachedFromWindow()
    }
}
