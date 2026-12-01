package com.chess.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.hypot

class FloatingBubbleView(
    context: Context,
    private val windowManager: WindowManager,
    private val layoutParams: WindowManager.LayoutParams
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEE1E232A.toInt() // Dark slate
        style = Paint.Style.FILL
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4CAF50.toInt() // Green ring
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt() // Vibrant green badge
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    var isAssistanceActive = true
        set(value) {
            field = value
            updateColors()
            invalidate()
        }

    var isThinking = false
        set(value) {
            field = value
            updateColors()
            invalidate()
        }

    var hasReviewAvailable = false
        set(value) {
            field = value
            invalidate()
        }

    var onClickListener: (() -> Unit)? = null
    var onLongClickListener: (() -> Unit)? = null

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var isDragging = false
    private var isLongPressTriggered = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private val longPressRunnable = Runnable {
        if (!isDragging) {
            isLongPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongClickListener?.invoke()
        }
    }

    init {
        elevation = 16f
    }

    private fun updateColors() {
        if (!isAssistanceActive) {
            ringPaint.color = 0xFF757575.toInt()
            textPaint.color = 0xFF9E9E9E.toInt()
        } else if (isThinking) {
            ringPaint.color = 0xFFFFB300.toInt()
            textPaint.color = Color.WHITE
        } else {
            ringPaint.color = 0xFF4CAF50.toInt()
            textPaint.color = Color.WHITE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                initialX = layoutParams.x
                initialY = layoutParams.y
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                isDragging = false
                isLongPressTriggered = false

                mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - initialTouchX
                val dy = event.rawY - initialTouchY
                if (hypot(dx, dy) > touchSlop) {
                    if (!isDragging) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    val dm = resources.displayMetrics
                    val maxX = (dm.widthPixels - width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - height).coerceAtLeast(0)
                    layoutParams.x = (initialX + dx).toInt().coerceIn(0, maxX)
                    layoutParams.y = (initialY + dy).toInt().coerceIn(0, maxY)
                    try {
                        windowManager.updateViewLayout(this, layoutParams)
                    } catch (_: Exception) {}
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (!isLongPressTriggered && !isDragging) {
                    onClickListener?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = (w.coerceAtMost(h) / 2f) - 6f
        val cx = w / 2f
        val cy = h / 2f

        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        val textY = cy - ((textPaint.descent() + textPaint.ascent()) / 2)
        canvas.drawText("♞", cx, textY, textPaint)

        if (hasReviewAvailable && isAssistanceActive && !isThinking) {
            val badgeX = cx + radius * 0.65f
            val badgeY = cy - radius * 0.65f
            canvas.drawCircle(badgeX, badgeY, 9f, badgePaint)
        }
    }
}
