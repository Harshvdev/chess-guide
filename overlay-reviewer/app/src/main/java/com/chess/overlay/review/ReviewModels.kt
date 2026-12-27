package com.chess.overlay.review

import com.chess.overlay.R
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp

enum class MoveClassification(
    val displayName: String,
    val symbol: String,
    val badgeColor: Int,
    val iconRes: Int,
    val highlightColor: Int,
    val textColor: Int = 0xFFFFFFFF.toInt()
) {
    BRILLIANT("Brilliant", "!!", 0xFF26C2A3.toInt(), R.drawable.ic_cls_brilliant, 0x7726C2A3),
    GREAT("Great", "!", 0xFF749BBF.toInt(), R.drawable.ic_cls_great, 0x77749BBF),
    BEST("Best", "★", 0xFF81B64C.toInt(), R.drawable.ic_cls_best, 0x779BC754),
    EXCELLENT("Excellent", "✓", 0xFF96BC4B.toInt(), R.drawable.ic_cls_excellent, 0x77F6F669),
    GOOD("Good", "•", 0xFF97AF8B.toInt(), R.drawable.ic_cls_good, 0x77F6F669),
    BOOK("Book", "B", 0xFFD5A47D.toInt(), R.drawable.ic_cls_book, 0x88C89B6E.toInt()),
    INACCURACY("Inaccuracy", "?!", 0xFFF7C045.toInt(), R.drawable.ic_cls_inaccuracy, 0x77F7C045, 0xFF1E1E1E.toInt()),
    MISTAKE("Mistake", "?", 0xFFFFA459.toInt(), R.drawable.ic_cls_mistake, 0x77FFA459),
    MISS("Miss", "×", 0xFFFF7769.toInt(), R.drawable.ic_cls_miss, 0x77FF7769),
    BLUNDER("Blunder", "??", 0xFFFA412D.toInt(), R.drawable.ic_cls_blunder, 0x88FA412D.toInt());

    fun isKeyMoment(): Boolean = when (this) {
        BRILLIANT, GREAT, INACCURACY, MISTAKE, MISS, BLUNDER -> true
        else -> false
    }

    fun isRetryable(): Boolean = when (this) {
        MISTAKE, MISS, BLUNDER -> true
        else -> false
    }

    companion object {
        fun fromName(name: String): MoveClassification {
            return entries.firstOrNull { it.name == name } ?: GOOD
        }
    }
}

enum class PhaseGrade(val label: String, val color: Int) {
    EXCELLENT("Excellent", 0xFF81B64C.toInt()),
    GOOD("Good", 0xFF96BC4B.toInt()),
    OKAY("Okay", 0xFFF7C045.toInt()),
    POOR("Needs Work", 0xFFCA3431.toInt()),
    NA("—", 0xFF7D7B78.toInt());

    companion object {
        fun fromAccuracy(acc: Double?): PhaseGrade = when {
            acc == null -> NA
            acc >= 85.0 -> EXCELLENT
            acc >= 70.0 -> GOOD
            acc >= 55.0 -> OKAY
            else -> POOR
        }

        fun fromName(name: String): PhaseGrade {
            return entries.firstOrNull { it.name == name } ?: NA
        }
    }
}

data class GamePhaseSummary(
    val opening: PhaseGrade,
    val middlegame: PhaseGrade,
    val endgame: PhaseGrade
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("opening", opening.name)
        put("middlegame", middlegame.name)
        put("endgame", endgame.name)
    }

    companion object {
        fun fromJson(obj: JSONObject?): GamePhaseSummary {
            if (obj == null) return GamePhaseSummary(PhaseGrade.NA, PhaseGrade.NA, PhaseGrade.NA)
            return GamePhaseSummary(
                opening = PhaseGrade.fromName(obj.optString("opening", "NA")),
                middlegame = PhaseGrade.fromName(obj.optString("middlegame", "NA")),
                endgame = PhaseGrade.fromName(obj.optString("endgame", "NA"))
            )
        }
    }
}

