// MC Status playtime tracker.
// A Cloudflare Worker that checks each Minecraft server once a minute (cron), records who plays
// and for how long in a SQLite Durable Object, and lets the Android app download those sessions.
//
// Endpoints (all /api/ calls need the header "Authorization: Bearer <TOKEN>"):
//   GET  /                  -> plain "running" text, no data
//   PUT  /api/servers       -> body {"servers":["host:port", ...]}: which servers to watch (max 6)
//   GET  /api/sessions      -> sessions changed since ?cursor=..., plus every session still open
//   POST /api/chat          -> from the Minecraft client mod: {"server","player","lines":[{"t","from","text"}]}
//                              (empty lines = "game still running" heartbeat)
//                              plus "done":[{"id","ok","note"}] for app messages it handled.
//                              Answers with "outbox": app messages waiting to be sent in game.
//   GET  /api/chat          -> chat lines with id > ?after=..., when the game last checked in, recent app messages
//                              (?fast=1: the Chat screen is open and active, so the mod checks in every second)
//   POST /api/chat/send     -> from the app: {"text","server"}: a chat line or /command to send as the player
//   GET  /api/usage         -> Durable Object requests counted today and yesterday (UTC days), for the app's monitor
import { connect } from "cloudflare:sockets";
import { DurableObject } from "cloudflare:workers";

const MAX_SERVERS = 6;              // free plan allows 6 connections open at once per run
const PING_TIMEOUT_MS = 6000;
const OFFLINE_GAP_MS = 5 * 60_000;  // no good check this long (e.g. tracker paused): everyone counts as gone
const OFFLINE_AFTER_FAILS = 2;      // pings failed this many times in a row: server is off, everyone left
const PARTIAL_GAP_MS = 10 * 60_000; // partial player list: unseen this long counts as left
const KEEP_MS = 400 * 86_400_000;   // keep a bit over a year of sessions
const PAGE = 2000;
const CHAT_KEEP = 500;              // keep the newest chat lines only
const OUT_MAX_TEXT = 256;           // Minecraft's own chat limit
const OUT_EXPIRE_MS = 60_000;       // an app message not sent within a minute is dropped
const OUT_MAX_PENDING = 5;          // stop the app from piling up messages
const OUT_KEEP = 50;
const WATCH_MS = 15_000;            // app polled within this long: the Chat screen is open, the mod goes fast
const TOUCH_MS = 5_000;
const DAILY_LIMIT = 100_000;        // free plan: Durable Object (and Worker) requests per day, resets 00:00 UTC
const USAGE_FLUSH = 25;             // save the request count every 25 requests (or each minute) to save row writes             // refresh "last seen" times at most this often (saves row writes)
const CHAT_MAX_BATCH = 50;          // lines per POST from the mod
const CHAT_MAX_TEXT = 1024;         // characters per line

// ---------- address helpers (same rules as the app's parseAddress) ----------

export function normalizeAddress(raw) {
  let t = String(raw || "").trim();
  if (t.startsWith("minecraft://")) t = t.slice("minecraft://".length);
  let host = t, port = 25565;
  const i = t.lastIndexOf(":");
  if (i > 0 && i < t.length - 1 && /^\d+$/.test(t.slice(i + 1))) {
    host = t.slice(0, i);
    port = Number(t.slice(i + 1));
  }
  host = host.toLowerCase();
  if (!/^[a-z0-9.-]{1,253}$/.test(host) || port < 1 || port > 65535 || port === 25) return null;
  return `${host}:${port}`;
}

function splitAddress(a) {
  const i = a.lastIndexOf(":");
  return [a.slice(0, i), Number(a.slice(i + 1))];
}

// ---------- Minecraft Server List Ping over TCP ----------

function varint(n) {
  const out = [];
  n >>>= 0;
  for (;;) {
    if ((n & ~0x7f) === 0) { out.push(n); return out; }
    out.push((n & 0x7f) | 0x80);
    n >>>= 7;
  }
}

