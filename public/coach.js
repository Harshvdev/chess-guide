// coach.js — engine analysis → a human coach note (Chess.com Game Review style).
// Input: { fenBefore, playedUci, fenAfter, top[5], after } from /api/coach.
// Output: { verdict, tone, why, refute, best } — verdict + causal reasons + lines.

import {
  fromFEN, matchUci, makeMove, toSAN, inCheck, findKing,
  isAttacked, rowOf,
} from './chess.js';

const VAL = { p: 1, n: 3, b: 3, r: 5, q: 9, k: 0 };
const PIECE = { p: 'pawn', n: 'knight', b: 'bishop', r: 'rook', q: 'queen', k: 'king' };
// center squares: d4 e4 d5 e5 c4 c5 f4 f5
const CENTER = [35, 36, 27, 28, 34, 37, 26, 29];
const BOOK_W = ['e4', 'd4', 'Nf3', 'c4'];
const BOOK_B = ['e5', 'c5', 'c6', 'e6', 'd5', 'd6', 'Nf6'];

function materialDiff(s) {
  let v = 0;
  for (const p of s.board) {
    if (!p) continue;
    const x = VAL[p.t] * 100;
    v += p.c === 'w' ? x : -x;
  }
  return v;
}
function totalPieces(s) {
  let n = 0;
  for (const p of s.board) if (p && p.t !== 'k') n++;
  return n;
}

/** Simulate a UCI PV from `fen`; returns SAN list + material swing (white perspective). */
function simulate(fen, pvUci, maxPly = 8) {
  let s = fromFEN(fen);
  const moves = [];
  const startMat = materialDiff(s);
  for (let i = 0; i < Math.min(maxPly, pvUci.length); i++) {
    const m = matchUci(s, pvUci[i]);
    if (!m) break;
    moves.push(toSAN(s, m));
    s = makeMove(s, m);
  }
  return { moves, finalState: s, netSwingWhite: materialDiff(s) - startMat };
}

function countAttackers(s, sq, by) {
  let n = 0;
  const r = rowOf(sq), c = sq % 8;
  const inB = (rr, cc) => rr >= 0 && rr < 8 && cc >= 0 && cc < 8;
  const pr = by === 'w' ? r + 1 : r - 1;
  for (const dc of [-1, 1]) {
    const cc = c + dc;
    if (inB(pr, cc)) { const p = s.board[pr * 8 + cc]; if (p && p.t === 'p' && p.c === by) n++; }
  }
  for (const [dr, dc] of [[-2,-1],[-2,1],[-1,-2],[-1,2],[1,-2],[1,2],[2,-1],[2,1]]) {
    const rr = r + dr, cc = c + dc;
    if (inB(rr, cc)) { const p = s.board[rr * 8 + cc]; if (p && p.t === 'n' && p.c === by) n++; }
  }
  for (const [dr, dc] of [[-1,-1],[-1,0],[-1,1],[0,-1],[0,1],[1,-1],[1,0],[1,1]]) {
    const rr = r + dr, cc = c + dc;
    if (inB(rr, cc)) { const p = s.board[rr * 8 + cc]; if (p && p.t === 'k' && p.c === by) n++; }
  }
  for (const [dirs, types] of [
    [[[-1,-1],[-1,1],[1,-1],[1,1]], ['b', 'q']],
    [[[-1,0],[1,0],[0,-1],[0,1]], ['r', 'q']],
  ]) {
    for (const [dr, dc] of dirs) {
      let rr = r + dr, cc = c + dc;
      while (inB(rr, cc)) {
        const p = s.board[rr * 8 + cc];
        if (p) { if (p.c === by && types.includes(p.t)) n++; break; }
        rr += dr; cc += dc;
      }
    }
  }
  return n;
}

