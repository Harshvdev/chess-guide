// app.js — UI logic (no dependencies). Talks to /api/bestmove.
import {
  initialState, toFEN, legalMoves, makeMove, gameStatus,
  toSAN, matchUci, inCheck, rowOf, colOf, sqName, FILES,
} from './chess.js';
import { buildCoachNote } from './coach.js';

// ---------- DOM ----------
const $ = (id) => document.getElementById(id);
const boardEl = $('board'), statusEl = $('status-banner'), movesEl = $('moves');
const evalFill = $('eval-fill'), evalNum = $('eval-num');
const engineInfoEl = $('engine-info'), thinkingEl = $('thinking');
const promoModal = $('promo-modal'), promoOpts = $('promo-options');

// ---------- state ----------
let state = initialState();
let history = [state];          // states, index 0 = initial position
let sanHistory = [];            // SAN strings, one per half-move
let posCounts = {};             // threefold-repetition map
let playerColor = 'w';
let orientation = 'w';
let engineOn = true;            // mid-game Stockfish toggle
let selected = -1;
let selMoves = [];
let lastMove = null;            // {from,to}
let hint = null;                // {from,to,san} best-move hint
let gameOver = false;
let resultText = '';
let redoStack = [];               // undone { state, san } entries, newest on top
let thinking = false;
let gameId = 0;                 // invalidates in-flight engine replies
let pendingPromo = null;        // {from,to,moves:[...]}
let evalWhiteCp = 0;            // centipawns, White perspective
let evalMate = null;
let clientElo = 3190;           // dialed opponent strength (for the badge)
// custom setup mode
let setupMode = false;
let setup = null;               // { board, turn, sel } while setting up
let savedGame = null;           // snapshot to restore on cancel

const pieceImg = (color, type) => `/pieces/${color.toUpperCase()}${type.toUpperCase()}.png`;

// build 64 square divs once
const squares = [];
for (let i = 0; i < 64; i++) {
  const d = document.createElement('div');
  d.className = 'sq';
  d.dataset.disp = i;
  boardEl.appendChild(d);
  squares.push(d);
}

// map display index (0..63, top-left to bottom-right) -> board index
function dispToBoard(d) {
  const dr = (d / 8) | 0, dc = d % 8;
  if (orientation === 'w') return dr * 8 + dc;
  return (7 - dr) * 8 + (7 - dc);
}
function boardToDisp(b) {
  const r = rowOf(b), c = colOf(b);
  if (orientation === 'w') return r * 8 + c;
  return (7 - r) * 8 + (7 - c);
}

// ---------- rendering ----------
function updateCards() {
  // player names (top = side at top of board)
  const topColor = orientation === 'w' ? 'b' : 'w';
  const topIsYou = topColor === playerColor;
  $('name-top').textContent = topIsYou ? 'You' : (engineOn ? 'Stockfish' : 'Manual');
  $('name-bottom').textContent = topIsYou ? (engineOn ? 'Stockfish' : 'Manual') : 'You';
  $('elo-top').textContent = topIsYou ? (playerColor === 'w' ? 'White' : 'Black') : (engineOn ? String(clientElo) : 'OFF');
  $('you-color').textContent = playerColor === 'w' ? 'White' : 'Black';
  $('avatar-top').textContent = topIsYou ? '♔' : '🤖';
  $('avatar-bottom').textContent = topIsYou ? '🤖' : '♔';
}

