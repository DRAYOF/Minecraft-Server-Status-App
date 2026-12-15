// MC Status playtime tracker.
// A Cloudflare Worker that checks each Minecraft server once a minute (cron), records who plays
// and for how long in a SQLite Durable Object, and lets the Android app download those sessions.
//
// Endpoints (all /api/ calls need the header "Authorization: Bearer <TOKEN>"):
//   GET  /                  -> plain "running" text, no data
//   PUT  /api/servers       -> body {"servers":["host:port", ...]}: this caller's servers (owner 6, invited phone 2)
//   GET  /api/sessions      -> sessions changed since ?cursor=..., plus every session still open
//   POST /api/chat          -> from the Minecraft client mod: {"server","player","lines":[{"t","from","text"}]}
//                              (empty lines = "game still running" heartbeat)
//                              plus "done":[{"id","ok","note"}] for app messages it handled.
//                              Answers with "outbox": app messages waiting to be sent in game.
//   GET  /api/chat          -> chat lines with id > ?after=..., when the game last checked in, recent app messages
//                              (?fast=1: the Chat screen is open and active, so the mod checks in every second)
//   POST /api/chat/send     -> from the app: {"text","server"}: a chat line or /command to send as the player
//   GET  /api/usage         -> Durable Object requests counted today and yesterday (UTC days), for the app's monitor
//
// Shared tracker (invite codes). Two kinds of caller:
//   owner  = the TOKEN secret (MC_TRACKER_TOKEN). Everything, including chat and the admin calls.
//   device = a per-phone key "dk_..." handed out once for a one-time invite code. Only servers,
//            sessions and usage. Never chat: game chat needs each person's own tracker and token.
//   POST   /api/redeem              -> no token: {"code","name"} -> {"key"}. The code then stops working.
//   GET    /api/admin               -> owner: {"invites":[...], "devices":[...], "servers":[...]}
//   POST   /api/admin/invites       -> owner: {"note"} -> a new random one-time code (valid INVITE_DAYS days)
//   DELETE /api/admin/invites/CODE  -> owner: cancel an unused code
//   DELETE /api/admin/devices/ID    -> owner: cut off one phone (its key stops working, its servers are dropped)
import { connect } from "cloudflare:sockets";
import { DurableObject } from "cloudflare:workers";

const MAX_SERVERS = 6;              // servers the owner (dev app, MC_TRACKER_TOKEN) can ask for
const DEVICE_SERVERS = 2;           // servers each invited phone (public app) can ask for
const TOTAL_SERVERS = 16;           // servers watched for everyone together
const PING_BATCH = 6;               // free plan: 6 connections open at once per run, so ping in groups of 6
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
const INVITE_DAYS = 7;              // an unused invite code stops working after this many days
const INVITE_MAX_OPEN = 20;         // unused codes at once
const DEVICE_MAX = 20;              // invited phones at once
const DEVICE_TOUCH_MS = 10 * 60_000; // refresh a phone's "last seen" at most this often (saves row writes)
const OWNER = "owner";              // device id used for the owner's own server list
// Letters and digits that can't be mixed up when read out (no 0/O, 1/I/L).
const CODE_ABC = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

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

// ---------- invite codes and device keys ----------

/** Random one-time code like "K7QP-2MXD-9HTA" (12 characters from 31, about 59 bits). */
export function newCode() {
  const b = crypto.getRandomValues(new Uint8Array(12));
  const c = [...b].map((x) => CODE_ABC[x % CODE_ABC.length]).join("");
  return `${c.slice(0, 4)}-${c.slice(4, 8)}-${c.slice(8)}`;
}

/** Codes are typed by hand: ignore case, spaces and dashes. */
export function cleanCode(raw) {
  return String(raw || "").toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, 32);
}

