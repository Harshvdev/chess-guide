# Crouton Chess

A simple, minimal, one-page chess app. Chess.com-style theme, Stockfish opponent at maximum ELO.

## Run

```bash
bun run server.ts        # or: bun start
# then open http://localhost:3000
```

Requires [Bun](https://bun.sh) and the Stockfish engine (bundled in
`stockfish/stockfish-linux-x86-64-universal`). Override the engine path with
`STOCKFISH_PATH=/path/to/stockfish` or the port with `PORT=3000`.

## How it works

- **Backend** — `server.ts` is a zero-dependency Bun server. Stockfish is spawned
  **once** and kept alive for every move (no per-request process fork). It runs
  with all CPU cores, 256 MB hash, Skill Level 20, `UCI_LimitStrength=false`,
  `UCI_Elo=3190` (true max strength), 700 ms per move. Requests are serialized
  through a promise queue so concurrent clients never interleave UCI commands.
- **Frontend** — vanilla HTML/CSS/JS, no build step, no dependencies.
  `public/chess.js` is a small hand-written chess rules engine (legal move
  generation, castling, en passant, promotion, check/checkmate/stalemate,
  50-move + insufficient material + threefold repetition, FEN, SAN — verified
  against known perft values). `public/app.js` renders the board and talks to
  `POST /api/bestmove {fen, movetime}`. Pieces are Chess.com's "neo" set
  (`public/pieces/*.png`).
- **Layout** — single page, zero scroll (`overflow: hidden`, `100dvh`).
  Desktop: side panel left, board right. Mobile: board on top, panel below.
  Board sized via container query units so it always fits the viewport.
- **Deliberately kept out** — clocks, captured-piece strip, PV line, sounds.

## Features

Play White or Black, click-to-move **or drag-and-drop** (mouse + touch) with
Chess.com-style legal-move dots (semitransparent discs) and capture rings,
eval bar, move list (SAN), New game / Flip / Undo, Resign, Draw offers,
promotion picker.

- **💡 Best move** — asks Stockfish for the top move and tints its from/to
  squares gold (works with the engine on or off).
- **⏸ Engine toggle** — switch Stockfish off mid-game and play both sides
  manually; switch it back on anytime and it immediately resumes its color
  from the current position. Undo respects the mode (one half-move in manual,
  a full round vs the engine).
- **✦ Custom Match** — empty board + piece palette: place any pieces, pick who
  moves first, then **▶ Play**. Validates (one king per side, no pawns on
  rank 1/8, side not to move can't be in check). The resulting position plays
  with all the usual options (engine toggle, best move, eval, drag & drop…).
  **✕ Cancel** restores the game you came from.
- **Coach** — after each of your moves, Stockfish analyzes the move two ways
  (MultiPV top-5 before it + the opponent's best continuation after it) and
  the app explains *why*: the concrete refutation line (material/mate swings
  read straight out of the PV), hanging-attack detection, and the best
  alternative with its threat. Verdict chip + expandable "Why?" detail.
  No LLM, no API key — everything runs on the local engine.
- **Settings (⚙)** — dial the opponent's strength (1320–3190 ELO, presets or
  slider) via `UCI_LimitStrength`/`UCI_Elo`. The coach deliberately analyzes
  at maximum strength always — reviewer trains harder than the opponent.
- **Redo (↪)** — restores moves you've undone (engine re-answers after a
  redone player move, like a normal move).

## API

- `GET /` — the app
- `GET /api/status` — `{ ok, engine, ready, elo }`
- `POST /api/bestmove` — `{ fen, movetime? }` →
  `{ bestmove, ponder, scoreCpWhite, mate, depth, pv, ms }`
