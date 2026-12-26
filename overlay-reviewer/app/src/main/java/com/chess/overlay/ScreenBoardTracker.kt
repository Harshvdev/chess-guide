package com.chess.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

class ScreenBoardTracker(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val screenDensityDpi: Int,
    private val onProjectionStopped: () -> Unit
) {

    companion object {
        private const val TAG = "ScreenBoardTracker"
        private const val MAX_HISTORY_SIZE = 300
        private const val POLL_INTERVAL_MS = 200L
        private const val ENGINE_MOVETIME_MS = 450
    }

    private val trackerJob = SupervisorJob()
    private val trackerScope = CoroutineScope(Dispatchers.Default + trackerJob)
    private val scanMutex = Mutex()
    private val evaluationGeneration = AtomicLong(0L)

    private val engine = ChessEngine(context.applicationContext)
    private val vision = BoardVisionEngine()

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reusableBitmap: Bitmap? = null
    private var reusablePaddedBitmap: Bitmap? = null

    private var currentSnapshot: BoardSnapshot? = null
    private val history = ArrayDeque<BoardSnapshot>()

    @Volatile
    private var userIsWhite = true
    @Volatile
    private var turnKnown = false
    @Volatile
    private var boardBounds: Rect = Rect(0, 733, screenWidth, 733 + screenWidth)

    @Volatile
    var timingMode: PreferencesManager.TimingMode = PreferencesManager.getTimingMode(context)

    @Volatile
    var selectedOpeningId: String? = PreferencesManager.getSelectedOpeningId(context)

    @Volatile
    var selectedVariationId: String? = PreferencesManager.getSelectedVariationId(context)

    @Volatile
    private var hasShownOutOfBook = false

    private fun activeOpeningIdForCurrentColor(): String? {
        val opId = selectedOpeningId?.takeIf { it.isNotBlank() } ?: return null
        val opening = OpeningBook.findOpening(context, opId) ?: return null
        return if (opening.isForWhite == userIsWhite) opId else null
    }

    private val effectiveTimingMode: PreferencesManager.TimingMode
        get() = if (activeOpeningIdForCurrentColor() != null) {
            PreferencesManager.TimingMode.BEFORE_TURN
        } else {
            timingMode
        }

    val currentUserIsWhite: Boolean
        get() = userIsWhite

    @Volatile
    var hasActiveBoard: Boolean = false
        private set

    val hasSnapshot: Boolean
        get() = currentSnapshot != null

    private var consecutiveNoBoardScans = 0
    private var pendingBoardSignature: String? = null
    private var pollJob: Job? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            onProjectionStopped()
        }
    }

    fun start() {
        Log.i(TAG, "Starting ScreenBoardTracker (${screenWidth}x$screenHeight @ $screenDensityDpi dpi)")
        trackerScope.launch {
            vision.loadBuiltInThemes(context.applicationContext)
            engine.startEngine()
        }

        mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "ChessReviewerCapture",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        pollJob = trackerScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                try {
                    captureAndProcess()
                } catch (e: Exception) {
                    Log.e(TAG, "Error in capture loop", e)
                }
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        trackerJob.cancel()

        try {
            mediaProjection.unregisterCallback(projectionCallback)
        } catch (_: Exception) {}
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        try {
            imageReader?.close()
        } catch (_: Exception) {}
        try {
            mediaProjection.stop()
        } catch (_: Exception) {}

        virtualDisplay = null
        imageReader = null
        reusableBitmap?.recycle()
        reusableBitmap = null
        reusablePaddedBitmap?.recycle()
        reusablePaddedBitmap = null

        engine.stopEngine()
    }

    fun getBoardBounds(): Rect = Rect(boardBounds)

    fun getSquareBounds(sq: String): Rect {
        val bb = boardBounds
        return ChessBoardState.getSquareRect(sq, bb.left, bb.top, bb.right, bb.bottom, userIsWhite)
    }

    fun onOpeningSelectionChanged(openingId: String?, variationId: String?) {
        selectedOpeningId = openingId
        selectedVariationId = variationId
        hasShownOutOfBook = false
        evaluationGeneration.incrementAndGet()
        if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
            trackerScope.launch {
                val snap = scanMutex.withLock { currentSnapshot }
                if (snap != null && snap.sideToMoveIsWhite == userIsWhite) {
                    evaluateSnapshotAsync(snap, isBestHighlight = true)
                }
            }
        }
    }

    fun onTimingModeChanged(newMode: PreferencesManager.TimingMode) {
        timingMode = newMode
        evaluationGeneration.incrementAndGet()
        if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
            trackerScope.launch {
                val snap = scanMutex.withLock { currentSnapshot }
                if (snap != null && snap.sideToMoveIsWhite == userIsWhite) {
                    evaluateSnapshotAsync(snap, isBestHighlight = true)
                }
            }
        }
    }

    fun evaluateCurrentBoardForReview(onResult: (MoveReview) -> Unit) {
        trackerScope.launch {
            val snap = scanMutex.withLock { currentSnapshot }
            if (snap != null) {
                evaluateSnapshotAsync(
                    snap,
                    isBestHighlight = (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN),
                    onResult = onResult
                )
            }
        }
    }

    private suspend fun captureAndProcess() {
        if (OverlayService.instance?.isOpeningSelectorShowing == true) return
        if (!scanMutex.tryLock()) return
        try {
            val reader = imageReader ?: return
            val image = reader.acquireLatestImage() ?: return
            val bitmap = try {
                imageToBitmap(image)
            } finally {
                image.close()
            } ?: return

            val bubbleRect = OverlayService.instance?.getBubbleScreenRect()
            val detected = vision.detectBoard(bitmap, bubbleRect)
            if (detected == null) {
                onNoBoardDetected()
                return
            }

            boardBounds = detected.bounds
            consecutiveNoBoardScans = 0
            if (!hasActiveBoard) {
                hasActiveBoard = true
                OverlayService.instance?.setBoardVisible(true)
            }

            // 1. Check starting position (exact 32-piece layout)
            val startOrientation = vision.detectStartingOrientation(detected)
            if (startOrientation != null) {
                val startBoard = buildStartingBoard()
                val prev = currentSnapshot
                if (prev == null || prev.board != startBoard || userIsWhite != startOrientation || !vision.isCalibrated) {
                    userIsWhite = startOrientation
                    vision.calibrateFromStartingPosition(detected, userIsWhite)
                    Log.i(TAG, "Starting position calibrated (userIsWhite=$userIsWhite)")
                    resetGameState(startBoard, sideToMoveIsWhite = true, knownTurn = true)
                    OverlayService.instance?.clearReview()
                    if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN && userIsWhite) {
                        evaluateSnapshotAsync(currentSnapshot!!, isBestHighlight = true)
                    }
                }
                return
            }

            val prev = currentSnapshot
            if (prev == null) {
                // Mid-game attach: reconstruct board using built-in Neo / Classic templates
                val sig = colorSignature(detected)
                if (sig != pendingBoardSignature) {
                    pendingBoardSignature = sig
                    return
                }
                pendingBoardSignature = null

                val recon = vision.reconstructBoardMidGame(detected) ?: return
                userIsWhite = recon.userIsWhite
                resetGameState(recon.board, sideToMoveIsWhite = recon.sideToMoveIsWhite, knownTurn = true)
                Log.i(
                    TAG,
                    "Mid-game board reconstructed (theme=${recon.themeName}, score=${"%.3f".format(recon.avgScore)}, userIsWhite=$userIsWhite, sideToMove=${if (recon.sideToMoveIsWhite) 'w' else 'b'})"
                )
                if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN && recon.sideToMoveIsWhite == userIsWhite) {
                    evaluateSnapshotAsync(currentSnapshot!!, isBestHighlight = true)
                }
                return
            }

            // 2. No occupancy/color change
            if (vision.matchesObservedColors(prev.board, detected, userIsWhite)) {
                pendingBoardSignature = null
                return
            }

            // Require two consecutive matching frames (200ms apart) so mid-animation frames
            // (e.g., a pawn passing through e3 on its way to e4) are never committed early.
            val sig = colorSignature(detected)
            if (sig != pendingBoardSignature) {
                pendingBoardSignature = sig
                return
            }
            pendingBoardSignature = null

            // 3. Check Undo / Back against history snapshots
            val undoIdx = findHistoryMatchIndex(detected)
            if (undoIdx != -1) {
                Log.i(TAG, "Undo detected via history snapshot (popping ${history.size - 1 - undoIdx} ply)")
                while (history.size - 1 > undoIdx) {
                    history.removeLast()
                }
                val restored = history.last()
                currentSnapshot = restored
                turnKnown = true
                evaluationGeneration.incrementAndGet()
                OverlayService.instance?.clearReview()
                if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN && restored.sideToMoveIsWhite == userIsWhite) {
                    evaluateSnapshotAsync(restored, isBestHighlight = true)
                }
                return
            }

            // 4. Single move detection
            val userNext = vision.inferNextBoardForSingleMove(prev.board, detected, userIsWhite, moverIsWhite = userIsWhite)
            val oppNext = vision.inferNextBoardForSingleMove(prev.board, detected, userIsWhite, moverIsWhite = !userIsWhite)

            if (userNext != null && oppNext == null) {
                val userMove = ChessBoardState.detectMove(prev.board, userNext, moverIsWhite = userIsWhite)
                if (userMove != null) {
                    Log.i(TAG, "User move detected: ${userMove.uci} (piece: ${userMove.piece})")
                    val nextSnap = advanceSnapshot(prev, userMove, nextSideIsWhite = !userIsWhite, actualBoard = userNext)
                    recordSnapshot(nextSnap)
                    turnKnown = true
                    OverlayService.instance?.dismissHighlight()

                    if (effectiveTimingMode == PreferencesManager.TimingMode.AFTER_TURN) {
                        evaluateUserMoveAsync(prev, userMove)
                    } else {
                        evaluationGeneration.incrementAndGet()
                        OverlayService.instance?.clearReview()
                    }
                    return
                }
            }

            if (oppNext != null && userNext == null) {
                val oppMove = ChessBoardState.detectMove(prev.board, oppNext, moverIsWhite = !userIsWhite)
                if (oppMove != null) {
                    Log.i(TAG, "Opponent moved: ${oppMove.uci} (piece: ${oppMove.piece})")
                    val nextSnap = advanceSnapshot(prev, oppMove, nextSideIsWhite = userIsWhite, actualBoard = oppNext)
                    recordSnapshot(nextSnap)
                    turnKnown = true

                    if (effectiveTimingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                        OverlayService.instance?.clearReview()
                        evaluateSnapshotAsync(nextSnap, isBestHighlight = true)
                    }
                    return
                }
            }

            // 5. Simultaneous two-move interval
            val firstIsWhite = if (turnKnown) prev.sideToMoveIsWhite else userIsWhite
            val twoMoves = vision.inferNextBoardForTwoMoves(prev.board, detected, userIsWhite, firstIsWhite)
                ?: if (!turnKnown) vision.inferNextBoardForTwoMoves(prev.board, detected, userIsWhite, !firstIsWhite) else null

            if (twoMoves != null) {
                val (firstMove, secondMove, finalBoard) = twoMoves
                val actualFirstWhite = firstMove.piece.isUpperCase()
                val midBoard = ChessBoardState.applyMove(prev.board, firstMove)
                val midSnap = advanceSnapshot(prev, firstMove, nextSideIsWhite = !actualFirstWhite, actualBoard = midBoard)
                val finalSnap = advanceSnapshot(midSnap, secondMove, nextSideIsWhite = actualFirstWhite, actualBoard = finalBoard)
                recordSnapshot(midSnap)
                recordSnapshot(finalSnap)
                turnKnown = true
                Log.i(TAG, "Two consecutive moves detected: ${firstMove.uci} then ${secondMove.uci}")

                if (effectiveTimingMode == PreferencesManager.TimingMode.AFTER_TURN) {
                    if (actualFirstWhite == userIsWhite) {
                        evaluateUserMoveAsync(prev, firstMove)
                    } else {
                        evaluateUserMoveAsync(midSnap, secondMove)
                    }
                } else {
                    if (finalSnap.sideToMoveIsWhite == userIsWhite) {
                        OverlayService.instance?.clearReview()
                        evaluateSnapshotAsync(finalSnap, isBestHighlight = true)
                    } else {
                        evaluationGeneration.incrementAndGet()
                        OverlayService.instance?.clearReview()
                    }
                }
                return
            }

            // 6. Major board reset (> 4 squares changed)
            if (vision.countColorDiffs(prev.board, detected, userIsWhite) > 4) {
                Log.i(TAG, "Board reset (>4 squares changed); clearing game state")
                evaluationGeneration.incrementAndGet()
                currentSnapshot = null
                history.clear()
                turnKnown = false
                OverlayService.instance?.clearReview()
            }
        } finally {
            scanMutex.unlock()
        }
    }

    private fun onNoBoardDetected() {
        pendingBoardSignature = null
        consecutiveNoBoardScans++
        if (consecutiveNoBoardScans < 2) return

        if (hasActiveBoard) {
            Log.i(TAG, "Chess board no longer visible; hiding overlay")
            hasActiveBoard = false
            OverlayService.instance?.setBoardVisible(false)
        }

        if (consecutiveNoBoardScans == 15) {
            vision.resetCalibration()
        }

        if (consecutiveNoBoardScans >= 150 && currentSnapshot != null) {
            Log.i(TAG, "Away from board >30s; clearing active game state")
            evaluationGeneration.incrementAndGet()
            currentSnapshot = null
            history.clear()
            turnKnown = false
            OverlayService.instance?.clearReview()
        }
    }

    private fun colorSignature(detected: DetectedBoard): String {
        val sb = StringBuilder(64)
        for (r in 0..7) {
            for (c in 0..7) {
                sb.append(
                    when (detected.squareColors[r][c]) {
                        SquareColor.EMPTY -> '.'
                        SquareColor.WHITE -> 'W'
                        SquareColor.BLACK -> 'B'
                        SquareColor.OCCLUDED -> '?'
                    }
                )
            }
        }
        return sb.toString()
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * screenWidth

        if (rowPadding <= 0) {
            val bmp = reusableBitmap?.takeIf { !it.isRecycled && it.width == screenWidth && it.height == screenHeight }
                ?: Bitmap.createBitmap(screenWidth, screenHeight, Bitmap.Config.ARGB_8888).also { reusableBitmap = it }
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)
            return bmp
        }

        val paddedWidth = screenWidth + rowPadding / pixelStride
        val padded = reusablePaddedBitmap?.takeIf { !it.isRecycled && it.width == paddedWidth && it.height == screenHeight }
            ?: Bitmap.createBitmap(paddedWidth, screenHeight, Bitmap.Config.ARGB_8888).also { reusablePaddedBitmap = it }
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)

        val cropped = Bitmap.createBitmap(padded, 0, 0, screenWidth, screenHeight)
        reusableBitmap?.recycle()
        reusableBitmap = cropped
        return cropped
    }

    private fun buildStartingBoard(): Map<String, Char> {
        val backWhite = charArrayOf('R', 'N', 'B', 'Q', 'K', 'B', 'N', 'R')
        val backBlack = charArrayOf('r', 'n', 'b', 'q', 'k', 'b', 'n', 'r')
        val board = HashMap<String, Char>(32)
        for (i in 0..7) {
            val file = 'a' + i
            board["${file}1"] = backWhite[i]
            board["${file}2"] = 'P'
            board["${file}7"] = 'p'
            board["${file}8"] = backBlack[i]
        }
        return board
    }

    private fun resetGameState(squares: Map<String, Char>, sideToMoveIsWhite: Boolean, knownTurn: Boolean) {
        evaluationGeneration.incrementAndGet()
        pendingBoardSignature = null
        hasShownOutOfBook = false
        turnKnown = knownTurn
        val snap = BoardSnapshot(
            board = HashMap(squares),
            sideToMoveIsWhite = sideToMoveIsWhite,
            castlingRights = CastlingRights.fromBoard(squares),
            enPassantTarget = null,
            fullmoveNumber = 1
        )
        currentSnapshot = snap
        history.clear()
        history.addLast(snap)
        trackerScope.launch {
            engine.newGame()
        }
    }

    private fun findHistoryMatchIndex(detected: DetectedBoard): Int {
        for (i in history.size - 2 downTo 0) {
            if (vision.matchesObservedColors(history[i].board, detected, userIsWhite)) {
                return i
            }
        }
        return -1
    }

    private fun advanceSnapshot(
        prev: BoardSnapshot,
        move: MoveResult,
        nextSideIsWhite: Boolean,
        actualBoard: Map<String, Char>
    ): BoardSnapshot {
        val nextCastling = prev.castlingRights.updateForMove(move.from, move.to)
        val nextEp = ChessBoardState.enPassantTargetAfter(move)
        val nextFullmove = if (move.piece.isLowerCase()) prev.fullmoveNumber + 1 else prev.fullmoveNumber
        return BoardSnapshot(
            board = HashMap(actualBoard),
            sideToMoveIsWhite = nextSideIsWhite,
            castlingRights = nextCastling,
            enPassantTarget = nextEp,
            fullmoveNumber = nextFullmove
        )
    }

    private fun recordSnapshot(snapshot: BoardSnapshot) {
        currentSnapshot = snapshot
        history.addLast(snapshot)
        while (history.size > MAX_HISTORY_SIZE) {
            history.removeFirst()
        }
    }

    private fun evaluateUserMoveAsync(snapshotBeforeMove: BoardSnapshot, userMove: MoveResult) {
        val overlay = OverlayService.instance ?: return
        if (!overlay.isAssistanceActive) return

        val gen = evaluationGeneration.incrementAndGet()
        val moverColor = if (userMove.piece.isUpperCase()) 'w' else 'b'
        val fenBefore = ChessBoardState.toFen(
            board = snapshotBeforeMove.board,
            activeColor = moverColor,
            castlingRights = snapshotBeforeMove.castlingRights,
            enPassantTarget = snapshotBeforeMove.enPassantTarget,
            fullmoveNumber = snapshotBeforeMove.fullmoveNumber
        )

        trackerScope.launch {
            overlay.setThinking(true)
            val result = engine.findBestMove(fenBefore, movetimeMs = ENGINE_MOVETIME_MS)

            if (gen != evaluationGeneration.get()) {
                Log.d(TAG, "Discarding stale user-move evaluation (gen=$gen)")
                return@launch
            }
            overlay.setThinking(false)

            if (result == null) {
                Log.w(TAG, "No engine result returned for FEN: $fenBefore")
                return@launch
            }

            val isBestMove = userMove.uci.equals(result.bestMoveUci, ignoreCase = true)
            Log.i(TAG, "Move evaluated: bestMove=${result.bestMoveUci}, userMove=${userMove.uci}, isBest=$isBestMove, FEN=$fenBefore")

            val fromSq = if (isBestMove) userMove.from else result.from
            val toSq = if (isBestMove) userMove.to else result.to
            overlay.setLatestReview(MoveReview(fromSq, toSq, isBestMove, userMove.uci, result.bestMoveUci))
        }
    }

    private fun evaluateSnapshotAsync(
        snapshot: BoardSnapshot,
        isBestHighlight: Boolean,
        onResult: ((MoveReview) -> Unit)? = null
    ) {
        val overlay = OverlayService.instance ?: return
        if (!overlay.isAssistanceActive) return

        val gen = evaluationGeneration.incrementAndGet()
        val opId = activeOpeningIdForCurrentColor()
        val varId = selectedVariationId

        if (opId != null) {
            val bookMatch = OpeningBook.findBookMove(context, snapshot, opId, varId)
            if (bookMatch != null) {
                Log.i(TAG, "Book move matched: ${bookMatch.opening.name} / ${bookMatch.variation.name} -> ${bookMatch.uci} (${bookMatch.san})")
                val rev = MoveReview(
                    fromSquare = bookMatch.from,
                    toSquare = bookMatch.to,
                    isBestMove = true,
                    userMoveUci = "",
                    bestMoveUci = bookMatch.uci,
                    isBookMove = true,
                    isOutOfBook = false,
                    label = bookMatch.displayLabel
                )
                if (onResult != null) {
                    onResult(rev)
                } else {
                    overlay.setLatestReview(rev)
                }
                return
            }
        }

        val activeColor = if (snapshot.sideToMoveIsWhite) 'w' else 'b'
        val fen = ChessBoardState.toFen(
            board = snapshot.board,
            activeColor = activeColor,
            castlingRights = snapshot.castlingRights,
            enPassantTarget = snapshot.enPassantTarget,
            fullmoveNumber = snapshot.fullmoveNumber
        )
        val shouldShowOutOfBook = opId != null && snapshot.fullmoveNumber <= 12 && !hasShownOutOfBook

        trackerScope.launch {
            overlay.setThinking(true)
            val result = engine.findBestMove(fen, movetimeMs = ENGINE_MOVETIME_MS)

            if (gen != evaluationGeneration.get()) {
                Log.d(TAG, "Discarding stale live evaluation (gen=$gen)")
                return@launch
            }
            overlay.setThinking(false)

            if (result != null) {
                val outOfBook = shouldShowOutOfBook && !hasShownOutOfBook
                if (outOfBook) {
                    hasShownOutOfBook = true
                }
                Log.i(TAG, "Live position evaluated ($activeColor): bestMove=${result.bestMoveUci} (from ${result.from} to ${result.to}), outOfBook=$outOfBook")
                val rev = MoveReview(
                    fromSquare = result.from,
                    toSquare = result.to,
                    isBestMove = isBestHighlight,
                    userMoveUci = "",
                    bestMoveUci = result.bestMoveUci,
                    isBookMove = false,
                    isOutOfBook = outOfBook,
                    label = if (outOfBook) "Out of book · Stockfish" else null
                )
                if (onResult != null) {
                    onResult(rev)
                } else {
                    overlay.setLatestReview(rev)
                }
            }
        }
    }
}
