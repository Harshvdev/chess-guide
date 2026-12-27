package com.chess.overlay.review

import android.content.Context
import com.chess.overlay.ChessEngine
import com.chess.overlay.MultiPvResult
import com.chess.overlay.OpeningBook
import com.chess.overlay.PreferencesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class GameReviewer(private val context: Context) {

    suspend fun analyze(
        game: ParsedGame,
        speed: PreferencesManager.ReviewSpeed,
        onProgress: (completed: Int, total: Int, statusText: String) -> Unit
    ): GameReviewReport? = withContext(Dispatchers.Default) {
        val engine = ChessEngine(context.applicationContext)
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) {
                engine.stopEngine()
            }
        }
        try {
            onProgress(0, game.moves.size, "Starting Stockfish...")
            if (!engine.startEngine()) {
                return@withContext null
            }
            engine.newGame()

            val total = game.moves.size
            val positionResults = ArrayList<MultiPvResult?>(total + 1)

            for (i in 0..total) {
                currentCoroutineContext().ensureActive()
                val fen = if (i < total) game.moves[i].fenBefore else game.moves.lastOrNull()?.fenAfter ?: game.startingFen
                val label = if (i < total) {
                    "Analyzing move ${game.moves[i].moveNumber}${if (game.moves[i].isWhite) "." else "…"} (${i + 1}/$total)"
                } else {
                    "Finalizing report..."
                }
                onProgress(i.coerceAtMost(total), total, label)

                val pvCount = if (i < total) speed.multiPv else 1
                val res = engine.analyzePositionMultiPv(fen, movetimeMs = speed.movetimeMs, multiPv = pvCount)
                positionResults.add(res)
            }

            // Classify every move
            val analyzedMoves = ArrayList<AnalyzedMove>(total)
            val whiteAccuracies = mutableListOf<Double>()
            val blackAccuracies = mutableListOf<Double>()
            var prevOpponentEpLoss = 0.0

            for (i in 0 until total) {
                val move = game.moves[i]
                val rating = if (move.isWhite) game.whiteElo else game.blackElo
                val beforeRes = positionResults[i]
                val afterRes = positionResults[i + 1]

                val bestLine = beforeRes?.lines?.firstOrNull()
                val secondLine = beforeRes?.lines?.getOrNull(1)
                // Prefer Stockfish's authoritative bestmove over last completed info line
                val bestMoveUci = beforeRes?.bestMoveUci ?: bestLine?.moveUci

                // Score from mover's perspective before the move
                val epBefore = MoveClassifier.expectedPoints(bestLine?.scoreCp, bestLine?.mateIn, rating)
                val epSecond = secondLine?.let {
                    MoveClassifier.expectedPoints(it.scoreCp, it.mateIn, rating)
                }

                // Score from side-to-move's perspective after the move (which is the OPPONENT of `move`)
                val afterLine = afterRes?.lines?.firstOrNull()
                val isLastMoveCheckmate = move.isCheckmateAfter || move.san.contains('#')
                val mateAfterForMover: Int?
                val cpAfterForMover: Int?
                val epAfter: Double

                if (isLastMoveCheckmate) {
                    mateAfterForMover = 0
                    cpAfterForMover = null
                    epAfter = 1.0
                } else {
                    mateAfterForMover = afterLine?.mateIn?.let { -it }
                    cpAfterForMover = afterLine?.scoreCp?.let { -it }
                    epAfter = MoveClassifier.expectedPoints(cpAfterForMover, mateAfterForMover, rating)
                }

                // Store eval always from White's perspective for eval bar & graph
                val evalBeforeWhiteCp = if (move.isWhite) bestLine?.scoreCp else bestLine?.scoreCp?.let { -it }
                val mateBeforeWhite = if (move.isWhite) bestLine?.mateIn else bestLine?.mateIn?.let { -it }

                val evalAfterWhiteCp = if (isLastMoveCheckmate) {
                    if (move.isWhite) 3000 else -3000
                } else if (move.isWhite) {
                    cpAfterForMover
                } else {
                    cpAfterForMover?.let { -it }
                }
                val mateAfterWhite = if (isLastMoveCheckmate) {
                    0
                } else if (move.isWhite) {
                    mateAfterForMover
                } else {
                    mateAfterForMover?.let { -it }
                }

                // Check full opening book depth (removed hardcoded ply <= 16 cutoff)
                val isBook = OpeningBook.isBookMove(context, move.fenBefore, move.uci)
                val classification = MoveClassifier.classifyMove(
                    move = move,
                    isBook = isBook,
                    bestMoveUci = bestMoveUci,
                    epBefore = epBefore,
                    epAfter = epAfter,
                    epSecondBest = epSecond,
                    mateBefore = bestLine?.mateIn,
                    mateAfterForMover = mateAfterForMover,
                    opponentPrevEpLoss = prevOpponentEpLoss
                )

                val epLoss = (epBefore - epAfter).coerceAtLeast(0.0)
                val moveAcc = if (classification == MoveClassification.BOOK) 100.0 else MoveClassifier.moveAccuracy(epLoss)

                if (classification != MoveClassification.BOOK) {
                    if (move.isWhite) whiteAccuracies.add(moveAcc) else blackAccuracies.add(moveAcc)
                }

                val bestFrom = bestMoveUci?.takeIf { it.length >= 4 }?.substring(0, 2)
                val bestTo = bestMoveUci?.takeIf { it.length >= 4 }?.substring(2, 4)
                val bestMoveSan = bestMoveUci?.let { PgnParser.uciToSan(move.fenBefore, it) }
                val pvUci = bestLine?.pvMoves?.take(8) ?: listOfNotNull(bestMoveUci)
                val isCheckAfter = isLastMoveCheckmate || move.san.contains('+') ||
                    PgnParser.findKingInCheckSquare(move.boardAfter, !move.isWhite) != null

                analyzedMoves.add(
                    AnalyzedMove(
                        ply = move.ply,
                        moveNumber = move.moveNumber,
                        isWhite = move.isWhite,
                        san = move.san,
                        uci = move.uci,
                        from = move.from,
                        to = move.to,
                        piece = move.piece,
                        bestMoveUci = bestMoveUci,
                        bestMoveSan = bestMoveSan,
                        bestFrom = bestFrom,
                        bestTo = bestTo,
                        pvUci = pvUci,
                        classification = classification,
                        evalBeforeCp = evalBeforeWhiteCp,
                        mateBefore = mateBeforeWhite,
                        evalAfterCp = evalAfterWhiteCp,
                        mateAfter = mateAfterWhite,
                        expectedPointsBefore = epBefore,
                        expectedPointsAfter = epAfter,
                        accuracy = moveAcc,
                        isCheckAfter = isCheckAfter,
                        fenBefore = move.fenBefore,
                        fenAfter = move.fenAfter
                    )
                )

                prevOpponentEpLoss = epLoss
            }

            val whiteAcc = if (whiteAccuracies.isEmpty()) 100.0 else whiteAccuracies.average()
            val blackAcc = if (blackAccuracies.isEmpty()) 100.0 else blackAccuracies.average()
            val whiteEstElo = MoveClassifier.estimateGameRating(whiteAcc, game.whiteElo, game.blackElo)
            val blackEstElo = MoveClassifier.estimateGameRating(blackAcc, game.blackElo, game.whiteElo)
            val whitePhases = MoveClassifier.computePhaseSummary(analyzedMoves, forWhite = true)
            val blackPhases = MoveClassifier.computePhaseSummary(analyzedMoves, forWhite = false)

            val report = GameReviewReport(
                gameId = game.id,
                whiteName = game.whiteName,
                blackName = game.blackName,
                whiteElo = game.whiteElo,
                blackElo = game.blackElo,
                result = game.result,
                date = game.date,
                timeControl = game.timeControl,
                eco = game.eco,
                openingName = game.openingName.ifBlank { EcoLookup.lookup(context, game.eco) },
                startingFen = game.startingFen,
                whiteAccuracy = whiteAcc,
                blackAccuracy = blackAcc,
                whiteEstimatedElo = whiteEstElo,
                blackEstimatedElo = blackEstElo,
                whitePhases = whitePhases,
                blackPhases = blackPhases,
                speedLabel = speed.label,
                analyzedAtMs = System.currentTimeMillis(),
                moves = analyzedMoves
            )

            ReviewCache.save(context, report)
            return@withContext report
        } finally {
            cancelHandle?.dispose()
            engine.stopEngine()
        }
    }
}
