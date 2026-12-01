package com.chess.overlay

import android.content.Context

object PreferencesManager {
    private const val PREFS_NAME = "chess_overlay_prefs"
    private const val KEY_TIMING_MODE = "timing_mode"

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
}
