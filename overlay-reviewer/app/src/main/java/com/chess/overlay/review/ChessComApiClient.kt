package com.chess.overlay.review

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

data class ChessComGameSummary(
    val id: String,
    val url: String,
    val endTimeEpochSec: Long,
    val timeClass: String,
    val rules: String,
    val whiteUsername: String,
    val whiteRating: Int,
    val whiteResult: String,
    val blackUsername: String,
    val blackRating: Int,
    val blackResult: String,
    val pgn: String
) {
    fun isUserWhite(username: String): Boolean {
        return whiteUsername.equals(username.trim(), ignoreCase = true)
    }

    fun outcomeLabelFor(username: String): String {
        val userRes = if (isUserWhite(username)) whiteResult else blackResult
        return when (userRes.lowercase()) {
            "win" -> "Win"
            "checkmated", "timeout", "resigned", "abandoned", "lose" -> "Loss"
            else -> "Draw"
        }
    }
}

object ChessComApiClient {

    private const val ALLOWED_HOST = "api.chess.com"
    private const val ALLOWED_PATH_PREFIX = "/pub/player/"
    private const val USER_AGENT = "ChessReviewerAndroid/1.0 (https://github.com/Harshvdev/chess-guide)"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 6 * 1024 * 1024 // 6 MB hard cap

    private val USERNAME_REGEX = Regex("""^[a-zA-Z0-9_-]{3,25}$""")

    suspend fun fetchLatestGame(username: String): Result<ChessComGameSummary> {
        return fetchRecentGames(username, limit = 1).mapCatching { games ->
            games.firstOrNull() ?: throw IllegalStateException("No standard finished games found for '$username'.")
        }
    }

    suspend fun fetchRecentGames(username: String, limit: Int = 25): Result<List<ChessComGameSummary>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleaned = username.trim().lowercase()
                if (cleaned.isEmpty()) {
                    throw IllegalArgumentException("Enter your Chess.com username in settings first.")
                }
                if (!USERNAME_REGEX.matches(cleaned)) {
                    throw IllegalArgumentException("Invalid Chess.com username format.")
                }

                val archivesUrl = "https://$ALLOWED_HOST$ALLOWED_PATH_PREFIX$cleaned/games/archives"
                val archivesJson = httpGet(archivesUrl)
                val archivesArr = JSONObject(archivesJson).optJSONArray("archives")
                    ?: throw IllegalStateException("No game archives found for '$username'.")

                if (archivesArr.length() == 0) {
                    throw IllegalStateException("No finished games found for '$username'.")
                }

                val collected = mutableListOf<ChessComGameSummary>()
                var idx = archivesArr.length() - 1
                var checkedMonths = 0

                while (idx >= 0 && collected.size < limit && checkedMonths < 3) {
                    val monthUrl = archivesArr.getString(idx)
                    if (!isAllowedChessComUrl(monthUrl)) {
                        idx--
                        checkedMonths++
                        continue
                    }

                    val monthJson = httpGet(monthUrl)
                    val gamesArr = JSONObject(monthJson).optJSONArray("games")

                    if (gamesArr != null) {
                        for (gIdx in gamesArr.length() - 1 downTo 0) {
                            val obj = gamesArr.optJSONObject(gIdx) ?: continue
                            val rules = obj.optString("rules", "chess")
                            val pgn = obj.optString("pgn", "")
                            if (rules != "chess" || pgn.isBlank()) continue
                            if (pgn.length > PgnParser.MAX_PGN_LENGTH) continue

                            val whiteObj = obj.optJSONObject("white") ?: continue
                            val blackObj = obj.optJSONObject("black") ?: continue
                            val url = obj.optString("url", "")
                            val uuid = obj.optString("uuid", "").ifBlank {
                                url.substringAfterLast('/').ifBlank { ReviewCache.sha256(pgn) }
                            }

                            collected.add(
                                ChessComGameSummary(
                                    id = uuid,
                                    url = url,
                                    endTimeEpochSec = obj.optLong("end_time", 0L),
                                    timeClass = obj.optString("time_class", "standard"),
                                    rules = rules,
                                    whiteUsername = whiteObj.optString("username", "White"),
                                    whiteRating = whiteObj.optInt("rating", 1200),
                                    whiteResult = whiteObj.optString("result", ""),
                                    blackUsername = blackObj.optString("username", "Black"),
                                    blackRating = blackObj.optInt("rating", 1200),
                                    blackResult = blackObj.optString("result", ""),
                                    pgn = pgn
                                )
                            )
                            if (collected.size >= limit) break
                        }
                    }

                    idx--
                    checkedMonths++
                }

                collected.sortByDescending { it.endTimeEpochSec }
                collected.take(limit)
            }
        }

    private fun isAllowedChessComUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(ALLOWED_HOST, ignoreCase = true) &&
                (uri.port == -1 || uri.port == 443) &&
                uri.userInfo == null &&
                uri.path != null &&
                uri.path.startsWith(ALLOWED_PATH_PREFIX) &&
                !uri.path.contains("..")
        } catch (_: Exception) {
            false
        }
    }

    private fun httpGet(urlStr: String): String {
        if (!isAllowedChessComUrl(urlStr)) {
            throw SecurityException("Blocked disallowed URL.")
        }

        val conn = (URL(urlStr).openConnection() as? HttpsURLConnection
            ?: throw SecurityException("HTTPS connection required.")).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }

        try {
            val code = conn.responseCode
            if (code == HttpsURLConnection.HTTP_NOT_FOUND) {
                throw IllegalStateException("Chess.com user not found (404). Check your username.")
            }
            if (code == 429) {
                throw IllegalStateException("Chess.com rate limited the request. Try again in a moment.")
            }
            if (code in 300..399) {
                throw SecurityException("Unexpected redirect (HTTP $code) from Chess.com API.")
            }
            if (code !in 200..299) {
                throw IllegalStateException("Chess.com API returned HTTP $code.")
            }

            val contentLength = conn.contentLengthLong
            if (contentLength > MAX_RESPONSE_BYTES) {
                throw IllegalStateException("Chess.com response exceeded maximum allowed size.")
            }

            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            BufferedInputStream(conn.inputStream).use { inp ->
                while (true) {
                    val read = inp.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_RESPONSE_BYTES) {
                        throw IllegalStateException("Chess.com response exceeded maximum allowed size.")
                    }
                    out.write(buf, 0, read)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }
}
