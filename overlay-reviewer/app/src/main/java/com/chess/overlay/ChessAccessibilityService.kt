package com.chess.overlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class ChessAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ChessAccessibilityService? = null
            private set

        private const val MAX_HISTORY_SIZE = 300
        private const val POLL_INTERVAL_MS = 300L
        private const val ENGINE_MOVETIME_MS = 450
    }

    private val tag = "ChessA11yService"
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Default + serviceJob)
    private val scanTrigger = Channel<Unit>(Channel.CONFLATED)

    private var engine: ChessEngine? = null
    private var currentSnapshot: BoardSnapshot? = null
    private val history = ArrayDeque<BoardSnapshot>()

    @Volatile
    private var userIsWhite = true
    @Volatile
    private var orientationLocked = false
    @Volatile
    private var turnKnown = false

    // Board bounding rectangle (default to full width square centered vertically on 1080x2400)
    @Volatile
    private var boardBounds: Rect = Rect(0, 733, 1080, 1813)

    // Cache of screen bounds for each square ("e2" -> Rect)
    private val squareBounds = mutableMapOf<String, Rect>()

    private var scannerJob: Job? = null
    @Volatile
    private var isUndoPending = false
    private val scanMutex = Mutex()
    private val evaluationGeneration = AtomicLong(0L)

    @Volatile
    var timingMode: PreferencesManager.TimingMode = PreferencesManager.TimingMode.AFTER_TURN

    @Volatile
    var hasActiveBoard: Boolean = false
        private set

    private var consecutiveNoBoardScans = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        timingMode = PreferencesManager.getTimingMode(this)
        Log.i(tag, "ChessAccessibilityService connected, timingMode=$timingMode")
        engine = ChessEngine(applicationContext)
        serviceScope.launch {
            engine?.startEngine()
        }

        scannerJob?.cancel()
        scannerJob = serviceScope.launch {
            while (isActive) {
                withTimeoutOrNull(POLL_INTERVAL_MS) {
                    scanTrigger.receive()
                }
                try {
                    scanCurrentBoard()
                } catch (e: Exception) {
                    Log.e(tag, "Error in scan ticker", e)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        if (pkg == packageName) return

        if (!isTargetChessPackage(pkg)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && hasActiveBoard) {
                scanTrigger.trySend(Unit)
            }
            return
        }

        // Check for explicit Undo / Back button clicks in Chess.com
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (isUndoOrBackClick(event)) {
                Log.i(tag, "Undo/Back clicked by user!")
                isUndoPending = true
                evaluationGeneration.incrementAndGet()
                OverlayService.instance?.clearReview()
                OverlayService.instance?.dismissHighlight()
            }
        }

        scanTrigger.trySend(Unit)
    }

    private fun isTargetChessPackage(pkg: String): Boolean {
        return pkg == "com.chess" || (pkg.startsWith("com.chess.") && pkg != "com.chess.overlay")
    }

    private fun isUndoOrBackClick(event: AccessibilityEvent): Boolean {
        val text = event.text.joinToString(" ")
        val desc = event.contentDescription?.toString() ?: ""
        if (matchesUndoLabel(text) || matchesUndoLabel(desc)) return true

        val source = event.source ?: return false
        val rid = source.viewIdResourceName ?: ""
        if (rid.contains("backControl", ignoreCase = true) || rid.contains("undo", ignoreCase = true)) {
            return true
        }
        return containsUndoText(source, depth = 0)
    }

    private fun containsUndoText(node: AccessibilityNodeInfo, depth: Int): Boolean {
        val t = node.text?.toString() ?: ""
        val d = node.contentDescription?.toString() ?: ""
        if (matchesUndoLabel(t) || matchesUndoLabel(d)) return true
        if (depth >= 2) return false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (containsUndoText(child, depth + 1)) return true
        }
        return false
    }

    private fun matchesUndoLabel(label: String): Boolean {
        return label.contains("undo", ignoreCase = true) ||
            label.trim().equals("back", ignoreCase = true)
    }

    private suspend fun scanCurrentBoard() {
        if (!scanMutex.tryLock()) return

        try {
            val activePkg = rootInActiveWindow?.packageName?.toString() ?: ""
            val isChessInForeground = isTargetChessPackage(activePkg)

            val roots = mutableListOf<AccessibilityNodeInfo>()
            if (isChessInForeground) {
                rootInActiveWindow?.let { roots.add(it) }
            }
            if (isChessInForeground || activePkg.isEmpty()) {
                try {
                    for (win in windows) {
                        val r = win.root ?: continue
                        val pkg = r.packageName?.toString() ?: ""
                        if (isTargetChessPackage(pkg) && !roots.contains(r)) {
                            roots.add(r)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(tag, "Error accessing windows", e)
                }
            }

            if (roots.isEmpty()) {
                onNoBoardDetected(leftChessApp = true)
                return
            }

            val squares = mutableMapOf<String, Char>()
            val boundsMap = mutableMapOf<String, Rect>()

            for (root in roots) {
                try {
                    findChessSquares(root, squares, boundsMap)
                } catch (e: Exception) {
                    Log.e(tag, "Error traversing node tree", e)
                }
            }

            // If no board squares exist in Chess.com (e.g., user exited the game to menus), hide overlay.
            if (squares.isEmpty()) {
                onNoBoardDetected(leftChessApp = false)
                return
            }

            // Require a valid chess board (1 king each, <=32 pieces, no pawns on rank 1/8)
            if (!ChessBoardState.isValidBoardState(squares)) {
                return
            }

            consecutiveNoBoardScans = 0
            if (!hasActiveBoard) {
                hasActiveBoard = true
                OverlayService.instance?.setBoardVisible(true)
            }

            // Calibrate board bounds from valid square rects
            calibrateBoardBounds(boundsMap)

            val isStartPos = ChessBoardState.isStartingPosition(squares)

            // Detect or re-detect orientation at starting position or when unlocked with enough pieces
            if (isStartPos || (!orientationLocked && squares.size >= 24)) {
                val detected = detectOrientation(squares, boundsMap)
                if (detected != null) {
                    if (!orientationLocked || userIsWhite != detected) {
                        userIsWhite = detected
                        Log.i(tag, "Board orientation locked: userIsWhite=$userIsWhite")
                    }
                    orientationLocked = true
                }
            }

            // Fill any missing square bounds from calibrated grid
            val bb = boardBounds
            for (file in 'a'..'h') {
                for (rank in '1'..'8') {
                    val sq = "$file$rank"
                    if (!boundsMap.containsKey(sq)) {
                        boundsMap[sq] = ChessBoardState.getSquareRect(sq, bb.left, bb.top, bb.right, bb.bottom, userIsWhite)
                    }
                }
            }

            synchronized(squareBounds) {
                squareBounds.clear()
                squareBounds.putAll(boundsMap)
            }

            val prev = currentSnapshot

            // 1. Exact starting position
            if (isStartPos) {
                if (prev == null || prev.board != squares) {
                    Log.i(tag, "Starting position detected (userIsWhite=$userIsWhite)")
                    resetGameState(squares, sideToMoveIsWhite = true, knownTurn = true)
                    OverlayService.instance?.clearReview()
                    OverlayService.instance?.dismissHighlight()
                    if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN && userIsWhite) {
                        evaluateSnapshotAsync(currentSnapshot!!, isBestHighlight = true)
                    }
                }
                return
            }

            // 2. First time attaching mid-game
            if (prev == null) {
                val initial = BoardSnapshot(
                    board = HashMap(squares),
                    sideToMoveIsWhite = userIsWhite,
                    castlingRights = CastlingRights.fromBoard(squares),
                    enPassantTarget = null,
                    fullmoveNumber = 1
                )
                currentSnapshot = initial
                history.clear()
                history.addLast(initial)
                turnKnown = false
                Log.i(tag, "Initial board recorded mid-game with ${squares.size} pieces (userIsWhite=$userIsWhite)")
                if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN && userIsWhite) {
                    evaluateSnapshotAsync(initial, isBestHighlight = true)
                }
                return
            }

            // No change
            if (prev.board == squares) {
                return
            }

            // 3. Check if board matches an earlier snapshot in history (reliable 1-ply / 2-ply Undo detection)
            val undoIdx = findHistoryMatchIndex(squares)
            if (undoIdx != -1) {
                Log.i(tag, "Undo detected via history snapshot (popping ${history.size - 1 - undoIdx} ply)")
                while (history.size - 1 > undoIdx) {
                    history.removeLast()
                }
                val restored = history.last()
                currentSnapshot = restored
                turnKnown = true
                isUndoPending = false
                evaluationGeneration.incrementAndGet()
                OverlayService.instance?.clearReview()
                OverlayService.instance?.dismissHighlight()
                if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN && restored.sideToMoveIsWhite == userIsWhite) {
                    evaluateSnapshotAsync(restored, isBestHighlight = true)
                }
                return
            }

            // 4. Explicit Undo or piece count increased from pre-history state
            if (isUndoPending || squares.size > prev.board.size) {
                Log.i(tag, "Undo detected (explicit/piece increase). Updating state without evaluating.")
                isUndoPending = false
                evaluationGeneration.incrementAndGet()
                OverlayService.instance?.clearReview()
                OverlayService.instance?.dismissHighlight()
                val restored = BoardSnapshot(
                    board = HashMap(squares),
                    sideToMoveIsWhite = userIsWhite,
                    castlingRights = CastlingRights.fromBoard(squares),
                    enPassantTarget = null,
                    fullmoveNumber = prev.fullmoveNumber
                )
                currentSnapshot = restored
                history.clear()
                history.addLast(restored)
                turnKnown = false
                if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                    evaluateSnapshotAsync(restored, isBestHighlight = true)
                }
                return
            }

            // 5. Single move detection (strictly validated)
            val userMove = ChessBoardState.detectMove(prev.board, squares, moverIsWhite = userIsWhite)
            val opponentMove = ChessBoardState.detectMove(prev.board, squares, moverIsWhite = !userIsWhite)

            if (userMove != null && opponentMove == null) {
                Log.i(tag, "User move detected: ${userMove.uci} (piece: ${userMove.piece})")
                val nextSnap = advanceSnapshot(prev, userMove, nextSideIsWhite = !userIsWhite, actualBoard = squares)
                recordSnapshot(nextSnap)
                turnKnown = true
                OverlayService.instance?.dismissHighlight()

                if (timingMode == PreferencesManager.TimingMode.AFTER_TURN) {
                    evaluateUserMoveAsync(prev, userMove)
                } else {
                    evaluationGeneration.incrementAndGet()
                    OverlayService.instance?.clearReview()
                }
                return
            }

            if (opponentMove != null && userMove == null) {
                Log.i(tag, "Opponent moved: ${opponentMove.uci} (piece: ${opponentMove.piece})")
                val nextSnap = advanceSnapshot(prev, opponentMove, nextSideIsWhite = userIsWhite, actualBoard = squares)
                recordSnapshot(nextSnap)
                turnKnown = true

                if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                    Log.i(tag, "Opponent moved in BEFORE_TURN mode: evaluating new position for user's turn")
                    OverlayService.instance?.clearReview()
                    evaluateSnapshotAsync(nextSnap, isBestHighlight = true)
                }
                return
            }

            // 6. Simultaneous two-move detection (e.g., fast bot replied before next 300ms poll)
            val expectedFirstIsWhite = if (turnKnown) prev.sideToMoveIsWhite else userIsWhite
            val twoMoves = ChessBoardState.detectTwoMoves(prev.board, squares, expectedFirstIsWhite)
                ?: if (!turnKnown) ChessBoardState.detectTwoMoves(prev.board, squares, !expectedFirstIsWhite) else null

            if (twoMoves != null) {
                val (firstMove, secondMove) = twoMoves
                val firstIsWhite = firstMove.piece.isUpperCase()
                val midBoard = ChessBoardState.applyMove(prev.board, firstMove)
                val midSnap = advanceSnapshot(prev, firstMove, nextSideIsWhite = !firstIsWhite, actualBoard = midBoard)
                val finalSnap = advanceSnapshot(midSnap, secondMove, nextSideIsWhite = firstIsWhite, actualBoard = squares)
                recordSnapshot(midSnap)
                recordSnapshot(finalSnap)
                turnKnown = true
                Log.i(tag, "Two consecutive moves detected: ${firstMove.uci} then ${secondMove.uci}")

                if (timingMode == PreferencesManager.TimingMode.AFTER_TURN) {
                    if (firstIsWhite == userIsWhite) {
                        evaluateUserMoveAsync(prev, firstMove)
                    } else {
                        evaluateUserMoveAsync(midSnap, secondMove)
                    }
                } else {
                    if (finalSnap.sideToMoveIsWhite == userIsWhite) {
                        evaluateSnapshotAsync(finalSnap, isBestHighlight = true)
                    } else {
                        evaluationGeneration.incrementAndGet()
                        OverlayService.instance?.clearReview()
                    }
                }
                return
            }

            // 7. Board reset / new game (> 4 squares changed and not a 2-move pair)
            if (ChessBoardState.isBoardResetOrNewGame(prev.board, squares)) {
                Log.i(tag, "Board reset or new game detected (>4 squares changed). Resetting orientation & state.")
                orientationLocked = false
                val detected = if (squares.size >= 24) detectOrientation(squares, boundsMap) else null
                if (detected != null) {
                    userIsWhite = detected
                    orientationLocked = true
                    Log.i(tag, "Re-locked orientation on reset: userIsWhite=$userIsWhite")
                }
                resetGameState(squares, sideToMoveIsWhite = userIsWhite, knownTurn = false)
                OverlayService.instance?.clearReview()
                OverlayService.instance?.dismissHighlight()
                if (timingMode == PreferencesManager.TimingMode.BEFORE_TURN && userIsWhite) {
                    evaluateSnapshotAsync(currentSnapshot!!, isBestHighlight = true)
                }
                return
            }

            // Mid-animation frame: do not overwrite currentSnapshot
            Log.d(tag, "Board changed but move not identified yet (possibly mid-animation)")
        } finally {
            scanMutex.unlock()
        }
    }

    private fun onNoBoardDetected(leftChessApp: Boolean) {
        consecutiveNoBoardScans++
        // Hide immediately when leaving Chess.com, or after 2 scans (~600ms) when in Chess.com menus
        val threshold = if (leftChessApp) 1 else 2
        if (consecutiveNoBoardScans < threshold) return

        if (hasActiveBoard) {
            Log.i(tag, "Chess board no longer visible (leftChessApp=$leftChessApp); hiding overlay")
            hasActiveBoard = false
            OverlayService.instance?.setBoardVisible(false)
        }

        if (!leftChessApp && currentSnapshot != null) {
            Log.i(tag, "Exited game screen inside Chess.com; clearing game state")
            evaluationGeneration.incrementAndGet()
            currentSnapshot = null
            history.clear()
            orientationLocked = false
            turnKnown = false
            isUndoPending = false
            OverlayService.instance?.clearReview()
        }
    }

    private fun calibrateBoardBounds(boundsMap: Map<String, Rect>) {
        if (boundsMap.size < 56) return
        var minL = Int.MAX_VALUE
        var minT = Int.MAX_VALUE
        var maxR = Int.MIN_VALUE
        var maxB = Int.MIN_VALUE

        for (r in boundsMap.values) {
            if (r.width() <= 0 || r.height() <= 0) continue
            if (r.left < minL) minL = r.left
            if (r.top < minT) minT = r.top
            if (r.right > maxR) maxR = r.right
            if (r.bottom > maxB) maxB = r.bottom
        }

        val w = maxR - minL
        val h = maxB - minT
        if (w >= 240 && h >= 240 && abs(w - h) <= w / 6) {
            boardBounds = Rect(minL, minT, maxR, maxB)
        }
    }

    private fun detectOrientation(squares: Map<String, Char>, boundsMap: Map<String, Rect>): Boolean? {
        var whiteSumY = 0L
        var whiteCount = 0
        var blackSumY = 0L
        var blackCount = 0

        for ((sq, piece) in squares) {
            val r = boundsMap[sq] ?: continue
            if (piece.isUpperCase()) {
                whiteSumY += r.centerY()
                whiteCount++
            } else {
                blackSumY += r.centerY()
                blackCount++
            }
        }

        if (whiteCount == 0 || blackCount == 0) return null
        return (whiteSumY / whiteCount) > (blackSumY / blackCount)
    }

    private fun resetGameState(squares: Map<String, Char>, sideToMoveIsWhite: Boolean, knownTurn: Boolean) {
        evaluationGeneration.incrementAndGet()
        isUndoPending = false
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
        serviceScope.launch {
            engine?.newGame()
        }
    }

    private fun findHistoryMatchIndex(squares: Map<String, Char>): Int {
        for (i in history.size - 2 downTo 0) {
            if (history[i].board == squares) {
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

        serviceScope.launch {
            overlay.setThinking(true)
            val result = engine?.findBestMove(fenBefore, movetimeMs = ENGINE_MOVETIME_MS)

            if (gen != evaluationGeneration.get()) {
                Log.d(tag, "Discarding stale user-move evaluation (gen=$gen)")
                return@launch
            }
            overlay.setThinking(false)

            if (result == null) {
                Log.w(tag, "No engine result returned for FEN: $fenBefore")
                return@launch
            }

            val isBestMove = userMove.uci.equals(result.bestMoveUci, ignoreCase = true)
            Log.i(tag, "Move evaluated: bestMove=${result.bestMoveUci}, userMove=${userMove.uci}, isBest=$isBestMove, FEN=$fenBefore")

            val fromSq = if (isBestMove) userMove.from else result.from
            val toSq = if (isBestMove) userMove.to else result.to

            overlay.setLatestReview(MoveReview(fromSq, toSq, isBestMove, userMove.uci, result.bestMoveUci))
        }
    }

    /**
     * Fallback live evaluation for the current board position when the user taps the bubble
     * before a move review or hint has been computed.
     */
    fun evaluateCurrentBoardForReview(onResult: (MoveReview) -> Unit) {
        serviceScope.launch {
            val snap = scanMutex.withLock { currentSnapshot }
            if (snap != null) {
                evaluateSnapshotAsync(snap, isBestHighlight = (timingMode == PreferencesManager.TimingMode.BEFORE_TURN), onResult = onResult)
            } else {
                scanCurrentBoard()
                val rescanned = scanMutex.withLock { currentSnapshot }
                if (rescanned != null) {
                    evaluateSnapshotAsync(rescanned, isBestHighlight = (timingMode == PreferencesManager.TimingMode.BEFORE_TURN), onResult = onResult)
                }
            }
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
        val activeColor = if (snapshot.sideToMoveIsWhite) 'w' else 'b'
        val fen = ChessBoardState.toFen(
            board = snapshot.board,
            activeColor = activeColor,
            castlingRights = snapshot.castlingRights,
            enPassantTarget = snapshot.enPassantTarget,
            fullmoveNumber = snapshot.fullmoveNumber
        )

        serviceScope.launch {
            overlay.setThinking(true)
            val result = engine?.findBestMove(fen, movetimeMs = ENGINE_MOVETIME_MS)

            if (gen != evaluationGeneration.get()) {
                Log.d(tag, "Discarding stale live evaluation (gen=$gen)")
                return@launch
            }
            overlay.setThinking(false)

            if (result != null) {
                Log.i(tag, "Live position evaluated ($activeColor): bestMove=${result.bestMoveUci} (from ${result.from} to ${result.to})")
                val rev = MoveReview(result.from, result.to, isBestMove = isBestHighlight, "", result.bestMoveUci)
                if (onResult != null) {
                    onResult(rev)
                } else {
                    overlay.setLatestReview(rev)
                }
            }
        }
    }

    fun getSquareBounds(sq: String): Rect {
        synchronized(squareBounds) {
            squareBounds[sq]?.let { return it }
        }
        val bb = boardBounds
        return ChessBoardState.getSquareRect(sq, bb.left, bb.top, bb.right, bb.bottom, userIsWhite)
    }

    private fun findChessSquares(
        node: AccessibilityNodeInfo,
        outSquares: MutableMap<String, Char>,
        outBounds: MutableMap<String, Rect>
    ) {
        val desc = node.contentDescription?.toString()
        if (!desc.isNullOrEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val sq = ChessBoardState.parseSquare(desc, rect)
            if (sq != null) {
                outBounds[sq.square] = sq.bounds
                if (sq.piece != null) {
                    outSquares[sq.square] = sq.piece
                }
                return
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            findChessSquares(child, outSquares, outBounds)
        }
    }

    override fun onInterrupt() {
        Log.w(tag, "ChessAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
        scannerJob?.cancel()
        serviceJob.cancel()
        scanTrigger.close()
        engine?.stopEngine()
    }
}