/** Reads a VarInt at pos. Returns [value, nextPos], or null if more bytes are needed. */
function readVarint(buf, pos) {
  let n = 0, shift = 0;
  for (let p = pos; p < buf.length; p++) {
    const b = buf[p];
    n |= (b & 0x7f) << shift;
    if ((b & 0x80) === 0) return [n >>> 0, p + 1];
    shift += 7;
    if (shift > 35) throw new Error("bad VarInt");
  }
  return null;
}

const frame = (body) => [...varint(body.length), ...body];

/** Names in the status sample that look like real players (servers often put text or ads there). */
export function realNames(sample) {
  if (!Array.isArray(sample)) return [];
  const out = new Set();
  for (const p of sample) {
    const name = p && typeof p.name === "string" ? p.name : "";
    const id = p && typeof p.id === "string" ? p.id : "";
    if (!name || name.length > 32 || /[\s§]/.test(name)) continue;
    if (/^0{8}-0{4}-0{4}-0{4}-0{12}$/.test(id)) continue; // fake entry
    if (name.toLowerCase() === "anonymous player") continue; // hidden by the player's settings
    out.add(name);
  }
  return [...out];
}

/** Parses one status response. Returns {online, max, names, sampleShown} or null if incomplete. */
export function parseStatus(buf) {
  const a = readVarint(buf, 0); if (!a) return null;
  const [len, p1] = a;
  if (buf.length < p1 + len) return null;
  const b = readVarint(buf, p1); if (!b) return null;
  const c = readVarint(buf, b[1]); if (!c) return null;
  const [slen, p3] = c;
  const j = JSON.parse(new TextDecoder().decode(buf.subarray(p3, p3 + slen)));
  const players = j.players || {};
  return {
    online: Number(players.online) || 0,
    max: Number(players.max) || 0,
    names: realNames(players.sample),
    sampleShown: Array.isArray(players.sample),
  };
}

async function ping(address) {
  const [host, port] = splitAddress(address);
  const socket = connect({ hostname: host, port });
  let timer;
  const work = (async () => {
    const w = socket.writable.getWriter();
    const hb = [...new TextEncoder().encode(host)];
    const hs = [0x00, ...varint(-1), ...varint(hb.length), ...hb, (port >> 8) & 0xff, port & 0xff, 1];
    await w.write(new Uint8Array([...frame(hs), ...frame([0x00])]));
    const r = socket.readable.getReader();
    let buf = new Uint8Array(0);
    for (;;) {
      const { value, done } = await r.read();
      if (done) throw new Error("server closed the connection");
      const next = new Uint8Array(buf.length + value.length);
      next.set(buf); next.set(value, buf.length);
      buf = next;
      if (buf.length > 1_048_576) throw new Error("response too large");
      const s = parseStatus(buf);
      if (s) return s;
    }
  })();
  const timeout = new Promise((_, rej) => { timer = setTimeout(() => rej(new Error("timed out")), PING_TIMEOUT_MS); });
  try {
    return await Promise.race([work, timeout]);
  } finally {
    clearTimeout(timer);
    socket.close().catch(() => {});
  }
}

// ---------- storage ----------

