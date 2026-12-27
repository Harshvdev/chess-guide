package com.chess.overlay.review

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.chess.overlay.PreferencesManager
import com.chess.overlay.databinding.ActivityRecentGamesBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentGamesActivity : AppCompatActivity() {

    companion object {
        fun launch(context: Context) {
            val intent = Intent(context, RecentGamesActivity::class.java).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var binding: ActivityRecentGamesBinding
    private var loadedGames: List<ChessComGameSummary> = emptyList()
    private var loadedUsername: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecentGamesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.recentGamesRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        binding.btnRecentBack.setOnClickListener { finish() }
        binding.btnPastePgn.setOnClickListener { showPastePgnDialog() }

        loadGames()
    }

    override fun onResume() {
        super.onResume()
        // Refresh cached "Reviewed ✓" badges after returning from GameReviewActivity
        if (loadedGames.isNotEmpty() && loadedUsername.isNotEmpty()) {
            lifecycleScope.launch {
                val cachedIds = withContext(Dispatchers.IO) {
                    loadedGames.filter { ReviewCache.has(this@RecentGamesActivity, it.id) }
                        .map { it.id }
                        .toSet()
                }
                renderGames(loadedGames, loadedUsername, cachedIds)
            }
        }
    }

    private fun loadGames() {
        val username = PreferencesManager.getChessComUsername(this)
        if (username.isBlank()) {
            binding.recentLoadingBar.visibility = View.GONE
            binding.tvRecentStatus.text = "Set your Chess.com username in main settings to browse recent games, or tap Paste PGN."
            return
        }

        binding.recentLoadingBar.visibility = View.VISIBLE
        binding.tvRecentStatus.visibility = View.VISIBLE
        binding.tvRecentStatus.text = "Fetching recent games for $username..."

        lifecycleScope.launch {
            val res = ChessComApiClient.fetchRecentGames(username, limit = 25)
            binding.recentLoadingBar.visibility = View.GONE

            val games = res.getOrElse { err ->
                binding.tvRecentStatus.text = err.message ?: "Failed to load games."
                return@launch
            }

            if (games.isEmpty()) {
                binding.tvRecentStatus.text = "No standard finished games found for $username."
                return@launch
            }

            val cachedIds = withContext(Dispatchers.IO) {
                games.filter { ReviewCache.has(this@RecentGamesActivity, it.id) }
                    .map { it.id }
                    .toSet()
            }

            loadedGames = games
            loadedUsername = username
            binding.tvRecentStatus.visibility = View.GONE
            renderGames(games, username, cachedIds)
        }
    }

    private fun renderGames(
        games: List<ChessComGameSummary>,
        username: String,
        cachedIds: Set<String>
    ) {
        val container = binding.recentGamesList
        container.removeAllViews()
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

        for (game in games) {
            val isCached = cachedIds.contains(game.id)
            val outcome = game.outcomeLabelFor(username)
            val outcomeColor = when (outcome) {
                "Win" -> 0xFF81B64C.toInt()
                "Loss" -> 0xFFFA412D.toInt()
                else -> 0xFFA3A3A0.toInt()
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                setBackgroundResource(com.chess.overlay.R.drawable.bg_card_dark)
                val tv = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                foreground = androidx.core.content.ContextCompat.getDrawable(this@RecentGamesActivity, tv.resourceId)
                isClickable = true
                isFocusable = true
                contentDescription = "${game.whiteUsername} versus ${game.blackUsername}, $outcome, ${game.timeClass}${if (isCached) ", reviewed" else ""}"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                setOnClickListener {
                    GameReviewActivity.launchWithPgn(this@RecentGamesActivity, game.pgn, game.id, username)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val playersTv = TextView(this).apply {
                text = "${game.whiteUsername} (${game.whiteRating}) vs ${game.blackUsername} (${game.blackRating})"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val outcomeTv = TextView(this).apply {
                text = outcome
                setTextColor(outcomeColor)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), 0, 0, 0)
            }

            topRow.addView(playersTv)
            topRow.addView(outcomeTv)

            val dateStr = if (game.endTimeEpochSec > 0) dateFmt.format(Date(game.endTimeEpochSec * 1000L)) else ""
            val metaTv = TextView(this).apply {
                text = buildString {
                    append(game.timeClass.replaceFirstChar { it.uppercase() })
                    if (dateStr.isNotBlank()) append(" · $dateStr")
                    if (isCached) append(" · Reviewed")
                }
                setTextColor(if (isCached) 0xFF81B64C.toInt() else 0xFFA3A3A0.toInt())
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
            }

            card.addView(topRow)
            card.addView(metaTv)
            container.addView(card)
        }
    }

    private fun showPastePgnDialog() {
        val input = EditText(this).apply {
            hint = "Paste PGN here..."
            minLines = 5
            maxLines = 10
            filters = arrayOf(InputFilter.LengthFilter(PgnParser.MAX_PGN_LENGTH))
            gravity = Gravity.TOP or Gravity.START
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF777774.toInt())
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val wrapper = LinearLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        AlertDialog.Builder(this)
            .setTitle("Review Pasted PGN")
            .setView(wrapper)
            .setPositiveButton("Review") { _, _ ->
                val pgn = input.text?.toString()?.trim().orEmpty()
                if (pgn.isEmpty()) {
                    Toast.makeText(this, "PGN is empty", Toast.LENGTH_SHORT).show()
                } else {
                    GameReviewActivity.launchWithPgn(this, pgn)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
