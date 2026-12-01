package com.chess.overlay

import android.graphics.Rect
import kotlin.math.abs

data class ChessSquare(
    val square: String, // e.g. "e2"
    val piece: Char?,   // 'P', 'N', 'B', 'R', 'Q', 'K' for White; 'p', 'n', 'b', 'r', 'q', 'k' for Black; null if empty
    val bounds: Rect
)

data class MoveResult(
    val from: String,
    val to: String,
    val uci: String,
    val piece: Char
)

data class CastlingRights(
    val whiteKingside: Boolean,
    val whiteQueenside: Boolean,
    val blackKingside: Boolean,
    val blackQueenside: Boolean
) {
    fun updateForMove(from: String, to: String): CastlingRights {
        var wk = whiteKingside
        var wq = whiteQueenside
        var bk = blackKingside
        var bq = blackQueenside

        if (from == "e1" || to == "e1") {
            wk = false
            wq = false
        }
        if (from == "h1" || to == "h1") wk = false
        if (from == "a1" || to == "a1") wq = false

        if (from == "e8" || to == "e8") {
            bk = false
            bq = false
        }
        if (from == "h8" || to == "h8") bk = false
        if (from == "a8" || to == "a8") bq = false

        return CastlingRights(wk, wq, bk, bq)
    }

    fun toFenString(): String {
        val sb = StringBuilder(4)
        if (whiteKingside) sb.append('K')
        if (whiteQueenside) sb.append('Q')
        if (blackKingside) sb.append('k')
        if (blackQueenside) sb.append('q')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    companion object {
        fun fromBoard(board: Map<String, Char>): CastlingRights {
            val whiteKing = board["e1"] == 'K'
            val blackKing = board["e8"] == 'k'
            return CastlingRights(
                whiteKingside = whiteKing && board["h1"] == 'R',
                whiteQueenside = whiteKing && board["a1"] == 'R',
                blackKingside = blackKing && board["h8"] == 'r',
                blackQueenside = blackKing && board["a8"] == 'r'
            )
        }
    }
}

data class BoardSnapshot(
    val board: Map<String, Char>,
    val sideToMoveIsWhite: Boolean,
    val castlingRights: CastlingRights,
    val enPassantTarget: String?,
    val fullmoveNumber: Int
)

object ChessBoardState {

    private val startingBackRankWhite = charArrayOf('R', 'N', 'B', 'Q', 'K', 'B', 'N', 'R')
    private val startingBackRankBlack = charArrayOf('r', 'n', 'b', 'q', 'k', 'b', 'n', 'r')

    /**
     * Computes the exact screen Rect for any square (a1..h8) given board bounds.
     */
    fun getSquareRect(square: String, boardLeft: Int, boardTop: Int, boardRight: Int, boardBottom: Int, userIsWhite: Boolean): Rect {
        val squareWidth = (boardRight - boardLeft) / 8
        val squareHeight = (boardBottom - boardTop) / 8

        val fileChar = square[0]
        val rankChar = square[1]

        val fileIdx = fileChar - 'a' // 0..7 for a..h
        val rankIdx = rankChar - '1' // 0..7 for 1..8

        val col = if (userIsWhite) fileIdx else 7 - fileIdx
        val row = if (userIsWhite) 7 - rankIdx else rankIdx

        val left = boardLeft + col * squareWidth
        val top = boardTop + row * squareHeight
        val right = left + squareWidth
        val bottom = top + squareHeight

        return Rect(left, top, right, bottom)
    }

    /**
     * Parses Chess.com accessibility content descriptions into a ChessSquare.
     */
    fun parseSquare(contentDesc: String, bounds: Rect): ChessSquare? {
        val desc = contentDesc.trim()
        if (desc.isEmpty()) return null

        // Format 1: "a6, empty" or "e4, empty" or "e4 empty"
        if (desc.contains("empty", ignoreCase = true)) {
            val parts = desc.split(',', ' ', ';')
            for (p in parts) {
                val s = p.trim().lowercase()
                if (isValidSquareName(s)) {
                    return ChessSquare(s, null, bounds)
                }
            }
        }

        // Format 2: "White Pawn on e2", "Black Knight on g8, selected", "White King on e1, in check"
        val onIndex = desc.lastIndexOf(" on ")
        if (onIndex != -1) {
            val rawAfterOn = desc.substring(onIndex + 4).trim()
            val parts = rawAfterOn.split(',', ' ', ';')
            var square: String? = null
            for (p in parts) {
                val s = p.trim().lowercase()
                if (isValidSquareName(s)) {
                    square = s
                    break
                }
            }
            if (square != null) {
                val pieceDesc = desc.substring(0, onIndex).trim()
                val pieceChar = parsePiece(pieceDesc)
                if (pieceChar != null) {
                    return ChessSquare(square, pieceChar, bounds)
                }
            }
        }

        return null
    }

    private fun isValidSquareName(s: String): Boolean {
        if (s.length != 2) return false
        return s[0] in 'a'..'h' && s[1] in '1'..'8'
    }

    private fun parsePiece(pieceDesc: String): Char? {
        val isWhite = pieceDesc.startsWith("White", ignoreCase = true)
        val isBlack = pieceDesc.startsWith("Black", ignoreCase = true)
        if (!isWhite && !isBlack) return null

        val p = when {
            pieceDesc.contains("Pawn", ignoreCase = true) -> 'p'
            pieceDesc.contains("Knight", ignoreCase = true) -> 'n'
            pieceDesc.contains("Bishop", ignoreCase = true) -> 'b'
            pieceDesc.contains("Rook", ignoreCase = true) -> 'r'
            pieceDesc.contains("Queen", ignoreCase = true) -> 'q'
            pieceDesc.contains("King", ignoreCase = true) -> 'k'
            else -> return null
        }
        return if (isWhite) p.uppercaseChar() else p
    }

    /**
     * Sanity-checks a scanned board so mid-animation duplicate-piece frames or invalid states
     * (like pawns on rank 1/8 or >1 king per side) are rejected.
     */
    fun isValidBoardState(board: Map<String, Char>): Boolean {
        if (board.size > 32) return false
        var whiteKings = 0
        var blackKings = 0
        var whiteCount = 0
        var blackCount = 0

        for ((sq, piece) in board) {
            if (!isValidSquareName(sq)) return false
            val rank = sq[1]
            if ((piece == 'P' || piece == 'p') && (rank == '1' || rank == '8')) {
                return false
            }
            if (piece.isUpperCase()) {
                whiteCount++
                if (piece == 'K') whiteKings++
            } else {
                blackCount++
                if (piece == 'k') blackKings++
            }
        }

        return whiteKings == 1 && blackKings == 1 && whiteCount <= 16 && blackCount <= 16
    }

    /**
     * Exact check for the standard 32-piece starting position.
     */
    fun isStartingPosition(board: Map<String, Char>): Boolean {
        if (board.size != 32) return false
        for (i in 0..7) {
            val file = ('a' + i)
            if (board["${file}1"] != startingBackRankWhite[i]) return false
            if (board["${file}2"] != 'P') return false
            if (board["${file}7"] != 'p') return false
            if (board["${file}8"] != startingBackRankBlack[i]) return false
        }
        return true
    }

    /**
     * Converts a board map and game state into a full FEN string.
     */
    fun toFen(
        board: Map<String, Char>,
        activeColor: Char = 'w',
        castlingRights: CastlingRights = CastlingRights.fromBoard(board),
        enPassantTarget: String? = null,
        fullmoveNumber: Int = 1
    ): String {
        val sb = StringBuilder()
        for (rank in 8 downTo 1) {
            var emptyCount = 0
            for (file in 'a'..'h') {
                val sq = "$file$rank"
                val piece = board[sq]
                if (piece == null) {
                    emptyCount++
                } else {
                    if (emptyCount > 0) {
                        sb.append(emptyCount)
                        emptyCount = 0
                    }
                    sb.append(piece)
                }
            }
            if (emptyCount > 0) {
                sb.append(emptyCount)
            }
            if (rank > 1) {
                sb.append('/')
            }
        }

        sb.append(' ').append(activeColor)
        sb.append(' ').append(castlingRights.toFenString())
        sb.append(' ').append(enPassantTarget ?: "-")
        sb.append(" 0 ").append(fullmoveNumber.coerceAtLeast(1))

        return sb.toString()
    }

    /**
     * Computes the en passant target square created by a double pawn push, or null otherwise.
     */
    fun enPassantTargetAfter(move: MoveResult): String? {
        if (move.piece == 'P' && move.from[1] == '2' && move.to[1] == '4') {
            return "${move.from[0]}3"
        }
        if (move.piece == 'p' && move.from[1] == '7' && move.to[1] == '5') {
            return "${move.from[0]}6"
        }
        return null
    }

    /**
     * Applies a detected MoveResult to a board map, returning the resulting board.
     */
    fun applyMove(board: Map<String, Char>, move: MoveResult): Map<String, Char> {
        val next = HashMap(board)
        next.remove(move.from)

        // Handle castling rook shift
        if (move.piece == 'K' && move.from == "e1") {
            if (move.to == "g1") {
                next.remove("h1")
                next["f1"] = 'R'
            } else if (move.to == "c1") {
                next.remove("a1")
                next["d1"] = 'R'
            }
        } else if (move.piece == 'k' && move.from == "e8") {
            if (move.to == "g8") {
                next.remove("h8")
                next["f8"] = 'r'
            } else if (move.to == "c8") {
                next.remove("a8")
                next["d8"] = 'r'
            }
        }

        // Handle en passant capture (pawn moved diagonally onto an empty square)
        if ((move.piece == 'P' || move.piece == 'p') && move.from[0] != move.to[0] && board[move.to] == null) {
            next.remove("${move.to[0]}${move.from[1]}")
        }

        val placedPiece = if (move.uci.length == 5) {
            val promoChar = move.uci[4]
            if (move.piece.isUpperCase()) promoChar.uppercaseChar() else promoChar.lowercaseChar()
        } else {
            move.piece
        }
        next[move.to] = placedPiece
        return next
    }

    /**
     * Compares `before` and `after` and returns the single legal-looking move played by `moverIsWhite`,
     * or null if the diff is not a single valid move for that side.
     */
    fun detectMove(before: Map<String, Char>, after: Map<String, Char>, moverIsWhite: Boolean): MoveResult? {
        val squaresEmptied = mutableListOf<String>()
        val squaresChanged = mutableListOf<String>()

        for (file in 'a'..'h') {
            for (rank in '1'..'8') {
                val sq = "$file$rank"
                val pBefore = before[sq]
                val pAfter = after[sq]
                if (pBefore != pAfter) {
                    if (pAfter == null) {
                        squaresEmptied.add(sq)
                    } else {
                        squaresChanged.add(sq)
                    }
                }
            }
        }

        val totalDiff = squaresEmptied.size + squaresChanged.size

        // Castling (4 squares change: king from/to + rook from/to)
        if (totalDiff == 4 && squaresEmptied.size == 2 && squaresChanged.size == 2) {
            if (moverIsWhite) {
                if (before["e1"] == 'K' && before["h1"] == 'R' &&
                    after["e1"] == null && after["h1"] == null &&
                    after["g1"] == 'K' && after["f1"] == 'R'
                ) {
                    return MoveResult("e1", "g1", "e1g1", 'K')
                }
                if (before["e1"] == 'K' && before["a1"] == 'R' &&
                    after["e1"] == null && after["a1"] == null &&
                    after["c1"] == 'K' && after["d1"] == 'R'
                ) {
                    return MoveResult("e1", "c1", "e1c1", 'K')
                }
            } else {
                if (before["e8"] == 'k' && before["h8"] == 'r' &&
                    after["e8"] == null && after["h8"] == null &&
                    after["g8"] == 'k' && after["f8"] == 'r'
                ) {
                    return MoveResult("e8", "g8", "e8g8", 'k')
                }
                if (before["e8"] == 'k' && before["a8"] == 'r' &&
                    after["e8"] == null && after["a8"] == null &&
                    after["c8"] == 'k' && after["d8"] == 'r'
                ) {
                    return MoveResult("e8", "c8", "e8c8", 'k')
                }
            }
            return null
        }

        // En passant (2 squares emptied: moving pawn + captured enemy pawn; 1 square changed: destination)
        if (totalDiff == 3 && squaresEmptied.size == 2 && squaresChanged.size == 1) {
            val to = squaresChanged[0]
            val targetPiece = after[to] ?: return null
            val expectedMoverPawn = if (moverIsWhite) 'P' else 'p'
            val expectedVictimPawn = if (moverIsWhite) 'p' else 'P'
            val expectedFromRank = if (moverIsWhite) '5' else '4'
            val expectedToRank = if (moverIsWhite) '6' else '3'

            if (targetPiece != expectedMoverPawn || to[1] != expectedToRank || before[to] != null) {
                return null
            }

            val capturedSq = "${to[0]}$expectedFromRank"
            val otherEmptied = squaresEmptied.firstOrNull { it != capturedSq } ?: return null
            if (squaresEmptied.contains(capturedSq) &&
                before[capturedSq] == expectedVictimPawn &&
                before[otherEmptied] == expectedMoverPawn &&
                otherEmptied[1] == expectedFromRank &&
                abs(otherEmptied[0] - to[0]) == 1
            ) {
                return MoveResult(otherEmptied, to, "${otherEmptied}${to}", expectedMoverPawn)
            }
            return null
        }

        // Standard move, capture, or promotion (1 square emptied, 1 square changed)
        if (totalDiff == 2 && squaresEmptied.size == 1 && squaresChanged.size == 1) {
            val from = squaresEmptied[0]
            val to = squaresChanged[0]
            val movedPiece = before[from] ?: return null
            val targetPiece = after[to] ?: return null

            if (movedPiece.isUpperCase() != moverIsWhite || targetPiece.isUpperCase() != moverIsWhite) {
                return null
            }

            // Cannot capture own piece
            val existingAtDest = before[to]
            if (existingAtDest != null && existingAtDest.isUpperCase() == moverIsWhite) {
                return null
            }

            if (!isPseudoLegalPieceMove(before, from, to, movedPiece, targetPiece, moverIsWhite)) {
                return null
            }

            val isPromotion = (movedPiece == 'P' && to[1] == '8') || (movedPiece == 'p' && to[1] == '1')
            val uci = if (isPromotion) {
                "${from}${to}${targetPiece.lowercaseChar()}"
            } else {
                "${from}${to}"
            }
            return MoveResult(from, to, uci, movedPiece)
        }

        return null
    }

    /**
     * Attempts to decompose `before -> after` into two consecutive moves:
     * first by `firstMoverIsWhite`, then by `!firstMoverIsWhite`.
     * Handles fast bot responses (including capture+recapture on the same square) within one poll interval.
     */
    fun detectTwoMoves(
        before: Map<String, Char>,
        after: Map<String, Char>,
        firstMoverIsWhite: Boolean
    ): Pair<MoveResult, MoveResult>? {
        val changedSquares = mutableListOf<String>()
        for (file in 'a'..'h') {
            for (rank in '1'..'8') {
                val sq = "$file$rank"
                if (before[sq] != after[sq]) {
                    changedSquares.add(sq)
                }
            }
        }
        if (changedSquares.size !in 2..8) return null

        val candidateFroms = changedSquares.filter { sq ->
            val p = before[sq]
            p != null && p.isUpperCase() == firstMoverIsWhite
        }

        // Candidate destination squares include changed squares plus castling targets
        val candidateTos = changedSquares.toMutableSet()
        if (firstMoverIsWhite && before["e1"] == 'K') {
            candidateTos.add("g1")
            candidateTos.add("c1")
        } else if (!firstMoverIsWhite && before["e8"] == 'k') {
            candidateTos.add("g8")
            candidateTos.add("c8")
        }

        for (from in candidateFroms) {
            val piece = before[from] ?: continue
            for (to in candidateTos) {
                if (from == to) continue

                val candidates = generateCandidateMoves(before, from, to, piece, firstMoverIsWhite)
                for (firstMove in candidates) {
                    val mid = applyMove(before, firstMove)
                    val secondMove = detectMove(mid, after, !firstMoverIsWhite)
                    if (secondMove != null) {
                        return Pair(firstMove, secondMove)
                    }
                }
            }
        }

        return null
    }

    private fun generateCandidateMoves(
        board: Map<String, Char>,
        from: String,
        to: String,
        piece: Char,
        moverIsWhite: Boolean
    ): List<MoveResult> {
        // Castling candidate
        if ((piece == 'K' && from == "e1" && (to == "g1" || to == "c1")) ||
            (piece == 'k' && from == "e8" && (to == "g8" || to == "c8"))
        ) {
            val rookFrom = if (to[0] == 'g') "h${from[1]}" else "a${from[1]}"
            val expectedRook = if (moverIsWhite) 'R' else 'r'
            if (board[rookFrom] == expectedRook) {
                val stepFile = if (to[0] == 'g') 'f' else 'd'
                if (board["$stepFile${from[1]}"] == null && board[to] == null) {
                    if (to[0] == 'g' || board["b${from[1]}"] == null) {
                        return listOf(MoveResult(from, to, "$from$to", piece))
                    }
                }
            }
        }

        // En passant candidate
        if ((piece == 'P' && from[1] == '5' && to[1] == '6') ||
            (piece == 'p' && from[1] == '4' && to[1] == '3')
        ) {
            val victimSq = "${to[0]}${from[1]}"
            val expectedVictim = if (moverIsWhite) 'p' else 'P'
            if (abs(to[0] - from[0]) == 1 && board[to] == null && board[victimSq] == expectedVictim) {
                return listOf(MoveResult(from, to, "$from$to", piece))
            }
        }

        val destPiece = board[to]
        if (destPiece != null && destPiece.isUpperCase() == moverIsWhite) {
            return emptyList()
        }

        val isPromotion = (piece == 'P' && to[1] == '8') || (piece == 'p' && to[1] == '1')
        if (isPromotion) {
            val promos = if (moverIsWhite) charArrayOf('Q', 'R', 'B', 'N') else charArrayOf('q', 'r', 'b', 'n')
            val results = mutableListOf<MoveResult>()
            for (promo in promos) {
                if (isPseudoLegalPieceMove(board, from, to, piece, promo, moverIsWhite)) {
                    results.add(MoveResult(from, to, "$from$to${promo.lowercaseChar()}", piece))
                }
            }
            return results
        }

        return if (isPseudoLegalPieceMove(board, from, to, piece, piece, moverIsWhite)) {
            listOf(MoveResult(from, to, "$from$to", piece))
        } else {
            emptyList()
        }
    }

    private fun isPseudoLegalPieceMove(
        board: Map<String, Char>,
        from: String,
        to: String,
        movedPiece: Char,
        targetPiece: Char,
        moverIsWhite: Boolean
    ): Boolean {
        val df = to[0] - from[0]
        val dr = to[1] - from[1]
        val adf = abs(df)
        val adr = abs(dr)
        if (adf == 0 && adr == 0) return false

        val isPromotion = (movedPiece == 'P' && to[1] == '8') || (movedPiece == 'p' && to[1] == '1')
        if (isPromotion) {
            if (targetPiece.isUpperCase() != moverIsWhite) return false
            val lower = targetPiece.lowercaseChar()
            if (lower != 'q' && lower != 'r' && lower != 'b' && lower != 'n') return false
        } else {
            if (targetPiece != movedPiece) return false
        }

        val captured = board[to]
        return when (movedPiece.lowercaseChar()) {
            'p' -> {
                val forward = if (moverIsWhite) dr else -dr
                val startRank = if (moverIsWhite) '2' else '7'
                when {
                    adf == 0 && forward == 1 -> captured == null
                    adf == 0 && forward == 2 && from[1] == startRank -> {
                        val midSq = "${from[0]}${(from[1].code + to[1].code).let { (it / 2).toChar() }}"
                        captured == null && board[midSq] == null
                    }
                    adf == 1 && forward == 1 -> captured != null && captured.isUpperCase() != moverIsWhite
                    else -> false
                }
            }
            'n' -> (adf == 1 && adr == 2) || (adf == 2 && adr == 1)
            'b' -> adf == adr && isPathClear(board, from, to)
            'r' -> (adf == 0 || adr == 0) && isPathClear(board, from, to)
            'q' -> (adf == adr || adf == 0 || adr == 0) && isPathClear(board, from, to)
            'k' -> adf <= 1 && adr <= 1
            else -> false
        }
    }

    private fun isPathClear(board: Map<String, Char>, from: String, to: String): Boolean {
        val stepF = (to[0] - from[0]).coerceIn(-1, 1)
        val stepR = (to[1] - from[1]).coerceIn(-1, 1)
        var f = from[0] + stepF
        var r = from[1] + stepR
        while (f != to[0] || r != to[1]) {
            if (board["$f$r"] != null) return false
            f += stepF
            r += stepR
        }
        return true
    }

    /**
     * In a single legal chess move, at most 4 squares change (e.g., castling changes 4 squares).
     * If more than 4 squares differ between two positions (and it wasn't a 2-move pair),
     * it is a game reset, restart, or new match.
     */
    fun isBoardResetOrNewGame(before: Map<String, Char>, after: Map<String, Char>): Boolean {
        var diffCount = 0
        for (file in 'a'..'h') {
            for (rank in '1'..'8') {
                val sq = "$file$rank"
                if (before[sq] != after[sq]) {
                    diffCount++
                    if (diffCount > 4) return true
                }
            }
        }
        return false
    }
}