export class Tracker extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS servers (
        address TEXT PRIMARY KEY, last_try INTEGER, last_ok INTEGER, last_complete INTEGER,
        online INTEGER, max INTEGER, names_hidden INTEGER DEFAULT 0, error TEXT);
      CREATE TABLE IF NOT EXISTS sessions (
        id INTEGER PRIMARY KEY AUTOINCREMENT, address TEXT NOT NULL, player TEXT NOT NULL,
        start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, open INTEGER NOT NULL, seq INTEGER NOT NULL);
      CREATE INDEX IF NOT EXISTS idx_open ON sessions(address, open);
      CREATE INDEX IF NOT EXISTS idx_seq ON sessions(seq, id);
    `);
    // v2: count failed pings in a row.
    const cols = this.sql.exec("PRAGMA table_info(servers)").toArray().map((c) => c.name);
    if (!cols.includes("fails")) this.sql.exec("ALTER TABLE servers ADD COLUMN fails INTEGER NOT NULL DEFAULT 0");
    // v3: game chat relayed by the client mod.
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS chat (
        id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, server TEXT, sender TEXT, text TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS chat_game (k INTEGER PRIMARY KEY CHECK (k = 1), seen INTEGER, server TEXT, player TEXT);
      CREATE TABLE IF NOT EXISTS chat_out (
        id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, server TEXT NOT NULL, text TEXT NOT NULL,
        status TEXT NOT NULL, done_t INTEGER, note TEXT);
      CREATE INDEX IF NOT EXISTS idx_out_status ON chat_out(status, id);
    `);
    this.sql.exec("CREATE TABLE IF NOT EXISTS usage (day TEXT PRIMARY KEY, requests INTEGER NOT NULL)");
    this.usageDay = null; this.usagePending = 0; this.usageFlushed = 0;
    const gcols = this.sql.exec("PRAGMA table_info(chat_game)").toArray().map((c) => c.name);
    if (!gcols.includes("app_seen")) this.sql.exec("ALTER TABLE chat_game ADD COLUMN app_seen INTEGER");
    if (!gcols.includes("app_every")) this.sql.exec("ALTER TABLE chat_game ADD COLUMN app_every INTEGER");
  }

  // ---------- game chat ----------

  // ---------- daily usage (every RPC call into this object is one billed request) ----------

  bump(now = Date.now()) {
    const day = new Date(now).toISOString().slice(0, 10);
    if (this.usageDay && this.usageDay !== day) this.flushUsage(now);
    this.usageDay = day;
    this.usagePending++;
    if (this.usagePending >= USAGE_FLUSH || now - this.usageFlushed >= 60_000) this.flushUsage(now);
  }

  flushUsage(now) {
    if (!this.usagePending || !this.usageDay) return;
    this.sql.exec("INSERT INTO usage(day, requests) VALUES(?,?) ON CONFLICT(day) DO UPDATE SET requests = requests + excluded.requests",
      this.usageDay, this.usagePending);
    this.sql.exec("DELETE FROM usage WHERE day < ?", new Date(now - 30 * 86_400_000).toISOString().slice(0, 10));
    this.usagePending = 0;
    this.usageFlushed = now;
  }

  usage(now) {
    this.bump(now);
    const today = new Date(now).toISOString().slice(0, 10);
    const yest = new Date(now - 86_400_000).toISOString().slice(0, 10);
    const get = (d) => (this.sql.exec("SELECT requests FROM usage WHERE day=?", d).toArray()[0] || { requests: 0 }).requests
      + (this.usageDay === d ? this.usagePending : 0);
    const reset = Date.UTC(new Date(now).getUTCFullYear(), new Date(now).getUTCMonth(), new Date(now).getUTCDate() + 1);
    return { today: get(today), yesterday: get(yest), limit: DAILY_LIMIT, resetsAt: reset, now };
  }

  chatPost(body, now) {
    this.bump(now);
    const server = String((body && body.server) || "").slice(0, 255) || null;
    const player = String((body && body.player) || "").slice(0, 32) || null;
    const lines = Array.isArray(body && body.lines) ? body.lines.slice(-CHAT_MAX_BATCH) : [];
    for (const l of lines) {
      const text = String((l && l.text) || "").slice(0, CHAT_MAX_TEXT);
      if (!text.trim()) continue;
      const t = Number.isFinite(l.t) && Math.abs(l.t - now) < 86_400_000 ? Math.round(l.t) : now;
      const sender = l.from ? String(l.from).slice(0, 32) : null;
      this.sql.exec("INSERT INTO chat(t, server, sender, text) VALUES(?,?,?,?)", t, server, sender, text);
    }
    const g = this.sql.exec("SELECT seen, server, player, app_seen, app_every FROM chat_game WHERE k=1").toArray()[0];
    if (!g || g.server !== server || g.player !== player || now - (g.seen || 0) >= TOUCH_MS) this.sql.exec(
      "INSERT INTO chat_game(k, seen, server, player) VALUES(1,?,?,?) " +
      "ON CONFLICT(k) DO UPDATE SET seen=excluded.seen, server=excluded.server, player=excluded.player",
      now, server, player);
    const watching = !!(g && g.app_seen && now - g.app_seen < WATCH_MS);
    // Trim to the newest CHAT_KEEP lines by message number: reads only the rows it deletes, not all 500.
    if (lines.length) {
      const top = this.sql.exec("SELECT MAX(id) AS m FROM chat").one().m || 0;
      if (top > CHAT_KEEP) this.sql.exec("DELETE FROM chat WHERE id <= ?", top - CHAT_KEEP);
    }
    // Results for app messages the mod handled.
    const done = Array.isArray(body && body.done) ? body.done.slice(0, 20) : [];
    for (const d of done) {
      if (!d || !Number.isInteger(d.id)) continue;
      this.sql.exec("UPDATE chat_out SET status=?, done_t=?, note=? WHERE id=? AND status='pending'",
        d.ok ? "sent" : "failed", now, d.note ? String(d.note).slice(0, 200) : null, d.id);
    }
    this.expireOut(now);
    const outbox = this.sql.exec(
      "SELECT id, server, text FROM chat_out WHERE status='pending' ORDER BY id LIMIT ?", OUT_MAX_PENDING).toArray();
    return { ok: true, outbox, watching, every: watching ? g.app_every || 1000 : null };
  }

  expireOut(now) {
    this.sql.exec("UPDATE chat_out SET status='expired', done_t=? WHERE status='pending' AND t < ?", now, now - OUT_EXPIRE_MS);
  }

  /** A chat line or /command from the app, to be sent in game by the mod. */
  chatSend(body, now) {
    this.bump(now);
    // Drop control characters and the section sign: Minecraft kicks players who send them.
    const text = String((body && body.text) || "").replace(/\u00a7./g, "").replace(/[\u0000-\u001f\u007f\u00a7]/g, "").trim();
    const server = String((body && body.server) || "").trim().toLowerCase().slice(0, 255);
    if (!text) return { error: "Type a message first." };
    if (text.length > OUT_MAX_TEXT) return { error: `Messages can be at most ${OUT_MAX_TEXT} characters.` };
    if (!server) return { error: "The game isn't in a server right now." };
    this.expireOut(now);
    const pending = this.sql.exec("SELECT COUNT(*) AS n FROM chat_out WHERE status='pending'").one().n;
    if (pending >= OUT_MAX_PENDING) return { error: "Still sending your earlier messages. Wait a moment." };
    this.sql.exec("INSERT INTO chat_out(t, server, text, status) VALUES(?,?,?,'pending')", now, server, text);
    const top = this.sql.exec("SELECT MAX(id) AS m FROM chat_out").one().m || 0;
    if (top > OUT_KEEP) this.sql.exec("DELETE FROM chat_out WHERE id <= ?", top - OUT_KEEP);
    return { ok: true, id: top };
  }

  chatGet(after, now, fast, every) {
    this.bump(now);
    const a = Number(after) || 0;
    const lines = this.sql.exec(
      "SELECT id, t, server, sender, text FROM chat WHERE id > ? ORDER BY id DESC LIMIT ?", a, CHAT_KEEP)
      .toArray().reverse()
      .map((r) => ({ id: r.id, t: r.t, server: r.server, from: r.sender, text: r.text }));
    const g = this.sql.exec("SELECT seen, server, player, app_seen, app_every FROM chat_game WHERE k=1").toArray()[0] || null;
    const ev = Math.min(10_000, Math.max(1_000, Number(every) || 1_000));
    // Tell the mod the Chat screen is open, so it checks in every second.
    if (fast && !g) this.sql.exec("INSERT INTO chat_game(k, app_seen, app_every) VALUES(1,?,?)", now, ev);
    else if (fast && (now - (g.app_seen || 0) >= TOUCH_MS || g.app_every !== ev))
      this.sql.exec("UPDATE chat_game SET app_seen=?, app_every=? WHERE k=1", now, ev);
    this.expireOut(now);
    const outbox = this.sql.exec(
      "SELECT id, t, text, status, done_t, note FROM chat_out ORDER BY id DESC LIMIT 5").toArray()
      .map((r) => ({ id: r.id, t: r.t, text: r.text, status: r.status, doneT: r.done_t, note: r.note }));
    return { now, lines, game: g && g.seen ? { seen: g.seen, server: g.server, player: g.player } : null, outbox };
  }

  list() {
    this.bump();
    return this.listAll();
  }

  listAll() {
    return this.sql.exec("SELECT address FROM servers ORDER BY address").toArray().map((r) => r.address);
  }

  setServers(addresses) {
    this.bump();
    const want = new Set(addresses);
    const seq = this.nextSeq();
    for (const a of this.listAll()) {
      if (want.has(a)) continue;
      this.closeAll(a, this.server(a), seq);
      this.sql.exec("DELETE FROM servers WHERE address=?", a);
    }
    for (const a of want) this.sql.exec("INSERT OR IGNORE INTO servers(address) VALUES(?)", a);
    return this.listAll();
  }

  server(a) {
    return this.sql.exec("SELECT * FROM servers WHERE address=?", a).toArray()[0] || null;
  }

  nextSeq() {
    const r = this.sql.exec("SELECT MAX(seq) AS m FROM sessions").one();
    return (r.m || 0) + 1;
  }

  /**
   * End time of an open session. With a complete player list nothing is written while a player
   * stays online; they were last seen at the server's last complete check.
   */
  static effEnd(row, sv) {
    return Math.max(row.end_ms, sv && sv.last_complete && sv.last_complete >= row.start_ms ? sv.last_complete : 0);
  }

  closeAll(a, sv, seq) {
    for (const row of this.sql.exec("SELECT * FROM sessions WHERE address=? AND open=1", a).toArray())
      this.sql.exec("UPDATE sessions SET open=0, end_ms=?, seq=? WHERE id=?", Tracker.effEnd(row, sv), seq, row.id);
  }

  /** Called by the cron once a minute with one result per server. */
  record(results, now) {
    this.bump(now);
    const seq = this.nextSeq();
    for (const r of results) {
      const sv = this.server(r.address);
      if (!sv) continue; // removed meanwhile
      // Too long without a good check (server down or tracker paused): close everything.
      if (sv.last_ok && now - sv.last_ok > OFFLINE_GAP_MS) this.closeAll(r.address, sv, seq);
      if (!r.ok) {
        // No answer: after a second miss in a row the server counts as turned off and everyone as gone.
        // Sessions end at the last time each player was seen. One retry avoids splitting a session over
        // a single dropped ping.
        const fails = (sv.fails || 0) + 1;
        if (fails === OFFLINE_AFTER_FAILS) this.closeAll(r.address, sv, seq);
        this.sql.exec("UPDATE servers SET last_try=?, error=?, fails=?, online=0 WHERE address=?",
          now, r.error.slice(0, 200), fails, r.address);
        continue;
      }
      const open = this.sql.exec("SELECT * FROM sessions WHERE address=? AND open=1", r.address).toArray();
      const seen = new Set(r.names);
      // Same rule as the app: the list is trusted only when it covers everyone online.
      const complete = r.names.length >= r.online;
      for (const row of open) {
        if (seen.has(row.player)) {
          seen.delete(row.player);
          if (!complete) this.sql.exec("UPDATE sessions SET end_ms=? WHERE id=?", now, row.id);
        } else {
          const end = Tracker.effEnd(row, sv);
          if (complete || now - end > PARTIAL_GAP_MS)
            this.sql.exec("UPDATE sessions SET open=0, end_ms=?, seq=? WHERE id=?", end, seq, row.id);
        }
      }
      for (const p of seen)
        this.sql.exec("INSERT INTO sessions(address, player, start_ms, end_ms, open, seq) VALUES(?,?,?,?,1,?)",
          r.address, p, now, now, seq);
      this.sql.exec(
        "UPDATE servers SET last_try=?, last_ok=?, last_complete=?, online=?, max=?, names_hidden=?, error=NULL, fails=0 WHERE address=?",
        now, now, complete ? now : sv.last_complete, r.online, r.max,
        r.online > 0 && r.names.length === 0 ? 1 : 0, r.address);
    }
    // Once a day, drop sessions older than the retention window.
    const d = new Date(now);
    if (d.getUTCHours() === 3 && d.getUTCMinutes() === 0)
      this.sql.exec("DELETE FROM sessions WHERE open=0 AND end_ms < ?", now - KEEP_MS);
  }

  /** Sessions changed after the cursor ("seq.id"), plus all open ones with their current end time. */
  sessions(cursor) {
    this.bump();
    const [cs, ci] = String(cursor || "0.0").split(".").map((x) => Number(x) || 0);
    const servers = new Map(this.sql.exec("SELECT * FROM servers").toArray().map((s) => [s.address, s]));
    const rows = this.sql.exec(
      "SELECT * FROM sessions WHERE seq > ? OR (seq = ? AND id > ?) ORDER BY seq, id LIMIT ?", cs, cs, ci, PAGE,
    ).toArray();
    const open = this.sql.exec("SELECT * FROM sessions WHERE open=1").toArray();
    const out = new Map();
    for (const r of [...rows, ...open]) out.set(r.id, r);
    const last = rows[rows.length - 1];
    return {
      now: Date.now(),
      cursor: last ? `${last.seq}.${last.id}` : `${cs}.${ci}`,
      more: rows.length === PAGE,
      servers: [...servers.values()].map((s) => ({
        address: s.address, lastCheck: s.last_try, lastOk: s.last_ok, online: s.online, max: s.max,
        namesHidden: !!s.names_hidden, error: s.error,
      })),
      sessions: [...out.values()].map((r) => ({
        id: r.id, address: r.address, player: r.player, start: r.start_ms,
        end: r.open ? Tracker.effEnd(r, servers.get(r.address)) : r.end_ms, open: !!r.open,
      })),
    };
  }
}