function render() {
  if (setupMode) { renderSetup(); return; }
  $('setup-box').classList.add('hidden');
  $('moves-box').classList.remove('hidden');
  const status = gameStatus(state);
  const check = status.check || inCheck(state, state.turn);
  // who the human may move right now
  const humanColor = engineOn ? playerColor : state.turn;

  for (let d = 0; d < 64; d++) {
    const b = dispToBoard(d);
    const el = squares[d];
    const piece = state.board[b];
    const isLight = (rowOf(b) + colOf(b)) % 2 === 0;
    const dr = (d / 8) | 0, dc = d % 8;
    el.className = 'sq ' + (isLight ? 'light' : 'dark')
      + (b === selected ? ' sel' : '')
      + (lastMove && (b === lastMove.from || b === lastMove.to) ? ' last' : '')
      + (hint && (b === hint.from || b === hint.to) ? ' hint' : '')
      + (check && piece && piece.t === 'k' && piece.c === state.turn ? ' check' : '');
    let html = '';
    if (piece) html += `<img class="piece-img" src="${pieceImg(piece.c, piece.t)}" alt="">`;
    // Chess.com legal-move indicators: dot for moves, ring for captures
    if (selected >= 0) {
      const targets = selMoves.filter((m) => m.to === b);
      if (targets.length) {
        const isCap = targets.some((m) => !!state.board[m.to] || !!m.ep);
        html += isCap ? '<span class="ring"></span>' : '<span class="dot"></span>';
      }
    }
    // coordinates: ranks on left column, files on bottom row
    const coordColor = isLight ? 'var(--dark)' : 'var(--light)';
    if (dc === 0) html += `<span class="coord" style="left:2px;top:1px;color:${coordColor}">${8 - rowOf(b)}</span>`;
    if (dr === 7) html += `<span class="coord" style="right:2px;bottom:1px;color:${coordColor}">${FILES[colOf(b)]}</span>`;
    el.innerHTML = html;
    el.style.cursor =
      (piece && piece.c === humanColor && !gameOver && !thinking) ? 'pointer' : 'default';
  }

  updateCards();

  // eval bar
  let winWhite;
  if (evalMate !== null) winWhite = evalMate > 0 ? 100 : 0;
  else winWhite = 100 / (1 + Math.pow(10, -evalWhiteCp / 400));
  if (orientation === 'w') evalFill.style.height = winWhite + '%';
  else evalFill.style.height = (100 - winWhite) + '%';
  const displayCp = orientation === 'w' ? evalWhiteCp : -evalWhiteCp;
  if (evalMate !== null) evalNum.textContent = (evalMate > 0 ? '+' : '') + 'M' + Math.abs(evalMate);
  else evalNum.textContent =
    (displayCp >= 0 ? '+' : '') + (displayCp / 100).toFixed(1);

  // status banner
  if (gameOver) {
    statusEl.textContent = resultText;
    statusEl.className = resultText.includes('win') ? 'win' : resultText.includes('Draw') ? 'draw' : 'loss';
  } else if (thinking) {
    statusEl.textContent = 'Stockfish is thinking…';
    statusEl.className = 'idle';
  } else if (engineOn && state.turn !== playerColor) {
    statusEl.textContent = check ? 'Check!' : 'Stockfish to move';
    statusEl.className = 'idle';
  } else {
    const turnName = engineOn || state.turn === playerColor
      ? (check ? 'Check! Your move' : 'Your move')
      : `${state.turn === 'w' ? 'White' : 'Black'} to move`;
    statusEl.textContent = hint ? `${turnName} · Best: ${hint.san}` : turnName;
    statusEl.className = 'idle';
  }
  thinkingEl.classList.toggle('hidden', !thinking);

  // buttons
  $('btn-undo').disabled = thinking || sanHistory.length === 0;
  $('btn-redo').disabled = thinking || redoStack.length === 0;
  $('btn-resign').disabled = gameOver || thinking;
  $('btn-draw').disabled = gameOver || thinking;
  $('btn-best').disabled = gameOver || thinking;
  $('btn-custom').disabled = false;
  $('btn-engine').textContent = engineOn ? '⏸ Engine: ON' : '▶ Engine: OFF';
  $('sel-color').disabled = sanHistory.length > 0;
  $('sel-color').value = playerColor;

  renderMoves();
}

