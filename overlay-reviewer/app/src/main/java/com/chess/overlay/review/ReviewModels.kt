package com.chess.overlay.review

import org.json.JSONArray
import org.json.JSONObject

enum class MoveClassification(
    val displayName: String,
    val symbol: String,
    val badgeColor: Int,
    val textColor: Int = 0xFFFFFFFF.toInt()
) {
    BRILLIANT("Brilliant", "!!", 0xFF1BADA6.toInt()),
    GREAT("Great", "!", 0xFF5C8BB0.toInt()),
    BOOK("Book", "B", 0xFFA88865.toInt()),
    BEST("Best", "★", 0xFF7FA650.toInt()),
    EXCELLENT("Excellent", "✓", 0xFF8FB862.toInt()),
    GOOD("Good", "•", 0xFF7E9970.toInt()),
    INACCURACY("Inaccuracy", "?!", 0xFFE6B422.toInt(), 0xFF1E1E1E.toInt()),
    MISTAKE("Mistake", "?", 0xFFE58225.toInt()),
    MISS("Miss", "×", 0xFFEB6B56.toInt()),
    BLUNDER("Blunder", "??", 0xFFC93A32.toInt());

    companion object {
        fun fromName(name: String): MoveClassification {
            return entries.firstOrNull { it.name == name } ?: GOOD
        }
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
    val bestFrom: String?,
    val bestTo: String?,
    val classification: MoveClassification,
    val evalAfterCp: Int?, // Always from White's perspective (+ = White better)
    val mateAfter: Int?,   // Always from White's perspective (+ = White mates in N)
    val expectedPointsBefore: Double, // Mover's perspective 0..1
    val expectedPointsAfter: Double,  // Mover's perspective 0..1
    val accuracy: Double,             // 0..100 for this move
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
        put("bestFrom", bestFrom ?: JSONObject.NULL)
        put("bestTo", bestTo ?: JSONObject.NULL)
        put("classification", classification.name)
        put("evalAfterCp", evalAfterCp ?: JSONObject.NULL)
        put("mateAfter", mateAfter ?: JSONObject.NULL)
        put("epBefore", expectedPointsBefore)
        put("epAfter", expectedPointsAfter)
        put("accuracy", accuracy)
        put("fenBefore", fenBefore)
        put("fenAfter", fenAfter)
    }

    companion object {
        fun fromJson(obj: JSONObject): AnalyzedMove = AnalyzedMove(
            ply = obj.getInt("ply"),
            moveNumber = obj.getInt("moveNumber"),
            isWhite = obj.getBoolean("isWhite"),
            san = obj.getString("san"),
            uci = obj.getString("uci"),
            from = obj.getString("from"),
            to = obj.getString("to"),
            piece = obj.getString("piece").first(),
            bestMoveUci = if (obj.isNull("bestMoveUci")) null else obj.getString("bestMoveUci"),
            bestFrom = if (obj.isNull("bestFrom")) null else obj.getString("bestFrom"),
            bestTo = if (obj.isNull("bestTo")) null else obj.getString("bestTo"),
            classification = MoveClassification.fromName(obj.getString("classification")),
            evalAfterCp = if (obj.isNull("evalAfterCp")) null else obj.getInt("evalAfterCp"),
            mateAfter = if (obj.isNull("mateAfter")) null else obj.getInt("mateAfter"),
            expectedPointsBefore = obj.optDouble("epBefore", 0.5),
            expectedPointsAfter = obj.optDouble("epAfter", 0.5),
            accuracy = obj.optDouble("accuracy", 50.0),
            fenBefore = obj.getString("fenBefore"),
            fenAfter = obj.getString("fenAfter")
        )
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
    val startingFen: String,
    val whiteAccuracy: Double,
    val blackAccuracy: Double,
    val speedLabel: String,
    val analyzedAtMs: Long,
    val moves: List<AnalyzedMove>
) {
    fun countFor(isWhite: Boolean, classification: MoveClassification): Int {
        return moves.count { it.isWhite == isWhite && it.classification == classification }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("gameId", gameId)
        put("whiteName", whiteName)
        put("blackName", blackName)
        put("whiteElo", whiteElo)
        put("blackElo", blackElo)
        put("result", result)
        put("date", date)
        put("timeControl", timeControl)
        put("eco", eco)
        put("startingFen", startingFen)
        put("whiteAccuracy", whiteAccuracy)
        put("blackAccuracy", blackAccuracy)
        put("speedLabel", speedLabel)
        put("analyzedAtMs", analyzedAtMs)
        val arr = JSONArray()
        for (m in moves) arr.put(m.toJson())
        put("moves", arr)
    }

    companion object {
        fun fromJson(obj: JSONObject): GameReviewReport {
            val arr = obj.getJSONArray("moves")
            val moves = ArrayList<AnalyzedMove>(arr.length())
            for (i in 0 until arr.length()) {
                moves.add(AnalyzedMove.fromJson(arr.getJSONObject(i)))
            }
            return GameReviewReport(
                gameId = obj.getString("gameId"),
                whiteName = obj.getString("whiteName"),
                blackName = obj.getString("blackName"),
                whiteElo = obj.getInt("whiteElo"),
                blackElo = obj.getInt("blackElo"),
                result = obj.getString("result"),
                date = obj.optString("date", ""),
                timeControl = obj.optString("timeControl", ""),
                eco = obj.optString("eco", ""),
                startingFen = obj.optString("startingFen", "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"),
                whiteAccuracy = obj.getDouble("whiteAccuracy"),
                blackAccuracy = obj.getDouble("blackAccuracy"),
                speedLabel = obj.optString("speedLabel", "Balanced"),
                analyzedAtMs = obj.optLong("analyzedAtMs", 0L),
                moves = moves
            )
        }
    }
}
