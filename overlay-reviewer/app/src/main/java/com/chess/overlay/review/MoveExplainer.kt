package com.chess.overlay.review

import kotlin.math.abs

/**
 * Generates concise, accurate, offline explanations for played moves and engine recommendations
 * grounded strictly in the real board state, Stockfish evaluation, and PV continuation.
 */
object MoveExplainer {

    fun explainPlayedMove(move: AnalyzedMove, openingName: String = ""): String {
        val side = if (move.isWhite) "White" else "Black"
        val bestSan = move.bestMoveSan
        val bestEval = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
        val afterEval = EvalFormatter.formatSigned(move.evalAfterCp, move.mateAfter)

        val isMate = move.mateAfter == 0 || move.san.contains('#')
        if (isMate) {
            return "$side delivers checkmate with ${move.san}!"
        }

        if (move.classification == MoveClassification.BOOK) {
            return if (openingName.isNotBlank()) {
                "Standard theory in the $openingName."
            } else {
                "This is a standard opening book move."
            }
        }

        val stateBefore by lazy(LazyThreadSafetyMode.NONE) {
            try { PgnParser.parseFenState(move.fenBefore) } catch (_: Exception) { null }
        }
        val boardBefore by lazy(LazyThreadSafetyMode.NONE) {
            stateBefore?.board.orEmpty()
        }
        val boardAfter by lazy(LazyThreadSafetyMode.NONE) {
            try { PgnParser.parseFenState(move.fenAfter).board } catch (_: Exception) { emptyMap() }
        }

        val movedPieceName = pieceName(move.piece)
        val isEnPassant by lazy(LazyThreadSafetyMode.NONE) {
            val sb = stateBefore ?: return@lazy false
            if (move.piece.lowercaseChar() != 'p') return@lazy false
            if (move.from.length != 2 || move.to.length != 2) return@lazy false
            if (move.to != sb.enPassant) return@lazy false
            if (abs(move.to[0] - move.from[0]) != 1) return@lazy false
            val expectedDir = if (move.isWhite) 1 else -1
            if ((move.to[1] - move.from[1]) != expectedDir) return@lazy false
            val expectedEpRank = if (move.isWhite) '6' else '3'
            if (move.to[1] != expectedEpRank) return@lazy false
            if (sb.board[move.to] != null) return@lazy false
            val victim = sb.board["${move.to[0]}${move.from[1]}"]
            victim != null && victim.lowercaseChar() == 'p' && victim.isUpperCase() != move.isWhite
        }
        val capturedPiece by lazy(LazyThreadSafetyMode.NONE) {
            boardBefore[move.to]?.takeIf { it.isUpperCase() != move.isWhite }
                ?: if (isEnPassant) boardBefore["${move.to[0]}${move.from[1]}"] else null
        }
        val isCapture = move.san.contains('x') || isEnPassant
        val isCastling = move.san.startsWith("O-O") || move.san.startsWith("0-0")
        val givesCheck = move.isCheckAfter || move.san.contains('+')
        val isPromotion = move.san.contains('=') || move.uci.length == 5
        val differsFromBest = bestSan != null && !move.bestMoveUci.equals(move.uci, ignoreCase = true)

        val pvPreview by lazy(LazyThreadSafetyMode.NONE) {
            buildPvPreview(stateBefore, move.fenBefore, move.pvUci, maxPlies = 4)
        }
        val hangingWarning by lazy(LazyThreadSafetyMode.NONE) {
            detectLeftHangingPiece(boardAfter, move.to, move.isWhite)
        }
        val forkNote by lazy(LazyThreadSafetyMode.NONE) {
            detectForkOnMove(boardAfter, move.to, move.isWhite)
        }

        return when (move.classification) {
            MoveClassification.BOOK -> "This is a standard opening book move."
            MoveClassification.BRILLIANT -> {
                val base = "${move.san} is a strong piece sacrifice ($afterEval)."
                if (pvPreview.isNotBlank()) "$base Line: $pvPreview" else base
            }
            MoveClassification.GREAT -> {
                val detail = when {
                    forkNote != null -> "$forkNote. "
                    isPromotion -> "Promoting here is critical. "
                    givesCheck -> "This forcing check is the only strong move. "
                    isEnPassant -> "Capturing en passant is the only strong move. "
                    else -> "This was a critical move — alternatives lose significant advantage. "
                }
                "${detail}Eval: $afterEval."
            }
            MoveClassification.BEST -> buildString {
                val victim = capturedPiece
                when {
                    isCastling && givesCheck -> append("Castling improves king safety while delivering check.")
                    isCastling -> append("Castling improves king safety and activates the rook.")
                    isPromotion && isCapture && victim != null -> append("Capturing the ${pieceName(victim)} and promoting is the top choice.")
                    isPromotion -> append("Promoting the pawn is the strongest move.")
                    isCapture && isEnPassant && victim != null -> append("Capturing the pawn en passant keeps control of the position.")
                    isCapture && victim != null -> append("Capturing the ${pieceName(victim)} keeps control of the position.")
                    forkNote != null -> append("$forkNote.")
                    givesCheck -> append("A strong check that keeps the initiative.")
                    else -> append("Top engine choice in this position.")
                }
                if (move.evalAfterCp != null || move.mateAfter != null) append(" Eval: $afterEval.")
            }
            MoveClassification.EXCELLENT -> {
                if (differsFromBest) {
                    "Very close to the top move ($bestSan). Position holds at $afterEval."
                } else {
                    "Solid play keeping the evaluation at $afterEval."
                }
            }
            MoveClassification.GOOD -> {
                val alt = if (differsFromBest) " $bestSan ($bestEval) was slightly sharper." else ""
                "A playable move ($afterEval).$alt"
            }
            MoveClassification.INACCURACY -> buildString {
                append("Drifts from $bestEval to $afterEval.")
                if (hangingWarning != null) append(" $hangingWarning.")
                if (differsFromBest) append(" Better was $bestSan.")
            }
            MoveClassification.MISTAKE -> buildString {
                if (hangingWarning != null) {
                    append("$hangingWarning. ")
                } else {
                    append("Drops the evaluation from $bestEval to $afterEval. ")
                }
                if (differsFromBest) {
                    append("$bestSan was stronger here.")
                }
            }
            MoveClassification.MISS -> buildString {
                append("Missed a winning chance ($bestEval → $afterEval).")
                if (differsFromBest) {
                    append(" Playing $bestSan would have capitalized on the opponent's error.")
                }
            }
            MoveClassification.BLUNDER -> buildString {
                val safeMate = move.mateAfter?.coerceIn(-999, 999)
                val victim = capturedPiece
                if (safeMate != null && ((move.isWhite && safeMate < 0) || (!move.isWhite && safeMate > 0))) {
                    val m = abs(safeMate)
                    append("Allows a forced checkmate in $m! ")
                } else if (hangingWarning != null) {
                    append("$hangingWarning! ")
                } else if (isCapture && isEnPassant && victim != null) {
                    append("Taking the pawn en passant overlooks a tactic ($bestEval → $afterEval). ")
                } else if (isCapture && victim != null) {
                    append("Taking the ${pieceName(victim)} overlooks a tactic ($bestEval → $afterEval). ")
                } else {
                    append("Severe mistake moving the $movedPieceName ($bestEval → $afterEval). ")
                }
                if (differsFromBest) {
                    append("Best was $bestSan.")
                }
            }
        }
    }

