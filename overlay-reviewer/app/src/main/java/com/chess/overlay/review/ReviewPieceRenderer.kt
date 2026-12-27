package com.chess.overlay.review

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * Draws original, clean geometric-Staunton chess pieces directly onto Canvas.
 * Crisp at any screen density and visually distinct from Chess.com's piece artwork.
 */
object ReviewPieceRenderer {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private const val WHITE_FILL = 0xFFFBF9F2.toInt()
    private const val WHITE_STROKE = 0xFF283438.toInt()
    private const val WHITE_DETAIL = 0xFF3E4E54.toInt()

    private const val BLACK_FILL = 0xFF2C373D.toInt()
    private const val BLACK_STROKE = 0xFF141B1E.toInt()
    private const val BLACK_DETAIL = 0xFFD9E1E4.toInt()

    fun drawPiece(canvas: Canvas, piece: Char, rect: RectF) {
        val isWhite = piece.isUpperCase()
        val s = rect.width().coerceAtMost(rect.height())
        if (s <= 0f) return

        fillPaint.color = if (isWhite) WHITE_FILL else BLACK_FILL
        strokePaint.color = if (isWhite) WHITE_STROKE else BLACK_STROKE
        strokePaint.strokeWidth = (s * 0.042f).coerceAtLeast(1.4f)
        detailPaint.color = if (isWhite) WHITE_DETAIL else BLACK_DETAIL
        detailPaint.strokeWidth = (s * 0.032f).coerceAtLeast(1.1f)

        canvas.save()
        canvas.translate(rect.left, rect.top)
        val scale = s / 100f
        canvas.scale(scale, scale)

        when (piece.lowercaseChar()) {
            'p' -> drawPawn(canvas)
            'r' -> drawRook(canvas)
            'n' -> drawKnight(canvas)
            'b' -> drawBishop(canvas)
            'q' -> drawQueen(canvas)
            'k' -> drawKing(canvas)
        }

        canvas.restore()
    }

