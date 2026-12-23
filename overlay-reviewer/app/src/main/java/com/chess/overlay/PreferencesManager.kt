package com.chess.overlay

import android.content.Context

object PreferencesManager {
    private const val PREFS_NAME = "chess_overlay_prefs"
    private const val KEY_TIMING_MODE = "timing_mode"
    private const val KEY_SELECTED_OPENING_ID = "selected_opening_id"
    private const val KEY_SELECTED_VARIATION_ID = "selected_variation_id"
    private const val KEY_ASSISTANCE_ENABLED = "assistance_enabled"

    enum class TimingMode {
        AFTER_TURN,
        BEFORE_TURN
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
}
