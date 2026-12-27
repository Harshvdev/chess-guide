package com.chess.overlay

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

data class EngineResult(
    val bestMoveUci: String,
    val from: String,
    val to: String,
    val scoreCp: Int? = null,
    val mateIn: Int? = null
)

data class EnginePvLine(
    val multipv: Int,
    val moveUci: String,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val pvMoves: List<String> = emptyList()
)

data class MultiPvResult(
    val bestMoveUci: String?,
    val lines: List<EnginePvLine>
)

class ChessEngine(private val context: Context) {

    private val tag = "ChessEngine"
    private val ioMutex = Mutex()

    @Volatile
    private var process: Process? = null
    @Volatile
    private var writer: OutputStreamWriter? = null
    @Volatile
    private var reader: BufferedReader? = null
    @Volatile
    private var isEngineReady = false
    @Volatile
    private var isShutDown = false

    suspend fun startEngine(): Boolean = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            startEngineLocked()
        }
    }

    private fun startEngineLocked(): Boolean {
        if (isShutDown) return false
        if (process != null && isEngineReady) return true

        try {
            val executable = getExecutableFile()
            if (!executable.exists()) {
                Log.e(tag, "Stockfish binary not found at ${executable.absolutePath}")
                return false
            }

            if (isShutDown) return false
            Log.i(tag, "Launching Stockfish from ${executable.absolutePath}")
            val pb = ProcessBuilder(executable.absolutePath)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            if (isShutDown) {
                try { proc.destroyForcibly() } catch (_: Exception) {}
                return false
            }
            process = proc

            val outWriter = OutputStreamWriter(proc.outputStream)
            val inReader = BufferedReader(InputStreamReader(proc.inputStream))
            writer = outWriter
            reader = inReader

            outWriter.write("uci\n")
            outWriter.flush()

            var line: String?
            while (inReader.readLine().also { line = it } != null) {
                if (line?.trim() == "uciok") {
                    break
                }
            }

            outWriter.write("setoption name Threads value 2\n")
            outWriter.write("setoption name Hash value 16\n")
            outWriter.write("isready\n")
            outWriter.flush()

            while (inReader.readLine().also { line = it } != null) {
                if (line?.trim() == "readyok") {
                    isEngineReady = true
                    Log.i(tag, "Stockfish is ready!")
                    return true
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to start Stockfish", e)
            destroyProcess()
        }
        return false
    }

    private fun getExecutableFile(): File {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val stockfishLib = File(nativeDir, "libstockfish.so")
        Log.i(tag, "Checking native library path: ${stockfishLib.absolutePath}, exists=${stockfishLib.exists()}, canExecute=${stockfishLib.canExecute()}")
        return stockfishLib
    }

    suspend fun newGame() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            if (!isEngineReady) return@withLock
            try {
                val w = writer ?: return@withLock
                val r = reader ?: return@withLock
                w.write("ucinewgame\n")
                w.write("isready\n")
                w.flush()
                var line: String?
                while (r.readLine().also { line = it } != null) {
                    if (line?.trim() == "readyok") break
                }
            } catch (e: Exception) {
                Log.w(tag, "Error resetting engine for new game", e)
                destroyProcess()
            }
        }
    }

    suspend fun findBestMove(fen: String, movetimeMs: Int = 350): EngineResult? =
        withContext(Dispatchers.IO) {
            val cleanFen = fen.trim()
            if (!fenRegex.matches(cleanFen)) {
                Log.w(tag, "Rejected invalid FEN format")
                return@withContext null
            }
            val clampedMoveTime = movetimeMs.coerceIn(50, 30_000)
            ioMutex.withLock {
                if (!isEngineReady && !startEngineLocked()) {
                    return@withLock null
                }

                val activeProc = process ?: return@withLock null
                try {
                    val w = writer ?: return@withLock null
                    val r = reader ?: return@withLock null

                    w.write("position fen $cleanFen\n")
                    w.write("go movetime $clampedMoveTime\n")
                    w.flush()

                    var bestMove: String? = null
                    var scoreCp: Int? = null
                    var mateIn: Int? = null
                    val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                    val watchdog = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                        delay(clampedMoveTime + 10_000L)
                        timedOut.set(true)
                        Log.w(tag, "Stockfish search timed out; destroying process to unblock readLine")
                        destroyProcess(activeProc)
                    }

                    try {
                        var line: String?
                        while (r.readLine().also { line = it } != null) {
                            if (timedOut.get()) return@withLock null
                            val currentLine = line ?: break

                            if (currentLine.startsWith("info ")) {
                                val parts = currentLine.split(" ")
                                val isBound = parts.contains("lowerbound") || parts.contains("upperbound")
                                if (!isBound) {
                                    val cpIdx = parts.indexOf("cp")
                                    if (cpIdx != -1 && cpIdx + 1 < parts.size) {
                                        scoreCp = parts[cpIdx + 1].toIntOrNull()
                                        mateIn = null
                                    }
                                    val mateIdx = parts.indexOf("mate")
                                    if (mateIdx != -1 && mateIdx + 1 < parts.size) {
                                        mateIn = parts[mateIdx + 1].toIntOrNull()
                                        scoreCp = null
                                    }
                                }
                            }

                            if (currentLine.startsWith("bestmove ")) {
                                val tokens = currentLine.split(" ")
                                if (tokens.size >= 2 && uciRegex.matches(tokens[1])) {
                                    bestMove = tokens[1]
                                }
                                break
                            }
                        }
                    } finally {
                        watchdog.cancel()
                    }

                    if (bestMove != null && bestMove.length >= 4) {
                        val from = bestMove.substring(0, 2)
                        val to = bestMove.substring(2, 4)
                        Log.i(tag, "Engine result: bestmove=$bestMove (from $from to $to), cp=$scoreCp, mate=$mateIn")
                        return@withLock EngineResult(bestMove, from, to, scoreCp, mateIn)
                    }
                } catch (e: Exception) {
                    Log.e(tag, "Error during Stockfish search", e)
                    destroyProcess(activeProc)
                }

                return@withLock null
            }
        }

    private val fenRegex = Regex("""^[pnbrqkPNBRQK1-8/]+ [wb] [KQkq-]+ (-|[a-h][36]) \d+ \d+$""")

    @Volatile
    private var currentMultiPv = 1
    private val uciRegex = Regex("^[a-h][1-8][a-h][1-8][qrbn]?$")

    suspend fun analyzePositionMultiPv(
        fen: String,
        movetimeMs: Int = 250,
        multiPv: Int = 2
    ): MultiPvResult? = withContext(Dispatchers.IO) {
        val cleanFen = fen.trim()
        if (!fenRegex.matches(cleanFen)) {
            Log.w(tag, "Rejected invalid FEN format")
            return@withContext null
        }
        val clampedMoveTime = movetimeMs.coerceIn(50, 30_000)
        val clampedPv = multiPv.coerceIn(1, 3)
        ioMutex.withLock {
            if (!isEngineReady && !startEngineLocked()) {
                return@withLock null
            }

            val activeProc = process ?: return@withLock null
            try {
                val w = writer ?: return@withLock null
                val r = reader ?: return@withLock null

                if (currentMultiPv != clampedPv) {
                    w.write("setoption name MultiPV value $clampedPv\n")
                    w.write("isready\n")
                    w.flush()
                    var readyLine: String?
                    while (r.readLine().also { readyLine = it } != null) {
                        if (readyLine?.trim() == "readyok") break
                    }
                    currentMultiPv = clampedPv
                }

                w.write("position fen $cleanFen\n")
                w.write("go movetime $clampedMoveTime\n")
                w.flush()

                var bestMove: String? = null
                val pvMap = LinkedHashMap<Int, EnginePvLine>()
                val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                val watchdog = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    delay(clampedMoveTime + 10_000L)
                    timedOut.set(true)
                    Log.w(tag, "Stockfish MultiPV search timed out; destroying process")
                    destroyProcess(activeProc)
                }

                try {
                    var line: String?
                    while (r.readLine().also { line = it } != null) {
                        if (timedOut.get()) return@withLock null
                        val currentLine = line ?: break

                        if (currentLine.startsWith("info ") && currentLine.contains(" pv ")) {
                            val parts = currentLine.split(" ")
                            val isBound = parts.contains("lowerbound") || parts.contains("upperbound")
                            if (!isBound) {
                                val mpvIdx = parts.indexOf("multipv")
                                val mpv = if (mpvIdx != -1 && mpvIdx + 1 < parts.size) {
                                    parts[mpvIdx + 1].toIntOrNull() ?: 1
                                } else {
                                    1
                                }
                                var scoreCp: Int? = null
                                var mateIn: Int? = null
                                val cpIdx = parts.indexOf("cp")
                                if (cpIdx != -1 && cpIdx + 1 < parts.size) {
                                    scoreCp = parts[cpIdx + 1].toIntOrNull()
                                }
                                val mateIdx = parts.indexOf("mate")
                                if (mateIdx != -1 && mateIdx + 1 < parts.size) {
                                    mateIn = parts[mateIdx + 1].toIntOrNull()
                                }
                                val pvIdx = parts.indexOf("pv")
                                val pvMoves = if (pvIdx != -1 && pvIdx + 1 < parts.size) {
                                    parts.subList(pvIdx + 1, minOf(parts.size, pvIdx + 11))
                                        .takeWhile { uciRegex.matches(it) }
                                } else {
                                    emptyList()
                                }
                                val firstMove = pvMoves.firstOrNull().orEmpty()
                                if (firstMove.length >= 4 && (scoreCp != null || mateIn != null)) {
                                    pvMap[mpv] = EnginePvLine(mpv, firstMove, scoreCp, mateIn, pvMoves)
                                }
                            }
                        }

                        if (currentLine.startsWith("bestmove ")) {
                            val tokens = currentLine.split(" ")
                            if (tokens.size >= 2 && uciRegex.matches(tokens[1])) {
                                bestMove = tokens[1]
                            }
                            break
                        }
                    }
                } finally {
                    watchdog.cancel()
                }

                val lines = pvMap.entries.sortedBy { it.key }.map { it.value }
                return@withLock MultiPvResult(bestMove, lines)
            } catch (e: Exception) {
                Log.e(tag, "Error during Stockfish MultiPV search", e)
                destroyProcess(activeProc)
            }

            return@withLock null
        }
    }

    /**
     * Non-blocking shutdown safe to invoke from lifecycle callbacks (e.g. onDestroy).
     */
    fun stopEngine() {
        isShutDown = true
        val toClose = swapOutProcess(null) ?: return
        Thread({
            closeProcessResources(toClose.first, toClose.second, toClose.third)
        }, "sf-shutdown").apply { isDaemon = true }.start()
    }

    private fun destroyProcess(expectedProc: Process? = null) {
        val toClose = swapOutProcess(expectedProc) ?: return
        closeProcessResources(toClose.first, toClose.second, toClose.third)
    }

    @Synchronized
    private fun swapOutProcess(expectedProc: Process?): Triple<Process?, OutputStreamWriter?, BufferedReader?>? {
        if (expectedProc != null && process !== expectedProc) {
            return null
        }
        isEngineReady = false
        currentMultiPv = 1
        val snap = Triple(process, writer, reader)
        process = null
        writer = null
        reader = null
        return snap
    }

    private fun closeProcessResources(proc: Process?, out: OutputStreamWriter?, inp: BufferedReader?) {
        try {
            out?.close()
        } catch (_: Exception) {}
        try {
            inp?.close()
        } catch (_: Exception) {}
        try {
            proc?.destroy()
            if (proc != null && proc.isAlive) {
                proc.destroyForcibly()
            }
        } catch (_: Exception) {}
    }
}
