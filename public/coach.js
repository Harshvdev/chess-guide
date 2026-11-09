// coach.js — turns Stockfish MultiPV analysis into a causal explanation.
// Input: { fenBefore, playedUci, fenAfter, top[5], after } from /api/coach.
// Output: { verdict, tone, why, refute, best } — sentences + lines to render.

import {
  fromFEN, matchUci, makeMove, toSAN, legalMoves, inCheck, findKing,
  isAttacked, rowOf, colOf, sqName, opp,
} from './chess.js';

const VAL = { p: 1, n: 3, b: 3, r: 5, q: 9, k: 0 };
const CENTER = [27, 28, 35, 36, 19, 20, 43, 44]; // d4 e4 d5 e5 c4 c5 f4 f5

function materialDiff(s) {
  // White minus Black in centipawns
  let v = 0;
  for (const p of s.board) {
    if (!p) continue;
    const x = VAL[p.t] * 100;
    v += p.c === 'w' ? x : -x;
  }
  return v;
}

/** Simulate a UCI PV from `fen`, returning SAN moves + per-ply walk. */
function simulate(fen, pvUci, maxPly = 8) {
  let s = fromFEN(fen);
  const moves = [];
  for (let i = 0; i < Math.min(maxPly, pvUci.length); i++) {
    const m = matchUci(s, pvUci[i]);
    if (!m) break;
    const sans = toSAN(s, m);
    const before = materialDiff(s);
    s = makeMove(s, m);
    moves.push({ san: sans, swing: materialDiff(s) - before, state: s });
  }
  return { moves, finalState: s };
}

