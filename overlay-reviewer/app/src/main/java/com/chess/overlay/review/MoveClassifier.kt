package com.chess.overlay.review

import kotlin.math.exp

object MoveClassifier {

    /**
     * Rating-aware Expected Points (win chance 0.0..1.0) from the side-to-move's perspective.
     * Steepness scales gently with player rating, matching the shape of Classification V2.
     */
    fun expectedPoints(cp: Int?, mateIn: Int?, rating: Int): Double {
        if (mateIn != null) {
            return when {
                mateIn > 0 -> (1.0 - (mateIn.coerceAtMost(20) * 0.002)).coerceIn(0.95, 1.0)
                mateIn < 0 -> ((-mateIn).coerceAtMost(20) * 0.002).coerceIn(0.0, 0.05)
                else -> 0.5
            }
        }
        val evalCp = (cp ?: 0).coerceIn(-1500, 1500)
        // Standard CAPS-like coefficient around 0.00368 at 1200 Elo, adjusted for rating
        val clampedRating = rating.coerceIn(400, 3000)
        val k = (0.00368208 + (clampedRating - 1200) * 0.00000065).coerceIn(0.0026, 0.0050)
        return 1.0 / (1.0 + exp(-k * evalCp))
    }

    /**
     * CAPS2-inspired per-move accuracy (0..100) from expected-points loss (0..1).
     */
    fun moveAccuracy(epLoss: Double): Double {
        val dropPct = (epLoss.coerceAtLeast(0.0)) * 100.0
        val raw = 103.1668 * exp(-0.04354 * dropPct) - 3.1669
        return raw.coerceIn(0.0, 100.0)
    }

    fun pieceValue(piece: Char?): Int = when (piece?.lowercaseChar()) {
        'p' -> 1
        'n', 'b' -> 3
        'r' -> 5
        'q' -> 9
        else -> 0
    }

    /**
     * Returns net material from the mover's perspective.
     */
    fun materialBalance(board: Map<String, Char>, forWhite: Boolean): Int {
        var score = 0
        for ((_, p) in board) {
            val v = pieceValue(p)
            score += if (p.isUpperCase() == forWhite) v else -v
        }
        return score
    }

    /**
     * True if the moved piece is non-pawn, worth >= 3, and lands on a square where it is
     * actually offered as a sacrifice (either undefended, or attacked by a strictly lower-value piece),
     * without capturing an equal or higher value piece.
     */
    fun isLikelyPieceSacrifice(move: ParsedMove): Boolean {
        val movedVal = pieceValue(move.piece)
        if (movedVal < 3) return false
        val capturedVal = pieceValue(move.capturedPiece)
        if (capturedVal >= movedVal) return false

        val afterBoard = move.boardAfter
        val lowestAttackerVal = lowestEnemyAttackerValue(afterBoard, move.to, !move.isWhite) ?: return false
        val friendlyDefends = PgnParser.isSquareAttacked(afterBoard, move.to, move.isWhite)

        // Real sacrifice: left completely undefended, or attacked by a strictly cheaper piece
        return !friendlyDefends || lowestAttackerVal < movedVal
    }

    private fun lowestEnemyAttackerValue(board: Map<String, Char>, square: String, byWhite: Boolean): Int? {
        val tf = square[0] - 'a'
        val tr = square[1] - '1'
        var minVal: Int? = null

        fun record(piece: Char) {
            val v = pieceValue(piece)
            if (v > 0 && (minVal == null || v < minVal!!)) {
                minVal = v
            }
        }

        // Check pawns
        val pawnChar = if (byWhite) 'P' else 'p'
        val pawnRank = if (byWhite) tr - 1 else tr + 1
        if (pawnRank in 0..7) {
            if (tf - 1 in 0..7 && board["${'a' + (tf - 1)}${'1' + pawnRank}"] == pawnChar) record(pawnChar)
            if (tf + 1 in 0..7 && board["${'a' + (tf + 1)}${'1' + pawnRank}"] == pawnChar) record(pawnChar)
        }
        if (minVal == 1) return 1

        // Check knights
        val knightChar = if (byWhite) 'N' else 'n'
        val jumps = arrayOf(
            intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
            intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2)
        )
        for (j in jumps) {
            val nf = tf + j[0]
            val nr = tr + j[1]
            if (nf in 0..7 && nr in 0..7 && board["${'a' + nf}${'1' + nr}"] == knightChar) {
                record(knightChar)
                break
            }
        }

