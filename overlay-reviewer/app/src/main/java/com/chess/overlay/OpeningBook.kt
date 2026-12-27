package com.chess.overlay

import android.content.Context
import android.util.Log
import org.json.JSONObject

data class OpeningStep(
    val fenKey: String,
    val uci: String,
    val san: String
)

data class OpeningVariation(
    val id: String,
    val name: String,
    val isMain: Boolean,
    val line: String,
    val steps: List<OpeningStep>
) {
    val fenToStep: Map<String, OpeningStep> by lazy {
        HashMap<String, OpeningStep>(steps.size * 2).apply {
            for (step in steps) {
                putIfAbsent(step.fenKey, step)
            }
        }
    }
}

data class OpeningDefinition(
    val id: String,
    val name: String,
    val color: String, // "white" or "black"
    val eco: String,
    val description: String,
    val variations: List<OpeningVariation>
) {
    val isForWhite: Boolean get() = color.equals("white", ignoreCase = true)
}

data class BookMoveMatch(
    val opening: OpeningDefinition,
    val variation: OpeningVariation,
    val uci: String,
    val san: String
) {
    val from: String get() = uci.substring(0, 2)
    val to: String get() = uci.substring(2, 4)
    val displayLabel: String
        get() {
            val shortOp = opening.name
                .replace(" Defense", "")
                .replace(" System", "")
                .replace(" Game", "")
                .replace(" (Spanish)", "")
            val shortVar = if (variation.name.length > 26) {
                variation.name.substring(0, 25).trimEnd() + "…"
            } else {
                variation.name
            }
            return "$shortOp: $shortVar ($san)"
        }
}

object OpeningBook {
    private const val TAG = "OpeningBook"
    private const val ASSET_FILE = "openings.json"

    @Volatile
    private var loadedOpenings: List<OpeningDefinition>? = null

    @Volatile
    var lastLoadError: String? = null
        private set

    fun ensureLoaded(context: Context): List<OpeningDefinition> {
        loadedOpenings?.let { return it }
        synchronized(this) {
            loadedOpenings?.let { return it }
            val parsed = loadFromAssets(context.applicationContext)
            loadedOpenings = parsed
            return parsed
        }
    }

    private fun loadFromAssets(context: Context): List<OpeningDefinition> {
        return try {
            val raw = context.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
            val root = JSONObject(raw)
            val arr = root.getJSONArray("openings")
            val result = ArrayList<OpeningDefinition>(arr.length())

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val varsArr = obj.getJSONArray("variations")
                val variations = ArrayList<OpeningVariation>(varsArr.length())

                for (j in 0 until varsArr.length()) {
                    val vObj = varsArr.getJSONObject(j)
                    val stepsArr = vObj.getJSONArray("steps")
                    val steps = ArrayList<OpeningStep>(stepsArr.length())
                    for (k in 0 until stepsArr.length()) {
                        val sObj = stepsArr.getJSONObject(k)
                        steps.add(
                            OpeningStep(
                                fenKey = sObj.getString("fenKey"),
                                uci = sObj.getString("uci"),
                                san = sObj.getString("san")
                            )
                        )
                    }
                    variations.add(
                        OpeningVariation(
                            id = vObj.getString("id"),
                            name = vObj.getString("name"),
                            isMain = vObj.optBoolean("isMain", false),
                            line = vObj.optString("line", ""),
                            steps = steps
                        )
                    )
                }

                result.add(
                    OpeningDefinition(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        color = obj.getString("color"),
                        eco = obj.optString("eco", ""),
                        description = obj.optString("description", ""),
                        variations = variations
                    )
                )
            }
            lastLoadError = null
            Log.i(TAG, "Loaded ${result.size} openings from assets/$ASSET_FILE")
            result
        } catch (e: Exception) {
            lastLoadError = e.message ?: "Failed to load $ASSET_FILE"
            Log.e(TAG, "Failed to load $ASSET_FILE", e)
            emptyList()
        }
    }

    fun getOpenings(context: Context): List<OpeningDefinition> = ensureLoaded(context)

    fun findOpening(context: Context, openingId: String?): OpeningDefinition? {
        if (openingId.isNullOrBlank()) return null
        return ensureLoaded(context).firstOrNull { it.id == openingId }
    }

    fun findVariation(context: Context, openingId: String?, variationId: String?): OpeningVariation? {
        if (openingId.isNullOrBlank() || variationId.isNullOrBlank()) return null
        return findOpening(context, openingId)?.variations?.firstOrNull { it.id == variationId }
    }

    fun fenKeyFromSnapshot(snapshot: BoardSnapshot): String {
        val activeColor = if (snapshot.sideToMoveIsWhite) 'w' else 'b'
        val fen = ChessBoardState.toFen(
            board = snapshot.board,
            activeColor = activeColor,
            castlingRights = snapshot.castlingRights,
            enPassantTarget = snapshot.enPassantTarget,
            fullmoveNumber = snapshot.fullmoveNumber
        )
        val parts = fen.split(' ')
        return if (parts.size >= 2) "${parts[0]} ${parts[1]}" else fen
    }

    /**
     * Looks up the recommended book move for the given position.
     * Priority:
     * 1. Pinned variation (if provided and matches the current position)
     * 2. Selected opening's main line
     * 3. Any other variation within the selected opening (handles sidelines & transpositions)
     */
    fun findBookMove(
        context: Context,
        snapshot: BoardSnapshot,
        openingId: String?,
        variationId: String? = null
    ): BookMoveMatch? {
        val opening = findOpening(context, openingId) ?: return null
        val fenKey = fenKeyFromSnapshot(snapshot)

        if (!variationId.isNullOrBlank()) {
            val pinned = opening.variations.firstOrNull { it.id == variationId }
            val step = pinned?.fenToStep?.get(fenKey)
            if (pinned != null && step != null) {
                return BookMoveMatch(opening, pinned, step.uci, step.san)
            }
        }

        // Prefer main line first
        val mainVar = opening.variations.firstOrNull { it.isMain }
        val mainStep = mainVar?.fenToStep?.get(fenKey)
        if (mainVar != null && mainStep != null) {
            return BookMoveMatch(opening, mainVar, mainStep.uci, mainStep.san)
        }

        // Fall back to any variation in the selected opening (matches opponent sidelines / transpositions)
        for (variation in opening.variations) {
            val step = variation.fenToStep[fenKey]
            if (step != null) {
                return BookMoveMatch(opening, variation, step.uci, step.san)
            }
        }

        return null
    }

    /**
     * Checks whether the given UCI move matches any opening line loaded from openings.json.
     */
    fun isBookMove(context: Context, fenBefore: String, uci: String): Boolean {
        val parts = fenBefore.split(' ')
        val fenKey = if (parts.size >= 2) "${parts[0]} ${parts[1]}" else fenBefore
        val openings = ensureLoaded(context)
        for (op in openings) {
            for (variation in op.variations) {
                val step = variation.fenToStep[fenKey]
                if (step != null && step.uci.equals(uci, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }
}