    private fun fillAndStroke(canvas: Canvas, path: Path) {
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawBase(canvas: Canvas, topY: Float = 78f, halfWidth: Float = 28f) {
        val base = Path().apply {
            moveTo(50f - halfWidth, 88f)
            lineTo(50f + halfWidth, 88f)
            lineTo(50f + halfWidth - 4f, topY)
            lineTo(50f - halfWidth + 4f, topY)
            close()
        }
        fillAndStroke(canvas, base)
        canvas.drawLine(50f - halfWidth + 6f, 83f, 50f + halfWidth - 6f, 83f, detailPaint)
    }

    private fun drawPawn(canvas: Canvas) {
        val body = Path().apply {
            moveTo(31f, 82f)
            quadTo(33f, 64f, 43f, 54f)
            lineTo(57f, 54f)
            quadTo(67f, 64f, 69f, 82f)
            close()
        }
        fillAndStroke(canvas, body)

        val collar = RectF(36f, 47f, 64f, 55f)
        canvas.drawRoundRect(collar, 4f, 4f, fillPaint)
        canvas.drawRoundRect(collar, 4f, 4f, strokePaint)

        canvas.drawCircle(50f, 34f, 15.5f, fillPaint)
        canvas.drawCircle(50f, 34f, 15.5f, strokePaint)

        drawBase(canvas, topY = 79f, halfWidth = 24f)
    }

    private fun drawRook(canvas: Canvas) {
        val body = Path().apply {
            moveTo(30f, 79f)
            lineTo(35f, 40f)
            lineTo(65f, 40f)
            lineTo(70f, 79f)
            close()
        }
        fillAndStroke(canvas, body)

        val crown = Path().apply {
            moveTo(26f, 40f)
            lineTo(26f, 20f)
            lineTo(36f, 20f)
            lineTo(36f, 28f)
            lineTo(44f, 28f)
            lineTo(44f, 20f)
            lineTo(56f, 20f)
            lineTo(56f, 28f)
            lineTo(64f, 28f)
            lineTo(64f, 20f)
            lineTo(74f, 20f)
            lineTo(74f, 40f)
            close()
        }
        fillAndStroke(canvas, crown)

        canvas.drawLine(34f, 46f, 66f, 46f, detailPaint)
        drawBase(canvas, topY = 77f, halfWidth = 27f)
    }

    private fun drawKnight(canvas: Canvas) {
        val head = Path().apply {
            moveTo(29f, 80f)
            quadTo(27f, 62f, 37f, 52f)
            quadTo(25f, 52f, 21f, 45f)
            lineTo(22f, 38f)
            lineTo(38f, 27f)
            lineTo(42f, 16f)
            lineTo(51f, 24f)
            quadTo(75f, 26f, 76f, 58f)
            lineTo(74f, 80f)
            close()
        }
        fillAndStroke(canvas, head)

        // Mane crease
        val mane = Path().apply {
            moveTo(52f, 29f)
            quadTo(66f, 36f, 66f, 58f)
            lineTo(65f, 75f)
        }
        canvas.drawPath(mane, detailPaint)

        // Eye & nostril
        val oldColor = fillPaint.color
        fillPaint.color = detailPaint.color
        canvas.drawCircle(39f, 35f, 2.7f, fillPaint)
        canvas.drawCircle(27f, 45f, 1.8f, fillPaint)
        fillPaint.color = oldColor

        drawBase(canvas, topY = 77f, halfWidth = 27f)
    }

    private fun drawBishop(canvas: Canvas) {
        val body = Path().apply {
            moveTo(31f, 80f)
            quadTo(35f, 60f, 42f, 50f)
            lineTo(58f, 50f)
            quadTo(65f, 60f, 69f, 80f)
            close()
        }
        fillAndStroke(canvas, body)

        val mitre = Path().apply {
            moveTo(50f, 18f)
            cubicTo(71f, 28f, 68f, 47f, 58f, 52f)
            lineTo(42f, 52f)
            cubicTo(32f, 47f, 29f, 28f, 50f, 18f)
            close()
        }
        fillAndStroke(canvas, mitre)

        // Finial
        canvas.drawCircle(50f, 15f, 5f, fillPaint)
        canvas.drawCircle(50f, 15f, 5f, strokePaint)

        // Diagonal mitre notch
        canvas.drawLine(51f, 29f, 60f, 38f, detailPaint)
        canvas.drawLine(45f, 37f, 55f, 37f, detailPaint)
        drawBase(canvas, topY = 77f, halfWidth = 26f)
    }

    private fun drawQueen(canvas: Canvas) {
        val body = Path().apply {
            moveTo(29f, 79f)
            lineTo(35f, 56f)
            lineTo(65f, 56f)
            lineTo(71f, 79f)
            close()
        }
        fillAndStroke(canvas, body)

        val crown = Path().apply {
            moveTo(34f, 57f)
            lineTo(20f, 28f)
            lineTo(37f, 44f)
            lineTo(36f, 20f)
            lineTo(46f, 41f)
            lineTo(50f, 16f)
            lineTo(54f, 41f)
            lineTo(64f, 20f)
            lineTo(63f, 44f)
            lineTo(80f, 28f)
            lineTo(66f, 57f)
            close()
        }
        fillAndStroke(canvas, crown)

        // Crown jewels
        val pts = arrayOf(
            floatArrayOf(19f, 26f),
            floatArrayOf(36f, 18f),
            floatArrayOf(50f, 14f),
            floatArrayOf(64f, 18f),
            floatArrayOf(81f, 26f)
        )
        for (p in pts) {
            canvas.drawCircle(p[0], p[1], 4.2f, fillPaint)
            canvas.drawCircle(p[0], p[1], 4.2f, strokePaint)
        }

        canvas.drawLine(36f, 57f, 64f, 57f, detailPaint)
        drawBase(canvas, topY = 77f, halfWidth = 27f)
    }

    private fun drawKing(canvas: Canvas) {
        // Cross finial
        canvas.drawLine(50f, 9f, 50f, 26f, strokePaint)
        canvas.drawLine(42f, 15f, 58f, 15f, strokePaint)

        val crown = Path().apply {
            moveTo(34f, 60f)
            cubicTo(18f, 42f, 26f, 25f, 42f, 29f)
            lineTo(50f, 34f)
            lineTo(58f, 29f)
            cubicTo(74f, 25f, 82f, 42f, 66f, 60f)
            close()
        }
        fillAndStroke(canvas, crown)

        // Center arch
        val arch = Path().apply {
            moveTo(41f, 57f)
            quadTo(50f, 34f, 59f, 57f)
        }
        canvas.drawPath(arch, detailPaint)

        val collar = RectF(32f, 57f, 68f, 79f)
        val body = Path().apply {
            moveTo(30f, 79f)
            lineTo(34f, 58f)
            lineTo(66f, 58f)
            lineTo(70f, 79f)
            close()
        }
        fillAndStroke(canvas, body)
        canvas.drawLine(collar.left + 4f, 66f, collar.right - 4f, 66f, detailPaint)

        drawBase(canvas, topY = 77f, halfWidth = 28f)
    }
}
