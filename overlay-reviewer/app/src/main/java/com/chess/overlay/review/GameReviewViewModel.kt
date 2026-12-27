package com.chess.overlay.review

import androidx.lifecycle.ViewModel

/**
 * Retains loaded review state across configuration changes (split-screen, foldables, rotation)
 * so the user stays on the exact page and ply without re-running Stockfish.
 */
class GameReviewViewModel : ViewModel() {
    var report: GameReviewReport? = null
    var boardSnapshots: List<Map<String, Char>> = emptyList()
    var fromCache: Boolean = false
    var currentPly: Int = 0
    var flipped: Boolean = false
    var showingSummary: Boolean = true
    var showBestArrowOverride: Boolean = true
    var explainExpanded: Boolean = false
}
