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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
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
    private var analysisLastFrom: String? = null
    private var analysisLastTo: String? = null
    private var analysisEngine: ChessEngine? = null
    private var liveAnalysisJob: Job? = null
    private var analysisJob: Job? = null
    private var showLineJob: Job? = null

    // Horizontal move strip views with O(1) highlight updates
    private val moveChipViews = HashMap<Int, TextView>()
    private var lastHighlightedPly: Int? = null
    private var inactiveChipBg: GradientDrawable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGameReviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewModel = ViewModelProvider(this)[GameReviewViewModel::class.java]

        inactiveChipBg = GradientDrawable().apply {
            setColor(ContextCompat.getColor(this@GameReviewActivity, R.color.surface))
            cornerRadius = dp(8).toFloat()
        }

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
            // Instant restore across configuration changes (no Stockfish re-run)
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

    private fun setupControls() {
        binding.btnCancelLoading.setOnClickListener {
            analysisJob?.cancel()
            finish()
        }
        binding.btnSummaryBack.setOnClickListener { finish() }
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
            updatePlayerStrips(currentBoardForDisplay())
            renderCurrentState(animateMove = false)
        }

        binding.btnFirst.setOnClickListener {
            exitSpecialModes()
            jumpToPly(0, animate = false)
        }
        binding.btnPrev.setOnClickListener {
            exitSpecialModes()
            jumpToPly(currentPly - 1, animate = true)
        }
        binding.btnNext.setOnClickListener {
            exitSpecialModes()
            jumpToPly(currentPly + 1, animate = true)
        }
        binding.btnLast.setOnClickListener {
            exitSpecialModes()
            jumpToPly(report?.moves?.size ?: 0, animate = false)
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
            if (mode == ReviewMode.SHOW_LINE || mode == ReviewMode.RETRY) {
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

                val snaps = withContext(Dispatchers.Default) {
                    val list = ArrayList<Map<String, Char>>(finalReport.moves.size + 1)
                    list.add(PgnParser.parseFenState(finalReport.startingFen).board)
                    for (m in finalReport.moves) {
                        list.add(PgnParser.parseFenState(m.fenAfter).board)
                    }
                    list
                }

                flipped = username.isNotEmpty() && finalReport.blackName.equals(username, ignoreCase = true)
                onReportReady(finalReport, snaps, fromCache = cached != null)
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

    private fun formatOpeningDisplay(loaded: GameReviewReport): String {
        val name = loaded.openingName.ifBlank { EcoLookup.lookup(this, loaded.eco) }
        val eco = loaded.eco.trim()
        return when {
            name.isNotBlank() && eco.isNotBlank() && !name.equals(eco, ignoreCase = true) -> "$eco · $name"
            name.isNotBlank() -> name
            eco.isNotBlank() -> eco
            else -> ""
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
        viewModel.report = loaded
        viewModel.boardSnapshots = snaps
        viewModel.fromCache = fromCache
        viewModel.flipped = flipped

        val metaParts = mutableListOf<String>()
        metaParts.add(if (fromCache) "Saved review" else "${loaded.speedLabel} review")
        val openingDisplay = formatOpeningDisplay(loaded)
        if (openingDisplay.isNotBlank()) metaParts.add(openingDisplay)
        if (loaded.timeControl.isNotBlank()) metaParts.add(loaded.timeControl)
        if (loaded.date.isNotBlank()) metaParts.add(loaded.date)
        if (loaded.result.isNotBlank()) metaParts.add(loaded.result)
        val metaText = metaParts.joinToString(" · ")

        binding.tvSummaryMeta.text = metaText
        binding.tvReviewMeta.text = buildString {
            val shortOpening = loaded.openingName.ifBlank { EcoLookup.lookup(this@GameReviewActivity, loaded.eco) }
                .ifBlank { loaded.eco }
            append(if (shortOpening.isNotBlank()) shortOpening else "Game Review")
            if (loaded.result.isNotBlank()) append(" · ${loaded.result}")
        }

        // Accuracy + Estimated Game Rating
        binding.tvWhiteAccName.text = "${loaded.whiteName} (${loaded.whiteElo})"
        binding.tvBlackAccName.text = "${loaded.blackName} (${loaded.blackElo})"
        binding.tvWhiteAccValue.text = String.format(Locale.US, "%.1f%%", loaded.whiteAccuracy)
        binding.tvBlackAccValue.text = String.format(Locale.US, "%.1f%%", loaded.blackAccuracy)
        binding.tvWhiteGameRating.text = "Est. ${loaded.whiteEstimatedElo}"
        binding.tvBlackGameRating.text = "Est. ${loaded.blackEstimatedElo}"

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
                setPadding(dp(4), dp(6), dp(4), dp(6))
                if (firstPly != null) {
                    isClickable = true
                    isFocusable = true
                    background = ContextCompat.getDrawable(this@GameReviewActivity, android.R.drawable.list_selector_background)
                    setOnClickListener { showReviewPage(firstPly) }
                } else {
                    alpha = 0.45f
                }
            }

            val badge = ImageView(this).apply {
                setImageResource(cls.iconRes)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = makeCircleBg(cls.badgeColor)
                contentDescription = cls.displayName
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            }

            val nameTv = TextView(this).apply {
                text = cls.displayName
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                }
            }

            val wTv = TextView(this).apply {
                text = whiteCount.toString()
                setTextColor(if (whiteCount > 0) 0xFFEEEED2.toInt() else 0xFF6B6965.toInt())
                textSize = 13f
                typeface = if (whiteCount > 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val bTv = TextView(this).apply {
                text = blackCount.toString()
                setTextColor(if (blackCount > 0) 0xFFFFFFFF.toInt() else 0xFF6B6965.toInt())
                textSize = 13f
                typeface = if (blackCount > 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            row.addView(badge)
            row.addView(nameTv)
            row.addView(wTv)
            row.addView(bTv)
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

        for ((label, iconRes, grades) in phases) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }

            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(0xFFB8B5B0.toInt())
                contentDescription = label
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            }

            val titleTv = TextView(this).apply {
                text = label
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                }
            }

            val wGradeTv = makeGradePill(grades.first)
            val bGradeTv = makeGradePill(grades.second).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            }

            row.addView(icon)
            row.addView(titleTv)
            row.addView(wGradeTv)
            row.addView(bGradeTv)
            container.addView(row)
        }
    }

    private fun makeGradePill(grade: PhaseGrade): TextView {
        return TextView(this).apply {
            text = grade.label
            setTextColor(grade.color)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(74)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(0xFF262421.toInt())
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun makeInlineClsBadge(cls: MoveClassification): LayerDrawable? {
        val icon = ContextCompat.getDrawable(this, cls.iconRes)?.mutate() ?: return null
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(cls.badgeColor)
            setStroke(dp(1), 0x88FFFFFF.toInt())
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
            val prefix = if (move.isWhite) "${move.moveNumber}. " else ""
            val showInlineBadge = when (move.classification) {
                MoveClassification.BRILLIANT,
                MoveClassification.GREAT,
                MoveClassification.BOOK,
                MoveClassification.INACCURACY,
                MoveClassification.MISTAKE,
                MoveClassification.MISS,
                MoveClassification.BLUNDER -> true
                else -> false
            }
            val sideLabel = if (move.isWhite) "White" else "Black"
            val evalLabel = EvalFormatter.formatSigned(move.evalAfterCp, move.mateAfter)
            val chip = TextView(this).apply {
                text = "$prefix${move.san}"
                setTextColor(0xFFEAEAEA.toInt())
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(40)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = inactiveChipBg?.constantState?.newDrawable()?.mutate() ?: inactiveChipBg
                contentDescription = "$sideLabel move ${move.moveNumber}: ${move.san}, ${move.classification.displayName}, eval $evalLabel"
                if (showInlineBadge) {
                    val badge = makeInlineClsBadge(move.classification)
                    setCompoundDrawablesRelative(badge, null, null, null)
                    compoundDrawablePadding = dp(5)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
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
                background = inactiveChipBg?.constantState?.newDrawable()?.mutate() ?: inactiveChipBg
                setTextColor(0xFFEAEAEA.toInt())
                typeface = Typeface.DEFAULT
                isSelected = false
            }
        }
        val activeView = moveChipViews[ply]
        if (activeView != null) {
            val cls = report?.moves?.getOrNull(ply - 1)?.classification
            activeView.background = GradientDrawable().apply {
                setColor(cls?.badgeColor ?: 0xFF45423E.toInt())
                cornerRadius = dp(8).toFloat()
            }
            activeView.setTextColor(cls?.textColor ?: Color.WHITE)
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
            try {
                PgnParser.parseFenState(activeFen).board
            } catch (_: Exception) {
                boardSnapshots.getOrNull(currentPly) ?: emptyMap()
            }
        } else {
            boardSnapshots.getOrNull(currentPly) ?: emptyMap()
        }
    }

    private fun updatePlayerStrips(board: Map<String, Char>) {
        val r = report ?: return
        val mat = PgnParser.materialInfo(board)
        val topIsWhite = flipped

        val topName = if (topIsWhite) "${r.whiteName} (${r.whiteElo})" else "${r.blackName} (${r.blackElo})"
        val botName = if (topIsWhite) "${r.blackName} (${r.blackElo})" else "${r.whiteName} (${r.whiteElo})"

        val topCap = if (topIsWhite) mat.capturedByWhite else mat.capturedByBlack
        val botCap = if (topIsWhite) mat.capturedByBlack else mat.capturedByWhite
        val topAdv = if (topIsWhite) mat.whiteAdvantage else -mat.whiteAdvantage
        val botAdv = -topAdv

        binding.tvTopPlayer.text = topName
        binding.tvTopMaterial.text = if (topAdv > 0) "$topCap +$topAdv" else topCap
        binding.topColorDot.setBackgroundColor(if (topIsWhite) 0xFFEEEED2.toInt() else 0xFF1E1D1A.toInt())

        binding.tvBottomPlayer.text = botName
        binding.tvBottomMaterial.text = if (botAdv > 0) "$botCap +$botAdv" else botCap
        binding.bottomColorDot.setBackgroundColor(if (topIsWhite) 0xFF1E1D1A.toInt() else 0xFFEEEED2.toInt())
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
            binding.ivCurrentBadge.background = makeCircleBg(0xFF45423E.toInt())
            binding.tvCurrentMoveLabel.text = "Starting position"
            binding.tvCurrentSubLabel.text = "${r.moves.size} plies · tap Next for key moments"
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

        val movePrefix = "${move.moveNumber}${if (move.isWhite) "." else "…"}"
        binding.tvCurrentMoveLabel.text = "$movePrefix ${move.san} · ${cls.displayName}"
        binding.tvCurrentSubLabel.text = if (shouldShowArrow && move.bestMoveSan != null) {
            val bestEval = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
            "Best: ${move.bestMoveSan} ($bestEval)"
        } else if (move.bestMoveSan != null && !move.shouldShowBestMoveArrow()) {
            "Best move played"
        } else {
            cls.displayName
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

        updatePlayerStrips(state.board)
        binding.reviewBoard.setState(
            board = state.board,
            flipped = flipped,
            interactiveEnabled = true,
            checkSquare = PgnParser.findKingInCheckSquare(state.board, move.isWhite)
        )
        binding.tvCurrentMoveLabel.text = "Retry · Find the best move"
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
                binding.tvCurrentMoveLabel.text = "Correct! $san"
                binding.tvCurrentSubLabel.text = "Tap Retry or Next to continue"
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
        liveAnalysisJob?.cancel()
        liveAnalysisJob = null
        if (mode == ReviewMode.ANALYSIS) {
            analysisEngine?.stopEngine()
            analysisEngine = null
        }
        analysisLastFrom = null
        analysisLastTo = null
        selectedSquare = null
        legalTargets = emptyList()
        mode = ReviewMode.NORMAL
        updateActionButtonStates()
    }

    private fun updateActionButtonStates() {
        val activeColor = ContextCompat.getColor(this, R.color.accent)
        val idleColor = ContextCompat.getColor(this, R.color.surface)
        val move = report?.moves?.getOrNull(currentPly - 1)

        val canRetry = move != null && move.classification.isRetryable() && !move.bestMoveUci.isNullOrBlank()
        binding.btnRetry.isEnabled = canRetry || mode == ReviewMode.RETRY
        binding.btnRetry.alpha = if (binding.btnRetry.isEnabled) 1f else 0.4f
        binding.btnRetry.backgroundTintList = ColorStateList.valueOf(if (mode == ReviewMode.RETRY) activeColor else idleColor)

        val hasPv = move != null && move.pvUci.isNotEmpty()
        binding.btnShowLine.isEnabled = hasPv || mode == ReviewMode.SHOW_LINE
        binding.btnShowLine.alpha = if (binding.btnShowLine.isEnabled) 1f else 0.4f
        binding.btnShowLine.text = if (mode == ReviewMode.SHOW_LINE) "Hide" else "Show"
        binding.btnShowLine.backgroundTintList = ColorStateList.valueOf(if (mode == ReviewMode.SHOW_LINE) activeColor else idleColor)

        binding.btnBestMove.backgroundTintList = ColorStateList.valueOf(
            if (showBestArrowOverride && (mode == ReviewMode.NORMAL || mode == ReviewMode.ANALYSIS)) activeColor else idleColor
        )

        binding.btnAnalysis.text = if (mode == ReviewMode.ANALYSIS) "Return" else "Analysis"
        binding.btnAnalysis.backgroundTintList = ColorStateList.valueOf(if (mode == ReviewMode.ANALYSIS) activeColor else idleColor)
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
