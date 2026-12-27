package com.chess.overlay.review

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

object ReviewCache {

    private const val DIR_NAME = "reviews"
    private const val PENDING_DIR_NAME = "pending_pgn"
    private const val MAX_CACHED_REVIEWS = 30
    private const val MAX_TOTAL_CACHE_BYTES = 10L * 1024L * 1024L // 10 MB
    private const val MAX_SINGLE_CACHE_BYTES = 2L * 1024L * 1024L // 2 MB
    private const val PENDING_TTL_MS = 60L * 60L * 1000L // 1 hour
    const val SCHEMA_VERSION = 2

    private val schemaRegex = Regex(""""schemaVersion"\s*:\s*(\d+)""")

    private fun reviewsDir(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun pendingDir(context: Context): File {
        val dir = File(context.cacheDir, PENDING_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun fileFor(context: Context, gameId: String): File {
        val key = sha256(gameId)
        return File(reviewsDir(context), "$key.json")
    }

    /**
     * Fast header check avoiding full JSON deserialization for list badges.
     */
    fun has(context: Context, gameId: String): Boolean {
        return try {
            val f = fileFor(context, gameId)
            if (!f.exists() || f.length() <= 0L || f.length() > MAX_SINGLE_CACHE_BYTES) return false
            val head = f.inputStream().use { inp ->
                val buf = ByteArray(256)
                val read = inp.read(buf)
                if (read <= 0) return false
                String(buf, 0, read, Charsets.UTF_8)
            }
            val match = schemaRegex.find(head) ?: return false
            match.groupValues[1].toIntOrNull() == SCHEMA_VERSION
        } catch (_: Exception) {
            false
        }
    }

    fun load(context: Context, gameId: String): GameReviewReport? {
        return try {
            val f = fileFor(context, gameId)
            if (!f.exists() || f.length() <= 0L || f.length() > MAX_SINGLE_CACHE_BYTES) return null
            val raw = f.readText(Charsets.UTF_8)
            val json = JSONObject(raw)
            if (json.optInt("schemaVersion", -1) != SCHEMA_VERSION) return null
            GameReviewReport.fromJson(json)
        } catch (_: Exception) {
            null
        }
    }

    fun save(context: Context, report: GameReviewReport) {
        try {
            val dir = reviewsDir(context)
            val target = fileFor(context, report.gameId)
            val tmp = File(dir, "${target.name}.${UUID.randomUUID()}.tmp")
            tmp.writeText(report.toJson().toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            pruneOld(context)
        } catch (_: Exception) {}
    }

    /**
     * Stages a PGN in private cache storage and returns a small token key to avoid
     * passing large strings through Android Intent Binder extras.
     */
    fun stagePendingPgn(context: Context, pgn: String): String {
        prunePending(context)
        val key = UUID.randomUUID().toString()
        val f = File(pendingDir(context), "$key.pgn")
        f.writeText(pgn, Charsets.UTF_8)
        return key
    }

    fun consumePendingPgn(context: Context, key: String): String? {
        if (!key.matches(Regex("""^[0-9a-fA-F-]{36}$"""))) return null
        return try {
            val f = File(pendingDir(context), "$key.pgn")
            if (!f.exists()) return null
            val content = f.readText(Charsets.UTF_8)
            f.delete()
            content
        } catch (_: Exception) {
            null
        }
    }

    private fun prunePending(context: Context) {
        val now = System.currentTimeMillis()
        pendingDir(context).listFiles()?.forEach { file ->
            if (now - file.lastModified() > PENDING_TTL_MS) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun pruneOld(context: Context) {
        val dir = reviewsDir(context)
        val now = System.currentTimeMillis()
        // Remove stale .tmp files from interrupted writes
        dir.listFiles { file -> file.extension == "tmp" }?.forEach { tmp ->
            if (now - tmp.lastModified() > 5L * 60L * 1000L) {
                try { tmp.delete() } catch (_: Exception) {}
            }
        }

        val files = dir.listFiles { file -> file.extension == "json" }?.toMutableList() ?: return
        files.sortBy { it.lastModified() }
        var totalBytes = files.sumOf { it.length() }

        while (files.size > MAX_CACHED_REVIEWS || totalBytes > MAX_TOTAL_CACHE_BYTES) {
            val oldest = files.removeFirstOrNull() ?: break
            totalBytes -= oldest.length()
            try {
                oldest.delete()
            } catch (_: Exception) {}
        }
    }

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
