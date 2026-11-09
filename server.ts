// server.ts — fast Bun server with two persistent Stockfish processes:
// the opponent (ELO-limited gameplay) and the coach (always max strength,
// analysis + best-move hints). Keeping them separate means gameplay latency
// never waits behind analysis, and hints never fight for the game process.
import { spawn } from "node:child_process";
import os from "node:os";
import path from "node:path";
import { fromFEN, inCheck, findKing, rowOf, colOf } from "./public/chess.js";

const PORT = Number(process.env.PORT || 3000);
const STOCKFISH =
  process.env.STOCKFISH_PATH ||
  path.resolve(import.meta.dir, "stockfish/stockfish-linux-x86-64-universal");
const PUBLIC_DIR = path.resolve(import.meta.dir, "public");

/** Lightweight FEN sanity check — FENs that crash Stockfish must never reach it. */
function fenOk(fen: string): boolean {
  const parts = fen.trim().split(/\s+/);
  if (parts.length < 2) return false;
  const rows = parts[0].split("/");
  if (rows.length !== 8) return false;
  let pieces = 0, wk = 0, bk = 0;
  for (const row of rows) {
    let files = 0;
    for (const ch of row) {
      if (ch >= "1" && ch <= "8") { files += Number(ch); continue; }
      if (!"pnbrqkPNBRQK".includes(ch)) return false;
      files++; pieces++;
      if (ch === "K") wk++;
      if (ch === "k") bk++;
    }
    if (files !== 8) return false;
  }
  return pieces <= 32 && wk === 1 && bk === 1 &&
    (parts[1] === "w" || parts[1] === "b");
}

/** Reject positions Stockfish / our rules would treat as illegal:
 *  pawns on rank 1/8, adjacent kings, side-not-to-move in check. */
function fenLegal(fen: string): boolean {
  try {
    const rows = fen.trim().split(/\s+/)[0].split("/");
    // pawns on rank 8 (first row) or rank 1 (last row)
    if (/[pP]/.test(rows[0]) || /[pP]/.test(rows[7])) return false;
    const s = fromFEN(fen);
    const wk = findKing(s, "w");
    const bk = findKing(s, "b");
    if (wk < 0 || bk < 0) return false;
    if (Math.max(Math.abs(rowOf(wk) - rowOf(bk)), Math.abs(colOf(wk) - colOf(bk))) <= 1) return false; // adjacent
    const other = s.turn === "w" ? "b" : "w";
    if (inCheck(s, other)) return false; // the side that just moved can't leave opponent in check / pass turn in check
    return true;
  } catch { return false; }
}
function fenOkLegal(fen: string): boolean { return fenOk(fen) && fenLegal(fen); }

const MIME: Record<string, string> = {
  ".html": "text/html",
  ".js": "text/javascript",
  ".css": "text/css",
  ".json": "application/json",
  ".wasm": "application/wasm",
  ".png": "image/png",
  ".svg": "image/svg+xml",
  ".ico": "image/x-icon",
};

// ---------------------------------------------------------------------------
// Persistent Stockfish (UCI) client
// ---------------------------------------------------------------------------
// All requests are serialized through a queue so concurrent clients never
// interleave commands on the single engine process.

type Info = { scoreCp: number | null; mate: number | null; depth: number; pv: string };

class Stockfish {
  private proc: ReturnType<typeof spawn> | null = null;
  private buffer = "";
  private queue: Promise<void> = Promise.resolve();
  private lineWaiters: Array<(line: string) => void> = [];
  private pendingRejects = new Set<(e: Error) => void>();
  name = "Stockfish (starting...)";
  ready = false;
  oppElo = 3190; // opponent strength dial; the coach always analyzes at max

  private label: string;
  private threads: number;

  constructor(label = "engine", threads?: number) {
    this.label = label;
    this.threads = threads ?? Math.max(1, os.cpus().length);
    this.start();
  }

  /** Set the opponent playground strength (1320–3190); 3190 = no limiting. */
  applyElo(elo: number) {
    elo = Math.min(3190, Math.max(1320, Math.round(elo)));
    this.oppElo = elo;
    if (this.proc && this.ready) {
      this.send(`setoption name UCI_LimitStrength value ${elo >= 3190 ? "false" : "true"}`);
      this.send(`setoption name UCI_Elo value ${elo}`);
    }
    return elo;
  }

  /** Re-apply the opponent (limited) strength right before one of its moves. */
  private sendOpponentOptions() {
    this.send(`setoption name UCI_LimitStrength value ${this.oppElo >= 3190 ? "false" : "true"}`);
    this.send(`setoption name UCI_Elo value ${this.oppElo}`);
  }

  /** The coach always analyzes at maximum strength, whatever the opponent dial is. */
  private sendReviewerOptions() {
    this.send("setoption name UCI_LimitStrength value false");
  }

