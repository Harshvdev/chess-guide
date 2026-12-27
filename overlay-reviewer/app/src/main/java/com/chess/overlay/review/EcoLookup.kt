package com.chess.overlay.review

import android.content.Context
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Safely resolves human-readable opening names from PGN Opening/ECOUrl headers
 * or a bundled ECO lookup table (`assets/eco_names.json`).
 */
object EcoLookup {

    private const val MAX_NAME_LEN = 80
    private const val MAX_SLUG_LEN = 256
    private val ecoCodeRegex = Regex("""^[A-E]\d{2}$""")
    private val moveSuffixRegex = Regex("""\s+(?:with\s+)?\d+\.+.*$""", RegexOption.IGNORE_CASE)
    private val allowedCharsRegex = Regex("""[^\p{L}\p{N}\s:,'\-.]""")
    private val multiSpaceRegex = Regex("""\s{2,}""")

    @Volatile
    private var cachedMap: Map<String, String>? = null

    fun parseEcoUrlToName(ecoUrl: String?): String {
        if (ecoUrl.isNullOrBlank()) return ""
        val trimmed = ecoUrl.trim()
        val marker = "/openings/"
        val idx = trimmed.indexOf(marker, ignoreCase = true)
        if (idx == -1) return ""
        var slug = trimmed.substring(idx + marker.length)
        // Strip query / fragment
        val qIdx = slug.indexOfAny(charArrayOf('?', '#'))
        if (qIdx != -1) slug = slug.substring(0, qIdx)
        slug = slug.take(MAX_SLUG_LEN)
        val decoded = try {
            URLDecoder.decode(slug, "UTF-8")
        } catch (_: Exception) {
            slug
        }
        val spaced = decoded.replace('-', ' ').trim()
        val withoutMoves = moveSuffixRegex.replace(spaced, "").trim()
        return sanitizeName(withoutMoves)
    }

    fun sanitizeName(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = allowedCharsRegex.replace(raw.trim(), "")
        return multiSpaceRegex.replace(cleaned, " ").trim().take(MAX_NAME_LEN)
    }

    fun lookup(context: Context, ecoCode: String?): String {
        val code = ecoCode?.trim()?.uppercase() ?: return ""
        if (!ecoCodeRegex.matches(code)) return ""
        val map = cachedMap ?: synchronized(this) {
            cachedMap ?: loadMap(context)?.also { cachedMap = it }
        } ?: return ""
        return map[code].orEmpty()
    }

    private fun loadMap(context: Context): Map<String, String>? {
        return try {
            val raw = context.assets.open("eco_names.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(raw)
            val result = HashMap<String, String>(json.length())
            val keys = json.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = json.optString(k, "")
            }
            result
        } catch (_: Exception) {
            null
        }
    }
}
