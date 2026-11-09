// chess.js — minimal, dependency-free chess rules engine
// Board layout: index 0 = a8 (top-left), index 63 = h1. White moves toward row 0.

export const FILES = 'abcdefgh';
export const idx = (r, c) => r * 8 + c;
export const rowOf = (i) => (i / 8) | 0;
export const colOf = (i) => i % 8;
export const sqName = (i) => FILES[colOf(i)] + (8 - rowOf(i));
export const parseSq = (s) => idx(8 - Number(s[1]), FILES.indexOf(s[0]));
export const opp = (c) => (c === 'w' ? 'b' : 'w');
const inB = (r, c) => r >= 0 && r < 8 && c >= 0 && c < 8;

export const START_FEN = 'rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1';

export function initialState() {
  return fromFEN(START_FEN);
}

export function fromFEN(fen) {
  const [place, turn = 'w', castling = '-', ep = '-', half = '0', full = '1'] =
    fen.trim().split(/\s+/);
  const board = Array(64).fill(null);
  let r = 0, c = 0;
  for (const ch of place) {
    if (ch === '/') { r++; c = 0; }
    else if (ch >= '1' && ch <= '8') { c += Number(ch); }
    else {
      board[idx(r, c)] = { t: ch.toLowerCase(), c: ch === ch.toUpperCase() ? 'w' : 'b' };
      c++;
    }
  }
  return {
    board,
    turn,
    castling: {
      K: castling.includes('K') ? 1 : 0,
      Q: castling.includes('Q') ? 1 : 0,
      k: castling.includes('k') ? 1 : 0,
      q: castling.includes('q') ? 1 : 0,
    },
    ep: ep === '-' ? -1 : parseSq(ep),
    half: Number(half),
    full: Number(full),
  };
}

export function toFEN(s) {
  const rows = [];
  for (let r = 0; r < 8; r++) {
    let row = '', empty = 0;
    for (let c = 0; c < 8; c++) {
      const p = s.board[idx(r, c)];
      if (!p) { empty++; continue; }
      if (empty) { row += empty; empty = 0; }
      row += p.c === 'w' ? p.t.toUpperCase() : p.t;
    }
    if (empty) row += empty;
    rows.push(row);
  }
  const cast =
    [s.castling.K && 'K', s.castling.Q && 'Q', s.castling.k && 'k', s.castling.q && 'q']
      .filter(Boolean).join('') || '-';
  return `${rows.join('/')} ${s.turn} ${cast} ${s.ep >= 0 ? sqName(s.ep) : '-'} ${s.half} ${s.full}`;
}

const KNIGHT_D = [[-2,-1],[-2,1],[-1,-2],[-1,2],[1,-2],[1,2],[2,-1],[2,1]];
const KING_D   = [[-1,-1],[-1,0],[-1,1],[0,-1],[0,1],[1,-1],[1,0],[1,1]];
const BISHOP_D = [[-1,-1],[-1,1],[1,-1],[1,1]];
const ROOK_D   = [[-1,0],[1,0],[0,-1],[0,1]];
const QUEEN_D  = [...BISHOP_D, ...ROOK_D];

export function findKing(s, color) {
  for (let i = 0; i < 64; i++) {
    const p = s.board[i];
    if (p && p.t === 'k' && p.c === color) return i;
  }
  return -1;
}

export function isAttacked(s, sq, by) {
  const r = rowOf(sq), c = colOf(sq);
  // pawns: white pawns attack upward (toward row 0), so attackers sit at r+1
  const pr = by === 'w' ? r + 1 : r - 1;
  for (const dc of [-1, 1]) {
    const cc = c + dc;
    if (inB(pr, cc)) {
      const p = s.board[idx(pr, cc)];
      if (p && p.t === 'p' && p.c === by) return true;
    }
  }
  for (const [dr, dc] of KNIGHT_D) {
    const rr = r + dr, cc = c + dc;
    if (inB(rr, cc)) {
      const p = s.board[idx(rr, cc)];
      if (p && p.t === 'n' && p.c === by) return true;
    }
  }
  for (const [dr, dc] of KING_D) {
    const rr = r + dr, cc = c + dc;
    if (inB(rr, cc)) {
      const p = s.board[idx(rr, cc)];
      if (p && p.t === 'k' && p.c === by) return true;
    }
  }
  for (const [dr, dc] of BISHOP_D) {
    let rr = r + dr, cc = c + dc;
    while (inB(rr, cc)) {
      const p = s.board[idx(rr, cc)];
      if (p) { if (p.c === by && (p.t === 'b' || p.t === 'q')) return true; break; }
      rr += dr; cc += dc;
    }
  }
  for (const [dr, dc] of ROOK_D) {
    let rr = r + dr, cc = c + dc;
    while (inB(rr, cc)) {
      const p = s.board[idx(rr, cc)];
      if (p) { if (p.c === by && (p.t === 'r' || p.t === 'q')) return true; break; }
      rr += dr; cc += dc;
    }
  }
  return false;
}

