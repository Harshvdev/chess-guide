package com.chess.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat

data class MoveReview(
    val fromSquare: String,
    val toSquare: String,
    val isBestMove: Boolean,
    val userMoveUci: String,
    val bestMoveUci: String
)

class OverlayService : Service() {

    companion object {
        @Volatile
        var instance: OverlayService? = null
            private set

        var onServiceStateChanged: ((Boolean) -> Unit)? = null
    }

    private val tag = "OverlayService"
    private lateinit var windowManager: WindowManager
    private var bubbleView: FloatingBubbleView? = null
    private var highlightView: BoardHighlightView? = null

    @Volatile
    var isAssistanceActive = true
        private set

    var timingMode: PreferencesManager.TimingMode = PreferencesManager.TimingMode.AFTER_TURN
        set(value) {
            field = value
            clearReview()
        }

    @Volatile
    var currentReview: MoveReview? = null
        private set

    @Volatile
    private var isBoardVisible = false

    private var pendingShowOnReady = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        timingMode = PreferencesManager.getTimingMode(this)

        startForegroundServiceNotification()

        if (!Settings.canDrawOverlays(this)) {
            Log.e(tag, "SYSTEM_ALERT_WINDOW permission not granted; stopping OverlayService")
            stopSelf()
            return
        }

        if (!setupOverlayViews()) {
            stopSelf()
            return
        }

        instance = this
        onServiceStateChanged?.invoke(true)
    }

    private fun startForegroundServiceNotification() {
        val channelId = "chess_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Chess Reviewer Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Chess Reviewer Running")
            .setContentText("Tap floating icon to toggle best move outline")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        startForeground(1001, notification)
    }

    private fun setupOverlayViews(): Boolean {
        val hlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val hlView = BoardHighlightView(this)
        val bubbleSizePx = (54 * resources.displayMetrics.density).toInt()
        val bubbleParams = WindowManager.LayoutParams(
            bubbleSizePx,
            bubbleSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - bubbleSizePx - 20
            y = (resources.displayMetrics.heightPixels * 0.35f).toInt()
        }

        val bView = FloatingBubbleView(this, windowManager, bubbleParams).apply {
            onClickListener = { onBubbleClicked() }
            onLongClickListener = { toggleAssistance() }
        }

        val initialVisible = ChessAccessibilityService.instance?.hasActiveBoard ?: true
        isBoardVisible = initialVisible
        bView.visibility = if (initialVisible) View.VISIBLE else View.GONE
        if (!initialVisible) {
            hlView.visibility = View.GONE
        }

        return try {
            windowManager.addView(hlView, hlParams)
            windowManager.addView(bView, bubbleParams)
            highlightView = hlView
            bubbleView = bView
            true
        } catch (e: Exception) {
            Log.e(tag, "Failed to attach overlay views", e)
            try {
                windowManager.removeView(hlView)
            } catch (_: Exception) {}
            false
        }
    }

    private fun onBubbleClicked() {
        if (!isAssistanceActive) {
            Toast.makeText(this, "Assistant paused (long-press to resume)", Toast.LENGTH_SHORT).show()
            return
        }

        val hlView = highlightView ?: return

        if (hlView.isShowing) {
            Log.i(tag, "Toggling highlight OFF")
            hlView.dismiss()
            return
        }

        if (bubbleView?.isThinking == true) {
            pendingShowOnReady = true
            Toast.makeText(this, "Evaluating best move...", Toast.LENGTH_SHORT).show()
            return
        }

        val review = currentReview
        if (review != null) {
            Log.i(tag, "$timingMode: Showing move from=${review.fromSquare} to=${review.toSquare}")
            showReview(review)
            return
        }

        val service = ChessAccessibilityService.instance
        if (service != null) {
            val msg = if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                "Finding best move..."
            } else {
                "Evaluating current position..."
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            service.evaluateCurrentBoardForReview { liveReview ->
                mainHandler.post {
                    if (!isAssistanceActive) return@post
                    currentReview = liveReview
                    bubbleView?.hasReviewAvailable = true
                    showReview(liveReview)
                }
            }
        } else {
            val emptyMsg = if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                "Scanning chessboard..."
            } else {
                "Play a move first to see review"
            }
            Toast.makeText(this, emptyMsg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleAssistance() {
        isAssistanceActive = !isAssistanceActive
        bubbleView?.isAssistanceActive = isAssistanceActive
        if (!isAssistanceActive) {
            pendingShowOnReady = false
            highlightView?.dismiss()
            Toast.makeText(this, "Chess Reviewer paused", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Chess Reviewer active", Toast.LENGTH_SHORT).show()
        }
    }

    fun setLatestReview(review: MoveReview) {
        Log.i(tag, "Latest review updated: from=${review.fromSquare}, to=${review.toSquare}, isBest=${review.isBestMove}")
        mainHandler.post {
            currentReview = review
            bubbleView?.hasReviewAvailable = true
            if (pendingShowOnReady) {
                pendingShowOnReady = false
                if (isAssistanceActive) {
                    showReview(review)
                }
            }
        }
    }

    fun clearReview() {
        currentReview = null
        pendingShowOnReady = false
        mainHandler.post {
            currentReview = null
            pendingShowOnReady = false
            bubbleView?.isThinking = false
            bubbleView?.hasReviewAvailable = false
            highlightView?.dismiss()
        }
    }

    fun setBoardVisible(visible: Boolean) {
        if (isBoardVisible == visible) return
        isBoardVisible = visible
        mainHandler.post {
            if (visible) {
                bubbleView?.visibility = View.VISIBLE
            } else {
                pendingShowOnReady = false
                bubbleView?.visibility = View.GONE
                highlightView?.dismissImmediate()
            }
        }
    }

    private fun showReview(review: MoveReview) {
        if (!isBoardVisible) return
        val service = ChessAccessibilityService.instance ?: return
        val fromBounds = service.getSquareBounds(review.fromSquare)
        val toBounds = service.getSquareBounds(review.toSquare)

        Log.i(tag, "showReview: fromSq=${review.fromSquare} ($fromBounds), toSq=${review.toSquare} ($toBounds), isBest=${review.isBestMove}")
        highlightView?.showHighlight(fromBounds, toBounds, review.isBestMove)
    }

    fun dismissHighlight() {
        mainHandler.post {
            highlightView?.dismiss()
        }
    }

    fun setThinking(thinking: Boolean) {
        mainHandler.post {
            bubbleView?.isThinking = thinking
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) {
            instance = null
            onServiceStateChanged?.invoke(false)
        }
        mainHandler.removeCallbacksAndMessages(null)
        try {
            bubbleView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {}
        try {
            highlightView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {}
        bubbleView = null
        highlightView = null
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