// ---------- custom setup ----------
function renderSetup() {
  $('setup-box').classList.remove('hidden');
  $('moves-box').classList.add('hidden');
  updateCards();

  for (let d = 0; d < 64; d++) {
    const b = dispToBoard(d);
    const el = squares[d];
    const piece = setup.board[b];
    const isLight = (rowOf(b) + colOf(b)) % 2 === 0;
    const dr = (d / 8) | 0, dc = d % 8;
    el.className = 'sq ' + (isLight ? 'light' : 'dark');
    let html = '';
    if (piece) html += `<img class="piece-img" src="${pieceImg(piece.c, piece.t)}" alt="">`;
    const coordColor = isLight ? 'var(--dark)' : 'var(--light)';
    if (dc === 0) html += `<span class="coord" style="left:2px;top:1px;color:${coordColor}">${8 - rowOf(b)}</span>`;
    if (dr === 7) html += `<span class="coord" style="right:2px;bottom:1px;color:${coordColor}">${FILES[colOf(b)]}</span>`;
    el.innerHTML = html;
    el.style.cursor = 'pointer';
  }

  // eval bar neutral
  evalFill.style.height = '50%';
  evalNum.textContent = '+0.0';

  statusEl.textContent = 'Custom setup — place pieces';
  statusEl.className = 'idle';
  thinkingEl.classList.add('hidden');

  // palette selection ring
  document.querySelectorAll('.pal-btn').forEach((btn) => {
    const s = btn.dataset.sel;
    const on = setup.sel && ((s.startsWith('w') || s.startsWith('b'))
      ? (setup.sel !== 'erase' && s === setup.sel.c + setup.sel.t)
      : s === setup.sel);
    btn.classList.toggle('sel', !!on);
  });
  $('btn-turn-w').classList.toggle('on', setup.turn === 'w');
  $('btn-turn-b').classList.toggle('on', setup.turn === 'b');

  // validation
  const loosePieces = setup.board.filter(Boolean).length;
  const v = validateSetup();
  $('setup-msg').textContent = loosePieces >= 32
    ? '32 pieces max — the engine can only handle so many'
    : v.ok ? 'Ready — pick who moves first and press Play' : v.reason;
  $('btn-play-custom').disabled = !v.ok;

  // buttons: game controls frozen while setting up
  $('btn-undo').disabled = true;
  $('btn-redo').disabled = true;
  $('btn-resign').disabled = true;
  $('btn-draw').disabled = true;
  $('btn-best').disabled = true;
  $('btn-custom').disabled = true;
  $('btn-engine').textContent = engineOn ? '⏸ Engine: ON' : '▶ Engine: OFF';
  $('sel-color').disabled = false;
  $('sel-color').value = playerColor;
}

function validateSetup() {
  const s = { board: setup.board, turn: setup.turn, castling: { K: 0, Q: 0, k: 0, q: 0 }, ep: -1, half: 0, full: 1 };
  const kings = { w: 0, b: 0 };
  for (let i = 0; i < 64; i++) {
    const p = setup.board[i];
    if (!p) continue;
    if (p.t === 'k') kings[p.c]++;
    if (p.t === 'p' && (rowOf(i) === 0 || rowOf(i) === 7))
      return { ok: false, reason: 'No pawns on rank 1 or 8' };
  }
  if (!kings.w || !kings.b) return { ok: false, reason: 'Each side needs exactly one king' };
  const other = setup.turn === 'w' ? 'b' : 'w';
  if (inCheck(s, other))
    return { ok: false, reason: `Illegal — the ${other === 'w' ? 'white' : 'black'} king is in check but it's not their turn` };
  return { ok: true };
}

// build the piece palette (Chess.com images + eraser)
(function buildPalette() {
  const el = $('palette');
  const mk = (sel, html, cls = '') => {
    const b = document.createElement('button');
    b.className = 'pal-btn ' + cls;
    b.dataset.sel = sel;
    b.innerHTML = html;
    b.onclick = () => { setup.sel = sel === 'erase' ? 'erase' : { c: sel[0], t: sel[1] }; renderSetup(); };
    el.appendChild(b);
  };
  mk('wk', `<img src="${pieceImg('w', 'k')}" alt="">`);
  mk('wq', `<img src="${pieceImg('w', 'q')}" alt="">`);
  mk('wr', `<img src="${pieceImg('w', 'r')}" alt="">`);
  mk('wb', `<img src="${pieceImg('w', 'b')}" alt="">`);
  mk('wn', `<img src="${pieceImg('w', 'n')}" alt="">`);
  mk('wp', `<img src="${pieceImg('w', 'p')}" alt="">`);
  mk('erase', '⌫', 'eraser');
  mk('bk', `<img src="${pieceImg('b', 'k')}" alt="">`);
  mk('bq', `<img src="${pieceImg('b', 'q')}" alt="">`);
  mk('br', `<img src="${pieceImg('b', 'r')}" alt="">`);
  mk('bb', `<img src="${pieceImg('b', 'b')}" alt="">`);
  mk('bn', `<img src="${pieceImg('b', 'n')}" alt="">`);
  mk('bp', `<img src="${pieceImg('b', 'p')}" alt="">`);
})();

