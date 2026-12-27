package com.chess.overlay.review

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.chess.overlay.ChessEngine
import com.chess.overlay.OpeningBook
import com.chess.overlay.PreferencesManager
import com.chess.overlay.R
import com.chess.overlay.databinding.ActivityGameReviewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class GameReviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FETCH_LATEST = "fetch_latest"
        const val EXTRA_PGN_TOKEN = "extra_pgn_token"
        const val EXTRA_GAME_ID = "extra_game_id"
        const val EXTRA_USERNAME = "extra_username"

        private const val KEY_SAVED_GAME_ID = "saved_game_id"
        private const val KEY_SAVED_PLY = "saved_ply"
        private const val KEY_SAVED_FLIPPED = "saved_flipped"
        private const val KEY_SAVED_SHOWING_SUMMARY = "saved_showing_summary"
        private const val KEY_SAVED_SHOW_BEST = "saved_show_best"
        private const val KEY_SAVED_EXPLAIN_EXPANDED = "saved_explain_expanded"

        fun launchLatest(context: Context, username: String? = null) {
            val intent = Intent(context, GameReviewActivity::class.java).apply {
                putExtra(EXTRA_FETCH_LATEST, true)
                putExtra(EXTRA_USERNAME, username ?: PreferencesManager.getChessComUsername(context))
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun launchWithPgn(context: Context, pgn: String, gameId: String? = null, username: String? = null) {
            val token = ReviewCache.stagePendingPgn(context, pgn)
            val intent = Intent(context, GameReviewActivity::class.java).apply {
                putExtra(EXTRA_PGN_TOKEN, token)
                if (!gameId.isNullOrBlank()) putExtra(EXTRA_GAME_ID, gameId)
                putExtra(EXTRA_USERNAME, username ?: PreferencesManager.getChessComUsername(context))
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private enum class ReviewMode {
        NORMAL, BEST_PREVIEW, RETRY, SHOW_LINE, LIVE_BRANCH
    }

    /**
     * Represents a live explored move played directly on the board (either side),
     * complete with real-time Stockfish evaluation and classification badge.
     */
    private data class LiveMoveNode(
        val move: AnalyzedMove,
        val prevOppEpLoss: Double,
        val isEvaluated: Boolean,
        val bestMoveCpForMover: Int?,
        val bestMateForMover: Int?,
        val afterCpWhite: Int?,
        val afterMateWhite: Int?,
        val afterBestUci: String?,
        val afterPvUci: List<String>
    )

    private lateinit var binding: ActivityGameReviewBinding
    private lateinit var viewModel: GameReviewViewModel
    private var report: GameReviewReport? = null
    private var boardSnapshots: List<Map<String, Char>> = emptyList()
    private var currentPly: Int = 0
    private var flipped: Boolean = false
    private var showBestArrowOverride: Boolean = true
    private var showingSummary: Boolean = true
    private var explainExpanded: Boolean = false
    private var mode: ReviewMode = ReviewMode.NORMAL
    private var isInitialEvalRender: Boolean = true

    // Interactive board & live dual-side play state
    private var activeFen: String = ""
    private var selectedSquare: String? = null
    private var legalTargets: List<PgnParser.LegalMove> = emptyList()
    private val liveBranch = ArrayList<LiveMoveNode>()
    private var liveEngine: ChessEngine? = null
    private var liveEvalJob: Job? = null
    private var liveEvalSeq: Long = 0L
    private val uciRegex = Regex("^[a-h][1-8][a-h][1-8][qrbn]?$")

    // Jobs
    private var analysisJob: Job? = null
    private var showLineJob: Job? = null
    private var fastForwardJob: Job? = null
    private var showLineFinished: Boolean = false

    // Horizontal move strip views with O(1) highlight updates
    private val moveChipViews = HashMap<Int, TextView>()
    private var lastHighlightedPly: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGameReviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewModel = ViewModelProvider(this)[GameReviewViewModel::class.java]

        ViewCompat.setOnApplyWindowInsetsListener(binding.reviewRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        setupControls()

        val vmReport = viewModel.report
        if (vmReport != null && viewModel.boardSnapshots.isNotEmpty()) {
            currentPly = viewModel.currentPly
            flipped = viewModel.flipped
            showBestArrowOverride = viewModel.showBestArrowOverride
            showingSummary = viewModel.showingSummary
            explainExpanded = viewModel.explainExpanded
            onReportReady(
                vmReport,
                viewModel.boardSnapshots,
                fromCache = viewModel.fromCache,
                restoreState = true
            )
            return
        }

        val savedGameId = savedInstanceState?.getString(KEY_SAVED_GAME_ID)
        if (!savedGameId.isNullOrBlank()) {
            currentPly = savedInstanceState.getInt(KEY_SAVED_PLY, 0)
            flipped = savedInstanceState.getBoolean(KEY_SAVED_FLIPPED, false)
            showingSummary = savedInstanceState.getBoolean(KEY_SAVED_SHOWING_SUMMARY, true)
            showBestArrowOverride = savedInstanceState.getBoolean(KEY_SAVED_SHOW_BEST, true)
            explainExpanded = savedInstanceState.getBoolean(KEY_SAVED_EXPLAIN_EXPANDED, false)
            restoreFromCacheAfterProcessDeath(savedGameId)
            return
        }

        startLoadingAndReview()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        report?.let {
            outState.putString(KEY_SAVED_GAME_ID, it.gameId)
            outState.putInt(KEY_SAVED_PLY, currentPly)
            outState.putBoolean(KEY_SAVED_FLIPPED, flipped)
            outState.putBoolean(KEY_SAVED_SHOWING_SUMMARY, showingSummary)
            outState.putBoolean(KEY_SAVED_SHOW_BEST, showBestArrowOverride)
            outState.putBoolean(KEY_SAVED_EXPLAIN_EXPANDED, explainExpanded)
        }
    }

    private fun restoreFromCacheAfterProcessDeath(gameId: String) {
        binding.loadingOverlay.visibility = View.VISIBLE
        binding.summaryPage.visibility = View.GONE
        binding.reviewPage.visibility = View.GONE
        binding.tvLoadingStatus.text = "Restoring saved review..."
        analysisJob = lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) {
                ReviewCache.load(this@GameReviewActivity, gameId)
            }
            if (cached == null) {
                currentPly = 0
                showingSummary = true
                showBestArrowOverride = true
                explainExpanded = false
                viewModel.explainExpanded = false
                val hadTokenOnly = !intent.getStringExtra(EXTRA_PGN_TOKEN).isNullOrBlank() &&
                    !intent.getBooleanExtra(EXTRA_FETCH_LATEST, false)
                if (hadTokenOnly) {
                    Toast.makeText(this@GameReviewActivity, "Saved review expired — please reopen the game", Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
                startLoadingAndReview()
                return@launch
            }
            val resolvedOpening = withContext(Dispatchers.IO) {
                cached.openingName.ifBlank { EcoLookup.lookup(this@GameReviewActivity, cached.eco) }
            }
            val snaps = withContext(Dispatchers.Default) {
                val list = ArrayList<Map<String, Char>>(cached.moves.size + 1)
                list.add(safeStateFromFen(cached.startingFen)?.board ?: emptyMap())
                for (m in cached.moves) {
                    list.add(safeStateFromFen(m.fenAfter)?.board ?: emptyMap())
                }
                list
            }
            onReportReady(
                cached.copy(openingName = resolvedOpening),
                snaps,
                fromCache = true,
                restoreState = true
            )
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun safeStateFromFen(fen: String): PgnParser.InternalState? {
        return try {
            PgnParser.parseFenState(fen)
        } catch (_: Exception) {
            null
        }
    }

    private fun pieceDrawableRes(piece: Char): Int = when (piece) {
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

    private fun setupControls() {
        binding.btnCancelLoading.setOnClickListener {
            analysisJob?.cancel()
            finish()
        }
        binding.btnSummaryBack.setOnClickListener { finish() }
        binding.btnSummaryAnalysis.setOnClickListener {
            showReviewPage(currentPly)
        }
        binding.btnStartReview.setOnClickListener {
            showReviewPage(0)
        }
        binding.summaryEvalGraph.onPlyCommitted = { ply ->
            showReviewPage(ply)
        }

        binding.btnBackToSummary.setOnClickListener {
            cancelTransientJobs()
            clearLiveBranch()
            mode = ReviewMode.NORMAL
            explainExpanded = false
            viewModel.explainExpanded = false
            showSummaryPage()
        }
        binding.btnFlipBoard.setOnClickListener {
            flipped = !flipped
            viewModel.flipped = flipped
            when (mode) {
                ReviewMode.BEST_PREVIEW -> {
                    activeAnalyzedMove()?.let { renderBestMovePreview(it, animateMove = false) }
                        ?: renderActiveView(animateMove = false)
                }
                ReviewMode.RETRY -> {
                    startRetryMode()
                }
                ReviewMode.SHOW_LINE -> {
                    showLineJob?.cancel()
                    showLineJob = null
                    showLineFinished = false
                    mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                    renderActiveView(animateMove = false)
                    updateExplainPanel()
                    updateActionButtonStates()
                }
                else -> {
                    updatePlayerStrips(currentBoardForDisplay())
                    renderActiveView(animateMove = false)
                }
            }
        }
        binding.btnReturnToGame.setOnClickListener {
            returnToGamePosition()
        }

        binding.btnPrev.setOnClickListener {
            cancelTransientJobs()
            if (liveBranch.isNotEmpty()) {
                undoLiveMove()
                return@setOnClickListener
            }
            if (mode == ReviewMode.BEST_PREVIEW || mode == ReviewMode.RETRY || mode == ReviewMode.SHOW_LINE) {
                mode = ReviewMode.NORMAL
            }
            jumpToPly(currentPly - 1, animate = true)
        }
        binding.btnPrev.setOnLongClickListener {
            cancelTransientJobs()
            clearLiveBranch()
            mode = ReviewMode.NORMAL
            jumpToPly(0, animate = false)
            true
        }
        binding.btnNext.setOnClickListener {
            cancelTransientJobs()
            if (liveBranch.isNotEmpty()) {
                returnToGamePosition()
                return@setOnClickListener
            }
            if (mode == ReviewMode.BEST_PREVIEW || mode == ReviewMode.RETRY || mode == ReviewMode.SHOW_LINE) {
                mode = ReviewMode.NORMAL
            }
            jumpToPly(currentPly + 1, animate = true)
        }
        binding.btnNext.setOnLongClickListener {
            cancelTransientJobs()
            clearLiveBranch()
            mode = ReviewMode.NORMAL
            jumpToPly(report?.moves?.size ?: 0, animate = false)
            true
        }

        // Big green Next button: animates rapidly move-by-move to the next key-moment badge!
        binding.btnKeyNext.setOnClickListener {
            animateToNextKeyMoment()
        }

        // Exact 3 Chess.com Android options: Explain, Best, Retry
        binding.btnExplain.setOnClickListener {
            cancelFastForward()
            explainExpanded = !explainExpanded
            viewModel.explainExpanded = explainExpanded
            if (!explainExpanded && mode == ReviewMode.SHOW_LINE) {
                showLineJob?.cancel()
                showLineJob = null
                showLineFinished = false
                mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                renderActiveView(animateMove = false)
            }
            updateExplainPanel()
            updateActionButtonStates()
        }

        binding.btnShowLine.setOnClickListener {
            cancelFastForward()
            if (mode == ReviewMode.SHOW_LINE) {
                showLineJob?.cancel()
                showLineJob = null
                showLineFinished = false
                mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                renderActiveView(animateMove = false)
                updateExplainPanel()
                updateActionButtonStates()
            } else {
                startShowLineMode()
            }
        }

        binding.btnBestMove.setOnClickListener {
            cancelTransientJobs()
            val move = activeAnalyzedMove() ?: return@setOnClickListener
            if (move.bestMoveUci.isNullOrBlank()) {
                Toast.makeText(this, "Best move already played", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (mode == ReviewMode.BEST_PREVIEW) {
                mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                renderActiveView(animateMove = false)
            } else {
                mode = ReviewMode.BEST_PREVIEW
                renderBestMovePreview(move)
            }
            updateExplainPanel()
            updateActionButtonStates()
        }

        binding.btnRetry.setOnClickListener {
            cancelTransientJobs()
            if (mode == ReviewMode.RETRY) {
                mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                renderActiveView(animateMove = false)
                updateExplainPanel()
                updateActionButtonStates()
            } else {
                startRetryMode()
            }
        }

        binding.reviewBoard.onSquareTapped = { square ->
            handleBoardSquareTap(square)
        }
    }

    private fun startLoadingAndReview() {
        val fetchLatest = intent.getBooleanExtra(EXTRA_FETCH_LATEST, false)
        val pgnToken = intent.getStringExtra(EXTRA_PGN_TOKEN)
        val gameIdHint = intent.getStringExtra(EXTRA_GAME_ID)
        val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty().trim()
        val speed = PreferencesManager.getReviewSpeed(this)

        binding.loadingOverlay.visibility = View.VISIBLE
        binding.summaryPage.visibility = View.GONE
        binding.reviewPage.visibility = View.GONE
        binding.tvLoadingHint.text = "${speed.label} mode (${speed.etaLabel})"

        analysisJob = lifecycleScope.launch {
            try {
                val pgnToUse: String
                val idHint: String?

                if (!pgnToken.isNullOrBlank()) {
                    val staged = withContext(Dispatchers.IO) {
                        ReviewCache.consumePendingPgn(this@GameReviewActivity, pgnToken)
                    }
                    if (staged.isNullOrBlank()) {
                        Toast.makeText(this@GameReviewActivity, "Could not load staged game PGN", Toast.LENGTH_LONG).show()
                        finish()
                        return@launch
                    }
                    pgnToUse = staged
                    idHint = gameIdHint
                } else if (fetchLatest) {
                    if (username.isEmpty()) {
                        Toast.makeText(this@GameReviewActivity, "Enter your Chess.com username in settings first", Toast.LENGTH_LONG).show()
                        finish()
                        return@launch
                    }
                    binding.tvLoadingStatus.text = "Fetching latest game for $username..."
                    val latestRes = ChessComApiClient.fetchLatestGame(username)
                    val summary = latestRes.getOrElse { err ->
                        Toast.makeText(this@GameReviewActivity, err.message ?: "Failed to fetch game", Toast.LENGTH_LONG).show()
                        finish()
                        return@launch
                    }
                    pgnToUse = summary.pgn
                    idHint = summary.id
                } else {
                    Toast.makeText(this@GameReviewActivity, "No game provided for review", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }

                val parsedGame = try {
                    withContext(Dispatchers.Default) {
                        PgnParser.parse(pgnToUse, idHint)
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@GameReviewActivity, "Invalid PGN: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }

                if (parsedGame.moves.isEmpty()) {
                    Toast.makeText(this@GameReviewActivity, "This game has no moves to review", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }

                binding.tvLoadingPlayers.text = "${parsedGame.whiteName} (${parsedGame.whiteElo}) vs ${parsedGame.blackName} (${parsedGame.blackElo})"

                val cached = withContext(Dispatchers.IO) {
                    ReviewCache.load(this@GameReviewActivity, parsedGame.id)
                }

                val finalReport = if (cached != null) {
                    cached
                } else {
                    binding.reviewProgressBar.max = parsedGame.moves.size
                    val reviewer = GameReviewer(this@GameReviewActivity)
                    reviewer.analyze(parsedGame, speed) { completed, total, statusText ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            binding.reviewProgressBar.max = total.coerceAtLeast(1)
                            binding.reviewProgressBar.progress = completed
                            binding.tvLoadingStatus.text = statusText
                        }
                    }
                }

                if (finalReport == null) {
                    Toast.makeText(this@GameReviewActivity, "Stockfish could not analyze this game", Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }

                val resolvedOpening = withContext(Dispatchers.IO) {
                    finalReport.openingName.ifBlank { EcoLookup.lookup(this@GameReviewActivity, finalReport.eco) }
                }
                val snaps = withContext(Dispatchers.Default) {
                    val list = ArrayList<Map<String, Char>>(finalReport.moves.size + 1)
                    list.add(safeStateFromFen(finalReport.startingFen)?.board ?: emptyMap())
                    for (m in finalReport.moves) {
                        list.add(safeStateFromFen(m.fenAfter)?.board ?: emptyMap())
                    }
                    list
                }

                flipped = username.isNotEmpty() && finalReport.blackName.equals(username, ignoreCase = true)
                onReportReady(finalReport.copy(openingName = resolvedOpening), snaps, fromCache = cached != null)
            } catch (_: CancellationException) {
                // Cancelled cleanly
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@GameReviewActivity, "Review error: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    private fun formatOpeningDisplay(eco: String, openingName: String): String {
        val e = eco.trim()
        val n = openingName.trim()
        return when {
            n.isBlank() -> e
            e.isBlank() -> n
            n.equals(e, ignoreCase = true) || n.startsWith("$e ", ignoreCase = true) -> n
            else -> "$e · $n"
        }
    }

    private fun onReportReady(
        loaded: GameReviewReport,
        snaps: List<Map<String, Char>>,
        fromCache: Boolean,
        restoreState: Boolean = false
    ) {
        report = loaded
        boardSnapshots = snaps
        currentPly = if (restoreState) currentPly.coerceIn(0, loaded.moves.size) else 0
        viewModel.report = loaded
        viewModel.boardSnapshots = snaps
        viewModel.fromCache = fromCache
        viewModel.flipped = flipped
        viewModel.currentPly = currentPly

        val openingDisplay = formatOpeningDisplay(loaded.eco, loaded.openingName)
        if (openingDisplay.isNotBlank()) {
            binding.tvSummaryOpening.visibility = View.VISIBLE
            binding.tvSummaryOpening.text = openingDisplay
        } else {
            binding.tvSummaryOpening.visibility = View.GONE
        }
        val metaParts = mutableListOf<String>()
        metaParts.add(if (fromCache) "Saved review" else "${loaded.speedLabel} review")
        if (loaded.timeControl.isNotBlank()) metaParts.add(loaded.timeControl)
        if (loaded.date.isNotBlank()) metaParts.add(loaded.date)
        if (loaded.result.isNotBlank()) metaParts.add(loaded.result)
        binding.tvSummaryMeta.text = metaParts.joinToString(" · ")
        binding.tvReviewMeta.text = "Game Review"

        binding.tvWhiteAccName.text = loaded.whiteName
        binding.tvBlackAccName.text = loaded.blackName
        binding.tvWhiteEloSub.text = "(${loaded.whiteElo})"
        binding.tvBlackEloSub.text = "(${loaded.blackElo})"

        val whiteWon = loaded.result == "1-0" || (loaded.result != "0-1" && loaded.whiteAccuracy > loaded.blackAccuracy)
        val blackWon = loaded.result == "0-1" || (loaded.result != "1-0" && loaded.blackAccuracy > loaded.whiteAccuracy)
        binding.whiteAvatarFrame.setBackgroundResource(if (whiteWon) R.drawable.bg_avatar_white_win else R.drawable.bg_avatar_white)
        binding.blackAvatarFrame.setBackgroundResource(if (blackWon) R.drawable.bg_avatar_black_win else R.drawable.bg_avatar_black)

        binding.tvWhiteAccValue.text = String.format(Locale.US, "%.1f", loaded.whiteAccuracy)
        binding.tvBlackAccValue.text = String.format(Locale.US, "%.1f", loaded.blackAccuracy)
        binding.tvWhiteGameRating.text = loaded.whiteEstimatedElo.toString()
        binding.tvBlackGameRating.text = loaded.blackEstimatedElo.toString()

        binding.summaryEvalGraph.setMoves(loaded.moves, currentPly)
        populateCountsTable(loaded)
        populatePhasesCard(loaded)
        populateMovesStrip(loaded)

        binding.loadingOverlay.visibility = View.GONE
        if (restoreState && !showingSummary) {
            showReviewPage(currentPly)
        } else {
            showSummaryPage()
        }
    }

    private fun showSummaryPage() {
        showingSummary = true
        viewModel.showingSummary = true
        binding.summaryEvalGraph.setCurrentPly(currentPly)
        binding.summaryPage.visibility = View.VISIBLE
        binding.reviewPage.visibility = View.GONE
    }

    private fun showReviewPage(ply: Int) {
        showingSummary = false
        viewModel.showingSummary = false
        binding.summaryPage.visibility = View.GONE
        binding.reviewPage.visibility = View.VISIBLE
        isInitialEvalRender = true
        jumpToPly(ply, animate = false)
    }

    private fun populateCountsTable(report: GameReviewReport) {
        val container = binding.countsContainer
        container.removeAllViews()

        for (cls in MoveClassification.entries) {
            val whiteCount = report.countFor(true, cls)
            val blackCount = report.countFor(false, cls)
            val firstPly = report.firstPlyFor(cls)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(40)
                setPadding(0, dp(4), 0, dp(4))
                if (firstPly != null) {
                    val tv = TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    foreground = ContextCompat.getDrawable(this@GameReviewActivity, tv.resourceId)
                    isClickable = true
                    isFocusable = true
                    contentDescription = "${cls.displayName}: White $whiteCount, Black $blackCount. Tap to jump."
                    setOnClickListener { showReviewPage(firstPly) }
                } else {
                    contentDescription = "${cls.displayName}: White 0, Black 0"
                }
            }

            val nameTv = TextView(this).apply {
                text = cls.displayName
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            }

            val rightGroup = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
            }

            val wTv = TextView(this).apply {
                text = whiteCount.toString()
                setTextColor(cls.badgeColor)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val badge = ImageView(this).apply {
                setImageResource(cls.iconRes)
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = makeCircleBg(cls.badgeColor)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            }

            val bTv = TextView(this).apply {
                text = blackCount.toString()
                setTextColor(cls.badgeColor)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            rightGroup.addView(wTv)
            rightGroup.addView(badge)
            rightGroup.addView(bTv)
            row.addView(nameTv)
            row.addView(rightGroup)
            container.addView(row)
        }
    }

    private fun populatePhasesCard(report: GameReviewReport) {
        val container = binding.phasesContainer
        container.removeAllViews()

        val phases = listOf(
            Triple("Opening", R.drawable.ic_phase_opening, report.whitePhases.opening to report.blackPhases.opening),
            Triple("Middlegame", R.drawable.ic_phase_middlegame, report.whitePhases.middlegame to report.blackPhases.middlegame),
            Triple("Endgame", R.drawable.ic_phase_endgame, report.whitePhases.endgame to report.blackPhases.endgame)
        )

        for ((label, _, grades) in phases) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(40)
                setPadding(0, dp(4), 0, dp(4))
            }

            val titleTv = TextView(this).apply {
                text = label
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            }

            val wWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            wWrap.addView(makePhaseBadge(grades.first))

            val bWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            bWrap.addView(makePhaseBadge(grades.second))

            row.addView(titleTv)
            row.addView(wWrap)
            row.addView(bWrap)
            container.addView(row)
        }
    }

    private fun makePhaseBadge(grade: PhaseGrade): View {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val iconRes = when (grade) {
            PhaseGrade.EXCELLENT -> R.drawable.ic_cls_best
            PhaseGrade.GOOD -> R.drawable.ic_cls_good
            PhaseGrade.OKAY -> R.drawable.ic_cls_inaccuracy
            PhaseGrade.POOR -> R.drawable.ic_cls_mistake
            PhaseGrade.NA -> 0
        }
        if (iconRes != 0) {
            val dot = ImageView(this).apply {
                setImageResource(iconRes)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = makeCircleBg(grade.color)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            }
            pill.addView(dot)
        } else {
            val tv = TextView(this).apply {
                text = "—"
                setTextColor(grade.color)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            }
            pill.addView(tv)
        }
        return pill
    }

    private fun makeInlineClsBadge(cls: MoveClassification): LayerDrawable? {
        val icon = ContextCompat.getDrawable(this, cls.iconRes)?.mutate() ?: return null
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(cls.badgeColor)
        }
        val size = dp(16)
        val inset = dp(3)
        return LayerDrawable(arrayOf(circle, icon)).apply {
            setLayerInset(1, inset, inset, inset, inset)
            setBounds(0, 0, size, size)
        }
    }

    private fun populateMovesStrip(report: GameReviewReport) {
        val container = binding.movesStripContainer
        container.removeAllViews()
        moveChipViews.clear()
        lastHighlightedPly = null

        for (move in report.moves) {
            if (move.isWhite) {
                val numTv = TextView(this).apply {
                    text = "${move.moveNumber}."
                    setTextColor(0xFF8A8A86.toInt())
                    textSize = 13f
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(2), 0)
                }
                container.addView(numTv)
            }

            val showInlineBadge = when (move.classification) {
                MoveClassification.BRILLIANT,
                MoveClassification.GREAT,
                MoveClassification.INACCURACY,
                MoveClassification.MISTAKE,
                MoveClassification.MISS,
                MoveClassification.BLUNDER -> true
                else -> false
            }
            val sideLabel = if (move.isWhite) "White" else "Black"
            val evalLabel = EvalFormatter.formatSigned(move.evalAfterCp, move.mateAfter)
            val baseTextColor = if (showInlineBadge) move.classification.badgeColor else 0xFFEAEAE6.toInt()

            val chip = TextView(this).apply {
                text = move.san
                tag = baseTextColor
                setTextColor(baseTextColor)
                textSize = 14f
                typeface = if (showInlineBadge) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(36)
                setPadding(dp(7), dp(4), dp(7), dp(4))
                contentDescription = "$sideLabel move ${move.moveNumber}: ${move.san}, ${move.classification.displayName}, eval $evalLabel"
                if (showInlineBadge) {
                    val badge = makeInlineClsBadge(move.classification)
                    setCompoundDrawablesRelative(badge, null, null, null)
                    compoundDrawablePadding = dp(4)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4) }
                setOnClickListener {
                    cancelTransientJobs()
                    clearLiveBranch()
                    mode = ReviewMode.NORMAL
                    jumpToPly(move.ply, animate = true)
                }
            }
            moveChipViews[move.ply] = chip
            container.addView(chip)
        }
    }

    private fun updateMoveStripHighlight(ply: Int) {
        val prev = lastHighlightedPly
        if (prev != null && prev != ply) {
            moveChipViews[prev]?.apply {
                background = null
                setTextColor((tag as? Int) ?: 0xFFEAEAE6.toInt())
                isSelected = false
            }
        }
        val activeView = moveChipViews[ply]
        if (activeView != null) {
            activeView.setBackgroundResource(R.drawable.bg_active_move_chip)
            activeView.setTextColor(Color.WHITE)
            activeView.typeface = Typeface.DEFAULT_BOLD
            activeView.isSelected = true
            activeView.post {
                if (isFinishing || isDestroyed) return@post
                val targetX = activeView.left - (binding.movesScrollView.width / 2) + (activeView.width / 2)
                binding.movesScrollView.smoothScrollTo(targetX.coerceAtLeast(0), 0)
            }
        }
        lastHighlightedPly = ply
    }

    // ==================== NAVIGATION & FAST-ANIMATED NEXT ====================

    private fun jumpToPly(
        ply: Int,
        animate: Boolean,
        animateDurationMs: Long = 160L,
        skipExplain: Boolean = false
    ) {
        val r = report ?: return
        currentPly = ply.coerceIn(0, r.moves.size)
        viewModel.currentPly = currentPly
        activeFen = if (currentPly == 0) r.startingFen else r.moves[currentPly - 1].fenAfter
        selectedSquare = null
        legalTargets = emptyList()
        updateMoveStripHighlight(currentPly)
        renderActiveView(animateMove = animate, animateDurationMs = animateDurationMs)
        if (!skipExplain) {
            updateExplainPanel()
        }
        updateActionButtonStates()
    }

    /**
     * Smoothly steps through every move one by one with fast piece-slide animations
     * until landing on the next key-moment badge (just like Chess.com Android).
     */
    private fun animateToNextKeyMoment() {
        val r = report ?: return
        // If already fast-forwarding, pause at the current intermediate ply
        if (fastForwardJob?.isActive == true) {
            fastForwardJob?.cancel()
            fastForwardJob = null
            updateExplainPanel()
            return
        }
        cancelTransientJobs()
        if (liveBranch.isNotEmpty()) {
            clearLiveBranch()
        }
        mode = ReviewMode.NORMAL

        val targetMove = r.moves.firstOrNull { it.ply > currentPly && it.isKeyMoment() }
            ?: r.moves.firstOrNull { it.isKeyMoment() }
        if (targetMove == null) {
            Toast.makeText(this, "No key moments in this game", Toast.LENGTH_SHORT).show()
            return
        }

        val targetPly = targetMove.ply
        if (targetPly <= currentPly) {
            // Wrapped back to an earlier key moment
            jumpToPly(targetPly, animate = false)
            return
        }

        val distance = targetPly - currentPly
        if (distance == 1) {
            jumpToPly(targetPly, animate = true, animateDurationMs = 170L)
            return
        }

        val stepDelayMs = when {
            distance > 18 -> 95L
            distance > 8 -> 130L
            else -> 165L
        }
        val slideMs = (stepDelayMs - 20L).coerceIn(70L, 150L)

        fastForwardJob = lifecycleScope.launch {
            while (currentPly < targetPly) {
                val nextPly = currentPly + 1
                jumpToPly(
                    nextPly,
                    animate = true,
                    animateDurationMs = slideMs,
                    skipExplain = nextPly < targetPly
                )
                if (currentPly < targetPly) {
                    delay(stepDelayMs)
                }
            }
            fastForwardJob = null
            updateExplainPanel()
        }
    }

    private fun activeAnalyzedMove(): AnalyzedMove? {
        if (liveBranch.isNotEmpty()) return liveBranch.last().move
        return report?.moves?.getOrNull(currentPly - 1)
    }

    private fun currentBoardForDisplay(): Map<String, Char> {
        return safeStateFromFen(activeFen)?.board ?: (boardSnapshots.getOrNull(currentPly) ?: emptyMap())
    }

    /**
     * Renders captured pieces with a crisp contrasting pill background matching piece color:
     * - Black captured pieces (lowercase) -> light white pill (#EAEAE6) + dark bold +N
     * - White captured pieces (uppercase) -> subtle dark pill (#1C1C1A) + light bold +N
     */
    private fun renderMaterialIcons(container: LinearLayout, pieces: List<Char>, advantage: Int) {
        container.removeAllViews()
        if (pieces.isEmpty() && advantage <= 0) {
            container.background = null
            return
        }

        val showingBlackPieces = pieces.firstOrNull()?.isLowerCase() == true
        if (pieces.isNotEmpty()) {
            container.setBackgroundResource(
                if (showingBlackPieces) R.drawable.bg_material_pill_light else R.drawable.bg_material_pill_dark
            )
            container.setPadding(dp(6), dp(2), dp(6), dp(2))
        } else {
            container.background = null
            container.setPadding(0, 0, 0, 0)
        }

        val size = dp(15)
        for (p in pieces.take(10)) {
            val res = pieceDrawableRes(p)
            if (res == 0) continue
            val iv = ImageView(this).apply {
                setImageResource(res)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(size, size)
            }
            container.addView(iv)
        }
        if (advantage > 0) {
            val tv = TextView(this).apply {
                text = "+$advantage"
                setTextColor(if (showingBlackPieces) 0xFF1A1A1A.toInt() else 0xFFD0D0CC.toInt())
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(if (pieces.isNotEmpty()) dp(4) else 0, 0, 0, 0)
            }
            container.addView(tv)
        }
    }

    private fun updatePlayerStrips(board: Map<String, Char>) {
        val r = report ?: return
        val mat = PgnParser.materialInfo(board)
        val topIsWhite = flipped

        val topName = if (topIsWhite) "${r.whiteName} (${r.whiteElo})" else "${r.blackName} (${r.blackElo})"
        val botName = if (topIsWhite) "${r.blackName} (${r.blackElo})" else "${r.whiteName} (${r.whiteElo})"

        val topPieces = if (topIsWhite) mat.capturedByWhitePieces else mat.capturedByBlackPieces
        val botPieces = if (topIsWhite) mat.capturedByBlackPieces else mat.capturedByWhitePieces
        val topAdv = if (topIsWhite) mat.whiteAdvantage else -mat.whiteAdvantage
        val botAdv = -topAdv

        binding.tvTopPlayer.text = topName
        binding.topColorDot.setBackgroundResource(if (topIsWhite) R.drawable.bg_dot_white else R.drawable.bg_dot_black)
        renderMaterialIcons(binding.topMaterialContainer, topPieces, topAdv)

        binding.tvBottomPlayer.text = botName
        binding.bottomColorDot.setBackgroundResource(if (topIsWhite) R.drawable.bg_dot_black else R.drawable.bg_dot_white)
        renderMaterialIcons(binding.bottomMaterialContainer, botPieces, botAdv)
    }

    private fun moveHeadlineText(move: AnalyzedMove): String {
        val suffix = when (move.classification) {
            MoveClassification.BRILLIANT -> "is brilliant!"
            MoveClassification.GREAT -> "is a great move"
            MoveClassification.BOOK -> "is a book move"
            MoveClassification.BEST -> "is the best move"
            MoveClassification.EXCELLENT -> "is excellent"
            MoveClassification.GOOD -> "is a good move"
            MoveClassification.INACCURACY -> "is an inaccuracy"
            MoveClassification.MISTAKE -> "is a mistake"
            MoveClassification.MISS -> "is a miss"
            MoveClassification.BLUNDER -> "is a blunder"
        }
        return "${move.san} $suffix"
    }

    private fun renderActiveView(animateMove: Boolean, animateDurationMs: Long = 160L) {
        val r = report ?: return
        val animateEval = !isInitialEvalRender
        isInitialEvalRender = false

        binding.btnReturnToGame.visibility = if (liveBranch.isNotEmpty()) View.VISIBLE else View.GONE

        if (liveBranch.isNotEmpty()) {
            val node = liveBranch.last()
            val move = node.move
            val board = safeStateFromFen(move.fenAfter)?.board ?: return
            activeFen = move.fenAfter
            updatePlayerStrips(board)

            val checkSq = if (move.isCheckAfter) PgnParser.findKingInCheckSquare(board, !move.isWhite) else null
            val showArrow = node.isEvaluated && showBestArrowOverride && move.shouldShowBestMoveArrow()

            binding.reviewBoard.setState(
                board = board,
                flipped = flipped,
                lastMoveFrom = move.from,
                lastMoveTo = move.to,
                bestMoveFrom = if (showArrow) move.bestFrom else null,
                bestMoveTo = if (showArrow) move.bestTo else null,
                classification = if (node.isEvaluated) move.classification else null,
                checkSquare = checkSq,
                interactiveEnabled = true,
                animateMove = animateMove,
                animateDurationMs = animateDurationMs
            )

            if (node.isEvaluated) {
                binding.evalBar.setEval(move.evalAfterCp, move.mateAfter, flipped, animate = animateEval)
                val cls = move.classification
                binding.ivCurrentBadge.setImageResource(cls.iconRes)
                binding.ivCurrentBadge.background = makeCircleBg(cls.badgeColor)
                binding.ivCurrentBadge.contentDescription = cls.displayName
                binding.tvCurrentMoveLabel.text = moveHeadlineText(move)
                val sideTag = if (move.isWhite) "White" else "Black"
                binding.tvCurrentSubLabel.text = if (showArrow && move.bestMoveSan != null) {
                    "$sideTag · Best: ${move.bestMoveSan}"
                } else {
                    "$sideTag · Tap to play"
                }
                binding.tvCurrentEval.text = EvalFormatter.formatSigned(move.evalAfterCp, move.mateAfter)
            } else {
                binding.ivCurrentBadge.setImageResource(R.drawable.ic_nav_explain)
                binding.ivCurrentBadge.background = makeCircleBg(0xFF3D3B38.toInt())
                binding.ivCurrentBadge.contentDescription = "Evaluating move"
                binding.tvCurrentMoveLabel.text = "${move.san} · Evaluating…"
                binding.tvCurrentSubLabel.text = if (move.isWhite) "White · Checking" else "Black · Checking"
                binding.tvCurrentEval.text = "…"
            }
            return
        }

        if (currentPly == 0) {
            val board = boardSnapshots.getOrNull(0) ?: return
            activeFen = r.startingFen
            updatePlayerStrips(board)
            binding.reviewBoard.setState(
                board = board,
                flipped = flipped,
                interactiveEnabled = true,
                animateMove = false
            )
            binding.evalBar.setEval(0, null, flipped, animate = animateEval)
            binding.ivCurrentBadge.setImageResource(R.drawable.ic_cls_good)
            binding.ivCurrentBadge.background = makeCircleBg(0xFF3D3B38.toInt())
            binding.ivCurrentBadge.contentDescription = "Starting position"
            binding.tvCurrentMoveLabel.text = "Starting position"
            binding.tvCurrentSubLabel.text = "Tap any piece to explore or tap Next"
            binding.tvCurrentEval.text = EvalFormatter.formatSigned(0, null)
            return
        }

        val move = r.moves.getOrNull(currentPly - 1) ?: return
        val board = boardSnapshots.getOrNull(currentPly) ?: return
        activeFen = move.fenAfter
        updatePlayerStrips(board)

        val checkSq = if (move.isCheckAfter) PgnParser.findKingInCheckSquare(board, !move.isWhite) else null
        val shouldShowArrow = showBestArrowOverride && move.shouldShowBestMoveArrow()

        binding.reviewBoard.setState(
            board = board,
            flipped = flipped,
            lastMoveFrom = move.from,
            lastMoveTo = move.to,
            bestMoveFrom = if (shouldShowArrow) move.bestFrom else null,
            bestMoveTo = if (shouldShowArrow) move.bestTo else null,
            classification = move.classification,
            checkSquare = checkSq,
            interactiveEnabled = true,
            animateMove = animateMove,
            animateDurationMs = animateDurationMs
        )
        binding.evalBar.setEval(
            move.evalAfterCp,
            move.mateAfter,
            flipped,
            resultHint = r.result.takeIf { it != "*" },
            animate = animateEval
        )

        val cls = move.classification
        binding.ivCurrentBadge.setImageResource(cls.iconRes)
        binding.ivCurrentBadge.background = makeCircleBg(cls.badgeColor)
        binding.ivCurrentBadge.contentDescription = cls.displayName

        binding.tvCurrentMoveLabel.text = moveHeadlineText(move)
        binding.tvCurrentSubLabel.text = if (shouldShowArrow && move.bestMoveSan != null) {
            val bestEval = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
            "Best: ${move.bestMoveSan} ($bestEval)"
        } else {
            val movePrefix = "${move.moveNumber}${if (move.isWhite) "." else "…"}"
            "$movePrefix ${move.san}"
        }
        binding.tvCurrentEval.text = EvalFormatter.formatSigned(move.evalAfterCp, move.mateAfter)
    }

    // ==================== EXPLAIN / BEST / RETRY ====================

    private fun updateExplainPanel() {
        val move = activeAnalyzedMove()
        if (!explainExpanded || move == null) {
            binding.explainPanel.visibility = View.GONE
            return
        }
        binding.explainPanel.visibility = View.VISIBLE
        val isUnevaluatedLive = liveBranch.isNotEmpty() && !liveBranch.last().isEvaluated
        if (isUnevaluatedLive) {
            binding.tvExplainText.text = "Stockfish is evaluating ${move.san}…"
            binding.btnShowLine.visibility = View.GONE
            return
        }
        val opening = report?.openingName.orEmpty()
        binding.tvExplainText.text = when (mode) {
            ReviewMode.BEST_PREVIEW -> MoveExplainer.explainBestMove(move)
            ReviewMode.RETRY -> "Find the strongest move for ${if (move.isWhite) "White" else "Black"}. Tap a piece on the board to try."
            ReviewMode.SHOW_LINE -> if (showLineFinished) "Continuation complete. Tap Hide to return." else "Playing engine continuation line…"
            else -> MoveExplainer.explainPlayedMove(move, opening)
        }
        val hasPv = move.pvUci.isNotEmpty()
        binding.btnShowLine.visibility = if (hasPv && mode != ReviewMode.RETRY) View.VISIBLE else View.GONE
        binding.ivShowIcon.setImageResource(
            if (mode == ReviewMode.SHOW_LINE && !showLineFinished) R.drawable.ic_nav_pause else R.drawable.ic_nav_play
        )
        binding.tvShowLabel.text = if (mode == ReviewMode.SHOW_LINE) "Hide" else "Show"
    }

    private fun renderBestMovePreview(move: AnalyzedMove, animateMove: Boolean = true) {
        val bestUci = move.bestMoveUci ?: return
        val applied = PgnParser.applyUciMove(move.fenBefore, bestUci) ?: return
        val nextState = safeStateFromFen(applied.first) ?: return
        val bf = bestUci.substring(0, 2)
        val bt = bestUci.substring(2, 4)
        val bestSan = move.bestMoveSan ?: PgnParser.uciToSan(move.fenBefore, bestUci) ?: bestUci

        updatePlayerStrips(applied.second)
        binding.reviewBoard.setState(
            board = applied.second,
            flipped = flipped,
            lastMoveFrom = bf,
            lastMoveTo = bt,
            bestMoveFrom = bf,
            bestMoveTo = bt,
            classification = MoveClassification.BEST,
            checkSquare = PgnParser.findKingInCheckSquare(applied.second, nextState.whiteToMove),
            interactiveEnabled = false,
            animateMove = animateMove
        )
        binding.evalBar.setEval(move.evalBeforeCp, move.mateBefore, flipped, animate = true)
        binding.ivCurrentBadge.setImageResource(MoveClassification.BEST.iconRes)
        binding.ivCurrentBadge.background = makeCircleBg(MoveClassification.BEST.badgeColor)
        binding.ivCurrentBadge.contentDescription = "Best move"
        binding.tvCurrentMoveLabel.text = "$bestSan was best"
        binding.tvCurrentSubLabel.text = "Tap Best again to return to ${move.san}"
        binding.tvCurrentEval.text = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
    }

    private fun startRetryMode() {
        val move = activeAnalyzedMove() ?: return
        if (move.bestMoveUci.isNullOrBlank()) {
            Toast.makeText(this, "No alternative move to retry here", Toast.LENGTH_SHORT).show()
            return
        }
        val state = safeStateFromFen(move.fenBefore) ?: run {
            Toast.makeText(this, "Position unavailable for retry", Toast.LENGTH_SHORT).show()
            return
        }
        mode = ReviewMode.RETRY
        activeFen = move.fenBefore
        selectedSquare = null
        legalTargets = emptyList()

        // Keep opponent's previous move highlighted for tactical context
        val prevMove = when {
            liveBranch.size >= 2 -> liveBranch[liveBranch.size - 2].move
            liveBranch.size == 1 -> report?.moves?.getOrNull(currentPly - 1)
            else -> report?.moves?.getOrNull(currentPly - 2)
        }

        updatePlayerStrips(state.board)
        binding.reviewBoard.setState(
            board = state.board,
            flipped = flipped,
            lastMoveFrom = prevMove?.from,
            lastMoveTo = prevMove?.to,
            interactiveEnabled = true,
            checkSquare = PgnParser.findKingInCheckSquare(state.board, move.isWhite)
        )
        binding.evalBar.setEval(move.evalBeforeCp, move.mateBefore, flipped, animate = true)
        binding.ivCurrentBadge.setImageResource(R.drawable.ic_nav_retry)
        binding.ivCurrentBadge.background = makeCircleBg(0xFF81B64C.toInt())
        binding.ivCurrentBadge.contentDescription = "Retry mode"
        binding.tvCurrentMoveLabel.text = "Find the best move"
        binding.tvCurrentSubLabel.text = if (move.isWhite) "White to move · tap a piece" else "Black to move · tap a piece"
        binding.tvCurrentEval.text = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
        updateExplainPanel()
        updateActionButtonStates()
    }

    private fun startShowLineMode() {
        val move = activeAnalyzedMove() ?: return
        val pv = move.pvUci
        if (pv.isEmpty()) {
            Toast.makeText(this, "No continuation line available", Toast.LENGTH_SHORT).show()
            return
        }
        showLineJob?.cancel()
        mode = ReviewMode.SHOW_LINE
        showLineFinished = false
        updateExplainPanel()
        updateActionButtonStates()

        showLineJob = lifecycleScope.launch {
            var state = safeStateFromFen(move.fenBefore) ?: run {
                mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
                updateExplainPanel()
                updateActionButtonStates()
                return@launch
            }
            val playedSan = mutableListOf<String>()
            for ((idx, uci) in pv.withIndex()) {
                val step = PgnParser.stepUciMove(state, uci) ?: break
                val nextState = step.nextState
                playedSan.add(step.san)
                val from = uci.substring(0, 2)
                val to = uci.substring(2, 4)
                val board = nextState.board

                updatePlayerStrips(board)
                binding.reviewBoard.setState(
                    board = board,
                    flipped = flipped,
                    lastMoveFrom = from,
                    lastMoveTo = to,
                    checkSquare = PgnParser.findKingInCheckSquare(board, nextState.whiteToMove),
                    interactiveEnabled = false,
                    animateMove = idx > 0
                )
                binding.tvCurrentMoveLabel.text = "Engine Line (${idx + 1}/${pv.size})"
                binding.tvCurrentSubLabel.text = playedSan.joinToString(" ")
                state = nextState
                delay(850L)
            }
            showLineFinished = true
            binding.tvCurrentMoveLabel.text = "Engine Line Complete"
            updateExplainPanel()
            updateActionButtonStates()
        }
    }

    // ==================== FREE DUAL-SIDE PLAY + REAL-TIME BADGES ====================

    private fun handleBoardSquareTap(square: String) {
        cancelFastForward()
        if (mode == ReviewMode.SHOW_LINE || mode == ReviewMode.BEST_PREVIEW) {
            return
        }
        val state = safeStateFromFen(activeFen) ?: return

        val matches = legalTargets.filter { it.to == square }
        if (selectedSquare != null && matches.isNotEmpty()) {
            if (matches.size > 1) {
                showPromotionPicker(matches)
            } else {
                executeUserBoardMove(matches.first())
            }
            return
        }

        val tappedPiece = state.board[square]
        if (tappedPiece != null && tappedPiece.isUpperCase() == state.whiteToMove) {
            selectedSquare = square
            legalTargets = PgnParser.legalTargetsFrom(activeFen, square)
            binding.reviewBoard.setInteractiveSelection(square, legalTargets.map { it.to }.toSet())
        } else {
            selectedSquare = null
            legalTargets = emptyList()
            binding.reviewBoard.setInteractiveSelection(null, emptySet())
        }
    }

    private fun showPromotionPicker(candidates: List<PgnParser.LegalMove>) {
        val labels = candidates.map { mv ->
            when (mv.promotionPiece?.lowercaseChar()) {
                'q' -> "Queen"
                'r' -> "Rook"
                'b' -> "Bishop"
                'n' -> "Knight"
                else -> mv.uci
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Promote pawn to")
            .setItems(labels) { _, which ->
                executeUserBoardMove(candidates[which])
            }
            .setNegativeButton("Cancel") { _, _ ->
                selectedSquare = null
                legalTargets = emptyList()
                binding.reviewBoard.setInteractiveSelection(null, emptySet())
            }
            .setOnCancelListener {
                selectedSquare = null
                legalTargets = emptyList()
                binding.reviewBoard.setInteractiveSelection(null, emptySet())
            }
            .show()
    }

    private fun executeUserBoardMove(match: PgnParser.LegalMove) {
        val uci = match.uci
        selectedSquare = null
        legalTargets = emptyList()

        val wasRetry = mode == ReviewMode.RETRY
        val retryingLiveNode = wasRetry && liveBranch.isNotEmpty()
        val retryTargetMove = if (wasRetry) activeAnalyzedMove() else null

        // Retry mode checks against the position's best move, AND still badges wrong tries in real time!
        if (wasRetry && retryTargetMove != null) {
            val expectedUci = retryTargetMove.bestMoveUci.orEmpty()
            val isExactBest = if (expectedUci.length == 5) {
                expectedUci.equals(uci, ignoreCase = true)
            } else {
                expectedUci.equals(uci, ignoreCase = true) ||
                    (retryTargetMove.bestFrom == match.from && retryTargetMove.bestTo == match.to)
            }
            if (isExactBest) {
                val fenBefore = activeFen
                val applied = PgnParser.applyUciMove(fenBefore, uci) ?: return
                val fenAfter = applied.first
                val board = applied.second
                val stateAfter = safeStateFromFen(fenAfter) ?: return
                val san = retryTargetMove.bestMoveSan ?: PgnParser.uciToSan(fenBefore, uci) ?: uci
                val isCheckAfter = PgnParser.findKingInCheckSquare(board, stateAfter.whiteToMove) != null
                val isMateAfter = isCheckAfter && PgnParser.generateLegalMoves(stateAfter).isEmpty()
                val evalAfterCpFixed = if (isMateAfter) {
                    if (retryTargetMove.isWhite) 3000 else -3000
                } else {
                    retryTargetMove.evalBeforeCp
                }
                val mateAfterFixed = when {
                    isMateAfter -> 0
                    retryTargetMove.mateBefore == null -> null
                    retryTargetMove.mateBefore > 0 -> (retryTargetMove.mateBefore - 1).coerceAtLeast(1)
                    retryTargetMove.mateBefore < 0 -> (retryTargetMove.mateBefore + 1).coerceAtMost(-1)
                    else -> 0
                }

                if (retryingLiveNode) {
                    liveBranch.removeAt(liveBranch.lastIndex)
                }
                val priorNode = liveBranch.lastOrNull()
                val priorGameMove = when {
                    priorNode != null -> null
                    retryingLiveNode -> report?.moves?.getOrNull(currentPly - 1)
                    else -> report?.moves?.getOrNull(currentPly - 2)
                }
                val prevOppEpLoss = priorNode?.let {
                    (it.move.expectedPointsBefore - it.move.expectedPointsAfter).coerceAtLeast(0.0)
                } ?: priorGameMove?.let {
                    (it.expectedPointsBefore - it.expectedPointsAfter).coerceAtLeast(0.0)
                } ?: 0.0

                val bestNodeMove = AnalyzedMove(
                    ply = retryTargetMove.ply,
                    moveNumber = retryTargetMove.moveNumber,
                    isWhite = retryTargetMove.isWhite,
                    san = san,
                    uci = uci,
                    from = match.from,
                    to = match.to,
                    piece = match.piece,
                    bestMoveUci = retryTargetMove.bestMoveUci,
                    bestMoveSan = san,
                    bestFrom = match.from,
                    bestTo = match.to,
                    pvUci = retryTargetMove.pvUci,
                    classification = MoveClassification.BEST,
                    evalBeforeCp = retryTargetMove.evalBeforeCp,
                    mateBefore = retryTargetMove.mateBefore,
                    evalAfterCp = evalAfterCpFixed,
                    mateAfter = mateAfterFixed,
                    expectedPointsBefore = retryTargetMove.expectedPointsBefore,
                    expectedPointsAfter = if (isMateAfter) 1.0 else retryTargetMove.expectedPointsBefore,
                    accuracy = 100.0,
                    isCheckAfter = isCheckAfter,
                    fenBefore = fenBefore,
                    fenAfter = fenAfter
                )
                liveBranch.add(
                    LiveMoveNode(
                        move = bestNodeMove,
                        prevOppEpLoss = prevOppEpLoss,
                        isEvaluated = true,
                        bestMoveCpForMover = if (retryTargetMove.isWhite) retryTargetMove.evalBeforeCp else retryTargetMove.evalBeforeCp?.let { -it },
                        bestMateForMover = if (retryTargetMove.isWhite) retryTargetMove.mateBefore else retryTargetMove.mateBefore?.let { -it },
                        afterCpWhite = evalAfterCpFixed,
                        afterMateWhite = mateAfterFixed,
                        afterBestUci = retryTargetMove.pvUci.getOrNull(1),
                        afterPvUci = if (retryTargetMove.pvUci.size > 1) retryTargetMove.pvUci.drop(1) else emptyList()
                    )
                )
                mode = ReviewMode.LIVE_BRANCH
                activeFen = fenAfter
                renderActiveView(animateMove = true)
                binding.tvCurrentMoveLabel.text = "Correct! $san is best"
                binding.tvCurrentSubLabel.text = "Tap any piece to continue"
                updateExplainPanel()
                updateActionButtonStates()
                return
            }
            // Wrong attempt: replace retried live node (if any) so it branches from fenBefore, not on top of the blunder
            if (retryingLiveNode) {
                liveBranch.removeAt(liveBranch.lastIndex)
            }
        }

        // Cancel any ongoing show-line/best preview and play the move live for whichever side's turn it is
        showLineJob?.cancel()
        showLineJob = null
        showLineFinished = false

        val fenBefore = activeFen
        val stateBefore = safeStateFromFen(fenBefore) ?: return
        val san = PgnParser.uciToSan(fenBefore, uci) ?: uci
        val applied = PgnParser.applyUciMove(fenBefore, uci) ?: return
        val fenAfter = applied.first
        val boardAfter = applied.second
        val stateAfter = safeStateFromFen(fenAfter) ?: return
        val isCheckAfter = PgnParser.findKingInCheckSquare(boardAfter, stateAfter.whiteToMove) != null
        val isCheckmateAfter = isCheckAfter && PgnParser.generateLegalMoves(stateAfter).isEmpty()

        val prevNode = liveBranch.lastOrNull()
        val prevGameMove = when {
            prevNode != null -> null
            wasRetry && !retryingLiveNode -> report?.moves?.getOrNull(currentPly - 2)
            else -> report?.moves?.getOrNull(currentPly - 1)
        }
        val nextPlyNum = when {
            wasRetry && !retryingLiveNode -> retryTargetMove?.ply ?: currentPly
            prevNode != null -> prevNode.move.ply + 1
            else -> currentPly + 1
        }
        val prevOppEpLoss = prevNode?.let {
            (it.move.expectedPointsBefore - it.move.expectedPointsAfter).coerceAtLeast(0.0)
        } ?: prevGameMove?.let {
            (it.expectedPointsBefore - it.expectedPointsAfter).coerceAtLeast(0.0)
        } ?: 0.0

        val placeholderMove = AnalyzedMove(
            ply = nextPlyNum,
            moveNumber = stateBefore.fullmoveNumber,
            isWhite = stateBefore.whiteToMove,
            san = san,
            uci = uci,
            from = match.from,
            to = match.to,
            piece = match.piece,
            bestMoveUci = null,
            bestMoveSan = null,
            bestFrom = null,
            bestTo = null,
            pvUci = emptyList(),
            classification = MoveClassification.GOOD,
            evalBeforeCp = null,
            mateBefore = null,
            evalAfterCp = null,
            mateAfter = null,
            expectedPointsBefore = 0.5,
            expectedPointsAfter = 0.5,
            accuracy = 100.0,
            isCheckAfter = isCheckAfter,
            fenBefore = fenBefore,
            fenAfter = fenAfter
        )

        val newNode = LiveMoveNode(
            move = placeholderMove,
            prevOppEpLoss = prevOppEpLoss,
            isEvaluated = false,
            bestMoveCpForMover = null,
            bestMateForMover = null,
            afterCpWhite = null,
            afterMateWhite = null,
            afterBestUci = null,
            afterPvUci = emptyList()
        )
        liveBranch.add(newNode)
        mode = ReviewMode.LIVE_BRANCH
        activeFen = fenAfter

        renderActiveView(animateMove = true)
        updateExplainPanel()
        updateActionButtonStates()

        val seq = ++liveEvalSeq
        val parsedMove = ParsedMove(
            ply = nextPlyNum,
            moveNumber = stateBefore.fullmoveNumber,
            isWhite = stateBefore.whiteToMove,
            san = san,
            uci = uci,
            from = match.from,
            to = match.to,
            piece = match.piece,
            capturedPiece = match.capturedPiece,
            promotionPiece = match.promotionPiece,
            isCastling = match.isCastling,
            isCheckmateAfter = isCheckmateAfter,
            fenBefore = fenBefore,
            fenAfter = fenAfter,
            boardBefore = stateBefore.board,
            boardAfter = boardAfter
        )

        // Reuse cached pre-move eval strictly when the FEN matches (handles both normal branching and Retry wrong tries!)
        val usePrevNodeAfter = prevNode != null && prevNode.move.fenAfter == fenBefore
        val cachedForFen = if (usePrevNodeAfter) null else report?.moves?.firstOrNull { it.fenBefore == fenBefore }
        val cachedBeforeCpWhite = if (usePrevNodeAfter) prevNode?.afterCpWhite else cachedForFen?.evalBeforeCp
        val cachedBeforeMateWhite = if (usePrevNodeAfter) prevNode?.afterMateWhite else cachedForFen?.mateBefore
        val cachedBeforeBestUci = if (usePrevNodeAfter) prevNode?.afterBestUci else cachedForFen?.bestMoveUci
        val cachedBeforePv = if (usePrevNodeAfter) prevNode?.afterPvUci.orEmpty() else cachedForFen?.pvUci.orEmpty()

        evaluateLiveMoveAsync(
            seq = seq,
            nodeIndex = liveBranch.lastIndex,
            parsedMove = parsedMove,
            isCheckAfter = isCheckAfter,
            prevOppEpLoss = prevOppEpLoss,
            cachedBeforeCpWhite = cachedBeforeCpWhite,
            cachedBeforeMateWhite = cachedBeforeMateWhite,
            cachedBeforeBestUci = cachedBeforeBestUci,
            cachedBeforePv = cachedBeforePv
        )
    }

    private fun cancelActiveLiveEval() {
        if (liveEvalJob?.isActive == true) {
            liveEngine?.requestStopSearch()
            liveEvalJob?.cancel()
        }
        liveEvalJob = null
    }

    private fun evaluateLiveMoveAsync(
        seq: Long,
        nodeIndex: Int,
        parsedMove: ParsedMove,
        isCheckAfter: Boolean,
        prevOppEpLoss: Double,
        cachedBeforeCpWhite: Int?,
        cachedBeforeMateWhite: Int?,
        cachedBeforeBestUci: String?,
        cachedBeforePv: List<String>
    ) {
        cancelActiveLiveEval()
        liveEvalJob = lifecycleScope.launch {
            val r = report ?: return@launch
            val rating = if (parsedMove.isWhite) r.whiteElo else r.blackElo
            val engine = liveEngine ?: ChessEngine(applicationContext).also { liveEngine = it }
            if (!engine.startEngine()) {
                if (seq == liveEvalSeq && nodeIndex == liveBranch.lastIndex && !isFinishing && !isDestroyed && mode == ReviewMode.LIVE_BRANCH && !showingSummary) {
                    binding.tvCurrentMoveLabel.text = parsedMove.san
                    binding.tvCurrentSubLabel.text = "Engine unavailable"
                    binding.tvCurrentEval.text = "—"
                }
                return@launch
            }
            if (seq != liveEvalSeq) return@launch

            // 1. Pre-move evaluation (run only if we don't already have the prior position's best move)
            val beforeCpForMover: Int?
            val beforeMateForMover: Int?
            val beforeBestUci: String?
            var beforeSecondEp: Double?
            val beforePv: List<String>

            if (cachedBeforeBestUci != null && (cachedBeforeCpWhite != null || cachedBeforeMateWhite != null)) {
                beforeCpForMover = if (parsedMove.isWhite) cachedBeforeCpWhite else cachedBeforeCpWhite?.let { -it }
                beforeMateForMover = if (parsedMove.isWhite) cachedBeforeMateWhite else cachedBeforeMateWhite?.let { -it }
                beforeBestUci = cachedBeforeBestUci
                beforeSecondEp = null
                beforePv = cachedBeforePv
            } else {
                val resBefore = engine.analyzePositionMultiPv(parsedMove.fenBefore, movetimeMs = 280, multiPv = 2)
                if (seq != liveEvalSeq || resBefore == null) return@launch
                val l1 = resBefore.lines.firstOrNull()
                val l2 = resBefore.lines.getOrNull(1)
                beforeCpForMover = l1?.scoreCp
                beforeMateForMover = l1?.mateIn
                beforeBestUci = resBefore.bestMoveUci ?: l1?.moveUci
                beforeSecondEp = l2?.let { MoveClassifier.expectedPoints(it.scoreCp, it.mateIn, rating) }
                beforePv = l1?.pvMoves?.take(8) ?: listOfNotNull(beforeBestUci)
            }

            // 2. Post-move evaluation (also cached on the node so the opponent's reply only needs 1 search!)
            val afterCpForMover: Int?
            val afterMateForMover: Int?
            val afterBestUci: String?
            val afterPv: List<String>

            if (parsedMove.isCheckmateAfter) {
                afterCpForMover = 3000
                afterMateForMover = 0
                afterBestUci = null
                afterPv = emptyList()
            } else {
                val resAfter = engine.analyzePositionMultiPv(parsedMove.fenAfter, movetimeMs = 300, multiPv = 1)
                if (seq != liveEvalSeq || resAfter == null) return@launch
                val a1 = resAfter.lines.firstOrNull()
                afterCpForMover = a1?.scoreCp?.let { -it }
                afterMateForMover = a1?.mateIn?.let { -it }
                afterBestUci = resAfter.bestMoveUci ?: a1?.moveUci
                afterPv = a1?.pvMoves?.take(8) ?: listOfNotNull(afterBestUci)
            }

            val epBefore = MoveClassifier.expectedPoints(beforeCpForMover, beforeMateForMover, rating)
            val epAfter = if (parsedMove.isCheckmateAfter) 1.0 else MoveClassifier.expectedPoints(afterCpForMover, afterMateForMover, rating)
            val isBook = withContext(Dispatchers.IO) {
                OpeningBook.isBookMove(this@GameReviewActivity, parsedMove.fenBefore, parsedMove.uci)
            }
            if (seq != liveEvalSeq) return@launch

            val isEngineBest = beforeBestUci != null && beforeBestUci.equals(parsedMove.uci, ignoreCase = true)
            val isSoundSacrifice = !isBook &&
                MoveClassifier.isLikelyPieceSacrifice(parsedMove) &&
                epBefore < 0.92 &&
                epAfter >= 0.45 &&
                isEngineBest

            // Lazy MultiPV=2 gap check ONLY when playing the cached #1 move (so cached evals can still grade GREAT!)
            if (beforeSecondEp == null && !isBook && !isSoundSacrifice && isEngineBest) {
                val resGap = engine.analyzePositionMultiPv(parsedMove.fenBefore, movetimeMs = 220, multiPv = 2)
                if (seq != liveEvalSeq) return@launch
                val g1 = resGap?.lines?.firstOrNull()
                val g2 = resGap?.lines?.getOrNull(1)
                val gapBest = resGap?.bestMoveUci ?: g1?.moveUci
                if (gapBest != null && gapBest.equals(parsedMove.uci, ignoreCase = true) && g1 != null && g2 != null) {
                    val epL1 = MoveClassifier.expectedPoints(g1.scoreCp, g1.mateIn, rating)
                    val epL2 = MoveClassifier.expectedPoints(g2.scoreCp, g2.mateIn, rating)
                    val gap = (epL1 - epL2).coerceAtLeast(0.0)
                    beforeSecondEp = (epBefore - gap).coerceIn(0.0, 1.0)
                }
            }

            // Run classification and SAN conversion off the main thread
            val evaluatedPair = withContext(Dispatchers.IO) {
                val cls = MoveClassifier.classifyMove(
                    move = parsedMove,
                    isBook = isBook,
                    bestMoveUci = beforeBestUci,
                    epBefore = epBefore,
                    epAfter = epAfter,
                    epSecondBest = beforeSecondEp,
                    mateBefore = beforeMateForMover,
                    mateAfterForMover = afterMateForMover,
                    opponentPrevEpLoss = prevOppEpLoss
                )

                val evalBeforeWhiteCp = if (parsedMove.isWhite) beforeCpForMover else beforeCpForMover?.let { -it }
                val mateBeforeWhite = if (parsedMove.isWhite) beforeMateForMover else beforeMateForMover?.let { -it }
                val evalAfterWhiteCp = if (parsedMove.isCheckmateAfter) {
                    if (parsedMove.isWhite) 3000 else -3000
                } else if (parsedMove.isWhite) {
                    afterCpForMover
                } else {
                    afterCpForMover?.let { -it }
                }
                val mateAfterWhite = if (parsedMove.isCheckmateAfter) {
                    0
                } else if (parsedMove.isWhite) {
                    afterMateForMover
                } else {
                    afterMateForMover?.let { -it }
                }
                val epLoss = (epBefore - epAfter).coerceAtLeast(0.0)
                val validBestUci = beforeBestUci?.takeIf { uciRegex.matches(it) }
                val bestFrom = validBestUci?.substring(0, 2)
                val bestTo = validBestUci?.substring(2, 4)
                val bestSan = validBestUci?.let { PgnParser.uciToSan(parsedMove.fenBefore, it) }

                val evaluatedMove = AnalyzedMove(
                    ply = parsedMove.ply,
                    moveNumber = parsedMove.moveNumber,
                    isWhite = parsedMove.isWhite,
                    san = parsedMove.san,
                    uci = parsedMove.uci,
                    from = parsedMove.from,
                    to = parsedMove.to,
                    piece = parsedMove.piece,
                    bestMoveUci = validBestUci,
                    bestMoveSan = bestSan,
                    bestFrom = bestFrom,
                    bestTo = bestTo,
                    pvUci = beforePv,
                    classification = cls,
                    evalBeforeCp = evalBeforeWhiteCp,
                    mateBefore = mateBeforeWhite,
                    evalAfterCp = evalAfterWhiteCp,
                    mateAfter = mateAfterWhite,
                    expectedPointsBefore = epBefore,
                    expectedPointsAfter = epAfter,
                    accuracy = MoveClassifier.moveAccuracy(epLoss),
                    isCheckAfter = isCheckAfter,
                    fenBefore = parsedMove.fenBefore,
                    fenAfter = parsedMove.fenAfter
                )
                Triple(evaluatedMove, evalAfterWhiteCp, mateAfterWhite)
            }

            if (isFinishing || isDestroyed || seq != liveEvalSeq) return@launch
            val (evaluatedMove, evalAfterWhiteCp, mateAfterWhite) = evaluatedPair

            if (nodeIndex in liveBranch.indices && liveBranch[nodeIndex].move.fenAfter == evaluatedMove.fenAfter) {
                liveBranch[nodeIndex] = LiveMoveNode(
                    move = evaluatedMove,
                    prevOppEpLoss = prevOppEpLoss,
                    isEvaluated = true,
                    bestMoveCpForMover = beforeCpForMover,
                    bestMateForMover = beforeMateForMover,
                    afterCpWhite = evalAfterWhiteCp,
                    afterMateWhite = mateAfterWhite,
                    afterBestUci = afterBestUci,
                    afterPvUci = afterPv
                )
            }

            if (nodeIndex != liveBranch.lastIndex || mode != ReviewMode.LIVE_BRANCH || showingSummary) return@launch

            val showArrow = showBestArrowOverride && evaluatedMove.shouldShowBestMoveArrow()
            binding.reviewBoard.updateLiveEvaluationOverlay(
                classification = evaluatedMove.classification,
                bestMoveFrom = if (showArrow) evaluatedMove.bestFrom else null,
                bestMoveTo = if (showArrow) evaluatedMove.bestTo else null
            )
            binding.evalBar.setEval(evalAfterWhiteCp, mateAfterWhite, flipped, animate = true)
            binding.ivCurrentBadge.setImageResource(evaluatedMove.classification.iconRes)
            binding.ivCurrentBadge.background = makeCircleBg(evaluatedMove.classification.badgeColor)
            binding.ivCurrentBadge.contentDescription = evaluatedMove.classification.displayName
            binding.tvCurrentMoveLabel.text = moveHeadlineText(evaluatedMove)
            val sideTag = if (evaluatedMove.isWhite) "White" else "Black"
            binding.tvCurrentSubLabel.text = if (showArrow && evaluatedMove.bestMoveSan != null) {
                "$sideTag · Best: ${evaluatedMove.bestMoveSan}"
            } else {
                "$sideTag · Tap to play"
            }
            binding.tvCurrentEval.text = EvalFormatter.formatSigned(evalAfterWhiteCp, mateAfterWhite)
            updateExplainPanel()
            updateActionButtonStates()
        }
    }

    private fun reEvaluateTopLiveNodeIfNeeded() {
        val top = liveBranch.lastOrNull() ?: return
        if (top.isEvaluated || liveEvalJob?.isActive == true) return
        val stateBefore = safeStateFromFen(top.move.fenBefore) ?: return
        val stateAfter = safeStateFromFen(top.move.fenAfter) ?: return
        val prevNode = liveBranch.getOrNull(liveBranch.lastIndex - 1)
        val usePrev = prevNode != null && prevNode.move.fenAfter == top.move.fenBefore
        val cachedForFen = if (usePrev) null else report?.moves?.firstOrNull { it.fenBefore == top.move.fenBefore }
        val isMateAfter = top.move.isCheckAfter && PgnParser.generateLegalMoves(stateAfter).isEmpty()
        val isEnPassantCapture = top.move.piece.lowercaseChar() == 'p' &&
            top.move.from.length == 2 &&
            top.move.to.length == 2 &&
            top.move.to == stateBefore.enPassant &&
            stateBefore.board[top.move.to] == null
        val capturedPiece = if (isEnPassantCapture) {
            stateBefore.board["${top.move.to[0]}${top.move.from[1]}"]
        } else {
            stateBefore.board[top.move.to]
        }
        val parsed = ParsedMove(
            ply = top.move.ply,
            moveNumber = top.move.moveNumber,
            isWhite = top.move.isWhite,
            san = top.move.san,
            uci = top.move.uci,
            from = top.move.from,
            to = top.move.to,
            piece = top.move.piece,
            capturedPiece = capturedPiece,
            promotionPiece = top.move.uci.getOrNull(4),
            isCastling = top.move.san.startsWith("O-O") || top.move.san.startsWith("0-0"),
            isCheckmateAfter = isMateAfter,
            fenBefore = top.move.fenBefore,
            fenAfter = top.move.fenAfter,
            boardBefore = stateBefore.board,
            boardAfter = stateAfter.board
        )
        evaluateLiveMoveAsync(
            seq = ++liveEvalSeq,
            nodeIndex = liveBranch.lastIndex,
            parsedMove = parsed,
            isCheckAfter = top.move.isCheckAfter,
            prevOppEpLoss = top.prevOppEpLoss,
            cachedBeforeCpWhite = if (usePrev) prevNode?.afterCpWhite else cachedForFen?.evalBeforeCp,
            cachedBeforeMateWhite = if (usePrev) prevNode?.afterMateWhite else cachedForFen?.mateBefore,
            cachedBeforeBestUci = if (usePrev) prevNode?.afterBestUci else cachedForFen?.bestMoveUci,
            cachedBeforePv = if (usePrev) prevNode?.afterPvUci.orEmpty() else cachedForFen?.pvUci.orEmpty()
        )
    }

    private fun undoLiveMove() {
        if (liveBranch.isEmpty()) return
        cancelActiveLiveEval()
        liveEvalSeq++
        liveBranch.removeAt(liveBranch.lastIndex)
        selectedSquare = null
        legalTargets = emptyList()
        mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
        if (liveBranch.isEmpty()) {
            // Keep liveEngine alive until onStop/onDestroy to avoid spawning overlapping Stockfish processes
            jumpToPly(currentPly, animate = false)
        } else {
            activeFen = liveBranch.last().move.fenAfter
            renderActiveView(animateMove = false)
            updateExplainPanel()
            updateActionButtonStates()
            reEvaluateTopLiveNodeIfNeeded()
        }
    }

    private fun returnToGamePosition() {
        cancelTransientJobs()
        clearLiveBranch()
        mode = ReviewMode.NORMAL
        jumpToPly(currentPly, animate = false)
    }

    private fun clearLiveBranch() {
        cancelActiveLiveEval()
        liveEvalSeq++
        liveBranch.clear()
    }

    private fun stopLiveEngine() {
        liveEngine?.requestStopSearch()
        liveEngine?.stopEngine()
        liveEngine = null
    }

    private fun cancelFastForward() {
        fastForwardJob?.cancel()
        fastForwardJob = null
    }

    private fun cancelTransientJobs() {
        cancelFastForward()
        showLineJob?.cancel()
        showLineJob = null
        showLineFinished = false
        selectedSquare = null
        legalTargets = emptyList()
    }

    private fun setActionItemState(icon: ImageView, label: TextView, active: Boolean, enabled: Boolean = true) {
        val color = when {
            !enabled -> 0xFF555552.toInt()
            active -> ContextCompat.getColor(this, R.color.accent)
            else -> ContextCompat.getColor(this, R.color.text_secondary)
        }
        icon.imageTintList = ColorStateList.valueOf(color)
        label.setTextColor(color)
    }

    private fun updateActionButtonStates() {
        val move = activeAnalyzedMove()

        val explainEnabled = move != null
        binding.btnExplain.isEnabled = explainEnabled
        setActionItemState(binding.ivExplainIcon, binding.tvExplainLabel, active = explainExpanded, enabled = explainEnabled)

        val bestEnabled = move != null && !move.bestMoveUci.isNullOrBlank()
        binding.btnBestMove.isEnabled = bestEnabled
        setActionItemState(binding.ivBestIcon, binding.tvBestLabel, active = mode == ReviewMode.BEST_PREVIEW, enabled = bestEnabled)

        val retryEnabled = move != null && !move.bestMoveUci.isNullOrBlank()
        binding.btnRetry.isEnabled = retryEnabled
        setActionItemState(binding.ivRetryIcon, binding.tvRetryLabel, active = mode == ReviewMode.RETRY, enabled = retryEnabled)
    }

    private fun makeCircleBg(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!showingSummary && mode == ReviewMode.LIVE_BRANCH && liveBranch.lastOrNull()?.isEvaluated == false) {
            reEvaluateTopLiveNodeIfNeeded()
        }
    }

    override fun onStop() {
        val wasFastForwarding = fastForwardJob?.isActive == true
        val wasShowingLine = mode == ReviewMode.SHOW_LINE
        cancelTransientJobs()
        cancelActiveLiveEval()
        liveEvalSeq++
        stopLiveEngine()
        if (wasShowingLine) {
            mode = if (liveBranch.isNotEmpty()) ReviewMode.LIVE_BRANCH else ReviewMode.NORMAL
            if (report != null && !showingSummary) {
                renderActiveView(animateMove = false)
                updateExplainPanel()
                updateActionButtonStates()
            }
        } else if (wasFastForwarding && report != null && !showingSummary) {
            updateExplainPanel()
        }
        super.onStop()
    }

    override fun onDestroy() {
        analysisJob?.cancel()
        cancelTransientJobs()
        clearLiveBranch()
        stopLiveEngine()
        super.onDestroy()
    }
}