  /** Fail every pending waiter (engine died) so callers never hang forever. */
  private failAll(why: string) {
    const rej = [...this.pendingRejects];
    this.pendingRejects.clear();
    for (const r of rej) r(new Error(why));
  }

  start() {
    this.ready = false;
    this.proc = spawn(STOCKFISH, [], { stdio: ["pipe", "pipe", "pipe"] });
    this.proc.stdout.setEncoding("utf8");
    this.proc.stderr.on("data", (d: Buffer) => {
      if (process.env.DEBUG) process.stderr.write(`[sf stderr] ${d}`);
    });
    this.proc.on("exit", (code) => {
      console.error(`[stockfish:${this.label}] exited (code ${code}), restarting in 1.5s`);
      this.ready = false;
      this.failAll("engine died (possibly an invalid position)");
      setTimeout(() => this.start(), 1500);
    });
    this.proc.stdout.on("data", (chunk: string) => {
      this.buffer += chunk;
      let nl: number;
      while ((nl = this.buffer.indexOf("\n")) >= 0) {
        const line = this.buffer.slice(0, nl).trim();
        this.buffer = this.buffer.slice(nl + 1);
        if (!line) continue;
        if (line.startsWith("id name")) this.name = line.slice(7).trim();
        // broadcast to all waiting line readers
        const waiters = this.lineWaiters;
        this.lineWaiters = [];
        for (const w of waiters) w(line);
      }
    });
    this.init();
  }

  private send(cmd: string) {
    this.proc?.stdin.write(cmd + "\n");
  }

  private readUntil(pred: (line: string) => boolean, info?: Info, onInfo?: (line: string) => void): Promise<string> {
    return new Promise((resolve, reject) => {
      this.pendingRejects.add(reject);
      const onLine = (line: string) => {
        onInfo?.(line);
        if (line.startsWith("info depth")) {
          const m = line.match(/score (cp|mate) (-?\d+)/);
          if (m && info) {
            if (m[1] === "cp") { info.scoreCp = Number(m[2]); info.mate = null; }
            else { info.mate = Number(m[2]); }
          }
          const dm = line.match(/depth (\d+)/);
          if (dm && info) info.depth = Number(dm[1]);
          const pvIdx = line.indexOf(" pv ");
          if (pvIdx >= 0 && info) info.pv = line.slice(pvIdx + 4).trim();
        }
        if (pred(line)) { this.pendingRejects.delete(reject); resolve(line); }
        else this.lineWaiters.push(onLine);
      };
      this.lineWaiters.push(onLine);
    });
  }

  /** Run one queued engine task with a hard timeout so a dead engine can't wedge the queue. */
  private run<T>(task: () => Promise<T>, timeoutMs = 45_000): Promise<T> {
    const guarded = () =>
      Promise.race([
        task(),
        new Promise<never>((_, reject) =>
          setTimeout(() => reject(new Error("engine timeout")), timeoutMs)),
      ]);
    const run = this.queue.then(guarded, guarded);
    this.queue = run.then(() => {}, () => {});
    return run;
  }

  private async init() {
    try {
      const threads = this.threads;
      const hash = 256; // MB
      this.send("uci");
      await this.readUntil((l) => l === "uciok");
      this.send(`setoption name Threads value ${threads}`);
      this.send(`setoption name Hash value ${hash}`);
      this.send("setoption name Ponder value false");
      this.send("setoption name MultiPV value 1");
      // full skill; the opponent Elo dial limits strength when < 3190
      this.send("setoption name Skill Level value 20");
      this.sendOpponentOptions();
      this.send("isready");
      await this.readUntil((l) => l === "readyok");
      this.ready = true;
      console.log(`[stockfish:${this.label}] ready (${this.name}, threads=${threads}, hash=${hash}MB)`);
    } catch (e) {
      console.error(`[stockfish:${this.label}] init error:`, e);
    }
  }