        // Check diagonal sliders (bishop / queen)
        val bishopChar = if (byWhite) 'B' else 'b'
        val queenChar = if (byWhite) 'Q' else 'q'
        val bDirs = arrayOf(intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
        for (d in bDirs) {
            var nf = tf + d[0]
            var nr = tr + d[1]
            while (nf in 0..7 && nr in 0..7) {
                val p = board["${'a' + nf}${'1' + nr}"]
                if (p != null) {
                    if (p == bishopChar || p == queenChar) record(p)
                    break
                }
                nf += d[0]
                nr += d[1]
            }
        }

        // Check straight sliders (rook / queen)
        val rookChar = if (byWhite) 'R' else 'r'
        val rDirs = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
        for (d in rDirs) {
            var nf = tf + d[0]
            var nr = tr + d[1]
            while (nf in 0..7 && nr in 0..7) {
                val p = board["${'a' + nf}${'1' + nr}"]
                if (p != null) {
                    if (p == rookChar || p == queenChar) record(p)
                    break
                }
                nf += d[0]
                nr += d[1]
            }
        }

        return minVal
    }

    fun classifyMove(
        move: ParsedMove,
        isBook: Boolean,
        bestMoveUci: String?,
        epBefore: Double,
        epAfter: Double,
        epSecondBest: Double?,
        mateBefore: Int?,
        mateAfterForMover: Int?,
        opponentPrevEpLoss: Double
    ): MoveClassification {
        if (isBook) return MoveClassification.BOOK

        val epLoss = (epBefore - epAfter).coerceAtLeast(0.0)
        val isEngineBest = bestMoveUci != null && bestMoveUci.equals(move.uci, ignoreCase = true)

        val isSoundSacrifice = isLikelyPieceSacrifice(move) &&
            epBefore < 0.92 &&
            epAfter >= 0.45 &&
            (isEngineBest || epLoss <= 0.015)

        if (isSoundSacrifice) {
            return MoveClassification.BRILLIANT
        }

        if (isEngineBest) {
            // Great move: only good move (big gap to 2nd best) OR critical swing
            val bigGap = epSecondBest != null && (epBefore - epSecondBest) >= 0.14
            val criticalHold = epBefore in 0.35..0.85 && epSecondBest != null && (epBefore - epSecondBest) >= 0.11
            if (bigGap || criticalHold) {
                return MoveClassification.GREAT
            }
            return MoveClassification.BEST
        }

        // Check for allowing a forced mate when not already getting mated
        val allowedMate = (mateBefore == null || mateBefore >= 0) && mateAfterForMover != null && mateAfterForMover < 0
        if (allowedMate) {
            return MoveClassification.BLUNDER
        }

        // Check for Miss: opponent just blundered/mistook and player failed to capitalize on winning chance
        if (opponentPrevEpLoss >= 0.12 && epBefore >= 0.70 && epAfter <= 0.58 && epLoss >= 0.12) {
            return MoveClassification.MISS
        }

        return when {
            epLoss >= 0.20 -> MoveClassification.BLUNDER
            epLoss >= 0.10 -> MoveClassification.MISTAKE
            epLoss >= 0.05 -> MoveClassification.INACCURACY
            epLoss >= 0.02 -> MoveClassification.GOOD
            else -> MoveClassification.EXCELLENT
        }
    }

    /**
     * Estimates a Chess.com-style game performance rating (Elo) from accuracy and player ratings.
     */
    fun estimateGameRating(accuracy: Double, playerElo: Int, opponentElo: Int): Int {
        val safeAcc = if (accuracy.isFinite()) accuracy.coerceIn(0.0, 100.0) else 50.0
        val base = ((playerElo + opponentElo) / 2.0).coerceIn(400.0, 2900.0)
        // Accuracy ~72% ~= playing at rating level; scale smoothly above/below
        val delta = ((safeAcc - 72.0) / 28.0) * 550.0
        val estimated = (base + delta).toInt().coerceIn(250, 3200)
        return ((estimated + 25) / 50) * 50
    }

    /**
     * Splits analyzed moves into Opening (<= move 10), Middlegame (non-pawn material > 24),
     * and Endgame (non-pawn material <= 24 after opening) and grades each phase by average accuracy.
     */
    fun computePhaseSummary(moves: List<AnalyzedMove>, forWhite: Boolean): GamePhaseSummary {
        val openingAcc = mutableListOf<Double>()
        val midAcc = mutableListOf<Double>()
        val endAcc = mutableListOf<Double>()

        for (m in moves) {
            if (m.isWhite != forWhite) continue
            val board = PgnParser.parseFenState(m.fenBefore).board
            var nonPawnMat = 0
            for ((_, p) in board) {
                val v = pieceValue(p)
                if (v >= 3) nonPawnMat += v
            }
            when {
                m.moveNumber <= 10 -> openingAcc.add(m.accuracy)
                nonPawnMat <= 24 -> endAcc.add(m.accuracy)
                else -> midAcc.add(m.accuracy)
            }
        }

        return GamePhaseSummary(
            opening = PhaseGrade.fromAccuracy(openingAcc.takeIf { it.isNotEmpty() }?.average()),
            middlegame = PhaseGrade.fromAccuracy(midAcc.takeIf { it.isNotEmpty() }?.average()),
            endgame = PhaseGrade.fromAccuracy(endAcc.takeIf { it.isNotEmpty() }?.average())
        )
    }
}
