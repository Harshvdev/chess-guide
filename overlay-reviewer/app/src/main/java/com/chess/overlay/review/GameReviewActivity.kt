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
        NORMAL, RETRY, SHOW_LINE, ANALYSIS
    }

    private lateinit var binding: ActivityGameReviewBinding
    private lateinit var viewModel: GameReviewViewModel
    private var report: GameReviewReport? = null
    private var boardSnapshots: List<Map<String, Char>> = emptyList()
    private var currentPly: Int = 0
    private var flipped: Boolean = false
    private var showBestArrowOverride: Boolean = true
    private var showingSummary: Boolean = true
    private var mode: ReviewMode = ReviewMode.NORMAL
    private var isInitialEvalRender: Boolean = true

    // Interactive Retry / Analysis state
    private var activeFen: String = ""
    private var selectedSquare: String? = null
    private var legalTargets: List<PgnParser.LegalMove> = emptyList()
    private val analysisHistory = ArrayDeque<Triple<String, String?, String?>>() // (fen, from, to)
    private var analysisLastFrom: String? = null
    private var analysisLastTo: String? = null
    private var analysisEngine: ChessEngine? = null
    private var liveAnalysisJob: Job? = null
    private var analysisJob: Job? = null
    private var showLineJob: Job? = null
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
            startAnalysisMode()
        }
        binding.btnStartReview.setOnClickListener {
            showReviewPage(0)
        }
        binding.summaryEvalGraph.onPlyCommitted = { ply ->
            showReviewPage(ply)
        }

        binding.btnBackToSummary.setOnClickListener {
            exitSpecialModes()
            showSummaryPage()
        }
        binding.btnFlipBoard.setOnClickListener {
            flipped = !flipped
            viewModel.flipped = flipped
            updatePlayerStrips(currentBoardForDisplay())
            renderCurrentState(animateMove = false)
        }

        binding.btnPrev.setOnClickListener {
            if (mode == ReviewMode.ANALYSIS && analysisHistory.size > 1) {
                undoAnalysisMove()
                return@setOnClickListener
            }
            exitSpecialModes()
            jumpToPly(currentPly - 1, animate = true)
        }
        binding.btnPrev.setOnLongClickListener {
            exitSpecialModes()
            jumpToPly(0, animate = false)
            true
        }
        binding.btnNext.setOnClickListener {
            exitSpecialModes()
            jumpToPly(currentPly + 1, animate = true)
        }
        binding.btnNext.setOnLongClickListener {
            exitSpecialModes()
            jumpToPly(report?.moves?.size ?: 0, animate = false)
            true
        }
        binding.btnKeyNext.setOnClickListener {
            exitSpecialModes()
            jumpToNextKeyMoment()
        }

        binding.btnRetry.setOnClickListener {
            if (mode == ReviewMode.RETRY) {
                exitSpecialModes()
                renderCurrentState(animateMove = false)
            } else {
                startRetryMode()
            }
        }
        binding.btnShowLine.setOnClickListener {
            if (mode == ReviewMode.SHOW_LINE) {
                exitSpecialModes()
                renderCurrentState(animateMove = false)
            } else {
                startShowLineMode()
            }
        }
        binding.btnBestMove.setOnClickListener {
            if (mode == ReviewMode.RETRY) return@setOnClickListener
            if (mode == ReviewMode.ANALYSIS) {
                showBestArrowOverride = !showBestArrowOverride
                viewModel.showBestArrowOverride = showBestArrowOverride
                updateActionButtonStates()
                if (showBestArrowOverride) {
                    runLiveAnalysis(activeFen)
                } else {
                    val state = safeStateFromFen(activeFen) ?: return@setOnClickListener
                    binding.reviewBoard.setState(
                        board = state.board,
                        flipped = flipped,
                        lastMoveFrom = analysisLastFrom,
                        lastMoveTo = analysisLastTo,
                        checkSquare = PgnParser.findKingInCheckSquare(state.board, state.whiteToMove),
                        interactiveEnabled = true
                    )
                }
                return@setOnClickListener
            }
            if (mode == ReviewMode.SHOW_LINE) {
                exitSpecialModes()
            }
            showBestArrowOverride = !showBestArrowOverride
            viewModel.showBestArrowOverride = showBestArrowOverride
            updateActionButtonStates()
            renderCurrentState(animateMove = false)
        }
        binding.btnAnalysis.setOnClickListener {
            if (mode == ReviewMode.ANALYSIS) {
                exitSpecialModes()
                renderCurrentState(animateMove = false)
            } else {
                startAnalysisMode()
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

        // Clean 2-line opening & meta display (never truncated uglily)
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

        // Players + green winner border (mirrors Chess.com Screenshot 1)
        binding.tvWhiteAccName.text = loaded.whiteName
        binding.tvBlackAccName.text = loaded.blackName
        binding.tvWhiteEloSub.text = "(${loaded.whiteElo})"
        binding.tvBlackEloSub.text = "(${loaded.blackElo})"

        val whiteWon = loaded.result == "1-0" || (loaded.result != "0-1" && loaded.whiteAccuracy > loaded.blackAccuracy)
        val blackWon = loaded.result == "0-1" || (loaded.result != "1-0" && loaded.blackAccuracy > loaded.whiteAccuracy)
        binding.whiteAvatarFrame.setBackgroundResource(if (whiteWon) R.drawable.bg_avatar_white_win else R.drawable.bg_avatar_white)
        binding.blackAvatarFrame.setBackgroundResource(if (blackWon) R.drawable.bg_avatar_black_win else R.drawable.bg_avatar_black)

        // Clean bold pills matching Screenshots 1–2 (no cluttered % inside pill)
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

    /**
     * Chess.com Android 3-column Move Breakdown matrix:
     * [Label (left)]  [White Count (bold colored)]  [26dp Circle Badge]  [Black Count (bold colored)]
     */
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

    /**
     * Clean borderless Chess.com Android horizontal move strip (Screenshot 4):
     * muted gray move numbers, colored inline badge + colored text for notable moves,
     * crisp bordered dark box ONLY on the active move.
     */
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
                    exitSpecialModes()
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

    private fun jumpToPly(ply: Int, animate: Boolean) {
        val r = report ?: return
        currentPly = ply.coerceIn(0, r.moves.size)
        viewModel.currentPly = currentPly
        updateMoveStripHighlight(currentPly)
        updateActionButtonStates()
        renderCurrentState(animateMove = animate)
    }

    private fun jumpToNextKeyMoment() {
        val r = report ?: return
        val next = r.moves.firstOrNull { it.ply > currentPly && it.isKeyMoment() }
            ?: r.moves.firstOrNull { it.isKeyMoment() }
        if (next != null) {
            jumpToPly(next.ply, animate = true)
        } else {
            Toast.makeText(this, "No key moments in this game", Toast.LENGTH_SHORT).show()
        }
    }

    private fun currentBoardForDisplay(): Map<String, Char> {
        return if (mode == ReviewMode.ANALYSIS || mode == ReviewMode.RETRY) {
            safeStateFromFen(activeFen)?.board ?: (boardSnapshots.getOrNull(currentPly) ?: emptyMap())
        } else {
            boardSnapshots.getOrNull(currentPly) ?: emptyMap()
        }
    }

    private fun renderMaterialIcons(container: LinearLayout, pieces: List<Char>, advantage: Int) {
        container.removeAllViews()
        val size = dp(15)
        for (p in pieces.take(10)) {
            val res = pieceDrawableRes(p)
            if (res == 0) continue
            val iv = ImageView(this).apply {
                setImageResource(res)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = if (p == pieces.lastOrNull()) 0 else -dp(3)
                }
            }
            container.addView(iv)
        }
        if (advantage > 0) {
            val tv = TextView(this).apply {
                text = "+$advantage"
                setTextColor(0xFFB8B5B0.toInt())
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(5), 0, 0, 0)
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
        return when (move.classification) {
            MoveClassification.BRILLIANT -> "${move.san} is brilliant!"
            MoveClassification.GREAT -> "${move.san} is a great move"
            MoveClassification.BOOK -> "${move.san} is a book move"
            MoveClassification.BEST -> "${move.san} is the best move"
            MoveClassification.EXCELLENT -> "${move.san} is excellent"
            MoveClassification.GOOD -> "${move.san} is a good move"
            MoveClassification.INACCURACY -> "${move.san} is an inaccuracy"
            MoveClassification.MISTAKE -> "${move.san} is a mistake"
            MoveClassification.MISS -> "${move.san} is a miss"
            MoveClassification.BLUNDER -> "${move.san} is a blunder"
        }
    }

    private fun renderCurrentState(animateMove: Boolean) {
        val r = report ?: return
        val animateEval = !isInitialEvalRender
        isInitialEvalRender = false

        if (currentPly == 0 && mode == ReviewMode.NORMAL) {
            val board = boardSnapshots.getOrNull(0) ?: return
            updatePlayerStrips(board)
            binding.reviewBoard.setState(board = board, flipped = flipped, animateMove = false)
            binding.evalBar.setEval(0, null, flipped, animate = animateEval)
            binding.ivCurrentBadge.setImageResource(R.drawable.ic_cls_good)
            binding.ivCurrentBadge.background = makeCircleBg(0xFF3D3B38.toInt())
            binding.ivCurrentBadge.contentDescription = "Starting position"
            binding.tvCurrentMoveLabel.text = "Starting position"
            binding.tvCurrentSubLabel.text = "${r.moves.size} plies · tap Next for key moves"
            binding.tvCurrentEval.text = EvalFormatter.formatSigned(0, null)
            return
        }

        val move = r.moves.getOrNull((currentPly - 1).coerceAtLeast(0)) ?: return
        val board = boardSnapshots.getOrNull(currentPly) ?: return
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
            animateMove = animateMove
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

    // ==================== SPECIAL MODES: RETRY / SHOW / ANALYSIS ====================

    private fun startRetryMode() {
        val r = report ?: return
        val move = r.moves.getOrNull(currentPly - 1) ?: return
        if (!move.classification.isRetryable() || move.bestMoveUci.isNullOrBlank()) {
            Toast.makeText(this, "Retry is available on Mistakes, Misses, and Blunders", Toast.LENGTH_SHORT).show()
            return
        }
        val state = safeStateFromFen(move.fenBefore) ?: run {
            Toast.makeText(this, "Position unavailable for retry", Toast.LENGTH_SHORT).show()
            return
        }
        exitSpecialModes()
        mode = ReviewMode.RETRY
        activeFen = move.fenBefore
        selectedSquare = null
        legalTargets = emptyList()

        // Preserve opponent's previous move highlight for clear tactical context
        val prevMove = r.moves.getOrNull(currentPly - 2)
        updatePlayerStrips(state.board)
        binding.reviewBoard.setState(
            board = state.board,
            flipped = flipped,
            lastMoveFrom = prevMove?.from,
            lastMoveTo = prevMove?.to,
            interactiveEnabled = true,
            checkSquare = PgnParser.findKingInCheckSquare(state.board, move.isWhite)
        )
        binding.ivCurrentBadge.setImageResource(R.drawable.ic_nav_retry)
        binding.ivCurrentBadge.background = makeCircleBg(0xFF81B64C.toInt())
        binding.ivCurrentBadge.contentDescription = "Retry mode"
        binding.tvCurrentMoveLabel.text = "Find the best move"
        binding.tvCurrentSubLabel.text = if (move.isWhite) "White to move" else "Black to move"
        updateActionButtonStates()
    }

    private fun startShowLineMode() {
        val r = report ?: return
        val move = r.moves.getOrNull(currentPly - 1) ?: return
        val pv = move.pvUci
        if (pv.isEmpty()) {
            Toast.makeText(this, "No continuation line available", Toast.LENGTH_SHORT).show()
            return
        }
        exitSpecialModes()
        mode = ReviewMode.SHOW_LINE
        showLineFinished = false
        updateActionButtonStates()

        showLineJob = lifecycleScope.launch {
            var fen = move.fenBefore
            val playedSan = mutableListOf<String>()
            for ((idx, uci) in pv.withIndex()) {
                val san = PgnParser.uciToSan(fen, uci) ?: break
                val applied = PgnParser.applyUciMove(fen, uci) ?: break
                val nextState = safeStateFromFen(applied.first) ?: break
                playedSan.add(san)
                val from = uci.substring(0, 2)
                val to = uci.substring(2, 4)
                val board = applied.second

                updatePlayerStrips(board)
                binding.reviewBoard.setState(
                    board = board,
                    flipped = flipped,
                    lastMoveFrom = from,
                    lastMoveTo = to,
                    checkSquare = PgnParser.findKingInCheckSquare(board, nextState.whiteToMove),
                    animateMove = idx > 0
                )
                binding.tvCurrentMoveLabel.text = "Engine Line (${idx + 1}/${pv.size})"
                binding.tvCurrentSubLabel.text = playedSan.joinToString(" ")
                fen = applied.first
                delay(900L)
            }
            showLineFinished = true
            binding.tvCurrentMoveLabel.text = "Engine Line Complete"
            updateActionButtonStates()
        }
    }

    private fun startAnalysisMode() {
        val r = report ?: return
        val fen = if (currentPly == 0) r.startingFen else r.moves.getOrNull(currentPly - 1)?.fenAfter ?: return
        val state = safeStateFromFen(fen) ?: run {
            Toast.makeText(this, "Position unavailable for analysis", Toast.LENGTH_SHORT).show()
            return
        }
        exitSpecialModes()
        mode = ReviewMode.ANALYSIS
        activeFen = fen
        selectedSquare = null
        legalTargets = emptyList()
        analysisLastFrom = r.moves.getOrNull(currentPly - 1)?.from
        analysisLastTo = r.moves.getOrNull(currentPly - 1)?.to
        analysisHistory.clear()
        analysisHistory.addLast(Triple(activeFen, analysisLastFrom, analysisLastTo))

        updatePlayerStrips(state.board)
        binding.reviewBoard.setState(
            board = state.board,
            flipped = flipped,
            lastMoveFrom = analysisLastFrom,
            lastMoveTo = analysisLastTo,
            checkSquare = PgnParser.findKingInCheckSquare(state.board, state.whiteToMove),
            interactiveEnabled = true
        )
        binding.tvCurrentMoveLabel.text = "Free Analysis"
        binding.tvCurrentSubLabel.text = "Tap a piece to explore moves"
        updateActionButtonStates()
        runLiveAnalysis(activeFen)
    }

    private fun undoAnalysisMove() {
        if (analysisHistory.size <= 1) return
        analysisHistory.removeLast()
        val prev = analysisHistory.last()
        activeFen = prev.first
        analysisLastFrom = prev.second
        analysisLastTo = prev.third
        selectedSquare = null
        legalTargets = emptyList()
        val state = safeStateFromFen(activeFen) ?: return
        updatePlayerStrips(state.board)
        binding.reviewBoard.setState(
            board = state.board,
            flipped = flipped,
            lastMoveFrom = analysisLastFrom,
            lastMoveTo = analysisLastTo,
            checkSquare = PgnParser.findKingInCheckSquare(state.board, state.whiteToMove),
            interactiveEnabled = true
        )
        binding.tvCurrentMoveLabel.text = "Free Analysis"
        binding.tvCurrentSubLabel.text = "Analyzing..."
        runLiveAnalysis(activeFen)
    }

    private fun handleBoardSquareTap(square: String) {
        if (mode != ReviewMode.RETRY && mode != ReviewMode.ANALYSIS) return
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
            .show()
    }

    private fun executeUserBoardMove(match: PgnParser.LegalMove) {
        val uci = match.uci
        if (mode == ReviewMode.RETRY) {
            val targetMove = report?.moves?.getOrNull(currentPly - 1) ?: return
            val expectedUci = targetMove.bestMoveUci.orEmpty()
            val isCorrect = if (expectedUci.length == 5) {
                expectedUci.equals(uci, ignoreCase = true)
            } else {
                expectedUci.equals(uci, ignoreCase = true) ||
                    (targetMove.bestFrom == match.from && targetMove.bestTo == match.to)
            }
            val applied = PgnParser.applyUciMove(activeFen, uci) ?: return
            val board = applied.second
            if (isCorrect) {
                val san = targetMove.bestMoveSan ?: PgnParser.uciToSan(activeFen, uci) ?: uci
                val checkSq = PgnParser.findKingInCheckSquare(board, !targetMove.isWhite)
                updatePlayerStrips(board)
                binding.reviewBoard.setState(
                    board = board,
                    flipped = flipped,
                    lastMoveFrom = match.from,
                    lastMoveTo = match.to,
                    classification = MoveClassification.BEST,
                    checkSquare = checkSq,
                    interactiveEnabled = false,
                    animateMove = true
                )
                binding.evalBar.setEval(targetMove.evalBeforeCp, targetMove.mateBefore, flipped, animate = true)
                binding.tvCurrentEval.text = EvalFormatter.formatSigned(targetMove.evalBeforeCp, targetMove.mateBefore)
                binding.ivCurrentBadge.setImageResource(MoveClassification.BEST.iconRes)
                binding.ivCurrentBadge.background = makeCircleBg(MoveClassification.BEST.badgeColor)
                binding.ivCurrentBadge.contentDescription = "Correct move"
                binding.tvCurrentMoveLabel.text = "Correct! $san is best"
                binding.tvCurrentSubLabel.text = "Tap Next for the next key moment"
                mode = ReviewMode.NORMAL
                updateActionButtonStates()
            } else {
                Toast.makeText(this, "Not the best move — try again!", Toast.LENGTH_SHORT).show()
                selectedSquare = null
                legalTargets = emptyList()
                binding.reviewBoard.setInteractiveSelection(null, emptySet())
            }
            return
        }

        // Free Analysis mode
        val san = PgnParser.uciToSan(activeFen, uci) ?: uci
        val applied = PgnParser.applyUciMove(activeFen, uci) ?: return
        val nextState = safeStateFromFen(applied.first) ?: return
        activeFen = applied.first
        analysisLastFrom = match.from
        analysisLastTo = match.to
        analysisHistory.addLast(Triple(activeFen, analysisLastFrom, analysisLastTo))
        selectedSquare = null
        legalTargets = emptyList()
        updatePlayerStrips(applied.second)
        binding.reviewBoard.setState(
            board = applied.second,
            flipped = flipped,
            lastMoveFrom = analysisLastFrom,
            lastMoveTo = analysisLastTo,
            checkSquare = PgnParser.findKingInCheckSquare(applied.second, nextState.whiteToMove),
            interactiveEnabled = true,
            animateMove = true
        )
        binding.tvCurrentMoveLabel.text = "Analysis · $san"
        binding.tvCurrentSubLabel.text = "Analyzing..."
        runLiveAnalysis(activeFen)
    }

    private fun runLiveAnalysis(fen: String) {
        liveAnalysisJob?.cancel()
        liveAnalysisJob = lifecycleScope.launch {
            val engine = analysisEngine ?: ChessEngine(applicationContext).also { analysisEngine = it }
            val ready = engine.startEngine()
            if (!ready || mode != ReviewMode.ANALYSIS) return@launch
            val res = engine.analyzePositionMultiPv(fen, movetimeMs = 550, multiPv = 1) ?: return@launch
            if (mode != ReviewMode.ANALYSIS || activeFen != fen) return@launch

            val state = safeStateFromFen(fen) ?: return@launch
            val line = res.lines.firstOrNull()
            val isWhiteTurn = state.whiteToMove
            val cpWhite = if (isWhiteTurn) line?.scoreCp else line?.scoreCp?.let { -it }
            val mateWhite = if (isWhiteTurn) line?.mateIn else line?.mateIn?.let { -it }
            val bestUci = res.bestMoveUci ?: line?.moveUci
            val bestSan = bestUci?.let { PgnParser.uciToSan(fen, it) }
            val bf = if (showBestArrowOverride) bestUci?.takeIf { it.length >= 4 }?.substring(0, 2) else null
            val bt = if (showBestArrowOverride) bestUci?.takeIf { it.length >= 4 }?.substring(2, 4) else null

            binding.reviewBoard.setState(
                board = state.board,
                flipped = flipped,
                lastMoveFrom = analysisLastFrom,
                lastMoveTo = analysisLastTo,
                bestMoveFrom = bf,
                bestMoveTo = bt,
                checkSquare = PgnParser.findKingInCheckSquare(state.board, isWhiteTurn),
                interactiveEnabled = true
            )
            binding.evalBar.setEval(cpWhite, mateWhite, flipped, animate = true)
            binding.tvCurrentEval.text = EvalFormatter.formatSigned(cpWhite, mateWhite)
            binding.tvCurrentSubLabel.text = if (bestSan != null) "Best: $bestSan" else "Live Stockfish"
        }
    }

    private fun exitSpecialModes() {
        showLineJob?.cancel()
        showLineJob = null
        showLineFinished = false
        liveAnalysisJob?.cancel()
        liveAnalysisJob = null
        if (mode == ReviewMode.ANALYSIS) {
            analysisEngine?.stopEngine()
            analysisEngine = null
            analysisHistory.clear()
        }
        analysisLastFrom = null
        analysisLastTo = null
        selectedSquare = null
        legalTargets = emptyList()
        mode = ReviewMode.NORMAL
        updateActionButtonStates()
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
        val move = report?.moves?.getOrNull(currentPly - 1)

        val canRetry = move != null && move.classification.isRetryable() && !move.bestMoveUci.isNullOrBlank()
        val retryEnabled = canRetry || mode == ReviewMode.RETRY
        binding.btnRetry.isEnabled = retryEnabled
        setActionItemState(binding.ivRetryIcon, binding.tvRetryLabel, active = mode == ReviewMode.RETRY, enabled = retryEnabled)

        val hasPv = move != null && move.pvUci.isNotEmpty()
        val showEnabled = hasPv || mode == ReviewMode.SHOW_LINE
        binding.btnShowLine.isEnabled = showEnabled
        binding.ivShowIcon.setImageResource(
            if (mode == ReviewMode.SHOW_LINE && !showLineFinished) R.drawable.ic_nav_pause else R.drawable.ic_nav_play
        )
        binding.tvShowLabel.text = if (mode == ReviewMode.SHOW_LINE) "Hide" else "Show"
        setActionItemState(binding.ivShowIcon, binding.tvShowLabel, active = mode == ReviewMode.SHOW_LINE, enabled = showEnabled)

        val bestEnabled = mode != ReviewMode.RETRY
        binding.btnBestMove.isEnabled = bestEnabled
        val bestActive = showBestArrowOverride && (mode == ReviewMode.NORMAL || mode == ReviewMode.ANALYSIS)
        setActionItemState(binding.ivBestIcon, binding.tvBestLabel, active = bestActive, enabled = bestEnabled)

        binding.tvAnalysisLabel.text = if (mode == ReviewMode.ANALYSIS) "Return" else "Analysis"
        setActionItemState(binding.ivAnalysisIcon, binding.tvAnalysisLabel, active = mode == ReviewMode.ANALYSIS, enabled = true)
    }

    private fun makeCircleBg(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    override fun onDestroy() {
        analysisJob?.cancel()
        showLineJob?.cancel()
        liveAnalysisJob?.cancel()
        analysisEngine?.stopEngine()
        analysisEngine = null
        super.onDestroy()
    }
}
