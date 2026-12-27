package com.chess.overlay

import android.content.Context

object PreferencesManager {
    private const val PREFS_NAME = "chess_overlay_prefs"
    private const val KEY_TIMING_MODE = "timing_mode"
    private const val KEY_SELECTED_OPENING_ID = "selected_opening_id"
    private const val KEY_SELECTED_VARIATION_ID = "selected_variation_id"
    private const val KEY_ASSISTANCE_ENABLED = "assistance_enabled"
    private const val KEY_REVIEW_ENABLED = "review_enabled"
    private const val KEY_CHESS_COM_USERNAME = "chess_com_username"
    private const val KEY_REVIEW_SPEED = "review_speed"

    enum class TimingMode {
        AFTER_TURN,
        BEFORE_TURN
    }

    enum class ReviewSpeed(
        val label: String,
        val etaLabel: String,
        val description: String,
        val movetimeMs: Int,
        val multiPv: Int
    ) {
        QUICK(
            label = "Quick",
            etaLabel = "~10–15 sec",
            description = "Fast move ratings & best-move arrows.",
            movetimeMs = 140,
            multiPv = 1
        ),
        BALANCED(
            label = "Balanced",
            etaLabel = "~20–30 sec",
            description = "Better tactics with Great & Brilliant detection.",
            movetimeMs = 260,
            multiPv = 2
        ),
        DEEP(
            label = "Deep",
            etaLabel = "~45–60 sec",
            description = "Strongest check for tricky middlegames & endgames.",
            movetimeMs = 480,
            multiPv = 2
        )
    }

    fun getTimingMode(context: Context): TimingMode {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val modeStr = prefs.getString(KEY_TIMING_MODE, TimingMode.AFTER_TURN.name)
        return try {
            TimingMode.valueOf(modeStr ?: TimingMode.AFTER_TURN.name)
        } catch (_: Exception) {
            TimingMode.AFTER_TURN
        }
    }

    fun setTimingMode(context: Context, mode: TimingMode) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_TIMING_MODE, mode.name).apply()
    }

    fun getSelectedOpeningId(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SELECTED_OPENING_ID, null)?.takeIf { it.isNotBlank() }
    }

    fun getSelectedVariationId(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SELECTED_VARIATION_ID, null)?.takeIf { it.isNotBlank() }
    }

    fun setSelectedOpening(context: Context, openingId: String?, variationId: String? = null) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_SELECTED_OPENING_ID, openingId)
            .putString(KEY_SELECTED_VARIATION_ID, variationId)
            .apply()
    }

    fun isAssistanceEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ASSISTANCE_ENABLED, true)
    }

    fun setAssistanceEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ASSISTANCE_ENABLED, enabled).apply()
    }

    fun isReviewEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_REVIEW_ENABLED, false)
    }

    fun setReviewEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_REVIEW_ENABLED, enabled).apply()
    }

    fun getChessComUsername(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_CHESS_COM_USERNAME, "").orEmpty().trim()
    }

    fun setChessComUsername(context: Context, username: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CHESS_COM_USERNAME, username.trim()).apply()
    }

    fun getReviewSpeed(context: Context): ReviewSpeed {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_REVIEW_SPEED, ReviewSpeed.BALANCED.name)
        return try {
            ReviewSpeed.valueOf(raw ?: ReviewSpeed.BALANCED.name)
        } catch (_: Exception) {
            ReviewSpeed.BALANCED
        }
    }

    fun setReviewSpeed(context: Context, speed: ReviewSpeed) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_REVIEW_SPEED, speed.name).apply()
    }
}