    fun explainBestMove(move: AnalyzedMove): String {
        val bestSan = move.bestMoveSan ?: return "No alternative move available."
        val bestEval = EvalFormatter.formatSigned(move.evalBeforeCp, move.mateBefore)
        val pvPreview = buildPvPreview(null, move.fenBefore, move.pvUci, maxPlies = 5)
        val safeMateBefore = move.mateBefore?.coerceIn(-999, 999)
        val mateNote = when {
            safeMateBefore != null && safeMateBefore != 0 &&
                ((move.isWhite && safeMateBefore > 0) || (!move.isWhite && safeMateBefore < 0)) ->
                "Forces checkmate in ${abs(safeMateBefore)}."
            else -> null
        }
        return buildString {
            append("$bestSan is the engine's top choice ($bestEval).")
            if (mateNote != null) append(" $mateNote")
            if (pvPreview.isNotBlank()) append(" Idea: $pvPreview")
        }
    }

    private fun buildPvPreview(
        initialState: PgnParser.InternalState?,
        fenBefore: String,
        pvUci: List<String>,
        maxPlies: Int
    ): String {
        if (pvUci.isEmpty()) return ""
        var state = initialState ?: try {
            PgnParser.parseFenState(fenBefore)
        } catch (_: Exception) {
            return ""
        }
        val sans = mutableListOf<String>()
        for (uci in pvUci.take(maxPlies)) {
            val step = PgnParser.stepUciMove(state, uci) ?: break
            sans.add(step.san)
            state = step.nextState
        }
        return sans.joinToString(" ")
    }

