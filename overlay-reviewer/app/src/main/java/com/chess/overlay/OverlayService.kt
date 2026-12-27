package com.chess.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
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
    val bestMoveUci: String,
    val isBookMove: Boolean = false,
    val isOutOfBook: Boolean = false,
    val label: String? = null
)

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "media_projection_result_code"
        const val EXTRA_DATA = "media_projection_data"

        @Volatile
        var instance: OverlayService? = null
            private set

        var onServiceStateChanged: ((Boolean) -> Unit)? = null
        var onOpeningSelectionChanged: ((openingId: String?, variationId: String?) -> Unit)? = null
    }

    private val tag = "OverlayService"
    private lateinit var windowManager: WindowManager
    private var bubbleView: FloatingBubbleView? = null
    private var highlightView: BoardHighlightView? = null
    private var selectorOverlay: OpeningSelectorOverlay? = null
    private var boardTracker: ScreenBoardTracker? = null

    @Volatile
    var isAssistanceActive = true
        private set

    @Volatile
    var selectedOpeningId: String? = null
        private set

    @Volatile
    var selectedVariationId: String? = null
        private set

    var timingMode: PreferencesManager.TimingMode = PreferencesManager.TimingMode.AFTER_TURN
        set(value) {
            field = value
            clearReview()
            boardTracker?.onTimingModeChanged(value)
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
        isAssistanceActive = PreferencesManager.isAssistanceEnabled(this)
        selectedOpeningId = PreferencesManager.getSelectedOpeningId(this)
        selectedVariationId = PreferencesManager.getSelectedVariationId(this)
        selectorOverlay = OpeningSelectorOverlay(this, windowManager)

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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && boardTracker == null) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_DATA)
            }

            if (resultCode == Activity.RESULT_OK && data != null) {
                startScreenTracker(resultCode, data)
            } else {
                Log.w(tag, "Missing MediaProjection grant; stopping OverlayService")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startScreenTracker(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(tag, "Failed to obtain MediaProjection", e)
            stopSelf()
            return
        }

        if (projection == null) {
            stopSelf()
            return
        }

        val (width, height, dpi) = getScreenMetrics()
        val tracker = ScreenBoardTracker(
            context = this,
            mediaProjection = projection,
            screenWidth = width,
            screenHeight = height,
            screenDensityDpi = dpi,
            onProjectionStopped = {
                mainHandler.post {
                    stopSelf()
                }
            }
        )
        tracker.timingMode = timingMode
        tracker.selectedOpeningId = selectedOpeningId
        tracker.selectedVariationId = selectedVariationId
        boardTracker = tracker
        tracker.start()
    }

    private fun getScreenMetrics(): Triple<Int, Int, Int> {
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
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
            .setContentText("Tap bubble for hint · Long-press bubble to pick opening")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notification)
        }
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

        val hlView = BoardHighlightView(this).apply {
            visibility = View.GONE
        }

        val (screenW, screenH, _) = getScreenMetrics()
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
            x = screenW - bubbleSizePx - 24
            // Place below the chess board by default so no squares are occluded
            y = (screenH * 0.765f).toInt()
        }

        val bView = FloatingBubbleView(this, windowManager, bubbleParams).apply {
            isAssistanceActive = this@OverlayService.isAssistanceActive
            onClickListener = { onBubbleClicked() }
            onLongClickListener = { showOpeningSelector() }
            visibility = View.GONE
        }

        isBoardVisible = false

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

    fun getBubbleScreenRect(): Rect? {
        val b = bubbleView ?: return null
        if (b.visibility != View.VISIBLE || b.width <= 0 || b.height <= 0) return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        val pad = 8
        return Rect(loc[0] - pad, loc[1] - pad, loc[0] + b.width + pad, loc[1] + b.height + pad)
    }

    fun setSelectedOpening(openingId: String?, variationId: String?) {
        selectedOpeningId = openingId?.takeIf { it.isNotBlank() }
        selectedVariationId = if (selectedOpeningId != null) variationId?.takeIf { it.isNotBlank() } else null
        PreferencesManager.setSelectedOpening(this, selectedOpeningId, selectedVariationId)

        if (!isAssistanceActive && selectedOpeningId != null) {
            isAssistanceActive = true
            PreferencesManager.setAssistanceEnabled(this, true)
            bubbleView?.isAssistanceActive = true
        }

        clearReview()
        boardTracker?.onOpeningSelectionChanged(selectedOpeningId, selectedVariationId)
        onOpeningSelectionChanged?.invoke(selectedOpeningId, selectedVariationId)

        val toastMsg = if (selectedOpeningId == null) {
            "Free play (Stockfish)"
        } else {
            val op = OpeningBook.findOpening(this, selectedOpeningId)
            val v = OpeningBook.findVariation(this, selectedOpeningId, selectedVariationId)
            if (op != null && v != null) "${op.name}: ${v.name}"
            else if (op != null) "${op.name} (Auto)"
            else "Opening selected"
        }
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun showOpeningSelector() {
        val tracker = boardTracker
        val detectedWhite = tracker?.currentUserIsWhite ?: true
        val reviewCallback: (() -> Unit)? = if (PreferencesManager.isReviewEnabled(this)) {
            {
                com.chess.overlay.review.GameReviewActivity.launchLatest(this)
            }
        } else {
            null
        }
        selectorOverlay?.show(
            detectedUserIsWhite = detectedWhite,
            selectedOpeningId = selectedOpeningId,
            selectedVariationId = selectedVariationId,
            isAssistanceActive = isAssistanceActive,
            onSelectOpening = { openingId, variationId ->
                setSelectedOpening(openingId, variationId)
            },
            onToggleAssistance = {
                toggleAssistance()
            },
            onReviewLastGame = reviewCallback
        )
    }

    private fun onBubbleClicked() {
        if (!isAssistanceActive) {
            Toast.makeText(this, "Assistant disabled (long-press to open menu)", Toast.LENGTH_SHORT).show()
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
            Log.i(tag, "Showing move from=${review.fromSquare} to=${review.toSquare} book=${review.isBookMove}")
            showReview(review)
            return
        }

        val tracker = boardTracker
        if (tracker != null && tracker.hasActiveBoard) {
            if (!tracker.hasSnapshot) {
                Toast.makeText(this, "Custom theme: start a new game from move 1 to calibrate", Toast.LENGTH_SHORT).show()
                return
            }
            val msg = if (!selectedOpeningId.isNullOrBlank()) {
                "Checking opening book..."
            } else if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                "Finding best move..."
            } else {
                "Evaluating current position..."
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            tracker.evaluateCurrentBoardForReview { liveReview ->
                mainHandler.post {
                    if (!isAssistanceActive) return@post
                    currentReview = liveReview
                    bubbleView?.hasReviewAvailable = true
                    showReview(liveReview)
                }
            }
        } else {
            Toast.makeText(this, "Open a chess game first", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleAssistance() {
        isAssistanceActive = !isAssistanceActive
        PreferencesManager.setAssistanceEnabled(this, isAssistanceActive)
        bubbleView?.isAssistanceActive = isAssistanceActive
        if (!isAssistanceActive) {
            pendingShowOnReady = false
            highlightView?.dismiss()
            Toast.makeText(this, "Chess Reviewer disabled", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Chess Reviewer active", Toast.LENGTH_SHORT).show()
            boardTracker?.onOpeningSelectionChanged(selectedOpeningId, selectedVariationId)
        }
    }

    fun setLatestReview(review: MoveReview) {
        Log.i(tag, "Latest review updated: from=${review.fromSquare}, to=${review.toSquare}, book=${review.isBookMove}, isBest=${review.isBestMove}")
        mainHandler.post {
            currentReview = review
            bubbleView?.hasReviewAvailable = true
            val autoShow = !selectedOpeningId.isNullOrBlank()
            if (pendingShowOnReady || autoShow) {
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

    val isOpeningSelectorShowing: Boolean
        get() = selectorOverlay?.isShowing == true

    fun setBoardVisible(visible: Boolean) {
        if (isBoardVisible == visible) return
        if (!visible && isOpeningSelectorShowing) return
        isBoardVisible = visible
        mainHandler.post {
            if (visible) {
                bubbleView?.visibility = View.VISIBLE
            } else {
                if (selectorOverlay?.isShowing == true) return@post
                pendingShowOnReady = false
                bubbleView?.visibility = View.GONE
                highlightView?.dismissImmediate()
            }
        }
    }

    private fun showReview(review: MoveReview) {
        if (!isBoardVisible) return
        val tracker = boardTracker ?: return
        val fromBounds = tracker.getSquareBounds(review.fromSquare)
        val toBounds = tracker.getSquareBounds(review.toSquare)
        val boardBounds = tracker.getBoardBounds()

        Log.i(tag, "showReview: fromSq=${review.fromSquare} ($fromBounds), toSq=${review.toSquare} ($toBounds), book=${review.isBookMove}")
        highlightView?.showHighlight(
            fromBounds = fromBounds,
            toBounds = toBounds,
            isBestMove = review.isBestMove,
            isBookMove = review.isBookMove,
            isOutOfBook = review.isOutOfBook,
            label = review.label,
            boardBounds = boardBounds
        )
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
        selectorOverlay?.dismiss()
        selectorOverlay = null
        boardTracker?.stop()
        boardTracker = null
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
