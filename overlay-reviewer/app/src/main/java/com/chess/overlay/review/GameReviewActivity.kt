package com.chess.overlay.review

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.chess.overlay.PreferencesManager
import com.chess.overlay.databinding.ActivityGameReviewBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class GameReviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FETCH_LATEST = "fetch_latest"
        const val EXTRA_PGN_TOKEN = "extra_pgn_token"
        const val EXTRA_GAME_ID = "extra_game_id"
        const val EXTRA_USERNAME = "extra_username"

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

    private lateinit var binding: ActivityGameReviewBinding
    private var report: GameReviewReport? = null
    private var boardSnapshots: List<Map<String, Char>> = emptyList()
    private var currentPly: Int = 0
    private var flipped: Boolean = false
    private var isPlaying: Boolean = false
    private var analysisJob: Job? = null

    private val playHandler = Handler(Looper.getMainLooper())
    private val playRunnable = object : Runnable {
        override fun run() {
            val r = report ?: return
            if (!isPlaying) return
            if (currentPly < r.moves.size) {
                jumpToPly(currentPly + 1)
                playHandler.postDelayed(this, 850L)
            } else {
                setPlaying(false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGameReviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.reviewRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        setupControls()
        startLoadingAndReview()
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnFlipBoard.setOnClickListener {
            flipped = !flipped
            updatePlayerStrips()
            renderCurrentPly()
        }
        binding.btnFirst.setOnClickListener {
            setPlaying(false)
            jumpToPly(0)
        }
        binding.btnPrev.setOnClickListener {
            setPlaying(false)
            jumpToPly(currentPly - 1)
        }
        binding.btnNext.setOnClickListener {
            setPlaying(false)
            jumpToPly(currentPly + 1)
        }
        binding.btnLast.setOnClickListener {
            setPlaying(false)
            val total = report?.moves?.size ?: 0
            jumpToPly(total)
        }
        binding.btnPlayPause.setOnClickListener {
            val r = report ?: return@setOnClickListener
            if (isPlaying) {
                setPlaying(false)
            } else {
                if (currentPly >= r.moves.size) jumpToPly(0)
                setPlaying(true)
            }
        }
        binding.evalGraph.onPlySelected = { ply ->
            setPlaying(false)
            jumpToPly(ply)
        }
    }

    private fun setPlaying(playing: Boolean) {
        isPlaying = playing
        binding.btnPlayPause.text = if (playing) "❚❚" else "▶"
        playHandler.removeCallbacks(playRunnable)
        if (playing) {
            playHandler.postDelayed(playRunnable, 650L)
        }
    }

    private fun startLoadingAndReview() {
        val fetchLatest = intent.getBooleanExtra(EXTRA_FETCH_LATEST, false)
        val pgnToken = intent.getStringExtra(EXTRA_PGN_TOKEN)
        val gameIdHint = intent.getStringExtra(EXTRA_GAME_ID)
        val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty().trim()
        val speed = PreferencesManager.getReviewSpeed(this)

        binding.loadingOverlay.visibility = View.VISIBLE
        binding.tvLoadingHint.text = "${speed.label} mode (${speed.etaLabel}) · Press Back to cancel"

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

                // Load cached review off the Main thread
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

                // Precompute board snapshots off the Main thread
                val snaps = withContext(Dispatchers.Default) {
                    val list = ArrayList<Map<String, Char>>(finalReport.moves.size + 1)
                    list.add(PgnParser.parseFenState(finalReport.startingFen).board)
                    for (m in finalReport.moves) {
                        list.add(PgnParser.parseFenState(m.fenAfter).board)
                    }
                    list
                }

                // Auto-orient board to the configured user's color
                flipped = username.isNotEmpty() && finalReport.blackName.equals(username, ignoreCase = true)
                onReportReady(finalReport, snaps, fromCache = cached != null)
            } catch (_: CancellationException) {
                // User cancelled by pressing Back
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@GameReviewActivity, "Review error: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    private fun onReportReady(loaded: GameReviewReport, snaps: List<Map<String, Char>>, fromCache: Boolean) {
        report = loaded
        boardSnapshots = snaps

        binding.tvReviewMeta.text = buildString {
            append(if (fromCache) "Saved review" else "${loaded.speedLabel} review")
            if (loaded.date.isNotBlank()) append(" · ${loaded.date}")
            if (loaded.result.isNotBlank()) append(" · ${loaded.result}")
        }

        binding.tvWhiteAccName.text = "${loaded.whiteName} (${loaded.whiteElo})"
        binding.tvBlackAccName.text = "${loaded.blackName} (${loaded.blackElo})"
        binding.tvWhiteAccValue.text = "%.1f%%".format(loaded.whiteAccuracy)
        binding.tvBlackAccValue.text = "%.1f%%".format(loaded.blackAccuracy)

        updatePlayerStrips()
        binding.evalGraph.setMoves(loaded.moves, 0)
        populateCountsTable(loaded)
        populateMovesList(loaded)

        binding.loadingOverlay.visibility = View.GONE
        jumpToPly(0)
    }

    private fun updatePlayerStrips() {
        val r = report ?: return
        val topIsWhite = flipped
        val topName = if (topIsWhite) "${r.whiteName} (${r.whiteElo})" else "${r.blackName} (${r.blackElo})"
        val topAcc = if (topIsWhite) r.whiteAccuracy else r.blackAccuracy
        val botName = if (topIsWhite) "${r.blackName} (${r.blackElo})" else "${r.whiteName} (${r.whiteElo})"
        val botAcc = if (topIsWhite) r.blackAccuracy else r.whiteAccuracy

        binding.tvTopPlayer.text = topName
        binding.tvTopAccuracy.text = "%.1f%%".format(topAcc)
        binding.topColorDot.setBackgroundColor(if (topIsWhite) 0xFFECEAD8.toInt() else 0xFF2C373D.toInt())

        binding.tvBottomPlayer.text = botName
        binding.tvBottomAccuracy.text = "%.1f%%".format(botAcc)
        binding.bottomColorDot.setBackgroundColor(if (topIsWhite) 0xFF2C373D.toInt() else 0xFFECEAD8.toInt())
    }

    private fun jumpToPly(ply: Int) {
        val r = report ?: return
        val clamped = ply.coerceIn(0, r.moves.size)
        currentPly = clamped
        renderCurrentPly()
    }

    private fun renderCurrentPly() {
        val r = report ?: return
        val board = boardSnapshots.getOrNull(currentPly) ?: return

        if (currentPly == 0) {
            binding.reviewBoard.setState(
                board = board,
                flipped = flipped
            )
            binding.evalBar.setEval(0, null, flipped)
            binding.tvCurrentBadge.text = "•"
            binding.tvCurrentBadge.setTextColor(Color.WHITE)
            binding.tvCurrentBadge.background = makeBadgeBg(0xFF3E4A52.toInt())
            binding.tvCurrentMoveLabel.text = "Starting position"
            binding.tvCurrentBestHint.text = "${r.moves.size} plies · tap ▶ or Next to review"
            binding.tvCurrentEval.text = "0.0"
        } else {
            val move = r.moves[currentPly - 1]
            val showBestArrow = move.shouldShowBestMoveArrow()

            binding.reviewBoard.setState(
                board = board,
                flipped = flipped,
                lastMoveFrom = move.from,
                lastMoveTo = move.to,
                bestMoveFrom = if (showBestArrow) move.bestFrom else null,
                bestMoveTo = if (showBestArrow) move.bestTo else null,
                classification = move.classification
            )

            binding.evalBar.setEval(move.evalAfterCp, move.mateAfter, flipped, r.result.takeIf { it != "*" })

            val cls = move.classification
            binding.tvCurrentBadge.text = cls.symbol
            binding.tvCurrentBadge.setTextColor(cls.textColor)
            binding.tvCurrentBadge.background = makeBadgeBg(cls.badgeColor)

            val movePrefix = "${move.moveNumber}${if (move.isWhite) "." else "…"}"
            binding.tvCurrentMoveLabel.text = "$movePrefix ${move.san} — ${cls.displayName}"
            binding.tvCurrentBestHint.text = if (showBestArrow && move.bestFrom != null && move.bestTo != null) {
                "Green arrow: best move (${move.bestFrom} → ${move.bestTo})"
            } else {
                cls.displayName
            }
            binding.tvCurrentEval.text = formatEval(move.evalAfterCp, move.mateAfter)
        }

        binding.evalGraph.setCurrentPly(currentPly)
        updateMoveRowHighlights()
    }

    private fun formatEval(cpWhite: Int?, mateWhite: Int?): String {
        return when {
            mateWhite == 0 -> "#"
            mateWhite != null -> if (mateWhite > 0) "+M$mateWhite" else "-M${abs(mateWhite)}"
            cpWhite != null -> {
                val pawns = cpWhite / 100.0
                if (pawns >= 0) "+%.2f".format(pawns) else "%.2f".format(pawns)
            }
            else -> "0.00"
        }
    }

    private fun populateCountsTable(report: GameReviewReport) {
        val container = binding.countsContainer
        container.removeAllViews()
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        for (cls in MoveClassification.entries) {
            val whiteCount = report.countFor(true, cls)
            val blackCount = report.countFor(false, cls)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(5), dp(4), dp(5))
            }

            val badge = TextView(this).apply {
                text = cls.symbol
                setTextColor(cls.textColor)
                textSize = if (cls.symbol.length >= 2) 10f else 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = makeBadgeBg(cls.badgeColor)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            }

            val nameTv = TextView(this).apply {
                text = cls.displayName
                setTextColor(0xFFDDE3E8.toInt())
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                }
            }

            val wTv = TextView(this).apply {
                text = whiteCount.toString()
                setTextColor(if (whiteCount > 0) 0xFFECEAD8.toInt() else 0xFF5D6770.toInt())
                textSize = 13f
                typeface = if (whiteCount > 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val bTv = TextView(this).apply {
                text = blackCount.toString()
                setTextColor(if (blackCount > 0) Color.WHITE else 0xFF5D6770.toInt())
                textSize = 13f
                typeface = if (blackCount > 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            row.addView(badge)
            row.addView(nameTv)
            row.addView(wTv)
            row.addView(bTv)
            container.addView(row)
        }
    }

    private val moveChipViews = HashMap<Int, TextView>()

    private fun populateMovesList(report: GameReviewReport) {
        val container = binding.movesListContainer
        container.removeAllViews()
        moveChipViews.clear()
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        var i = 0
        while (i < report.moves.size) {
            val first = report.moves[i]
            val whiteMove: AnalyzedMove?
            val blackMove: AnalyzedMove?
            val rowMoveNumber: Int

            if (first.isWhite) {
                whiteMove = first
                rowMoveNumber = first.moveNumber
                val candidateBlack = report.moves.getOrNull(i + 1)
                if (candidateBlack != null && !candidateBlack.isWhite) {
                    blackMove = candidateBlack
                    i += 2
                } else {
                    blackMove = null
                    i += 1
                }
            } else {
                // Handle custom FENs starting with Black to move
                whiteMove = null
                blackMove = first
                rowMoveNumber = first.moveNumber
                i += 1
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }

            val numTv = TextView(this).apply {
                text = "$rowMoveNumber."
                setTextColor(0xFF7D8892.toInt())
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(dp(30), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            row.addView(numTv)

            if (whiteMove != null) {
                val wChip = makeMoveChip(whiteMove, dp)
                moveChipViews[whiteMove.ply] = wChip
                row.addView(wChip)
            } else {
                val placeholder = TextView(this).apply {
                    text = "…"
                    setTextColor(0xFF5D6770.toInt())
                    textSize = 13f
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(6)
                    }
                }
                row.addView(placeholder)
            }

            if (blackMove != null) {
                val bChip = makeMoveChip(blackMove, dp)
                moveChipViews[blackMove.ply] = bChip
                row.addView(bChip)
            } else {
                val spacer = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                }
                row.addView(spacer)
            }

            container.addView(row)
        }
    }

    private fun makeMoveChip(move: AnalyzedMove, dp: (Int) -> Int): TextView {
        val showSym = when (move.classification) {
            MoveClassification.BRILLIANT,
            MoveClassification.GREAT,
            MoveClassification.INACCURACY,
            MoveClassification.MISTAKE,
            MoveClassification.MISS,
            MoveClassification.BLUNDER -> " ${move.classification.symbol}"
            else -> ""
        }
        return TextView(this).apply {
            text = "${move.san}$showSym"
            setTextColor(0xFFEAEAEA.toInt())
            textSize = 13f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                setPlaying(false)
                jumpToPly(move.ply)
            }
        }
    }

    private fun updateMoveRowHighlights() {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        for ((ply, tv) in moveChipViews) {
            if (ply == currentPly) {
                val cls = report?.moves?.getOrNull(ply - 1)?.classification
                tv.background = GradientDrawable().apply {
                    setColor(cls?.badgeColor ?: 0xFF3E4A52.toInt())
                    cornerRadius = dp(8).toFloat()
                }
                tv.setTextColor(cls?.textColor ?: Color.WHITE)
                tv.typeface = Typeface.DEFAULT_BOLD
            } else {
                tv.background = GradientDrawable().apply {
                    setColor(0xFF262D35.toInt())
                    cornerRadius = dp(8).toFloat()
                }
                tv.setTextColor(0xFFEAEAEA.toInt())
                tv.typeface = Typeface.DEFAULT
            }
        }
    }

    private fun makeBadgeBg(color: Int): GradientDrawable {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8).toFloat()
        }
    }

    override fun onDestroy() {
        setPlaying(false)
        analysisJob?.cancel()
        super.onDestroy()
    }
}