/**
 * Unified eval scaling curve and display formatter shared across EvalBarView, EvalGraphView,
 * and Review screens so the bar height, graph curve, and labels stay 100% consistent.
 */
object EvalFormatter {
    private const val CLAMP_CP = 1200
    private const val LOGISTIC_K = 0.0038

    fun whiteWinFraction(cpWhite: Int?, mateWhite: Int?): Float {
        if (mateWhite == 0) return if ((cpWhite ?: 0) >= 0) 1f else 0f
        val raw = when {
            mateWhite != null -> if (mateWhite > 0) 0.96 else 0.04
            cpWhite != null -> {
                val clamped = cpWhite.coerceIn(-CLAMP_CP, CLAMP_CP)
                1.0 / (1.0 + exp(-LOGISTIC_K * clamped))
            }
            else -> 0.5
        }
        return raw.toFloat().coerceIn(0.04f, 0.96f)
    }

    fun formatSigned(cpWhite: Int?, mateWhite: Int?): String = when {
        mateWhite == 0 -> "#"
        mateWhite != null -> if (mateWhite > 0) "+M$mateWhite" else "-M${abs(mateWhite)}"
        cpWhite != null -> {
            val pawns = cpWhite / 100.0
            if (abs(pawns) < 0.005) "0.00"
            else if (pawns > 0) String.format(java.util.Locale.US, "+%.2f", pawns)
            else String.format(java.util.Locale.US, "%.2f", pawns)
        }
        else -> "0.00"
    }

    fun formatBarLabel(cpWhite: Int?, mateWhite: Int?, resultHint: String? = null): String = when {
        mateWhite == 0 && resultHint != null && resultHint != "*" -> resultHint
        mateWhite == 0 -> if ((cpWhite ?: 0) >= 0) "1-0" else "0-1"
        mateWhite != null -> "M${abs(mateWhite)}"
        cpWhite != null -> {
            val pawns = cpWhite / 100.0
            if (abs(pawns) < 0.05) "0.0"
            else if (abs(pawns) >= 10) String.format(java.util.Locale.US, "%.0f", abs(pawns))
            else String.format(java.util.Locale.US, "%.1f", abs(pawns))
        }
        else -> "0.0"
    }
}