export function pseudoMoves(s, color) {
  const moves = [];
  const dir = color === 'w' ? -1 : 1;
  const startRow = color === 'w' ? 6 : 1;
  const promoRow = color === 'w' ? 0 : 7;
  for (let i = 0; i < 64; i++) {
    const p = s.board[i];
    if (!p || p.c !== color) continue;
    const r = rowOf(i), c = colOf(i);
    const add = (to, extra = {}) => moves.push({ from: i, to, piece: p.t, color, promotion: null, ...extra });
    if (p.t === 'p') {
      const r1 = r + dir;
      if (inB(r1, c) && !s.board[idx(r1, c)]) {
        if (r1 === promoRow) {
          for (const pr of ['q', 'r', 'b', 'n'])
            moves.push({ from: i, to: idx(r1, c), piece: 'p', color, promotion: pr });
        } else {
          add(idx(r1, c));
          if (r === startRow) {
            const r2 = r + 2 * dir;
            if (!s.board[idx(r2, c)])
              moves.push({ from: i, to: idx(r2, c), piece: 'p', color, promotion: null, double: true });
          }
        }
      }
      for (const dc of [-1, 1]) {
        const rr = r + dir, cc = c + dc;
        if (!inB(rr, cc)) continue;
        const j = idx(rr, cc), t = s.board[j];
        if (t && t.c !== color) {
          if (rr === promoRow) {
            for (const pr of ['q', 'r', 'b', 'n'])
              moves.push({ from: i, to: j, piece: 'p', color, promotion: pr });
          } else add(j);
        } else if (j === s.ep) add(j, { ep: true });
      }
    } else if (p.t === 'n' || p.t === 'k') {
      const D = p.t === 'n' ? KNIGHT_D : KING_D;
      for (const [dr, dc] of D) {
        const rr = r + dr, cc = c + dc;
        if (!inB(rr, cc)) continue;
        const j = idx(rr, cc), t = s.board[j];
        if (!t || t.c !== color) add(j);
      }
      if (p.t === 'k') {
        const home = color === 'w' ? 7 : 0;
        const enemy = opp(color);
        if (r === home && c === 4) {
          const K = color === 'w' ? 'K' : 'k', Q = color === 'w' ? 'Q' : 'q';
          if (s.castling[K] && !s.board[idx(home, 5)] && !s.board[idx(home, 6)]
            && s.board[idx(home, 7)]?.t === 'r' && s.board[idx(home, 7)]?.c === color
            && !isAttacked(s, idx(home, 4), enemy) && !isAttacked(s, idx(home, 5), enemy)
            && !isAttacked(s, idx(home, 6), enemy))
            moves.push({ from: i, to: idx(home, 6), piece: 'k', color, promotion: null, castle: 'K' });
          if (s.castling[Q] && !s.board[idx(home, 3)] && !s.board[idx(home, 2)] && !s.board[idx(home, 1)]
            && s.board[idx(home, 0)]?.t === 'r' && s.board[idx(home, 0)]?.c === color
            && !isAttacked(s, idx(home, 4), enemy) && !isAttacked(s, idx(home, 3), enemy)
            && !isAttacked(s, idx(home, 2), enemy))
            moves.push({ from: i, to: idx(home, 2), piece: 'k', color, promotion: null, castle: 'Q' });
        }
      }
    } else {
      const D = p.t === 'b' ? BISHOP_D : p.t === 'r' ? ROOK_D : QUEEN_D;
      for (const [dr, dc] of D) {
        let rr = r + dr, cc = c + dc;
        while (inB(rr, cc)) {
          const j = idx(rr, cc), t = s.board[j];
          if (!t) add(j);
          else { if (t.c !== color) add(j); break; }
          rr += dr; cc += dc;
        }
      }
    }
  }
  return moves;
}

