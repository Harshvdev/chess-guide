package com.chess.overlay.review

import com.chess.overlay.CastlingRights
import com.chess.overlay.ChessBoardState
import kotlin.math.abs

data class ParsedMove(
    val ply: Int, // 1-indexed
    val moveNumber: Int,
    val isWhite: Boolean,
    val san: String,
    val uci: String,
    val from: String,
    val to: String,
    val piece: Char, // Uppercase for White, lowercase for Black
    val capturedPiece: Char?,
    val promotionPiece: Char?,
    val isCastling: Boolean,
    val isCheckmateAfter: Boolean,
    val fenBefore: String,
    val fenAfter: String,
    val boardBefore: Map<String, Char>,
    val boardAfter: Map<String, Char>
)

data class ParsedGame(
    val id: String,
    val whiteName: String,
    val blackName: String,
    val whiteElo: Int,
    val blackElo: Int,
    val result: String,
    val date: String,
    val timeControl: String,
    val eco: String,
    val openingName: String = "",
    val pgn: String,
    val startingFen: String,
    val startingBoard: Map<String, Char>,
    val moves: List<ParsedMove>
)

object PgnParser {

    const val MAX_PGN_LENGTH = 128_000
    const val MAX_PLIES = 600
    private const val DEFAULT_START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    private val HEADER_REGEX = Regex("""^\s*\[([A-Za-z0-9_]+)\s+"((?:\\.|[^"\\])*)"\]\s*$""")
    private val WS_REGEX = Regex("""\s+""")
    private val MOVE_NUM_REGEX = Regex("""^\d+\.+""")
    private val EN_PASSANT_REGEX = Regex("""^[a-h][36]$""")

    fun parse(pgn: String, idHint: String? = null): ParsedGame {
        if (pgn.length > MAX_PGN_LENGTH) {
            throw IllegalArgumentException("PGN exceeds maximum supported length ($MAX_PGN_LENGTH characters).")
        }

        val headers = LinkedHashMap<String, String>()
        val moveTextBuilder = StringBuilder()
        for (rawLine in pgn.lines()) {
            if (rawLine.isBlank() && moveTextBuilder.isEmpty()) continue
            val match = HEADER_REGEX.matchEntire(rawLine)
            if (match != null && moveTextBuilder.isEmpty()) {
                val key = match.groupValues[1]
                val value = match.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\")
                headers[key] = value
            } else {
                moveTextBuilder.append(' ').append(rawLine)
            }
        }

        val startFen = headers["FEN"]?.takeIf { it.isNotBlank() } ?: DEFAULT_START_FEN
        var state = parseFenState(startFen)
        val normalizedStartFen = state.toFen()
        val startingBoard = HashMap(state.board)

        val sanTokens = extractSanTokens(moveTextBuilder.toString())
        if (sanTokens.size > MAX_PLIES) {
            throw IllegalArgumentException("PGN exceeds maximum supported move count ($MAX_PLIES plies).")
        }
        val parsedMoves = ArrayList<ParsedMove>(sanTokens.size)

        var ply = 0
        for (rawSan in sanTokens) {
            val cleanSan = rawSan.trimEnd('+', '#', '!', '?')
            if (cleanSan.isEmpty()) continue

            val legalMoves = generateLegalMoves(state)
            val matched = matchSanMove(cleanSan, legalMoves, state)
                ?: throw IllegalArgumentException("Could not parse move '$rawSan' at ply ${ply + 1}")

            val fenBefore = state.toFen()
            val boardBefore = HashMap(state.board)
            val nextState = applyLegalMove(state, matched)
            val fenAfter = nextState.toFen()
            val boardAfter = HashMap(nextState.board)

            // Detect real checkmate from board state (handles PGNs that omit '#')
            val nextKingChar = if (nextState.whiteToMove) 'K' else 'k'
            val nextKingSq = boardAfter.entries.firstOrNull { it.value == nextKingChar }?.key
            val isCheckAfter = nextKingSq != null && isSquareAttacked(boardAfter, nextKingSq, !nextState.whiteToMove)
            val isCheckmateAfter = isCheckAfter && generateLegalMoves(nextState).isEmpty()

            ply++
            parsedMoves.add(
                ParsedMove(
                    ply = ply,
                    moveNumber = state.fullmoveNumber,
                    isWhite = state.whiteToMove,
                    san = rawSan,
                    uci = matched.uci,
                    from = matched.from,
                    to = matched.to,
                    piece = matched.piece,
                    capturedPiece = matched.capturedPiece,
                    promotionPiece = matched.promotionPiece,
                    isCastling = matched.isCastling,
                    isCheckmateAfter = isCheckmateAfter,
                    fenBefore = fenBefore,
                    fenAfter = fenAfter,
                    boardBefore = boardBefore,
                    boardAfter = boardAfter
                )
            )
            state = nextState
        }

        val whiteName = headers["White"].orEmpty().ifBlank { "White" }
        val blackName = headers["Black"].orEmpty().ifBlank { "Black" }
        val whiteElo = headers["WhiteElo"]?.toIntOrNull() ?: 1200
        val blackElo = headers["BlackElo"]?.toIntOrNull() ?: 1200
        val result = headers["Result"].orEmpty().ifBlank { "*" }
        val date = headers["Date"].orEmpty()
        val timeControl = headers["TimeControl"].orEmpty()
        val eco = headers["ECO"].orEmpty()
        val openingName = EcoLookup.sanitizeName(headers["Opening"])
            .ifBlank { EcoLookup.parseEcoUrlToName(headers["ECOUrl"]) }
        val gameId = idHint?.takeIf { it.isNotBlank() }
            ?: headers["Link"]?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: ReviewCache.sha256(pgn)

        return ParsedGame(
            id = gameId,
            whiteName = whiteName,
            blackName = blackName,
            whiteElo = whiteElo,
            blackElo = blackElo,
            result = result,
            date = date,
            timeControl = timeControl,
            eco = eco,
            openingName = openingName,
            pgn = pgn,
            startingFen = normalizedStartFen,
            startingBoard = startingBoard,
            moves = parsedMoves
        )
    }