data class AnalyzedMove(
    val ply: Int,
    val moveNumber: Int,
    val isWhite: Boolean,
    val san: String,
    val uci: String,
    val from: String,
    val to: String,
    val piece: Char,
    val bestMoveUci: String?,
    val bestMoveSan: String?,
    val bestFrom: String?,
    val bestTo: String?,
    val pvUci: List<String> = emptyList(),
    val classification: MoveClassification,
    val evalBeforeCp: Int? = null, // White's perspective
    val mateBefore: Int? = null,   // White's perspective
    val evalAfterCp: Int?,         // White's perspective (+ = White better)
    val mateAfter: Int?,           // White's perspective (+ = White mates in N)
    val expectedPointsBefore: Double, // Mover's perspective 0..1
    val expectedPointsAfter: Double,  // Mover's perspective 0..1
    val accuracy: Double,             // 0..100 for this move
    val isCheckAfter: Boolean = false,
    val fenBefore: String,
    val fenAfter: String
) {
    fun shouldShowBestMoveArrow(): Boolean {
        if (bestFrom.isNullOrBlank() || bestTo.isNullOrBlank()) return false
        if (bestMoveUci == uci) return false
        return classification != MoveClassification.BOOK &&
            classification != MoveClassification.BEST &&
            classification != MoveClassification.BRILLIANT
    }

    fun isKeyMoment(): Boolean = classification.isKeyMoment()

    fun toJson(): JSONObject = JSONObject().apply {
        put("ply", ply)
        put("moveNumber", moveNumber)
        put("isWhite", isWhite)
        put("san", san)
        put("uci", uci)
        put("from", from)
        put("to", to)
        put("piece", piece.toString())
        put("bestMoveUci", bestMoveUci ?: JSONObject.NULL)
        put("bestMoveSan", bestMoveSan ?: JSONObject.NULL)
        put("bestFrom", bestFrom ?: JSONObject.NULL)
        put("bestTo", bestTo ?: JSONObject.NULL)
        val pvArr = JSONArray()
        for (mv in pvUci) pvArr.put(mv)
        put("pvUci", pvArr)
        put("classification", classification.name)
        put("evalBeforeCp", evalBeforeCp ?: JSONObject.NULL)
        put("mateBefore", mateBefore ?: JSONObject.NULL)
        put("evalAfterCp", evalAfterCp ?: JSONObject.NULL)
        put("mateAfter", mateAfter ?: JSONObject.NULL)
        put("epBefore", expectedPointsBefore)
        put("epAfter", expectedPointsAfter)
        put("accuracy", accuracy)
        put("isCheckAfter", isCheckAfter)
        put("fenBefore", fenBefore)
        put("fenAfter", fenAfter)
    }

    companion object {
        private val SQUARE_REGEX = Regex("^[a-h][1-8]$")
        private val UCI_REGEX = Regex("^[a-h][1-8][a-h][1-8][qrbn]?$")

        fun fromJson(obj: JSONObject): AnalyzedMove {
            val pvList = mutableListOf<String>()
            val pvArr = obj.optJSONArray("pvUci")
            if (pvArr != null) {
                val limit = pvArr.length().coerceAtMost(16)
                for (i in 0 until limit) {
                    val mv = pvArr.getString(i)
                    if (UCI_REGEX.matches(mv)) {
                        pvList.add(mv)
                    }
                }
            }
            val uci = obj.getString("uci")
            val from = obj.getString("from")
            val to = obj.getString("to")
            val pieceStr = obj.getString("piece")
            if (!SQUARE_REGEX.matches(from) || !SQUARE_REGEX.matches(to) || !UCI_REGEX.matches(uci) || pieceStr.isEmpty()) {
                throw IllegalArgumentException("Invalid cached move fields")
            }
            val rawBestUci = if (obj.isNull("bestMoveUci")) null else obj.optString("bestMoveUci").takeIf { UCI_REGEX.matches(it) }
            val rawBestFrom = if (obj.isNull("bestFrom")) null else obj.optString("bestFrom").takeIf { SQUARE_REGEX.matches(it) }
            val rawBestTo = if (obj.isNull("bestTo")) null else obj.optString("bestTo").takeIf { SQUARE_REGEX.matches(it) }
            return AnalyzedMove(
                ply = obj.getInt("ply"),
                moveNumber = obj.getInt("moveNumber"),
                isWhite = obj.getBoolean("isWhite"),
                san = obj.getString("san"),
                uci = uci,
                from = from,
                to = to,
                piece = pieceStr.first(),
                bestMoveUci = rawBestUci,
                bestMoveSan = if (obj.isNull("bestMoveSan")) null else obj.optString("bestMoveSan").takeIf { it.isNotBlank() },
                bestFrom = rawBestFrom,
                bestTo = rawBestTo,
                pvUci = pvList,
                classification = MoveClassification.fromName(obj.getString("classification")),
                evalBeforeCp = if (obj.isNull("evalBeforeCp") || !obj.has("evalBeforeCp")) null else obj.getInt("evalBeforeCp"),
                mateBefore = if (obj.isNull("mateBefore") || !obj.has("mateBefore")) null else obj.getInt("mateBefore").coerceIn(-999, 999),
                evalAfterCp = if (obj.isNull("evalAfterCp")) null else obj.getInt("evalAfterCp"),
                mateAfter = if (obj.isNull("mateAfter")) null else obj.getInt("mateAfter").coerceIn(-999, 999),
                expectedPointsBefore = obj.optDouble("epBefore", 0.5),
                expectedPointsAfter = obj.optDouble("epAfter", 0.5),
                accuracy = obj.optDouble("accuracy", 50.0),
                isCheckAfter = obj.optBoolean("isCheckAfter", false),
                fenBefore = obj.getString("fenBefore"),
                fenAfter = obj.getString("fenAfter")
            )
        }
    }
}