// ---------- worker entry points ----------

const stub = (env) => env.TRACKER.get(env.TRACKER.idFromName("main"));

const json = (o, status = 200) =>
  new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json" } });

async function authorized(req, env) {
  const got = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
  const enc = new TextEncoder();
  const a = enc.encode(got), b = enc.encode(env.TOKEN);
  return a.byteLength === b.byteLength && crypto.subtle.timingSafeEqual(a, b);
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/") return new Response("MC Status tracker is running.\n");
    if (!url.pathname.startsWith("/api/")) return new Response("Not found\n", { status: 404 });
    if (!env.TOKEN || env.TOKEN.length < 16) return json({ error: "TOKEN secret is not set (use 16+ characters)." }, 503);
    if (!(await authorized(req, env))) return json({ error: "Wrong token." }, 401);

    if (url.pathname === "/api/servers" && req.method === "PUT") {
      const body = await req.json().catch(() => null);
      const list = Array.isArray(body && body.servers) ? body.servers : null;
      if (!list) return json({ error: "Send {\"servers\": [\"host:port\", ...]}" }, 400);
      const addrs = [...new Set(list.map(normalizeAddress).filter(Boolean))];
      if (addrs.length > MAX_SERVERS) return json({ error: `At most ${MAX_SERVERS} servers.` }, 400);
      return json({ servers: await stub(env).setServers(addrs) });
    }
    if (url.pathname === "/api/sessions" && req.method === "GET")
      return json(await stub(env).sessions(url.searchParams.get("cursor")));
    if (url.pathname === "/api/chat" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      if (!body) return json({ error: "Send JSON." }, 400);
      return json(await stub(env).chatPost(body, Date.now()));
    }
    if (url.pathname === "/api/usage" && req.method === "GET")
      return json(await stub(env).usage(Date.now()));
    if (url.pathname === "/api/chat/send" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      const r = await stub(env).chatSend(body, Date.now());
      return json(r, r.error ? 400 : 200);
    }
    if (url.pathname === "/api/chat" && req.method === "GET")
      return json(await stub(env).chatGet(url.searchParams.get("after"), Date.now(),
        url.searchParams.get("fast") === "1", url.searchParams.get("every")));
    return json({ error: "Not found" }, 404);
  },

  async scheduled(event, env) {
    const s = stub(env);
    const list = await s.list();
    if (!list.length) return;
    const results = await Promise.all(list.map((address) =>
      ping(address).then(
        (r) => ({ address, ok: true, ...r }),
        (e) => ({ address, ok: false, error: String((e && e.message) || e) }),
      )));
    await s.record(results, event.scheduledTime || Date.now());
  },
};