  /** MultiPV analysis: top-N lines from `fen`, deepest info per line (white perspective).
   *  With `onlyMove`, searches just that UCI move (its true eval, for moves outside top-N). */
  analyze(fen: string, depth = 16, multipv = 5, onlyMove?: string): Promise<Array<{
    move: string; ponder: string | null; scoreCpWhite: number | null;
    mate: number | null; depth: number; pv: string;
  }>> {
    const task = async (): Promise<Array<{
      move: string; ponder: string | null; scoreCpWhite: number | null;
      mate: number | null; depth: number; pv: string;
    }>> => {
      const lines = new Map<number, { scoreCp: number | null; mate: number | null; depth: number; pv: string }>();
      const collect = (line: string) => {
        if (!line.startsWith("info depth")) return;
        const idx = Number(/multipv (\d+)/.exec(line)?.[1] || 1);
        const prev = lines.get(idx) ?? { scoreCp: null, mate: null, depth: 0, pv: "" };
        const m = /score (cp|mate) (-?\d+)/.exec(line);
        if (m) {
          if (m[1] === "cp") { prev.scoreCp = Number(m[2]); prev.mate = null; }
          else { prev.mate = Number(m[2]); }
        }
        const dm = /depth (\d+)/.exec(line);
        if (dm) prev.depth = Number(dm[1]);
        const pvIdx = line.indexOf(" pv ");
        if (pvIdx >= 0) prev.pv = line.slice(pvIdx + 4).trim();
        lines.set(idx, prev);
      };
      this.send(`setoption name MultiPV value ${multipv}`);
      this.sendReviewerOptions(); // analysis always at maximum strength
      this.send(`position fen ${fen}`);
      this.send(`go depth ${depth}${onlyMove ? ` searchmoves ${onlyMove}` : ""}`);
      const bestLine = await this.readUntil((l) => l.startsWith("bestmove"), undefined, collect);
      const parts = bestLine.split(/\s+/);
      const bestmove = parts[1] || "";
      const ponder = parts[3] || null;
      const sideToMoveWhite = fen.split(/\s+/)[1] === "w";
      const out: Array<{ move: string; ponder: string | null; scoreCpWhite: number | null; mate: number | null; depth: number; pv: string }> = [];
      for (let i = 1; i <= multipv; i++) {
        const info = lines.get(i);
        if (!info || !info.pv) continue;
        const move = i === 1 ? bestmove : info.pv.split(/\s+/)[0];
        let scoreCpWhite = info.scoreCp;
        let mate = info.mate;
        if (scoreCpWhite !== null && !sideToMoveWhite) scoreCpWhite = -scoreCpWhite;
        if (mate !== null && !sideToMoveWhite) mate = -mate;
        out.push({ move, ponder: i === 1 ? ponder : null, scoreCpWhite, mate, depth: info.depth, pv: info.pv });
      }
      return out;
    };
    return this.run(task);
  }

  /** Returns bestmove + eval (white perspective). */
  bestMove(fen: string, movetime = 700): Promise<{
    bestmove: string; ponder: string | null; scoreCpWhite: number | null;
    mate: number | null; depth: number; pv: string;
  }> {
    const task = async (): Promise<{
      bestmove: string; ponder: string | null; scoreCpWhite: number | null;
      mate: number | null; depth: number; pv: string;
    }> => {
      const info: Info = { scoreCp: null, mate: null, depth: 0, pv: "" };
      this.send("setoption name MultiPV value 1");
      this.sendOpponentOptions(); // the opponent plays at the dialed ELO
      this.send(`position fen ${fen}`);
      this.send(`go movetime ${movetime}`);
      const line = await this.readUntil((l) => l.startsWith("bestmove"), info);
      const parts = line.split(/\s+/);
      const bestmove = parts[1] || "";
      const ponder = parts[3] || null;
      // info.score is relative to side-to-move; convert to White perspective.
      const sideToMoveWhite = fen.split(/\s+/)[1] === "w";
      let scoreCpWhite = info.scoreCp;
      let mate = info.mate;
      if (scoreCpWhite !== null && !sideToMoveWhite) scoreCpWhite = -scoreCpWhite;
      if (mate !== null && !sideToMoveWhite) mate = -mate;
      return { bestmove, ponder, scoreCpWhite, mate, depth: info.depth, pv: info.pv };
    };
    return this.run(task, 10_000);
  }
}

// Two processes sharing the machine: gameplay latency can never wait on analysis.
const totalCores = Math.max(2, os.cpus().length);
const gameThreads = Math.max(2, Math.ceil(totalCores / 2));
const coachThreads = Math.max(2, totalCores - gameThreads);
const engine = new Stockfish("opponent", gameThreads);      // ELO-limited gameplay
const coachEngine = new Stockfish("coach", coachThreads);   // permanent max-strength analysis

// deterministic best-move hints: same position always answers the same move
const hintCache = new Map<string, { bestmove: string; ponder: string | null; depth: number }>();

// ---------------------------------------------------------------------------
// HTTP server (Bun.serve — fast, zero-dependency)
// ---------------------------------------------------------------------------

async function serveStatic(pathname: string): Promise<Response | null> {
  const rel = pathname === "/" ? "index.html" : pathname.slice(1);
  // Prevent directory traversal.
  if (rel.includes("..")) return new Response("Forbidden", { status: 403 });
  const file = Bun.file(path.join(PUBLIC_DIR, rel));
  if (await file.exists()) {
    const ext = path.extname(rel);
    return new Response(file, {
      headers: { "content-type": MIME[ext] || "application/octet-stream", "cache-control": "no-cache" },
    });
  }
  return null;
}