function b64url(bytes) {
  let s = "";
  for (const x of bytes) s += String.fromCharCode(x);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** Per-phone access key. Only its SHA-256 is stored, so a copy of the database can't be used to sign in. */
export function newDeviceKey() {
  return "dk_" + b64url(crypto.getRandomValues(new Uint8Array(32)));
}

export async function sha256(text) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map((x) => x.toString(16).padStart(2, "0")).join("");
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
    // v4: shared tracker. One-time invite codes, invited phones (key hash only), and which phone asked for which server.
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS invites (
        code TEXT PRIMARY KEY, note TEXT, created INTEGER NOT NULL, expires INTEGER NOT NULL,
        used INTEGER, device TEXT);
      CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY, key_hash TEXT NOT NULL UNIQUE, name TEXT, note TEXT,
        created INTEGER NOT NULL, seen INTEGER);
      CREATE TABLE IF NOT EXISTS device_servers (device TEXT NOT NULL, address TEXT NOT NULL, PRIMARY KEY (device, address));
    `);
    // First start with v4: the servers watched so far are the owner's.
    if (!this.sql.exec("SELECT COUNT(*) AS n FROM device_servers").one().n)
      this.sql.exec("INSERT OR IGNORE INTO device_servers(device, address) SELECT ?, address FROM servers", OWNER);
  }

  // ---------- invites and invited phones ----------

  /** The invited phone with this key hash, or null. Updates its "last seen" now and then. */
  device(hash, now = Date.now()) {
    const d = this.sql.exec("SELECT * FROM devices WHERE key_hash=?", hash).toArray()[0] || null;
    if (d && now - (d.seen || 0) >= DEVICE_TOUCH_MS) this.sql.exec("UPDATE devices SET seen=? WHERE id=?", now, d.id);
    return d;
  }

  /**
   * One call per request from an invited phone, so checking its key costs no extra request.
   * op: "servers" (args = address list), "sessions" (args = cursor) or "usage".
   */
  asDevice(hash, op, args, now) {
    const d = this.device(hash, now);
    if (d && op === "servers" && args.length > DEVICE_SERVERS) {
      this.bump(now);
      return { error: `Each phone can track at most ${DEVICE_SERVERS} servers. Turn off history for some.`, status: 400 };
    }
    if (!d) { this.bump(now); return { error: "This phone's access was removed. Ask the tracker owner for a new invite code.", status: 401 }; }
    if (op === "servers") return this.setServers(args, d.id);
    if (op === "sessions") return this.sessions(args);
    if (op === "usage") return this.usage(now);
    this.bump(now);
    return { error: "Not found", status: 404 };
  }

  /** Swaps a one-time code for a new phone key. The code can't be used again. */
  redeem(code, keyHash, name, now) {
    this.bump(now);
    const c = cleanCode(code);
    const inv = c ? this.sql.exec("SELECT * FROM invites WHERE replace(code,'-','')=?", c).toArray()[0] : null;
    const bad = { error: "That code doesn't work. Check it, or ask the owner for a new one.", status: 403 };
    if (!inv) return bad;
    if (inv.used) return { error: "That code was already used. Each code works once. Ask the owner for a new one.", status: 403 };
    if (inv.expires < now) return { error: "That code has expired. Ask the owner for a new one.", status: 403 };
    if (this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n >= DEVICE_MAX)
      return { error: "The tracker is full. Ask the owner to remove an old phone.", status: 403 };
    const id = "d" + b64url(crypto.getRandomValues(new Uint8Array(6)));
    this.sql.exec("INSERT INTO devices(id, key_hash, name, note, created, seen) VALUES(?,?,?,?,?,?)",
      id, keyHash, String(name || "").slice(0, 60) || null, inv.note, now, now);
    this.sql.exec("UPDATE invites SET used=?, device=? WHERE code=?", now, id, inv.code);
    return { ok: true, id };
  }

  adminList(now) {
    this.bump(now);
    this.sql.exec("DELETE FROM invites WHERE used IS NULL AND expires < ?", now - 30 * 86_400_000);
    const servers = this.sql.exec("SELECT device, address FROM device_servers ORDER BY address").toArray();
    return {
      now,
      invites: this.sql.exec("SELECT code, note, created, expires FROM invites WHERE used IS NULL AND expires >= ? ORDER BY created DESC", now)
        .toArray(),
      devices: this.sql.exec("SELECT id, name, note, created, seen FROM devices ORDER BY created").toArray()
        .map((d) => ({ ...d, servers: servers.filter((s) => s.device === d.id).map((s) => s.address) })),
      servers: [...new Set(servers.map((s) => s.address))],
      maxServers: TOTAL_SERVERS,
    };
  }

  createInvite(note, now) {
    this.bump(now);
    const open = this.sql.exec("SELECT COUNT(*) AS n FROM invites WHERE used IS NULL AND expires >= ?", now).one().n;
    if (open >= INVITE_MAX_OPEN) return { error: `At most ${INVITE_MAX_OPEN} unused codes. Cancel some first.`, status: 400 };
    for (let i = 0; i < 5; i++) {
      const code = newCode();
      if (this.sql.exec("SELECT 1 FROM invites WHERE code=?", code).toArray().length) continue;
      const expires = now + INVITE_DAYS * 86_400_000;
      this.sql.exec("INSERT INTO invites(code, note, created, expires) VALUES(?,?,?,?)",
        code, String(note || "").trim().slice(0, 40) || null, now, expires);
      return { code, expires };
    }
    return { error: "Try again.", status: 500 };
  }

  cancelInvite(code, now) {
    this.bump(now);
    this.sql.exec("DELETE FROM invites WHERE replace(code,'-','')=? AND used IS NULL", cleanCode(code));
    return { ok: true };
  }

  removeDevice(id, now) {
    this.bump(now);
    this.sql.exec("DELETE FROM devices WHERE id=?", id);
    this.sql.exec("DELETE FROM device_servers WHERE device=?", id);
    this.applyServers();
    return { ok: true };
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

  /**
   * Saves one phone's server list (the owner's phone uses OWNER), then watches every server any phone
   * asked for. At most MAX_SERVERS in total, shared by everyone.
   */
  setServers(addresses, device = OWNER) {
    this.bump();
    const others = this.sql.exec("SELECT DISTINCT address FROM device_servers WHERE device<>?", device).toArray()
      .map((r) => r.address);
    const total = new Set([...others, ...addresses]);
    if (total.size > TOTAL_SERVERS) {
      const free = Math.max(0, TOTAL_SERVERS - new Set(others).size);
      return {
        error: `The tracker is full: it watches at most ${TOTAL_SERVERS} servers for everyone, ` +
          `and ${free} slot(s) are free for you. Turn off history for some servers.`,
        status: 400,
      };
    }
    this.sql.exec("DELETE FROM device_servers WHERE device=?", device);
    for (const a of addresses) this.sql.exec("INSERT OR IGNORE INTO device_servers(device, address) VALUES(?,?)", device, a);
    return { servers: this.applyServers() };
  }

  /** Watches exactly the servers some phone asked for; closes the sessions of servers nobody wants any more. */
  applyServers() {
    const want = new Set(this.sql.exec("SELECT DISTINCT address FROM device_servers").toArray().map((r) => r.address));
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

function bearer(req) {
  return (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "").trim();
}

function isOwner(got, env) {
  const enc = new TextEncoder();
  const a = enc.encode(got), b = enc.encode(env.TOKEN);
  return a.byteLength === b.byteLength && crypto.subtle.timingSafeEqual(a, b);
}

/** Answer from a Durable Object call: {error, status} becomes an error response. */
const reply = (r) => (r && r.error ? json({ error: r.error }, r.status || 400) : json(r));

const CHAT_OWN_ONLY = "Game chat needs your own Cloudflare tracker and token. An invite only shares playtime.";

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const path = url.pathname;
    if (path === "/") return new Response("MC Status tracker is running.\n");
    if (!path.startsWith("/api/")) return new Response("Not found\n", { status: 404 });
    if (!env.TOKEN || env.TOKEN.length < 16) return json({ error: "TOKEN secret is not set (use 16+ characters)." }, 503);

    // Swap a one-time invite code for this phone's own key. No token needed (that's the point).
    if (path === "/api/redeem" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      if (!body || !cleanCode(body.code)) return json({ error: "Type the invite code." }, 400);
      const key = newDeviceKey();
      const r = await stub(env).redeem(body.code, await sha256(key), body.name, Date.now());
      return r.error ? reply(r) : json({ ok: true, key });
    }

    const got = bearer(req);
    const owner = isOwner(got, env);
    if (!owner && !got.startsWith("dk_")) return json({ error: "Wrong token." }, 401);

    let addrs = null;
    if (path === "/api/servers" && req.method === "PUT") {
      const body = await req.json().catch(() => null);
      const list = Array.isArray(body && body.servers) ? body.servers : null;
      if (!list) return json({ error: "Send {\"servers\": [\"host:port\", ...]}" }, 400);
      addrs = [...new Set(list.map(normalizeAddress).filter(Boolean))];
      if (addrs.length > MAX_SERVERS) return json({ error: `At most ${MAX_SERVERS} servers.` }, 400);
    }

    // Invited phone: playtime only, checked and answered in one Durable Object call.
    if (!owner) {
      const hash = await sha256(got);
      const now = Date.now();
      if (addrs) return reply(await stub(env).asDevice(hash, "servers", addrs, now));
      if (path === "/api/sessions" && req.method === "GET")
        return reply(await stub(env).asDevice(hash, "sessions", url.searchParams.get("cursor"), now));
      if (path === "/api/usage" && req.method === "GET") return reply(await stub(env).asDevice(hash, "usage", null, now));
      if (path.startsWith("/api/chat")) return json({ error: CHAT_OWN_ONLY }, 403);
      return json({ error: "Only the tracker owner can do that." }, 403);
    }

    if (addrs) return reply(await stub(env).setServers(addrs));
    if (path === "/api/sessions" && req.method === "GET")
      return json(await stub(env).sessions(url.searchParams.get("cursor")));
    if (path === "/api/chat" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      if (!body) return json({ error: "Send JSON." }, 400);
      return json(await stub(env).chatPost(body, Date.now()));
    }
    if (path === "/api/usage" && req.method === "GET")
      return json(await stub(env).usage(Date.now()));
    if (path === "/api/chat/send" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      const r = await stub(env).chatSend(body, Date.now());
      return json(r, r.error ? 400 : 200);
    }
    if (path === "/api/chat" && req.method === "GET")
      return json(await stub(env).chatGet(url.searchParams.get("after"), Date.now(),
        url.searchParams.get("fast") === "1", url.searchParams.get("every")));

    // Owner only: invite codes and invited phones.
    if (path === "/api/admin" && req.method === "GET") return reply(await stub(env).adminList(Date.now()));
    if (path === "/api/admin/invites" && req.method === "POST") {
      const body = await req.json().catch(() => ({}));
      return reply(await stub(env).createInvite(body && body.note, Date.now()));
    }
    const m = path.match(/^\/api\/admin\/(invites|devices)\/([A-Za-z0-9_-]{1,40})$/);
    if (m && req.method === "DELETE")
      return reply(m[1] === "invites" ? await stub(env).cancelInvite(m[2], Date.now()) : await stub(env).removeDevice(m[2], Date.now()));
    return json({ error: "Not found" }, 404);
  },

  async scheduled(event, env) {
    const s = stub(env);
    const list = await s.list();
    if (!list.length) return;
    // Groups of PING_BATCH so a queued connection's timeout doesn't start before it can open.
    const results = [];
    for (let i = 0; i < list.length; i += PING_BATCH)
      results.push(...await Promise.all(list.slice(i, i + PING_BATCH).map((address) =>
        ping(address).then(
          (r) => ({ address, ok: true, ...r }),
          (e) => ({ address, ok: false, error: String((e && e.message) || e) }),
        ))));
    await s.record(results, event.scheduledTime || Date.now());
  },
};