    private fun detectLeftHangingPiece(board: Map<String, Char>, square: String, byWhite: Boolean): String? {
        val piece = board[square] ?: return null
        val valMoved = MoveClassifier.pieceValue(piece)
        if (valMoved < 3) return null
        val attacked = PgnParser.isSquareAttacked(board, square, !byWhite)
        val defended = PgnParser.isSquareAttacked(board, square, byWhite)
        if (attacked && !defended) {
            return "Leaves the ${pieceName(piece)} on $square undefended"
        }
        return null
    }

    private fun detectForkOnMove(board: Map<String, Char>, square: String, byWhite: Boolean): String? {
        if (square.length != 2) return null
        val piece = board[square] ?: return null
        if (piece.lowercaseChar() !in charArrayOf('n', 'q', 'b', 'r', 'p')) return null
        val tf = square[0] - 'a'
        val tr = square[1] - '1'
        if (tf !in 0..7 || tr !in 0..7) return null
        var targets = 0
        var hitsKing = false
        for ((sq, p) in board) {
            if (sq.length != 2 || p.isUpperCase() == byWhite) continue
            val v = MoveClassifier.pieceValue(p)
            val isKing = p.lowercaseChar() == 'k'
            if (!isKing && v < 3) continue
            val ef = sq[0] - 'a'
            val er = sq[1] - '1'
            if (ef !in 0..7 || er !in 0..7) continue
            if (attacksSquare(board, piece, tf, tr, ef, er, byWhite)) {
                targets++
                if (isKing) hitsKing = true
            }
        }
        return if (targets >= 2) {
            if (hitsKing) "Delivers a check and attacks another piece"
            else "Creates a double attack on enemy pieces"
        } else null
    }

    private fun attacksSquare(
        board: Map<String, Char>,
        piece: Char,
        f1: Int,
        r1: Int,
        f2: Int,
        r2: Int,
        isWhite: Boolean
    ): Boolean {
        val df = f2 - f1
        val dr = r2 - r1
        return when (piece.lowercaseChar()) {
            'p' -> dr == (if (isWhite) 1 else -1) && abs(df) == 1
            'n' -> (abs(df) == 1 && abs(dr) == 2) || (abs(df) == 2 && abs(dr) == 1)
            'b' -> abs(df) == abs(dr) && df != 0 && isPathClear(board, f1, r1, f2, r2)
            'r' -> (df == 0 || dr == 0) && (df != 0 || dr != 0) && isPathClear(board, f1, r1, f2, r2)
            'q' -> ((df == 0 || dr == 0) || abs(df) == abs(dr)) && (df != 0 || dr != 0) && isPathClear(board, f1, r1, f2, r2)
            else -> false
        }
    }

    private fun isPathClear(board: Map<String, Char>, f1: Int, r1: Int, f2: Int, r2: Int): Boolean {
        if (f1 !in 0..7 || r1 !in 0..7 || f2 !in 0..7 || r2 !in 0..7) return false
        val stepF = dfSign(f2 - f1)
        val stepR = dfSign(r2 - r1)
        var cf = f1 + stepF
        var cr = r1 + stepR
        var steps = 0
        while ((cf != f2 || cr != r2) && steps < 8) {
            if (cf !in 0..7 || cr !in 0..7) return false
            if (board.containsKey("${'a' + cf}${'1' + cr}")) return false
            cf += stepF
            cr += stepR
            steps++
        }
        return cf == f2 && cr == r2
    }

    private fun dfSign(v: Int): Int = when {
        v > 0 -> 1
        v < 0 -> -1
        else -> 0
    }

    private fun pieceName(piece: Char): String = when (piece.lowercaseChar()) {
        'p' -> "pawn"
        'n' -> "knight"
        'b' -> "bishop"
        'r' -> "rook"
        'q' -> "queen"
        'k' -> "king"
        else -> "piece"
    }
}