function countAttackers(s, sq, by) {
  // approximate: knight/king/pawn adjacency + slider rays until blocked
  let n = 0;
  const r = rowOf(sq), c = colOf(sq);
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

function fmtEval(cp) {
  const pawns = Math.abs(cp / 100).toFixed(1);
  return `${pawns} pawn${pawns === '1.0' ? '' : 's'}`;
}

export function buildCoachNote({ fenBefore, playedUci, fenAfter, top, after }) {
  const before = fromFEN(fenBefore);
  const mover = before.turn;
  const played = matchUci(before, playedUci);
  if (!played || !top || !top.length)
    return { verdict: 'Coach', tone: 'idle', why: 'No analysis available.', refute: '', best: '' };

  // evals from the mover's perspective (mate becomes a huge number)
  const toMover = (line) => {
    if (!line) return null;
    if (line.mate !== null && line.mate !== undefined)
      return (mover === 'w' ? line.mate : -line.mate) * 1e5;
    const cp = line.scoreCpWhite ?? 0;
    return mover === 'w' ? cp : -cp;
  };
  const best = top[0];
  const playedLine = top.find((l) => l.move === playedUci);
  const bestEval = toMover(best);
  // if the played move falls outside the top-5, don't fabricate an exact
  // delta: use a conservative estimate (just below the worst top-5 line)
  const playedOutsideTop5 = !playedLine;
  const playedEval = playedLine
    ? toMover(playedLine)
    : toMover(top[top.length - 1]) - 50;
  const delta = bestEval - playedEval;
  const rank = playedLine ? top.indexOf(playedLine) + 1 : top.length + 1;

  // --- verdict band ---
  let verdict, tone;
  if (delta <= 5) { verdict = 'Best move'; tone = 'best'; }
  else if (delta <= 15) { verdict = 'Good'; tone = 'good'; }
  else if (delta < 40) { verdict = 'Inaccuracy'; tone = 'warn'; }
  else if (delta < 100) { verdict = 'Mistake'; tone = 'bad'; }
  else { verdict = 'Blunder'; tone = 'blunder'; }

  // --- refutation (opponent's best reply line with what it wins) ---
  let refute = '';
  let refuteLoss = 0; // material + eval swing against the mover
  let mateFollows = null;
  if (after && after.pv) {
    const sim = simulate(fenAfter, after.pv.split(/\s+/), 8);
    refute = sim.moves.map((m) => m.san).join(' ');
    for (const m of sim.moves) {
      const swingMover = mover === 'w' ? -m.swing : m.swing;
      if (swingMover <= -300) refuteLoss = Math.max(refuteLoss, -swingMover);
    }
    if (after.mate !== null && after.mate !== undefined) mateFollows = Math.abs(after.mate);
  }

  // --- best move + its concrete threat ---
  let bestTxt = '';
  if (best && best.pv) {
    const sim = simulate(fenBefore, best.pv.split(/\s+/), 6);
    const bestSan = sim.moves[0]?.san || best.move;
    const threat = sim.moves[1]?.san || sim.moves[2]?.san || '';
    bestTxt = `Best was ${bestSan}${threat ? ` — ${threat} follows` : ''}.`;
  }

  // --- static features of the played move (after the move) ---
  const afterState = fromFEN(fenAfter);
  const features = [];
  const enemy = opp(mover);
  const destPiece = afterState.board[played.to];
  const victim = before.board[played.to]; // captured piece, if any
  const isCapture = !!victim || played.ep;

  if (played.castle) features.push('castles — the king tucks away safe');
  if (destPiece && inCheck(afterState, enemy)) features.push(`gives check`);
  if (isCapture && victim) {
    const defs = countAttackers(before, played.to, mover);
    const atts = countAttackers(before, played.to, enemy);
    if (atts <= defs) features.push(`wins the ${victim.t} on ${sqName(played.to)} — it just isn't defended enough`);
    else features.push(`trades into a recapture situation — the ${victim.t} is protected`);
  }
  if (destPiece) {
    const atts = countAttackers(afterState, played.to, enemy);
    const defs = countAttackers(afterState, played.to, mover);
    if (atts >= 1 && atts > defs && VAL[destPiece.t] >= 3)
      features.push(`lands where ${atts} enemy piece${atts > 1 ? 's' : ''} attack it${defs ? ` and only ${defs} defends` : ' entirely undefended'} — it hangs`);
  }
  if (played.piece === 'n' || played.piece === 'b') {
    const backRank = mover === 'w' ? 7 : 0;
    if (rowOf(played.from) === backRank) features.push('brings a piece off the back rank into the game');
  }
  if (played.piece === 'p' && CENTER.includes(played.to))
    features.push('claims the center');
  if (played.piece === 'k' && !played.castle)
    features.push('moves the king toward the center — risky while the center is open');
  // rescues a threatened piece?
  for (let i = 0; i < 64; i++) {
    const p = before.board[i];
    if (p && p.c === mover && isAttacked(before, i, enemy) && i !== played.from && i !== played.to) {
      const r = rowOf(played.to), c = colOf(played.to);
      const or = rowOf(i), oc = colOf(i);
      const knightDist = (Math.abs(r - or) === 2 && Math.abs(c - oc) === 1)
        || (Math.abs(r - or) === 1 && Math.abs(c - oc) === 2);
      if (Math.abs(r - or) + Math.abs(c - oc) === 1 || knightDist)
        features.push(`rescues the attacked ${p.t}`);
    }
  }

  // --- compose the note ---
  const why = [];
  if (mateFollows) {
    why.push(`Mate in ${mateFollows} follows: ${refute}.`);
  } else if (refuteLoss >= 300) {
    why.push(`It loses material right away: ${refute} — down ~${fmtEval(refuteLoss, null)} for nothing.`);
  }
  if (delta > 0) {
    const miss = playedOutsideTop5 ? 'not even among the top 5 moves' : 'worse than the best option';
    why.push(`Engine-wise it's ${miss}, about ${fmtEval(delta)} behind.`);
  }
  if (features.length) why.push(features.join('; ') + '.');
  if (!why.length) why.push('No concrete issue — the line simply flows a little worse without a tactical reason.');

  return {
    verdict, tone,
    why: why.join(' '),
    refute: refute ? `Refutation: ${refute}` : '',
    best: bestTxt,
    delta: Math.round(delta),
    rank,
  };
}