    private fun extractSanTokens(rawMoveText: String): List<String> {
        val stripped = StringBuilder(rawMoveText.length)
        var i = 0
        var parenDepth = 0
        while (i < rawMoveText.length) {
            val c = rawMoveText[i]
            when {
                c == '{' -> {
                    i++
                    while (i < rawMoveText.length && rawMoveText[i] != '}') i++
                    stripped.append(' ')
                }
                c == ';' -> {
                    while (i < rawMoveText.length && rawMoveText[i] != '\n') i++
                    stripped.append(' ')
                }
                c == '(' -> {
                    parenDepth++
                    stripped.append(' ')
                }
                c == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    stripped.append(' ')
                }
                parenDepth == 0 -> stripped.append(c)
            }
            i++
        }

        val tokens = mutableListOf<String>()
        val rawTokens = stripped.toString().split(WS_REGEX)
        for (tok in rawTokens) {
            if (tok.isEmpty()) continue
            if (tok.startsWith('$')) continue
            if (tok == "1-0" || tok == "0-1" || tok == "1/2-1/2" || tok == "*") continue
            val afterNum = tok.replace(MOVE_NUM_REGEX, "")
            if (afterNum.isEmpty()) continue
            tokens.add(afterNum)
        }
        return tokens
    }

    internal data class InternalState(
        val board: Map<String, Char>,
        val whiteToMove: Boolean,
        val castling: CastlingRights,
        val enPassant: String?,
        val halfmoveClock: Int,
        val fullmoveNumber: Int
    ) {
        fun toFen(): String {
            val active = if (whiteToMove) 'w' else 'b'
            val base = ChessBoardState.toFen(
                board = board,
                activeColor = active,
                castlingRights = castling,
                enPassantTarget = enPassant,
                fullmoveNumber = fullmoveNumber
            )
            // Replace default halfmove clock 0 with tracked clock
            val parts = base.split(' ').toMutableList()
            if (parts.size >= 6) {
                parts[4] = halfmoveClock.toString()
            }
            return parts.joinToString(" ")
        }
    }

    internal data class LegalMove(
        val from: String,
        val to: String,
        val piece: Char,
        val capturedPiece: Char?,
        val promotionPiece: Char?,
        val isCastling: Boolean,
        val isEnPassant: Boolean
    ) {
        val uci: String
            get() = if (promotionPiece != null) {
                "$from$to${promotionPiece.lowercaseChar()}"
            } else {
                "$from$to"
            }
    }

    private val CASTLING_REGEX = Regex("""^(?:-|K?Q?k?q?)$""")

    internal fun parseFenState(fen: String): InternalState {
        val trimmed = fen.trim()
        if (trimmed.length > 128) {
            throw IllegalArgumentException("Invalid FEN: exceeds maximum length")
        }
        val parts = trimmed.split(WS_REGEX)
        if (parts.size < 2) {
            throw IllegalArgumentException("Invalid FEN: missing fields")
        }
        val board = HashMap<String, Char>()
        val ranks = parts[0].split('/')
        if (ranks.size != 8) {
            throw IllegalArgumentException("Invalid FEN: expected 8 ranks, got ${ranks.size}")
        }
        val validPieces = "pnbrqkPNBRQK"
        var whiteKings = 0
        var blackKings = 0
        var pieceCount = 0
        for (rIdx in ranks.indices) {
            val rank = 8 - rIdx
            var fileIdx = 0
            for (ch in ranks[rIdx]) {
                if (ch in '1'..'8') {
                    fileIdx += ch - '0'
                } else if (ch in validPieces) {
                    if (fileIdx >= 8) {
                        throw IllegalArgumentException("Invalid FEN: rank $rank exceeds 8 files")
                    }
                    val sq = "${'a' + fileIdx}$rank"
                    board[sq] = ch
                    pieceCount++
                    if (ch == 'K') whiteKings++
                    if (ch == 'k') blackKings++
                    fileIdx++
                } else {
                    throw IllegalArgumentException("Invalid FEN: unexpected character '$ch'")
                }
            }
            if (fileIdx != 8) {
                throw IllegalArgumentException("Invalid FEN: rank $rank has $fileIdx files instead of 8")
            }
        }
        if (whiteKings != 1 || blackKings != 1) {
            throw IllegalArgumentException("Invalid FEN: expected exactly one king per side")
        }
        if (pieceCount > 32) {
            throw IllegalArgumentException("Invalid FEN: piece count exceeds 32")
        }
        val sideStr = parts.getOrNull(1) ?: "w"
        if (sideStr != "w" && sideStr != "b") {
            throw IllegalArgumentException("Invalid FEN: active color must be 'w' or 'b'")
        }
        val whiteToMove = sideStr == "w"
        val rawCast = parts.getOrNull(2).orEmpty().ifEmpty { "-" }
        if (!CASTLING_REGEX.matches(rawCast)) {
            throw IllegalArgumentException("Invalid FEN: invalid castling rights")
        }
        val castling = CastlingRights(
            whiteKingside = rawCast.contains('K'),
            whiteQueenside = rawCast.contains('Q'),
            blackKingside = rawCast.contains('k'),
            blackQueenside = rawCast.contains('q')
        )
        val rawEp = parts.getOrNull(3)
        val ep = if (rawEp != null && rawEp != "-" && EN_PASSANT_REGEX.matches(rawEp)) rawEp else null
        val half = (parts.getOrNull(4)?.toIntOrNull() ?: 0).coerceIn(0, 999_999)
        val full = (parts.getOrNull(5)?.toIntOrNull() ?: 1).coerceIn(1, 999_999)
        return InternalState(board, whiteToMove, castling, ep, half, full)
    }

    internal fun generateLegalMoves(state: InternalState): List<LegalMove> {
        val pseudo = mutableListOf<LegalMove>()
        val isWhite = state.whiteToMove
        val board = state.board

        for ((sq, piece) in board) {
            if (piece.isUpperCase() != isWhite) continue
            val f = sq[0] - 'a'
            val r = sq[1] - '1'

            when (piece.lowercaseChar()) {
                'p' -> {
                    val dir = if (isWhite) 1 else -1
                    val startRank = if (isWhite) 1 else 6
                    val promoRank = if (isWhite) 7 else 0
                    val nextR = r + dir
                    if (nextR in 0..7) {
                        val oneFwd = sqName(f, nextR)
                        if (board[oneFwd] == null) {
                            addPawnMoves(pseudo, sq, oneFwd, piece, null, nextR == promoRank, isWhite, false)
                            val twoR = r + dir * 2
                            if (r == startRank && twoR in 0..7) {
                                val twoFwd = sqName(f, twoR)
                                if (board[twoFwd] == null) {
                                    pseudo.add(LegalMove(sq, twoFwd, piece, null, null, false, false))
                                }
                            }
                        }
                        for (df in intArrayOf(-1, 1)) {
                            val nf = f + df
                            if (nf !in 0..7) continue
                            val capSq = sqName(nf, nextR)
                            val target = board[capSq]
                            if (target != null && target.isUpperCase() != isWhite) {
                                addPawnMoves(pseudo, sq, capSq, piece, target, nextR == promoRank, isWhite, false)
                            } else if (capSq == state.enPassant) {
                                val victimSq = sqName(nf, r)
                                val victim = board[victimSq]
                                if (victim != null && victim.lowercaseChar() == 'p' && victim.isUpperCase() != isWhite) {
                                    pseudo.add(LegalMove(sq, capSq, piece, victim, null, false, true))
                                }
                            }
                        }
                    }
                }
                'n' -> {
                    val jumps = arrayOf(
                        intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
                        intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2)
                    )
                    for (j in jumps) {
                        val nf = f + j[0]
                        val nr = r + j[1]
                        if (nf !in 0..7 || nr !in 0..7) continue
                        val to = sqName(nf, nr)
                        val target = board[to]
                        if (target == null || target.isUpperCase() != isWhite) {
                            pseudo.add(LegalMove(sq, to, piece, target, null, false, false))
                        }
                    }
                }
                'b' -> addSlidingMoves(pseudo, board, sq, f, r, piece, isWhite, BISHOP_DIRS)
                'r' -> addSlidingMoves(pseudo, board, sq, f, r, piece, isWhite, ROOK_DIRS)
                'q' -> {
                    addSlidingMoves(pseudo, board, sq, f, r, piece, isWhite, BISHOP_DIRS)
                    addSlidingMoves(pseudo, board, sq, f, r, piece, isWhite, ROOK_DIRS)
                }
                'k' -> {
                    for (df in -1..1) {
                        for (dr in -1..1) {
                            if (df == 0 && dr == 0) continue
                            val nf = f + df
                            val nr = r + dr
                            if (nf !in 0..7 || nr !in 0..7) continue
                            val to = sqName(nf, nr)
                            val target = board[to]
                            if (target == null || target.isUpperCase() != isWhite) {
                                pseudo.add(LegalMove(sq, to, piece, target, null, false, false))
                            }
                        }
                    }
                    // Castling
                    if (isWhite && sq == "e1") {
                        if (state.castling.whiteKingside &&
                            board["f1"] == null && board["g1"] == null &&
                            board["h1"] == 'R' &&
                            !isSquareAttacked(board, "e1", false) &&
                            !isSquareAttacked(board, "f1", false) &&
                            !isSquareAttacked(board, "g1", false)
                        ) {
                            pseudo.add(LegalMove("e1", "g1", 'K', null, null, true, false))
                        }
                        if (state.castling.whiteQueenside &&
                            board["d1"] == null && board["c1"] == null && board["b1"] == null &&
                            board["a1"] == 'R' &&
                            !isSquareAttacked(board, "e1", false) &&
                            !isSquareAttacked(board, "d1", false) &&
                            !isSquareAttacked(board, "c1", false)
                        ) {
                            pseudo.add(LegalMove("e1", "c1", 'K', null, null, true, false))
                        }
                    } else if (!isWhite && sq == "e8") {
                        if (state.castling.blackKingside &&
                            board["f8"] == null && board["g8"] == null &&
                            board["h8"] == 'r' &&
                            !isSquareAttacked(board, "e8", true) &&
                            !isSquareAttacked(board, "f8", true) &&
                            !isSquareAttacked(board, "g8", true)
                        ) {
                            pseudo.add(LegalMove("e8", "g8", 'k', null, null, true, false))
                        }
                        if (state.castling.blackQueenside &&
                            board["d8"] == null && board["c8"] == null && board["b8"] == null &&
                            board["a8"] == 'r' &&
                            !isSquareAttacked(board, "e8", true) &&
                            !isSquareAttacked(board, "d8", true) &&
                            !isSquareAttacked(board, "c8", true)
                        ) {
                            pseudo.add(LegalMove("e8", "c8", 'k', null, null, true, false))
                        }
                    }
                }
            }
        }

        val kingChar = if (isWhite) 'K' else 'k'
        return pseudo.filter { move ->
            val after = applyLegalMove(state, move).board
            val kingSq = after.entries.firstOrNull { it.value == kingChar }?.key ?: return@filter false
            !isSquareAttacked(after, kingSq, !isWhite)
        }
    }

    private fun addPawnMoves(
        out: MutableList<LegalMove>,
        from: String,
        to: String,
        piece: Char,
        captured: Char?,
        isPromo: Boolean,
        isWhite: Boolean,
        isEp: Boolean
    ) {
        if (isPromo) {
            val promos = if (isWhite) charArrayOf('Q', 'R', 'B', 'N') else charArrayOf('q', 'r', 'b', 'n')
            for (p in promos) {
                out.add(LegalMove(from, to, piece, captured, p, false, isEp))
            }
        } else {
            out.add(LegalMove(from, to, piece, captured, null, false, isEp))
        }
    }

    private fun addSlidingMoves(
        out: MutableList<LegalMove>,
        board: Map<String, Char>,
        from: String,
        f: Int,
        r: Int,
        piece: Char,
        isWhite: Boolean,
        dirs: Array<IntArray>
    ) {
        for (d in dirs) {
            var nf = f + d[0]
            var nr = r + d[1]
            while (nf in 0..7 && nr in 0..7) {
                val to = sqName(nf, nr)
                val target = board[to]
                if (target == null) {
                    out.add(LegalMove(from, to, piece, null, null, false, false))
                } else {
                    if (target.isUpperCase() != isWhite) {
                        out.add(LegalMove(from, to, piece, target, null, false, false))
                    }
                    break
                }
                nf += d[0]
                nr += d[1]
            }
        }
    }

    internal fun applyLegalMove(state: InternalState, move: LegalMove): InternalState {
        val next = HashMap(state.board)
        next.remove(move.from)

        if (move.isCastling) {
            if (move.to == "g1") {
                next.remove("h1")
                next["f1"] = 'R'
            } else if (move.to == "c1") {
                next.remove("a1")
                next["d1"] = 'R'
            } else if (move.to == "g8") {
                next.remove("h8")
                next["f8"] = 'r'
            } else if (move.to == "c8") {
                next.remove("a8")
                next["d8"] = 'r'
            }
        }

        if (move.isEnPassant) {
            next.remove("${move.to[0]}${move.from[1]}")
        }

        next[move.to] = move.promotionPiece ?: move.piece

        val newEp = when {
            move.piece == 'P' && move.from[1] == '2' && move.to[1] == '4' -> "${move.from[0]}3"
            move.piece == 'p' && move.from[1] == '7' && move.to[1] == '5' -> "${move.from[0]}6"
            else -> null
        }

        val newCastling = state.castling.updateForMove(move.from, move.to)
        val newHalf = if (move.piece.lowercaseChar() == 'p' || move.capturedPiece != null) 0 else state.halfmoveClock + 1
        val newFull = if (state.whiteToMove) state.fullmoveNumber else state.fullmoveNumber + 1

        return InternalState(
            board = next,
            whiteToMove = !state.whiteToMove,
            castling = newCastling,
            enPassant = newEp,
            halfmoveClock = newHalf,
            fullmoveNumber = newFull
        )
    }

    private fun matchSanMove(san: String, legalMoves: List<LegalMove>, state: InternalState): LegalMove? {
        // Handle castling (both letter O and digit 0)
        val normCastle = san.replace('0', 'O')
        if (normCastle == "O-O") {
            val target = if (state.whiteToMove) "g1" else "g8"
            return legalMoves.firstOrNull { it.isCastling && it.to == target }
        }
        if (normCastle == "O-O-O") {
            val target = if (state.whiteToMove) "c1" else "c8"
            return legalMoves.firstOrNull { it.isCastling && it.to == target }
        }

        var working = san
        var promoChar: Char? = null
        val eqIdx = working.indexOf('=')
        if (eqIdx != -1 && eqIdx + 1 < working.length) {
            promoChar = working[eqIdx + 1].lowercaseChar()
            working = working.substring(0, eqIdx)
        } else if (working.length >= 3 && working.last().lowercaseChar() in charArrayOf('q', 'r', 'b', 'n') && working[working.length - 2] in '1'..'8') {
            // Handle e.g. e8Q without '='
            promoChar = working.last().lowercaseChar()
            working = working.dropLast(1)
        }

        working = working.replace("x", "")
        if (working.length < 2) return null

        val destSq = working.takeLast(2).lowercase()
        val prefix = working.dropLast(2)

        val pieceType: Char
        val disambig: String
        if (prefix.isNotEmpty() && prefix[0] in charArrayOf('N', 'B', 'R', 'Q', 'K')) {
            pieceType = prefix[0].lowercaseChar()
            disambig = prefix.substring(1)
        } else {
            pieceType = 'p'
            disambig = prefix
        }

        var disambigFile: Char? = null
        var disambigRank: Char? = null
        for (ch in disambig) {
            if (ch in 'a'..'h') disambigFile = ch
            if (ch in '1'..'8') disambigRank = ch
        }

        return legalMoves.firstOrNull { move ->
            move.piece.lowercaseChar() == pieceType &&
                move.to == destSq &&
                (disambigFile == null || move.from[0] == disambigFile) &&
                (disambigRank == null || move.from[1] == disambigRank) &&
                (promoChar == null || move.promotionPiece?.lowercaseChar() == promoChar)
        }
    }

    internal fun isSquareAttacked(board: Map<String, Char>, square: String, byWhite: Boolean): Boolean {
        val tf = square[0] - 'a'
        val tr = square[1] - '1'

        // Pawns
        val pawnChar = if (byWhite) 'P' else 'p'
        val pawnRank = if (byWhite) tr - 1 else tr + 1
        if (pawnRank in 0..7) {
            if (tf - 1 in 0..7 && board[sqName(tf - 1, pawnRank)] == pawnChar) return true
            if (tf + 1 in 0..7 && board[sqName(tf + 1, pawnRank)] == pawnChar) return true
        }

        // Knights
        val knightChar = if (byWhite) 'N' else 'n'
        val jumps = arrayOf(
            intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
            intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2)
        )
        for (j in jumps) {
            val nf = tf + j[0]
            val nr = tr + j[1]
            if (nf in 0..7 && nr in 0..7 && board[sqName(nf, nr)] == knightChar) return true
        }

        // King
        val kingChar = if (byWhite) 'K' else 'k'
        for (df in -1..1) {
            for (dr in -1..1) {
                if (df == 0 && dr == 0) continue
                val nf = tf + df
                val nr = tr + dr
                if (nf in 0..7 && nr in 0..7 && board[sqName(nf, nr)] == kingChar) return true
            }
        }

        // Bishops / Queens
        val bishopChar = if (byWhite) 'B' else 'b'
        val queenChar = if (byWhite) 'Q' else 'q'
        for (d in BISHOP_DIRS) {
            var nf = tf + d[0]
            var nr = tr + d[1]
            while (nf in 0..7 && nr in 0..7) {
                val p = board[sqName(nf, nr)]
                if (p != null) {
                    if (p == bishopChar || p == queenChar) return true
                    break
                }
                nf += d[0]
                nr += d[1]
            }
        }

        // Rooks / Queens
        val rookChar = if (byWhite) 'R' else 'r'
        for (d in ROOK_DIRS) {
            var nf = tf + d[0]
            var nr = tr + d[1]
            while (nf in 0..7 && nr in 0..7) {
                val p = board[sqName(nf, nr)]
                if (p != null) {
                    if (p == rookChar || p == queenChar) return true
                    break
                }
                nf += d[0]
                nr += d[1]
            }
        }

        return false
    }

    internal data class UciStep(
        val san: String,
        val move: LegalMove,
        val nextState: InternalState
    )

    internal fun stepUciMove(state: InternalState, uci: String): UciStep? {
        return try {
            val legal = generateLegalMoves(state)
            val mv = legal.firstOrNull { it.uci.equals(uci, ignoreCase = true) } ?: return null
            val next = applyLegalMove(state, mv)
            val san = formatSan(legal, mv, next)
            UciStep(san = san, move = mv, nextState = next)
        } catch (_: Exception) {
            null
        }
    }

    private fun formatSan(legal: List<LegalMove>, mv: LegalMove, nextState: InternalState): String {
        if (mv.isCastling) {
            val base = if (mv.to[0] == 'g') "O-O" else "O-O-O"
            return base + checkSuffix(nextState)
        }
        val sb = StringBuilder()
        val pLower = mv.piece.lowercaseChar()
        if (pLower != 'p') {
            sb.append(pLower.uppercaseChar())
            val ambig = legal.filter {
                it !== mv && it.piece == mv.piece && it.to == mv.to
            }
            if (ambig.isNotEmpty()) {
                val sameFile = ambig.any { it.from[0] == mv.from[0] }
                val sameRank = ambig.any { it.from[1] == mv.from[1] }
                when {
                    !sameFile -> sb.append(mv.from[0])
                    !sameRank -> sb.append(mv.from[1])
                    else -> sb.append(mv.from)
                }
            }
        } else if (mv.capturedPiece != null) {
            sb.append(mv.from[0])
        }
        if (mv.capturedPiece != null) sb.append('x')
        sb.append(mv.to)
        if (mv.promotionPiece != null) {
            sb.append('=').append(mv.promotionPiece.uppercaseChar())
        }
        sb.append(checkSuffix(nextState))
        return sb.toString()
    }

    internal fun uciToSan(fen: String, uci: String): String? {
        return try {
            val state = parseFenState(fen)
            stepUciMove(state, uci)?.san
        } catch (_: Exception) {
            null
        }
    }

    private fun checkSuffix(nextState: InternalState): String {
        val kChar = if (nextState.whiteToMove) 'K' else 'k'
        val kSq = nextState.board.entries.firstOrNull { it.value == kChar }?.key ?: return ""
        val inCheck = isSquareAttacked(nextState.board, kSq, !nextState.whiteToMove)
        if (!inCheck) return ""
        return if (generateLegalMoves(nextState).isEmpty()) "#" else "+"
    }

    internal fun applyUciMove(fen: String, uci: String): Pair<String, Map<String, Char>>? {
        return try {
            val state = parseFenState(fen)
            val legal = generateLegalMoves(state)
            val mv = legal.firstOrNull { it.uci.equals(uci, ignoreCase = true) } ?: return null
            val next = applyLegalMove(state, mv)
            next.toFen() to next.board
        } catch (_: Exception) {
            null
        }
    }

    internal fun legalTargetsFrom(fen: String, square: String): List<LegalMove> {
        return try {
            val state = parseFenState(fen)
            generateLegalMoves(state).filter { it.from == square }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun findKingInCheckSquare(board: Map<String, Char>, whiteToMove: Boolean): String? {
        val kChar = if (whiteToMove) 'K' else 'k'
        val kSq = board.entries.firstOrNull { it.value == kChar }?.key ?: return null
        return if (isSquareAttacked(board, kSq, !whiteToMove)) kSq else null
    }

    data class MaterialInfo(
        val capturedByWhite: String, // Black pieces captured by White, rendered as symbols
        val capturedByBlack: String, // White pieces captured by Black, rendered as symbols
        val capturedByWhitePieces: List<Char> = emptyList(),
        val capturedByBlackPieces: List<Char> = emptyList(),
        val whiteAdvantage: Int      // Positive = White ahead, negative = Black ahead
    )

    internal fun materialInfo(board: Map<String, Char>): MaterialInfo {
        val startCounts = mapOf('P' to 8, 'N' to 2, 'B' to 2, 'R' to 2, 'Q' to 1, 'p' to 8, 'n' to 2, 'b' to 2, 'r' to 2, 'q' to 1)
        val present = HashMap<Char, Int>()
        var wMat = 0
        var bMat = 0
        for ((_, p) in board) {
            present[p] = (present[p] ?: 0) + 1
            val v = MoveClassifier.pieceValue(p)
            if (p.isUpperCase()) wMat += v else bMat += v
        }
        val orderWhite = listOf('q' to "♛", 'r' to "♜", 'b' to "♝", 'n' to "♞", 'p' to "♟")
        val orderBlack = listOf('Q' to "♕", 'R' to "♖", 'B' to "♗", 'N' to "♘", 'P' to "♙")
        val byWhite = StringBuilder()
        val byWhiteList = ArrayList<Char>()
        for ((ch, sym) in orderWhite) {
            val missing = ((startCounts[ch] ?: 0) - (present[ch] ?: 0)).coerceAtLeast(0)
            repeat(missing) {
                byWhite.append(sym)
                byWhiteList.add(ch)
            }
        }
        val byBlack = StringBuilder()
        val byBlackList = ArrayList<Char>()
        for ((ch, sym) in orderBlack) {
            val missing = ((startCounts[ch] ?: 0) - (present[ch] ?: 0)).coerceAtLeast(0)
            repeat(missing) {
                byBlack.append(sym)
                byBlackList.add(ch)
            }
        }
        return MaterialInfo(byWhite.toString(), byBlack.toString(), byWhiteList, byBlackList, wMat - bMat)
    }

    private fun sqName(fileIdx: Int, rankIdx: Int): String = "${'a' + fileIdx}${'1' + rankIdx}"

    private val BISHOP_DIRS = arrayOf(
        intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
    )
    private val ROOK_DIRS = arrayOf(
        intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1)
    )
}