data class GameReviewReport(
    val gameId: String,
    val whiteName: String,
    val blackName: String,
    val whiteElo: Int,
    val blackElo: Int,
    val result: String,
    val date: String,
    val timeControl: String,
    val eco: String,
    val openingName: String = "",
    val startingFen: String,
    val whiteAccuracy: Double,
    val blackAccuracy: Double,
    val whiteEstimatedElo: Int = whiteElo,
    val blackEstimatedElo: Int = blackElo,
    val whitePhases: GamePhaseSummary = GamePhaseSummary(PhaseGrade.NA, PhaseGrade.NA, PhaseGrade.NA),
    val blackPhases: GamePhaseSummary = GamePhaseSummary(PhaseGrade.NA, PhaseGrade.NA, PhaseGrade.NA),
    val speedLabel: String,
    val analyzedAtMs: Long,
    val moves: List<AnalyzedMove>
) {
    fun countFor(isWhite: Boolean, classification: MoveClassification): Int {
        return moves.count { it.isWhite == isWhite && it.classification == classification }
    }

    fun firstPlyFor(classification: MoveClassification): Int? {
        return moves.firstOrNull { it.classification == classification }?.ply
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", ReviewCache.SCHEMA_VERSION)
        put("gameId", gameId)
        put("whiteName", whiteName)
        put("blackName", blackName)
        put("whiteElo", whiteElo)
        put("blackElo", blackElo)
        put("result", result)
        put("date", date)
        put("timeControl", timeControl)
        put("eco", eco)
        put("openingName", openingName)
        put("startingFen", startingFen)
        put("whiteAccuracy", whiteAccuracy)
        put("blackAccuracy", blackAccuracy)
        put("whiteEstimatedElo", whiteEstimatedElo)
        put("blackEstimatedElo", blackEstimatedElo)
        put("whitePhases", whitePhases.toJson())
        put("blackPhases", blackPhases.toJson())
        put("speedLabel", speedLabel)
        put("analyzedAtMs", analyzedAtMs)
        val arr = JSONArray()
        for (m in moves) arr.put(m.toJson())
        put("moves", arr)
    }

    companion object {
        fun fromJson(obj: JSONObject): GameReviewReport {
            val arr = obj.getJSONArray("moves")
            val limit = arr.length().coerceAtMost(PgnParser.MAX_PLIES)
            val moves = ArrayList<AnalyzedMove>(limit)
            for (i in 0 until limit) {
                moves.add(AnalyzedMove.fromJson(arr.getJSONObject(i)))
            }
            val wElo = obj.getInt("whiteElo")
            val bElo = obj.getInt("blackElo")
            return GameReviewReport(
                gameId = obj.getString("gameId"),
                whiteName = obj.getString("whiteName"),
                blackName = obj.getString("blackName"),
                whiteElo = wElo,
                blackElo = bElo,
                result = obj.getString("result"),
                date = obj.optString("date", ""),
                timeControl = obj.optString("timeControl", ""),
                eco = obj.optString("eco", ""),
                openingName = obj.optString("openingName", ""),
                startingFen = obj.optString("startingFen", "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"),
                whiteAccuracy = obj.getDouble("whiteAccuracy"),
                blackAccuracy = obj.getDouble("blackAccuracy"),
                whiteEstimatedElo = obj.optInt("whiteEstimatedElo", wElo),
                blackEstimatedElo = obj.optInt("blackEstimatedElo", bElo),
                whitePhases = GamePhaseSummary.fromJson(obj.optJSONObject("whitePhases")),
                blackPhases = GamePhaseSummary.fromJson(obj.optJSONObject("blackPhases")),
                speedLabel = obj.optString("speedLabel", "Balanced"),
                analyzedAtMs = obj.optLong("analyzedAtMs", 0L),
                moves = moves
            )
        }
    }
}