$('btn-turn-w').onclick = () => { setup.turn = 'w'; renderSetup(); };
$('btn-turn-b').onclick = () => { setup.turn = 'b'; renderSetup(); };

function placeAt(b) {
  if (setup.sel === 'erase' || !setup.sel) {
    if (setup.sel === 'erase' || setup.board[b]) setup.board[b] = null;
  } else if (!setup.board[b] && setup.board.filter(Boolean).length >= 32) {
    // Stockfish crashes on >32 pieces — refuse to exceed the limit
  } else {
    if (setup.sel.t === 'k') {
      // one king per side: remove the old one
      for (let i = 0; i < 64; i++) {
        const p = setup.board[i];
        if (p && p.t === 'k' && p.c === setup.sel.c) setup.board[i] = null;
      }
    }
    setup.board[b] = { c: setup.sel.c, t: setup.sel.t };
  }
  renderSetup();
}

$('btn-custom').onclick = () => {
  if (setupMode || thinking) return;
  gameId++;               // cancel any in-flight engine reply
  thinking = false;
  hideCoach();
  savedGame = {
    state, history: [...history], sanHistory: [...sanHistory],
    posCounts: { ...posCounts }, lastMove, gameOver, resultText,
    selected, selMoves, hint, evalWhiteCp, evalMate, playerColor,
    redoStack: [...redoStack],
  };
  setupMode = true;
  setup = { board: Array(64).fill(null), turn: playerColor, sel: null };
  promoModal.classList.add('hidden');
  renderSetup();
};

$('btn-cancel-custom').onclick = () => {
  setupMode = false;
  setup = null;
  if (savedGame) {
    ({ state, history, sanHistory, posCounts, lastMove, gameOver, resultText,
       selected, selMoves, hint, evalWhiteCp, evalMate, playerColor, redoStack } = savedGame);
    savedGame = null;
    render();
  } else {
    newGame();
  }
};

$('btn-play-custom').onclick = () => {
  if (!setupMode || !validateSetup().ok) return;
  state = { board: setup.board, turn: setup.turn, castling: { K: 0, Q: 0, k: 0, q: 0 }, ep: -1, half: 0, full: 1 };
  history = [state];
  sanHistory = [];
  posCounts = {};
  redoStack = [];
  rebuildCounts();
  lastMove = null;
  gameOver = false;
  resultText = '';
  selected = -1; selMoves = [];
  hint = null;
  evalWhiteCp = 0; evalMate = null;
  setupMode = false;
  setup = null;
  savedGame = null;
  render();
  if (engineOn && state.turn !== playerColor) requestEngine();
};

function renderMoves() {
  movesEl.innerHTML = '';
  for (let i = 0; i < sanHistory.length; i += 2) {
    const num = document.createElement('span');
    num.className = 'num';
    num.textContent = (i / 2 + 1) + '.';
    movesEl.appendChild(num);
    const w = document.createElement('span');
    w.className = 'mv' + (i === sanHistory.length - 1 ? ' cur' : '');
    w.textContent = sanHistory[i];
    movesEl.appendChild(w);
    const b = document.createElement('span');
    b.className = 'mv' + (i + 1 === sanHistory.length - 1 ? ' cur' : '');
    b.textContent = sanHistory[i + 1] || '';
    movesEl.appendChild(b);
  }
  movesEl.scrollTop = movesEl.scrollHeight;
}

// ---------- position key (threefold repetition) ----------
function posKey(s) {
  return toFEN(s).split(' ').slice(0, 3).join(' ');
}
function rebuildCounts() {
  posCounts = {};
  for (const h of history) {
    const k = posKey(h);
    posCounts[k] = (posCounts[k] || 0) + 1;
  }
}