Bun.serve({
  port: PORT,
  async fetch(req) {
    const url = new URL(req.url);

    if (req.method === "GET" && url.pathname === "/api/status") {
      return Response.json({ ok: true, engine: engine.name, ready: engine.ready, elo: engine.oppElo });
    }

    if (req.method === "POST" && url.pathname === "/api/elo") {
      try {
        const body = (await req.json()) as { elo?: number };
        const elo = engine.applyElo(Number(body.elo) || 3190);
        return Response.json({ ok: true, elo });
      } catch {
        return Response.json({ error: "invalid elo" }, { status: 400 });
      }
    }

    if (req.method === "POST" && url.pathname === "/api/coach") {
      try {
        const body = (await req.json()) as { fenBefore?: string; fenAfter?: string; played?: string; depth?: number };
        const fenBefore = String(body.fenBefore || "").trim();
        const fenAfter = String(body.fenAfter || "").trim();
        const played = String(body.played || "").trim();
        if (!fenBefore || !fenAfter)
          return Response.json({ error: "fenBefore and fenAfter required" }, { status: 400 });
        if (!coachEngine.ready)
          return Response.json({ error: "engine warming up" }, { status: 503 });
        if (!fenOkLegal(fenBefore) || !fenOkLegal(fenAfter))
          return Response.json({ error: "invalid FEN" }, { status: 400 });
        const depth = Math.min(20, Math.max(10, Number(body.depth) || 16));
        const t0 = performance.now();
        // search BEFORE the move for the top-5 (your move's rank), and AFTER
        // for the opponent's best continuation (the refutation / the proof).
        const top = await coachEngine.analyze(fenBefore, depth, 5);
        // if the played move falls outside the top-5, score it like-for-like
        // with a dedicated search on that exact move
        let playedLine = top.find((l) => l.move === played) ?? null;
        if (!playedLine && played) {
          const extra = await coachEngine.analyze(fenBefore, depth, 1, played);
          playedLine = extra[0] ?? null;
        }
        const after = await coachEngine.analyze(fenAfter, depth, 2);
        return Response.json({ top, played: playedLine, after: after[0] ?? null, ms: Math.round(performance.now() - t0) });
      } catch (e) {
        console.error("[api] coach error:", e);
        return Response.json({ error: "engine error" }, { status: 500 });
      }
    }

    if (req.method === "POST" && url.pathname === "/api/hint") {
      try {
        const body = (await req.json()) as { fen?: string };
        const fen = body.fen ? String(body.fen).trim() : "";
        if (!fenOkLegal(fen))
          return Response.json({ error: "fen required or invalid" }, { status: 400 });
        if (!coachEngine.ready)
          return Response.json({ error: "engine warming up" }, { status: 503 });
        // fixed-depth search (same work every call) + per-position cache =>
        // the same board always yields the same hint, instantly on repeats
        const cached = hintCache.get(fen);
        if (cached) return Response.json({ ...cached, cached: true });
        if (hintCache.size > 500) hintCache.clear();
        const t0 = performance.now();
        const lines = await coachEngine.analyze(fen, 18, 1);
        const line = lines[0];
        if (!line) return Response.json({ error: "analysis failed" }, { status: 503 });
        const ans = { bestmove: line.move, ponder: line.ponder, depth: line.depth };
        hintCache.set(fen, ans);
        return Response.json({ ...ans, ms: Math.round(performance.now() - t0) });
      } catch (e) {
        console.error("[api] hint error:", e);
        return Response.json({ error: "engine error" }, { status: 500 });
      }
    }

    if (req.method === "POST" && url.pathname === "/api/bestmove") {
      try {
        const body = (await req.json()) as { fen?: string; movetime?: number };
        const fen = body.fen ? String(body.fen).trim() : "";
        if (!fenOkLegal(fen))
          return Response.json({ error: "fen required or invalid" }, { status: 400 });
        if (!engine.ready)
          return Response.json({ error: "engine warming up" }, { status: 503 });
        const movetime = Math.min(5000, Math.max(50, Number(body.movetime) || 700));
        const t0 = performance.now();
        const res = await engine.bestMove(fen, movetime);
        return Response.json({ ...res, ms: Math.round(performance.now() - t0 + movetime) });
      } catch (e) {
        console.error("[api] bestmove error:", e);
        return Response.json({ error: "engine error" }, { status: 500 });
      }
    }

    if (req.method === "GET") {
      const res = await serveStatic(url.pathname);
      if (res) return res;
      return new Response("Not found", { status: 404 });
    }
    return new Response("Method not allowed", { status: 405 });
  },
});

console.log(`♟ Crouton Chess on http://localhost:${PORT} (Stockfish max ELO 3190)`);
