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

    suspend fun startEngine(): Boolean = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            startEngineLocked()
        }
    }

    private fun startEngineLocked(): Boolean {
        if (process != null && isEngineReady) return true

        try {
            val executable = getExecutableFile()
            if (!executable.exists()) {
                Log.e(tag, "Stockfish binary not found at ${executable.absolutePath}")
                return false
            }

            if (!executable.canExecute()) {
                executable.setExecutable(true)
            }

            Log.i(tag, "Launching Stockfish from ${executable.absolutePath}")
            val pb = ProcessBuilder(executable.absolutePath)
            pb.redirectErrorStream(true)
            val proc = pb.start()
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
        if (stockfishLib.exists()) {
            return stockfishLib
        }
        return File(context.filesDir, "stockfish")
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
            if (fen.contains('\n') || fen.contains('\r')) {
                Log.w(tag, "Rejected FEN containing newline")
                return@withContext null
            }
            ioMutex.withLock {
                if (!isEngineReady && !startEngineLocked()) {
                    return@withLock null
                }

                try {
                    val w = writer ?: return@withLock null
                    val r = reader ?: return@withLock null

                    w.write("position fen $fen\n")
                    w.write("go movetime $movetimeMs\n")
                    w.flush()

                    var bestMove: String? = null
                    var scoreCp: Int? = null
                    var mateIn: Int? = null
                    val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                    val watchdog = GlobalScope.launch(Dispatchers.Default) {
                        delay(movetimeMs + 10_000L)
                        timedOut.set(true)
                        Log.w(tag, "Stockfish search timed out; destroying process to unblock readLine")
                        destroyProcess()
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
                                if (tokens.size >= 2) {
                                    bestMove = tokens[1]
                                }
                                break
                            }
                        }
                    } finally {
                        watchdog.cancel()
                    }

                    if (bestMove != null && bestMove.length >= 4 && bestMove != "(none)") {
                        val from = bestMove.substring(0, 2)
                        val to = bestMove.substring(2, 4)
                        Log.i(tag, "Engine result: bestmove=$bestMove (from $from to $to), cp=$scoreCp, mate=$mateIn")
                        return@withLock EngineResult(bestMove, from, to, scoreCp, mateIn)
                    }
                } catch (e: Exception) {
                    Log.e(tag, "Error during Stockfish search", e)
                    destroyProcess()
                }

                return@withLock null
            }
        }

    /**
     * Non-blocking shutdown safe to invoke from lifecycle callbacks (e.g. onDestroy).
     */
    fun stopEngine() {
        destroyProcess()
    }

    private fun destroyProcess() {
        isEngineReady = false
        val proc = process
        val out = writer
        val inp = reader
        process = null
        writer = null
        reader = null

        try {
            out?.close()
        } catch (_: Exception) {}
        try {
            inp?.close()
        } catch (_: Exception) {}
        try {
            proc?.destroy()
        } catch (_: Exception) {}
    }
}