// ---------- game flow ----------
function applyMove(m) {
  const legal = legalMoves(state, state.turn);
  const san = toSAN(state, m, legal);
  const fenBefore = toFEN(state);
  const uci = sqName(m.from) + sqName(m.to) + (m.promotion || '');
  redoStack = []; // a fresh move truncates the redo future
  state = makeMove(state, m);
  history.push(state);
  sanHistory.push(san);
  lastMove = { from: m.from, to: m.to };
  selected = -1; selMoves = [];
  hint = null;
  const k = posKey(state);
  posCounts[k] = (posCounts[k] || 0) + 1;

  const st = gameStatus(state);
  if (posCounts[k] >= 3 && !st.over) endGame('1/2-1/2', 'Draw — threefold repetition');
  else if (st.over) {
    if (st.reason === 'checkmate') {
      const winner = st.result === '1-0' ? 'w' : 'b';
      const youWon = winner === playerColor;
      endGame(st.result, youWon ? 'Checkmate — You win! 🎉' : !engineOn
        ? 'Checkmate — ' + (winner === 'w' ? 'White' : 'Black') + ' wins'
        : 'Checkmate — Stockfish wins');
    } else {
      endGame(st.result, `Draw — ${st.reason}`);
    }
  }

  render();
  // engine first (board stays snappy), coach analysis runs after it resolves.
  // capture the after-FEN NOW — state changes when the engine moves.
  const fenAfter = toFEN(state);
  const enginePromise = (!gameOver && engineOn && state.turn !== playerColor)
    ? requestEngine() : Promise.resolve();
  if (!gameOver && m.color === playerColor)
    enginePromise.then(() => requestCoach(fenBefore, uci, fenAfter));
}

// ---------- coach ----------
async function requestCoach(fenBefore, uci, fenAfter) {
  const id = gameId;
  $('coach-box').classList.remove('hidden');
  $('coach-chip').textContent = 'Coach';
  $('coach-chip').className = 'idle';
  $('coach-text').textContent = 'Quarterbacking your move…';
  $('coach-detail').classList.add('hidden');
  $('coach-why').classList.add('hidden');
  try {
    const res = await fetch('/api/coach', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ fenBefore, fenAfter, played: uci, depth: 14 }),
    });
    const data = await res.json();
    if (id !== gameId || !res.ok || data.error) return;
    renderCoach(buildCoachNote({ fenBefore, playedUci: uci, fenAfter, top: data.top, played: data.played, after: data.after }));
  } catch {
    if (id === gameId) $('coach-box').classList.add('hidden');
  }
}

function renderCoach(note) {
  const chip = $('coach-chip');
  chip.textContent = note.verdict;
  chip.className = note.tone;
  $('coach-text').textContent = note.why;
  const bits = [];
  if (note.refute) bits.push(note.refute);
  if (note.best) bits.push(note.best);
  const detail = $('coach-detail');
  detail.textContent = bits.join('  ');
  detail.classList.add('hidden');
  $('coach-why').classList.toggle('hidden', bits.length === 0);
}

$('coach-why').onclick = () => {
  $('coach-detail').classList.toggle('hidden');
};

function hideCoach() {
  $('coach-box').classList.add('hidden');
}

function endGame(result, text) {
  gameOver = true;
  resultText = `${text}  (${result})`;
  render();
}

async function askEngine(fen, movetime) {
  const res = await fetch('/api/bestmove', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ fen, movetime }),
  });
  return res.json();
}

async function requestEngine() {
  thinking = true;
  render();
  const id = gameId;
  try {
    const data = await askEngine(toFEN(state), 700);
    if (id !== gameId) return; // new game / undo / toggle in the meantime
    if (!data.bestmove) { engineInfoEl.textContent = 'Engine error — try New game'; return; }
    evalWhiteCp = data.scoreCpWhite ?? 0;
    evalMate = data.mate ?? null;
    engineInfoEl.textContent = `Engine: ${data.depth ? 'depth ' + data.depth : 'ready'} · ${data.ms ?? '?'}ms`;
    const m = matchUci(state, data.bestmove);
    thinking = false;
    if (!m) { engineInfoEl.textContent = 'Engine returned an illegal move'; render(); return; }
    applyMove(m);
  } catch (e) {
    if (id !== gameId) return;
    engineInfoEl.textContent = 'Engine offline — is the server running?';
    thinking = false;
    render();
  }
}