export function makeMove(s, m) {
  const s2 = {
    board: s.board.slice(),
    turn: opp(s.turn),
    castling: { ...s.castling },
    ep: -1,
    half: s.half + 1,
    full: s.full + (s.turn === 'b' ? 1 : 0),
  };
  const p = s2.board[m.from];
  const isCapture = !!s.board[m.to] || !!m.ep;
  s2.board[m.from] = null;
  s2.board[m.to] = m.promotion ? { t: m.promotion, c: p.c } : p;
  if (m.ep) s2.board[idx(rowOf(m.from), colOf(m.to))] = null;
  if (m.castle) {
    const home = p.c === 'w' ? 7 : 0;
    if (m.castle === 'K') { s2.board[idx(home, 5)] = s2.board[idx(home, 7)]; s2.board[idx(home, 7)] = null; }
    else { s2.board[idx(home, 3)] = s2.board[idx(home, 0)]; s2.board[idx(home, 0)] = null; }
  }
  if (p.t === 'p' || isCapture) s2.half = 0;
  if (m.double) s2.ep = idx((rowOf(m.from) + rowOf(m.to)) / 2, colOf(m.from));
  if (p.t === 'k') {
    if (p.c === 'w') { s2.castling.K = 0; s2.castling.Q = 0; }
    else { s2.castling.k = 0; s2.castling.q = 0; }
  }
  if (p.t === 'r') {
    if (m.from === idx(7, 7)) s2.castling.K = 0;
    if (m.from === idx(7, 0)) s2.castling.Q = 0;
    if (m.from === idx(0, 7)) s2.castling.k = 0;
    if (m.from === idx(0, 0)) s2.castling.q = 0;
  }
  // rook captured on its home square
  if (m.to === idx(7, 7)) s2.castling.K = 0;
  if (m.to === idx(7, 0)) s2.castling.Q = 0;
  if (m.to === idx(0, 7)) s2.castling.k = 0;
  if (m.to === idx(0, 0)) s2.castling.q = 0;
  return s2;
}

export function legalMoves(s, color = s.turn) {
  return pseudoMoves(s, color).filter((m) => {
    const s2 = makeMove(s, m);
    const k = findKing(s2, color);
    return k >= 0 && !isAttacked(s2, k, opp(color));
  });
}

export function inCheck(s, color = s.turn) {
  const k = findKing(s, color);
  return k >= 0 && isAttacked(s, k, opp(color));
}

function insufficientMaterial(s) {
  const ps = s.board.filter(Boolean).filter((p) => p.t !== 'k');
  if (ps.length === 0) return true;
  if (ps.length === 1 && (ps[0].t === 'b' || ps[0].t === 'n')) return true;
  return false;
}

export function gameStatus(s) {
  const moves = legalMoves(s, s.turn);
  const check = inCheck(s, s.turn);
  if (moves.length === 0)
    return check
      ? { over: true, result: s.turn === 'w' ? '0-1' : '1-0', reason: 'checkmate' }
      : { over: true, result: '1/2-1/2', reason: 'stalemate' };
  if (s.half >= 100) return { over: true, result: '1/2-1/2', reason: 'fifty-move rule' };
  if (insufficientMaterial(s)) return { over: true, result: '1/2-1/2', reason: 'insufficient material' };
  return { over: false, check };
}

/** Match a UCI move string like "e2e4" / "e7e8q" to a legal move. */
export function matchUci(s, uci) {
  const from = uci.slice(0, 2);
  const to = uci.slice(2, 4);
  const promo = uci[4] || null;
  const fromI = parseSq(from), toI = parseSq(to);
  return legalMoves(s).find((m) => m.from === fromI && m.to === toI && (m.promotion || null) === promo) || null;
}

function moveSuffix(s, m) {
  const s2 = makeMove(s, m);
  const st = gameStatus(s2);
  if (st.over && st.reason === 'checkmate') return '#';
  if (inCheck(s2, s2.turn)) return '+';
  return '';
}

export function toSAN(s, m, legal = null) {
  if (m.castle === 'K') return 'O-O' + moveSuffix(s, m);
  if (m.castle === 'Q') return 'O-O-O' + moveSuffix(s, m);
  const dest = sqName(m.to);
  const isCap = !!s.board[m.to] || !!m.ep;
  let str = '';
  if (m.piece === 'p') {
    if (isCap) str += FILES[colOf(m.from)] + 'x';
    str += dest;
    if (m.promotion) str += '=' + m.promotion.toUpperCase();
  } else {
    str += m.piece.toUpperCase();
    const others = (legal || legalMoves(s)).filter(
      (x) => x.to === m.to && x.from !== m.from && x.piece === m.piece
    );
    if (others.length) {
      const sameFile = others.some((x) => colOf(x.from) === colOf(m.from));
      const sameRank = others.some((x) => rowOf(x.from) === rowOf(m.from));
      if (!sameFile) str += FILES[colOf(m.from)];
      else if (!sameRank) str += String(8 - rowOf(m.from));
      else str += sqName(m.from);
    }
    if (isCap) str += 'x';
    str += dest;
  }
  return str + moveSuffix(s, m);
}