export function buildCoachNote({ fenBefore, playedUci, fenAfter, top, played: playedLineData, after }) {
  const before = fromFEN(fenBefore);
  const mover = before.turn;
  const enemy = mover === 'w' ? 'b' : 'w';
  const played = matchUci(before, playedUci); // the played move object
  if (!played || !top || !top.length)
    return { verdict: 'Coach', tone: 'idle', why: 'No analysis available.', refute: '', best: '' };

  const playedSan = toSAN(before, played);
  const best = top[0];
  const bestSim = best.pv ? simulate(fenBefore, best.pv.split(/\s+/), 6) : null;
  const bestSan = bestSim?.moves[0] || best.move;

  // evals from the mover's perspective; shorter mates score higher
  const toMover = (line) => {
    if (!line) return null;
    if (line.mate !== null && line.mate !== undefined) {
      const signed = mover === 'w' ? line.mate : -line.mate;
      const mag = 1e5 - Math.abs(signed) * 100;
      return signed > 0 ? mag : -mag;
    }
    const cp = line.scoreCpWhite ?? 0;
    return mover === 'w' ? cp : -cp;
  };
  const matesMover = (line) =>
    line && line.mate !== null && line.mate !== undefined &&
    (line.mate > 0) === (mover === 'w');

  const bestEval = toMover(best);
  // server's dedicated search on this exact move (like-for-like eval), if provided
  const playedLine = playedLineData || top.find((l) => l.move === playedUci);
  const outsideTop5 = !top.some((l) => l.move === playedUci);
  const playedEval = playedLine ? toMover(playedLine) : toMover(top[top.length - 1]) - 50;
  const delta = bestEval - playedEval;
  const rank = playedLine && top.some((l) => l.move === playedUci)
    ? top.findIndex((l) => l.move === playedUci) + 1 : top.length + 1;

  // --- mate situations first (never shown as "pawns") ---
  const playedAlsoMates = playedLine && matesMover(playedLine) &&
    Math.abs((playedLine.mate ?? 99)) <= Math.abs(best.mate ?? -99) + 2;
  if (matesMover(best) && playedUci !== best.move && !playedAlsoMates) {
    const fullSim = best.pv ? simulate(fenBefore, best.pv.split(/\s+/), 16) : null;
    const matingLine = fullSim?.moves.join(' ') || (best.pv || '');
    return {
      verdict: 'Missed Win', tone: 'miss',
      why: `You had mate in ${Math.abs(best.mate)}: ${bestSan}. Why didn't you play ${bestSan}?`,
      refute: matingLine ? `Winning line: ${matingLine}` : '',
      best: `Best was ${bestSan}.`,
    };
  }

  // --- book moves (opening theory, close to best) ---
  const bookList = mover === 'w' ? BOOK_W : BOOK_B;
  const openingPhase = before.full <= 12;
  const bookOk = before.full <= 2
    ? rank <= 5 && delta <= 100
    : rank <= 3 && delta <= 50;
  if (openingPhase && bookList.includes(playedSan) && delta <= 100 && rank <= 5 && bookOk) {
    let txt;
    if (played.piece === 'p' && (played.to === 28 || played.to === 35 || played.to === 27 || played.to === 36))
      txt = 'Book! Claims the center and keeps every option open.';
    else if (played.piece === 'n')
      txt = 'Book! Develops a key piece and eyes the center.';
    else txt = 'Book! A staple of opening theory.';
    return { verdict: 'Book!', tone: 'book', why: txt, refute: '', best: '' };
  }

  // --- verdict band (mover centipawns) ---
  let verdict, tone;
  if (delta <= 25) { verdict = 'Best move'; tone = 'best'; }
  else if (delta <= 50) { verdict = 'Excellent'; tone = 'elite'; }
  else if (delta <= 110) { verdict = 'Good'; tone = 'good'; }
  else if (delta <= 190) { verdict = 'Inaccuracy'; tone = 'warn'; }
  else if (delta <= 340) { verdict = 'Mistake'; tone = 'bad'; }
  else { verdict = 'Blunder'; tone = 'blunder'; }

  // won-position override: never call technique noise a blunder — but only
  // while the played move actually keeps the position won
  if (Math.abs(bestEval) > 600 && verdict === 'Blunder') {
    if (playedEval > 600) { verdict = 'Inaccuracy'; tone = 'warn'; }
    else if (playedEval > 200) { verdict = 'Mistake'; tone = 'bad'; }
  }

  // --- brilliance: best move that sacrifices material and still holds ---
  const afterState = fromFEN(fenAfter);
  const matBefore = materialDiff(before) * (mover === 'w' ? 1 : -1);
  const matAfter = materialDiff(afterState) * (mover === 'w' ? 1 : -1);
  const materialDropped = matBefore - matAfter; // >0 means mover lost material on THIS move
  const destP = afterState.board[played.to];
  const destAtts = destP ? countAttackers(afterState, played.to, enemy) : 0;
  const destDefs = destP ? countAttackers(afterState, played.to, mover) : 0;
  // Offer = move onto a square where the (valuable) piece is en prise but
  // defensible, yet engine says the position still holds (delta small).
  const isOffer = destP && VAL[destP.t] >= 3 && destAtts >= 1 && destAtts >= destDefs && destDefs >= 1;
  const playedDeliversMateEarly = !!playedLine && matesMover(playedLine);
  const isSac = (materialDropped >= 300 || isOffer) && delta <= 25 && rank <= 2 && !playedDeliversMateEarly;
  if (isSac) { verdict = 'Brilliant!'; tone = 'brilliant'; }
  if (rank === 1 && delta <= 25 && !isSac && verdict !== 'Brilliant!') {
    // stays Best
  }

  // --- refutation: opponent's best line, NET material swing over the line ---
  let refute = '';
  let netLossCp = 0;
  let mateAgainst = null;
  if (after && after.pv) {
    const sim = simulate(fenAfter, after.pv.split(/\s+/), 8);
    const swingMover = sim.netSwingWhite * (mover === 'w' ? 1 : -1);
    if (swingMover < 0) netLossCp = -swingMover;
    if (after.mate !== null && after.mate !== undefined &&
        (after.mate > 0) === (enemy === 'w')) {
      mateAgainst = Math.abs(after.mate);
      refute = sim.moves.join(' '); // always show the mating line
    }
    // Mistakes/Blunders must always show the concrete punishment so the
    // verdict is never an empty claim. Inaccuracies only when confirmed loss.
    if (!refute && ['Mistake', 'Blunder'].includes(verdict) && sim.moves.length) {
      refute = sim.moves.map((m) => m).join(' ');
    } else if (!refute && netLossCp >= 250 && delta >= 100 && verdict === 'Inaccuracy' && sim.moves.length) {
      refute = sim.moves.map((m) => m).join(' ');
    }
  }

  // if the played move delivers mate, say so proudly (even a quieter mate)
  const playedDeliversMate = !!playedLine && matesMover(playedLine);
  // mating slower than available ≠ praise: grade it Inaccuracy without celebrating
  const playedMatesSlower = playedDeliversMate && matesMover(best) &&
    playedUci !== best.move && Math.abs(playedLine.mate) > Math.abs(best.mate);
  if (playedMatesSlower && verdict !== 'Blunder') { verdict = 'Inaccuracy'; tone = 'warn'; }

  // --- static features of the played move ---
  const features = [];
  const victim = before.board[played.to];
  const isCapture = !!victim || played.ep;
  const piecesOnBoard = totalPieces(before);

  if (played.castle) features.push('casts the king to safety');
  if (isCapture && victim) {
    const recapture = countAttackers(afterState, played.to, enemy);
    const defs = countAttackers(afterState, played.to, mover);
    if (recapture === 0) features.push(`wins the ${PIECE[victim.t]} — nobody recaptures`);
    else if (recapture <= defs) features.push(`wins a ${PIECE[victim.t]} — it's short of defenders`);
    else features.push(`wins the ${PIECE[victim.t]}, but the recapture is coming`);
  }
  const destPiece = afterState.board[played.to];
  if (destPiece) {
    const atts = countAttackers(afterState, played.to, enemy);
    const defs = countAttackers(afterState, played.to, mover);
    if (atts >= 1 && atts > defs && VAL[destPiece.t] >= 3)
      features.push(`lands where ${atts} enemy piece${atts > 1 ? 's' : ''} attack it${defs ? ` and only ${defs} defends` : ' entirely undefended'} — it hangs`);
  }
  if ((played.piece === 'n' || played.piece === 'b') && rowOf(played.from) === (mover === 'w' ? 7 : 0))
    features.push('brings a piece off the back rank into play');
  // premature queen: out before the army is ready — chased with tempo
  let prematureQueen = false;
  if (played.piece === 'q' && before.full <= 12) {
    const homeMinors = mover === 'w' ? [57, 62, 58, 61] : [1, 6, 2, 5];
    const out = homeMinors.filter((i) => {
      const p = before.board[i];
      return !(p && p.c === mover && (p.t === 'n' || p.t === 'b'));
    }).length;
    if (out <= 1) prematureQueen = true;
  }
  if (played.piece === 'p' && CENTER.includes(played.to)) features.push('claims the center');
  if (played.piece === 'k' && !played.castle && piecesOnBoard > 12)
    features.push('moves the king while the center is wide open — risky');
  // rescues a threatened major/minor piece?
  outer: for (let i = 0; i < 64; i++) {
    const p = before.board[i];
    if (!p || p.c !== mover || VAL[p.t] < 3) continue;
    if (i === played.from || i === played.to) continue;
    if (!isAttacked(before, i, enemy)) continue;
    const r = rowOf(played.to), c = played.to % 8;
    const or = rowOf(i), oc = i % 8;
    const kingDist = Math.abs(r - or) + Math.abs(c - oc) === 1;
    const knightDist = (Math.abs(r - or) === 2 && Math.abs(c - oc) === 1)
      || (Math.abs(r - or) === 1 && Math.abs(c - oc) === 2);
    if (kingDist || knightDist) { features.push(`rescues the attacked ${PIECE[p.t]}`); break outer; }
  }
  if (!playedDeliversMate && inCheck(afterState, enemy)) features.push('gives check');

  // Never praise a mistake: positive features are suppressed on negative
  // verdicts, and a mating move stands alone (no capture jargon after mate).
  const filteredFeatures = playedDeliversMate
    ? []
    : ['Inaccuracy', 'Mistake', 'Blunder'].includes(verdict)
      ? features.filter((f) => f.includes('hangs') || f.includes('risky') || f.includes('recapture is coming'))
      : features;

  // --- best-move threat, built from the tactic itself ---
  let bestTxt = '';
  if (rank > 1 && delta > 25) {
    const bestMove = matchUci(before, best.move);
    const bestVictim = bestMove ? before.board[bestMove.to] : null;
    // signed swing for mover: must actually GAIN material (not just trade equal
    // or lose) before claiming the best move "wins" something.
    const bestSwingMover = bestSim ? bestSim.netSwingWhite * (mover === 'w' ? 1 : -1) : 0;
    if (bestVictim && bestSwingMover >= 200)
      bestTxt = `Best was ${bestSan} — it wins the ${PIECE[bestVictim.t]} on ${bestMove ? squareName(bestMove.to) : '?'}.`;
    else if (bestMove && bestSim && bestSim.moves.length >= 2 && /x|\+|#/.test(bestSim.moves[1])) {
      bestTxt = `Best was ${bestSan} — ${bestSim.moves[1]} follows, winning the initiative.`;
    } else bestTxt = `Best was ${bestSan}.`;
    if (outsideTop5) bestTxt = `Not among the five best tries — ${bestTxt.charAt(0).toLowerCase()}${bestTxt.slice(1)}`;
  }

  // --- premature queen: a coaching note, never a verdict override ---
  // It only applies when the move actually costs AND the opponent's first
  // reply attacks the queen for real (verified by simulation, not guessed).
  // If the engine rates the move top or near-top, the queen's sortie is fine —
  // the premature-queen concern is already priced into the eval.
  let queenChasedBy = '';
  if (prematureQueen && delta > 100 && after && after.pv) {
    const replySim = simulate(fenAfter, after.pv.split(/\s+/), 1);
    const dest = played.to;
    const piece = replySim.finalState.board[dest];
    if (replySim.moves.length && piece && piece.t === 'q' && piece.c === mover &&
        isAttacked(replySim.finalState, dest, enemy)) {
      queenChasedBy = replySim.moves[0];
    }
  }

  // --- compose why (causal language only — no pawn figures, no machine talk) ---
  const whyParts = [];
  if (queenChasedBy) {
    whyParts.push(`The queen is out before your pieces are ready — ${queenChasedBy} chases it with tempo.`);
  } else if (prematureQueen && delta > 100) {
    whyParts.push('The queen is out early and the army isn\'t following — a little premature.');
  }
  if (playedDeliversMate && playedMatesSlower) {
    whyParts.push(`Still mate — but the fast kill was just there: mate in ${Math.abs(best.mate)} with ${bestSan}.`);
  } else if (playedDeliversMate) {
    const mateN = Math.abs(playedLine.mate);
    whyParts.push(mateN <= 3
      ? `Mate in ${mateN} — ${playedSan}, you end it here.`
      : `Mate in ${mateN} is forced after ${playedSan} — the mating attack continues.`);
  } else if (mateAgainst) {
    whyParts.push(`Mate in ${mateAgainst} follows: ${refute}.`);
  } else if (refute && delta >= 100 && ['Mistake', 'Blunder', 'Inaccuracy'].includes(verdict)) {
    whyParts.push(`The punishment is ${refute}${netLossCp >= 250 ? ' — you come out down material for the trouble' : ''}.`);
  }
  if (filteredFeatures.length) whyParts.push(filteredFeatures.join('; ') + '.');
  if (!whyParts.length) {
    if (tone === 'best' || tone === 'book' || tone === 'elite' || tone === 'good')
      whyParts.push('A perfectly sensible plan for this position.');
    else if (tone === 'warn' || tone === 'bad' || tone === 'blunder')
      whyParts.push('No single tactical point — the move just quietly gives up the edge.');
    else whyParts.push('A perfectly sensible plan for this position.');
  }

  return {
    verdict, tone,
    why: whyParts.join(' '),
    refute: refute && delta >= 100 ? `Punishment: ${refute}` : '',
    best: bestTxt,
    delta: Math.round(delta),
    rank,
  };
}

function squareName(i) {
  return 'abcdefgh'[i % 8] + (8 - rowOf(i));
}