// best-move hint (highlight from/to squares; engine need not be on)
$('btn-best').onclick = async () => {
  if (setupMode || gameOver || thinking) return;
  thinking = true;
  render();
  const id = gameId;
  try {
    // deterministic hints from the coach process: fixed depth + per-position
    // cache, so the same position always answers the same move
    const res = await fetch('/api/hint', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ fen: toFEN(state) }),
    });
    const data = await res.json();
    if (id !== gameId) { thinking = false; render(); return; }
    if (!res.ok || !data.bestmove) throw new Error(data.error || 'hint failed');
    const m = matchUci(state, data.bestmove);
    thinking = false;
    if (m) {
      const legal = legalMoves(state, state.turn);
      hint = { from: m.from, to: m.to, san: toSAN(state, m, legal) };
    }
    render();
  } catch {
    thinking = false;
    if (id === gameId) engineInfoEl.textContent = 'Engine offline — is the server running?';
    render();
  }
};

// engine toggle — off = move both sides yourself; on = resume its color
$('btn-engine').onclick = () => {
  if (setupMode) { engineOn = !engineOn; render(); return; } // applies from Play
  if (gameOver) return;
  gameId++;               // invalidate any in-flight engine reply
  thinking = false;
  engineOn = !engineOn;
  selected = -1; selMoves = [];
  hint = null;
  if (engineOn && state.turn !== playerColor) requestEngine();
  else render();
};

// ---------- interaction (tap = click-to-move, drag = pick & drop) ----------
function squareFromPoint(x, y) {
  const r = boardEl.getBoundingClientRect();
  const col = Math.floor((x - r.left) / (r.width / 8));
  const row = Math.floor((y - r.top) / (r.height / 8));
  if (row < 0 || row > 7 || col < 0 || col > 7) return -1;
  return dispToBoard(row * 8 + col);
}

function tryMove(fromIdx, toIdx) {
  if (fromIdx < 0 || toIdx < 0) return false;
  const candidates = legalMoves(state, state.turn)
    .filter((m) => m.from === fromIdx && m.to === toIdx);
  if (!candidates.length) return false;
  if (candidates.length > 1 && candidates[0].promotion) {
    selected = fromIdx; selMoves = legalMoves(state, state.turn).filter((m) => m.from === fromIdx);
    pendingPromo = { from: fromIdx, to: toIdx, moves: candidates };
    showPromo(candidates);
    render();
    return true;
  }
  applyMove(candidates[0]);
  return true;
}

function selectAt(b) {
  const piece = state.board[b];
  if (piece && piece.c === state.turn) {
    selected = b;
    selMoves = legalMoves(state, state.turn).filter((m) => m.from === b);
  } else {
    selected = -1; selMoves = [];
  }
  render();
}

let drag = null; // {from, startX, startY, active, ghost}

boardEl.addEventListener('pointerdown', (e) => {
  if (setupMode) {
    if (e.button !== undefined && e.button !== 0) return;
    const b = squareFromPoint(e.clientX, e.clientY);
    if (b >= 0) placeAt(b); // click-to-place in custom setup
    return;
  }
  if (gameOver || thinking || pendingPromo) return;
  if (engineOn && state.turn !== playerColor) return; // engine's turn
  if (e.button !== undefined && e.button !== 0) return; // left button / touch only
  const b = squareFromPoint(e.clientX, e.clientY);
  if (b < 0) return;
  const piece = state.board[b];
  // pressed on own piece → select (dots appear) and arm a potential drag
  if (piece && piece.c === state.turn) {
    drag = { from: b, startX: e.clientX, startY: e.clientY, active: false, ghost: null, wasSelected: b === selected };
    selectAt(b);
  }
});

boardEl.addEventListener('dragstart', (e) => e.preventDefault()); // no native <img> drag

window.addEventListener('pointermove', (e) => {
  if (!drag) return;
  if (!drag.active) {
    if (Math.hypot(e.clientX - drag.startX, e.clientY - drag.startY) < 5) return;
    // begin drag: clone the piece image as a floating ghost
    const piece = state.board[drag.from];
    if (!piece) { drag = null; return; }
    const r = boardEl.getBoundingClientRect();
    const sqSize = r.width / 8;
    const ghost = document.createElement('img');
    ghost.src = pieceImg(piece.c, piece.t);
    ghost.className = 'drag-ghost';
    ghost.style.width = ghost.style.height = sqSize + 'px';
    document.body.appendChild(ghost);
    drag.ghost = ghost;
    drag.active = true;
    drag.sqSize = sqSize;
    document.body.classList.add('dragging');
  }
  const g = drag.ghost;
  g.style.left = e.clientX - drag.sqSize / 2 + 'px';
  g.style.top = e.clientY - drag.sqSize / 2 + 'px';
  // highlight the hovered square
  const b = squareFromPoint(e.clientX, e.clientY);
  if (b !== drag.hover) {
    if (drag.hover >= 0) squares[boardToDisp(drag.hover)].classList.remove('drop-hover');
    drag.hover = b;
    if (b >= 0) squares[boardToDisp(b)].classList.add('drop-hover');
  }
}, { passive: true });

window.addEventListener('pointerup', (e) => {
  const b = squareFromPoint(e.clientX, e.clientY);
  if (!drag) {
    // tap on a target square without pressing a piece first (second half of click-to-move)
    if (setupMode || gameOver || thinking) return;
    if (b >= 0 && selected >= 0 && b !== selected && tryMove(selected, b)) return;
    return;
  }
  const { from, active, wasSelected } = drag;
  if (drag.hover >= 0) squares[boardToDisp(drag.hover)].classList.remove('drop-hover');
  if (drag.ghost) drag.ghost.remove();
  document.body.classList.remove('dragging');
  drag = null;
  if (gameOver || thinking) return;
  if (active) {
    // dropped: move if legal, otherwise leave selection + dots in place
    if (!tryMove(from, b) && b >= 0 && b !== from) selectAt(b);
  } else if (b >= 0) {
    if (wasSelected && b === from) {
      // tapped the piece that was showing dots → dismiss dots + hint
      selected = -1; selMoves = []; hint = null; render();
    } else if (selected >= 0 && b !== selected && tryMove(selected, b)) {
      return;
    } else if (b !== selected) {
      selectAt(b);
    }
  }
}, { passive: true });

// clicking anywhere outside the board dismisses dots + best-move hint
document.addEventListener('pointerdown', (e) => {
  if (e.target.closest && e.target.closest('#board')) return;
  if (selected >= 0 || hint) {
    selected = -1; selMoves = []; hint = null;
    render();
  }
});

function showPromo(moves) {
  promoOpts.innerHTML = '';
  const seen = new Set();
  for (const m of moves) {
    if (!m.promotion || seen.has(m.promotion)) continue;
    seen.add(m.promotion);
    const btn = document.createElement('button');
    btn.innerHTML = `<img class="promo-img" src="${pieceImg(state.turn, m.promotion)}" alt="">`;
    btn.onclick = () => {
      promoModal.classList.add('hidden');
      const chosen = pendingPromo.moves.find((x) => x.promotion === m.promotion);
      pendingPromo = null;
      if (chosen) applyMove(chosen);
    };
    promoOpts.appendChild(btn);
  }
  promoModal.classList.remove('hidden');
}
promoModal.addEventListener('click', (e) => {
  if (e.target === promoModal) { promoModal.classList.add('hidden'); pendingPromo = null; }
});

// keyboard: Esc cancels promotion / selection / hint
addEventListener('keydown', (e) => {
  if (e.key === 'Escape') {
    promoModal.classList.add('hidden');
    pendingPromo = null;
    selected = -1; selMoves = []; hint = null;
    render();
  }
});

// ---------- buttons ----------
function newGame() {
  gameId++;
  setupMode = false;
  setup = null;
  savedGame = null;
  redoStack = [];
  hideCoach();
  state = initialState();
  history = [state];
  sanHistory = [];
  posCounts = {};
  rebuildCounts();
  playerColor = $('sel-color').value;
  orientation = playerColor;
  selected = -1; selMoves = [];
  lastMove = null;
  hint = null;
  gameOver = false;
  resultText = '';
  thinking = false;
  pendingPromo = null;
  evalWhiteCp = 0; evalMate = null;
  promoModal.classList.add('hidden');
  render();
  if (engineOn && state.turn !== playerColor) requestEngine();
}
$('btn-new').onclick = newGame;
$('sel-color').onchange = () => {
  playerColor = $('sel-color').value;
  if (setupMode) { renderSetup(); return; } // just switches color while setting up
  newGame();
};
$('btn-flip').onclick = () => { orientation = orientation === 'w' ? 'b' : 'w'; render(); };
function popUndo() {
  // move the newest half-move onto the redo stack (state + its SAN)
  const prevState = history.pop();
  const san = sanHistory.pop();
  redoStack.push({ state: prevState, san });
  state = history[history.length - 1];
}

$('btn-undo').onclick = () => {
  if (setupMode || thinking || sanHistory.length === 0) return;
  gameId++;
  if (engineOn) {
    // pop until it's the player's turn again (undo engine + player move)
    if (history.length > 1) {
      popUndo();
      if (state.turn !== playerColor && history.length > 1) popUndo();
    } else { state = initialState(); history = [state]; sanHistory = []; }
  } else {
    // manual mode: take back a single half-move
    popUndo();
  }
  gameOver = false; resultText = '';
  lastMove = null;
  hint = null;
  hideCoach();
  selected = -1; selMoves = [];
  rebuildCounts();
  render();
};

$('btn-redo').onclick = () => {
  if (setupMode || thinking || redoStack.length === 0) return;
  gameId++;
  const entry = redoStack.pop();
  history.push(entry.state);
  sanHistory.push(entry.san);
  state = entry.state;
  gameOver = false; resultText = '';
  lastMove = null;
  hint = null;
  hideCoach();
  selected = -1; selMoves = [];
  rebuildCounts();
  render();
  if (engineOn && state.turn !== playerColor) requestEngine();
};
$('btn-resign').onclick = () => {
  if (setupMode || gameOver || thinking) return;
  endGame(playerColor === 'w' ? '0-1' : '1-0', 'You resigned — Stockfish wins');
};
$('btn-draw').onclick = () => {
  if (setupMode || gameOver || thinking) return;
  const playerEval = playerColor === 'w' ? evalWhiteCp : -evalWhiteCp;
  if (playerEval >= -50) endGame('1/2-1/2', 'Draw agreed');
  else {
    statusEl.textContent = 'Draw declined — Stockfish is better';
    statusEl.className = 'idle';
    setTimeout(render, 1500);
  }
};

// ---------- settings ----------
const settingsModal = $('settings-modal');
$('btn-settings').onclick = () => { settingsModal.classList.remove('hidden'); };
$('btn-close-settings').onclick = () => { settingsModal.classList.add('hidden'); };
settingsModal.addEventListener('click', (e) => {
  if (e.target === settingsModal) settingsModal.classList.add('hidden');
});

function setEloUI(elo) {
  clientElo = elo;
  $('elo-slider').value = elo;
  $('elo-val').textContent = elo >= 3190 ? '3190 (max)' : String(elo);
  render(); // badge refresh — harmless when setup covered by modal
}
async function applyElo(elo) {
  setEloUI(elo);
  try {
    const d = await fetch('/api/elo', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ elo }),
    }).then((r) => r.json());
    if (d.elo) setEloUI(d.elo);
  } catch { /* engine not reachable; the dial still shows locally */ }
}
$('elo-slider').oninput = (e) => applyElo(Number(e.target.value));
document.querySelectorAll('.set-presets button').forEach((b) => {
  b.onclick = () => applyElo(Number(b.dataset.elo));
});

// engine info (+ sync the ELO dial with the server)
fetch('/api/status')
  .then((r) => r.json())
  .then((d) => {
    engineInfoEl.textContent = `Engine: ${d.engine} · max ELO 3190`;
    setEloUI(d.elo ?? 3190);
  })
  .catch(() => { engineInfoEl.textContent = 'Engine: offline'; });

rebuildCounts();
render();
