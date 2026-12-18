// MC Status playtime tracker.
// A Cloudflare Worker that checks each Minecraft server once a minute (cron), records who plays
// and for how long in a SQLite Durable Object, and lets the Android app download those sessions.
// One copy of each server's data is shared by every phone that tracks it (one ping per server per minute).
//
// Three kinds of caller (header "Authorization: Bearer ..."):
//   phone  = a key "dk_..." the app got once for a one-time access code. What it may do is set per phone
//            in the dashboard: level play (playtime) / read (+ read chat) / full (+ send chat), max servers,
//            daily request limit, paused. Requests are counted per phone per day.
//   mod    = a key "dk_..." the chat mod on a PC got for the SAME access code as the person's phone. One code joins
//            once from the app and once from the mod; both keys belong to one user, with usage counted together.
//            The mod may only post chat (level read), and at level full also pick up app messages to send in game.
//   owner  = the TOKEN secret (MC_TRACKER_TOKEN): older chat mods and app versions. Not needed once the mod uses a code.
//   admin  = the ADMIN secret, typed into the dashboard app. Only manages access; never reads sessions or chat.
//
// Endpoints:
//   GET    /                         -> plain "running" text, no data
//   POST   /api/redeem               -> no token, chat mod only: {"code","client":"mod"} -> {"key", ...}. The code is the
//                                       one-time link code the user's own phone made (/api/mod-code); nobody makes codes by hand.
//   POST   /api/request              -> no token: {"name","poll","appId"} -> {"id"}. A new phone asks for access by itself (no code to
//                                       type). Nothing is given until the owner approves it in the dashboard.
//   POST   /api/request/status       -> no token: {"id","poll"} -> {"status":"pending"|"denied"} or, once approved, the
//                                       phone's key ({"status":"approved","key",...}) exactly once. "poll" is a secret only
//                                       that phone knows (the Worker keeps its hash), so nobody else can pick the key up.
//   POST   /api/request/cancel       -> no token: {"id","poll"}: drops this phone's waiting request (Delete my cloud data)
//   POST   /api/subscribe            -> no token or the phone's key: {"purchaseToken","product","appId","name"}. The tracker
//                                       checks the Google Play subscription with Google itself; if it's paid up, the phone
//                                       gets its key ({"key", plan:"sub", ...}). Same purchase again = same user, new key.
//   GET    /api/plan                 -> no token: {"open"}: false when the tracker has no room for new subscribers
//   DELETE /api/me                   -> phone: deletes this user and everything kept for them (Play's data deletion rule)
//   GET    /privacy                  -> the privacy policy page (linked from the app and the Play listing)
//   POST   /api/mod-code             -> phone (read/full): a one-time code (1 day) that links this user's chat mod
//   GET    /api/me                   -> phone: its level, limits and requests used today
//   (GET /api/sessions with ?v=<change number the phone has> also returns "access" {level, limits, settings}
//    once whenever the owner changed something, so changes reach the phone with no extra request.)
//   PUT    /api/servers              -> phone/owner: {"servers":["host:port", ...]}: this caller's servers
//   GET    /api/sessions             -> phone/owner: sessions changed since ?cursor=..., plus every session still open
//                                       (a phone only gets the servers it asked for)
//   GET    /api/usage                -> phone/owner: requests counted today and yesterday (UTC days)
//   POST   /api/chat                 -> mod key or owner (chat mod): {"server","player","lines":[...],"done":[...]} -> {"outbox"}
//   GET    /api/chat                 -> phone (read/full) or owner: chat lines with id > ?after=... Each user only gets the
//                                       chat their own mod sent; app messages only go to their own mod.
//   POST   /api/chat/send            -> phone (full) or owner: {"text","server"}: a line or /command to send as the player
//   GET    /api/admin                -> admin: codes, phones (with request stats), server counts
//   POST   /api/admin/requests/ID    -> admin: {"approve":true,"name","level","maxServers","dailyLimit"} or {"approve":false}
//   POST   /api/admin/devices/ID     -> admin (PATCH also works): {"name","level","maxServers","dailyLimit","paused","resetCount",
//                                       "unlink":"app"|"mod"} (unlink = cut off just the phone or just the chat mod)
//   POST   /api/admin/credits        -> admin: {"items":[{"color":"#RRGGBB","name","role","note"}]} credits page (write only, sent with sync)
//   DELETE /api/admin/devices/ID     -> admin: revoke a phone (its key stops working, its servers are dropped)
//   GET    /api/admin/chat/ID        -> admin: that user's game chat (?after=, ?fast=1), from their own chat mod only
//   POST   /api/admin/chat/ID        -> admin: {"text","server"}: send through that user's mod (the player sees a note)
//   (POST /api/admin/devices/ID also takes "modRead" / "modReply": true, false or null to override the mod's
//    allowread / allowreply switches; the mod gets them with its next check-in and tells the player in chat.)
import { connect } from "cloudflare:sockets";
import { DurableObject } from "cloudflare:workers";
import { checkPurchase, PRODUCT } from "./play.js";

const MAX_SERVERS = 6;              // servers the owner token can ask for; default max for a "full" code
const DEVICE_SERVERS = 2;           // default max servers for other codes (changeable per phone in the dashboard)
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
const DEVICE_MAX = 500;             // users at once (free + subscribers). Past this, nobody new gets in (Subscribe shows "Full").
const REQUEST_MAX = 5000;           // access requests waiting at once. Every install asks by itself, so this is large.
const REQUEST_DAYS = 14;            // a declined request is forgotten after this many days
const MIN_REQUEST_APP = "2.5.1";    // oldest app version that may ask for access (BlockPulse); older MC Status builds can't
const REQUEST_IDLE_DAYS = 180;      // a waiting request whose app hasn't checked in this long is deleted (PDPA retention)
const SUB_RECHECK_MS = 30 * 60_000; // a subscription past its end is asked about again at most this often
const DEVICE_TOUCH_MS = 10 * 60_000; // refresh a phone's "last seen" at most this often (saves row writes)
const OWNER = "owner";              // device id used for the owner's own server list
// Letters and digits that can't be mixed up when read out (no 0/O, 1/I/L).
const CODE_ABC = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
// What an access code allows: play = playtime only, read = playtime + read game chat, full = also send chat.
const LEVELS = ["play", "read", "full"];
const CHAT_NOT_ALLOWED = "This access code is for playtime only. Ask the owner for chat access.";
const MOD_NO_SEND = "The chat mod isn't allowed to send. The owner can change that in the dashboard.";
const noKey = () => "none:" + b64url(crypto.getRandomValues(new Uint8Array(9))); // never matches a real key hash

const dayOf = (ms) => new Date(ms).toISOString().slice(0, 10);

/**
 * Settings the owner can set on a phone, and the values allowed. Anything else is dropped.
 * sync = minutes between tracker syncs, chatSpeed = seconds between chat checks, chatIdle = minutes (0 = never).
 */
const CREDITS_MAX = 20; // colours on the hidden credits page

/** "#RRGGBB" in upper case from "rrggbb" / "#rgb" / "#RRGGBB", or null. */
/** The App ID an app shows in its Settings: "MC-" and 8 letters/digits (no 0/O/1/I). Anything else is dropped. */
export function cleanAppId(raw) {
  const s = String(raw || "").toUpperCase();
  return /^MC-[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$/.test(s) ? s : null;
}

export function cleanHex(raw) {
  let h = String(raw || "").trim().replace(/^#/, "");
  if (/^[0-9a-fA-F]{3}$/.test(h)) h = h.split("").map((c) => c + c).join("");
  return /^[0-9a-fA-F]{6}$/.test(h) ? "#" + h.toUpperCase() : null;
}

const PUSHABLE = { sync: [1, 2, 5, 10, 15], chatSpeed: [1, 2, 3, 5], chatIdle: [0, 5, 10, 30] };

/** Settings JSON to store, or null when the phone chooses everything. */
export function cleanSettings(raw) {
  const out = {};
  for (const [k, allowed] of Object.entries(PUSHABLE)) {
    const v = raw && raw[k];
    if (v !== null && v !== undefined && allowed.includes(Number(v))) out[k] = Number(v);
  }
  return Object.keys(out).length ? JSON.stringify(out) : null;
}

/** Whole number in [lo, hi], or the fallback if it isn't a number. */
export function clampInt(v, lo, hi, fallback) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.min(hi, Math.max(lo, Math.round(n))) : fallback;
}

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
  // Rejection sampling: only bytes below 248 (= 8 x 31) are used, so every letter is equally likely.
  let c = "";
  while (c.length < 12)
    for (const x of crypto.getRandomValues(new Uint8Array(16)))
      if (x < 248 && c.length < 12) c += CODE_ABC[x % CODE_ABC.length];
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
    // v8: game chat is kept per user ("ch" = the user's id, or "owner" for the owner token). A user's app only
    // reads the lines their own chat mod sent, and only their own mod sends their messages in game.
    const ccols = this.sql.exec("PRAGMA table_info(chat)").toArray().map((c) => c.name);
    if (!ccols.includes("ch")) this.sql.exec("ALTER TABLE chat ADD COLUMN ch TEXT NOT NULL DEFAULT 'owner'");
    const ocols = this.sql.exec("PRAGMA table_info(chat_out)").toArray().map((c) => c.name);
    if (!ocols.includes("ch")) this.sql.exec("ALTER TABLE chat_out ADD COLUMN ch TEXT NOT NULL DEFAULT 'owner'");
    // v9: who typed an app message: null = the user's own app, "owner" = the tracker owner's dashboard.
    if (!ocols.includes("by")) this.sql.exec("ALTER TABLE chat_out ADD COLUMN by TEXT");
    this.sql.exec(`
      CREATE INDEX IF NOT EXISTS idx_chat_ch ON chat(ch, id);
      CREATE INDEX IF NOT EXISTS idx_out_ch ON chat_out(ch, status, id);
      CREATE TABLE IF NOT EXISTS chat_games (
        ch TEXT PRIMARY KEY, seen INTEGER, server TEXT, player TEXT, app_seen INTEGER, app_every INTEGER);
    `);
    // v4: shared tracker. One-time access codes, phones that used one (key hash only), what each phone may do,
    // which servers each phone asked for, and how many requests each phone made per day.
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS invites (
        code TEXT PRIMARY KEY, note TEXT, level TEXT NOT NULL DEFAULT 'play', max_servers INTEGER NOT NULL DEFAULT 2,
        daily_limit INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, expires INTEGER NOT NULL, used INTEGER, device TEXT);
      CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY, key_hash TEXT NOT NULL UNIQUE, name TEXT, level TEXT NOT NULL DEFAULT 'play',
        max_servers INTEGER NOT NULL DEFAULT 2, daily_limit INTEGER NOT NULL DEFAULT 0, paused INTEGER NOT NULL DEFAULT 0,
        created INTEGER NOT NULL, seen INTEGER, app TEXT);
      CREATE TABLE IF NOT EXISTS device_servers (device TEXT NOT NULL, address TEXT NOT NULL, PRIMARY KEY (device, address));
      CREATE TABLE IF NOT EXISTS device_usage (
        device TEXT NOT NULL, day TEXT NOT NULL, kind TEXT NOT NULL, n INTEGER NOT NULL, PRIMARY KEY (device, day, kind));
    `);
    // v5: settings the owner pushes to a phone, and a change number. Any change from the dashboard raises ver;
    // the phone sends the ver it has with its normal sync and only then gets the new access + settings (no extra calls).
    const dcols = this.sql.exec("PRAGMA table_info(devices)").toArray().map((c) => c.name);
    if (!dcols.includes("push")) this.sql.exec("ALTER TABLE devices ADD COLUMN push TEXT");
    if (!dcols.includes("ver")) this.sql.exec("ALTER TABLE devices ADD COLUMN ver INTEGER NOT NULL DEFAULT 1");
    if (!dcols.includes("acked")) this.sql.exec("ALTER TABLE devices ADD COLUMN acked INTEGER NOT NULL DEFAULT 0");
    // v6: credits easter egg: colours the owner adds (hex), each credited to a person. Same for every phone.
    this.sql.exec("CREATE TABLE IF NOT EXISTS credits (pos INTEGER PRIMARY KEY, color TEXT NOT NULL, name TEXT NOT NULL, role TEXT, note TEXT)");
    // v7: one user = the phone app and (optionally) the chat mod on their PC, joined with the same code.
    // The mod has its own key (mod_hash). A user whose phone hasn't joined (or was cut off) has key_hash "none:...".
    if (!dcols.includes("mod_hash")) {
      this.sql.exec("ALTER TABLE devices ADD COLUMN mod_hash TEXT");
      this.sql.exec("ALTER TABLE devices ADD COLUMN mod_seen INTEGER");
      this.sql.exec("ALTER TABLE devices ADD COLUMN mod_app TEXT");
    }
    this.sql.exec("CREATE UNIQUE INDEX IF NOT EXISTS devices_mod ON devices(mod_hash)");
    // v9: the owner can override the chat mod's allowread / allowreply switches: {"read":bool|null,"reply":bool|null}.
    const dcols9 = this.sql.exec("PRAGMA table_info(devices)").toArray().map((c) => c.name);
    if (!dcols9.includes("mod_force")) this.sql.exec("ALTER TABLE devices ADD COLUMN mod_force TEXT");
    const icols = this.sql.exec("PRAGMA table_info(invites)").toArray().map((c) => c.name);
    if (!icols.includes("mod_used")) this.sql.exec("ALTER TABLE invites ADD COLUMN mod_used INTEGER");
    // v10: phones ask for access by themselves; the owner approves or denies in the dashboard. The key is only
    // made when the approved phone picks it up (so it's never stored, only its hash in devices).
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS access_requests (
        id TEXT PRIMARY KEY, poll_hash TEXT NOT NULL, name TEXT, app TEXT, created INTEGER NOT NULL, seen INTEGER,
        status TEXT NOT NULL DEFAULT 'pending', level TEXT, max_servers INTEGER, daily_limit INTEGER, decided INTEGER);
    `);
    // v11: the App ID each app shows in its Settings ("MC-XXXX-XXXX"), so the owner can tell who is who.
    const rcols = this.sql.exec("PRAGMA table_info(access_requests)").toArray().map((c) => c.name);
    if (!rcols.includes("app_id")) this.sql.exec("ALTER TABLE access_requests ADD COLUMN app_id TEXT");
    const dcols11 = this.sql.exec("PRAGMA table_info(devices)").toArray().map((c) => c.name);
    if (!dcols11.includes("app_id")) this.sql.exec("ALTER TABLE devices ADD COLUMN app_id TEXT");
    // v12: Google Play subscriptions. plan = "free" (owner gave access) or "sub" (paid). sub_token is the Play purchase
    // token (needed to ask Google again when the paid time ends), sub_until = end of the paid time.
    const dcols12 = this.sql.exec("PRAGMA table_info(devices)").toArray().map((c) => c.name);
    if (!dcols12.includes("plan")) {
      this.sql.exec("ALTER TABLE devices ADD COLUMN plan TEXT NOT NULL DEFAULT 'free'");
      this.sql.exec("ALTER TABLE devices ADD COLUMN sub_hash TEXT");
      this.sql.exec("ALTER TABLE devices ADD COLUMN sub_token TEXT");
      this.sql.exec("ALTER TABLE devices ADD COLUMN sub_until INTEGER");
      this.sql.exec("ALTER TABLE devices ADD COLUMN sub_checked INTEGER");
    }
    this.sql.exec("CREATE INDEX IF NOT EXISTS devices_sub ON devices(sub_hash)");
    this.sql.exec("CREATE INDEX IF NOT EXISTS requests_app ON access_requests(app_id)");
    // First start with v4: the servers watched so far are the owner's.
    if (!this.sql.exec("SELECT COUNT(*) AS n FROM device_servers").one().n)
      this.sql.exec("INSERT OR IGNORE INTO device_servers(device, address) SELECT ?, address FROM servers", OWNER);
    this.devPending = new Map(); // "device|day|kind" -> requests not yet saved
    this.devFlushed = 0;
  }

  // ---------- per-phone request counts (kept in memory, saved now and then to save row writes) ----------

  countDevice(id, kind, now) {
    const k = `${id}|${dayOf(now)}|${kind}`;
    this.devPending.set(k, (this.devPending.get(k) || 0) + 1);
    let total = 0;
    for (const v of this.devPending.values()) total += v;
    if (total >= USAGE_FLUSH || now - this.devFlushed >= 60_000) this.flushDevices(now);
  }

  flushDevices(now) {
    for (const [k, n] of this.devPending) {
      const [device, day, kind] = k.split("|");
      this.sql.exec("INSERT INTO device_usage(device, day, kind, n) VALUES(?,?,?,?) " +
        "ON CONFLICT(device, day, kind) DO UPDATE SET n = n + excluded.n", device, day, kind, n);
    }
    this.devPending.clear();
    this.devFlushed = now;
    this.sql.exec("DELETE FROM device_usage WHERE day < ?", dayOf(now - 30 * 86_400_000));
  }

  /** Requests per day for one phone, saved plus not yet saved: {day: {kind: n}}. */
  deviceDays(id) {
    const out = {};
    const add = (day, kind, n) => { (out[day] ||= {})[kind] = ((out[day] || {})[kind] || 0) + n; };
    for (const r of this.sql.exec("SELECT day, kind, n FROM device_usage WHERE device=?", id).toArray()) add(r.day, r.kind, r.n);
    for (const [k, n] of this.devPending) {
      const [device, day, kind] = k.split("|");
      if (device === id) add(day, kind, n);
    }
    return out;
  }

  deviceToday(id, now) {
    const d = this.deviceDays(id)[dayOf(now)] || {};
    return Object.values(d).reduce((a, b) => a + b, 0);
  }

  // ---------- phones that used an access code ----------

  /** The phone with this key hash, or null. Updates its "last seen" and app version now and then. */
  device(hash, now, app) {
    const d = this.sql.exec("SELECT * FROM devices WHERE key_hash=? OR mod_hash=?", hash, hash).toArray()[0] || null;
    if (!d) return null;
    d.client = d.mod_hash === hash ? "mod" : "app";
    const [seen, ver, col] = d.client === "mod" ? [d.mod_seen, d.mod_app, "mod_"] : [d.seen, d.app, ""];
    if (now - (seen || 0) >= DEVICE_TOUCH_MS || (app && app !== ver))
      this.sql.exec(`UPDATE devices SET ${col}seen=?, ${col}app=COALESCE(?, ${col}app) WHERE id=?`, now, app || null, d.id);
    return d;
  }

  /** The owner's overrides for a chat mod's allowread / allowreply: true / false, or null = the player decides. */
  static modForce(d) {
    const f = d.mod_force ? JSON.parse(d.mod_force) : {};
    return { read: typeof f.read === "boolean" ? f.read : null, reply: typeof f.reply === "boolean" ? f.reply : null };
  }

  /** What this phone may do, for the app's Settings. */
  static me(d, used) {
    return {
      name: d.name, level: d.level, maxServers: d.max_servers, dailyLimit: d.daily_limit,
      usedToday: used, paused: !!d.paused, chat: d.level !== "play", send: d.level === "full",
      ver: d.ver || 1, settings: d.push ? JSON.parse(d.push) : {}, mod: !!d.mod_hash,
      plan: d.plan || "free", subUntil: d.plan === "sub" ? d.sub_until || 0 : null,
    };
  }

  /** Credits for the hidden page, sent with access (only when something changed). */
  credits() {
    return this.sql.exec("SELECT color, name, role, note FROM credits ORDER BY pos").toArray();
  }

  /**
   * Replaces the credits: [{color "#RRGGBB", name, role, note}], in page order. Write only (never read back by
   * the dashboard). Every phone's change number goes up, so each phone gets them once on its next sync.
   */
  setCredits(items, now) {
    this.bump(now);
    this.sql.exec("DELETE FROM credits");
    let pos = 0;
    for (const it of Array.isArray(items) ? items.slice(0, CREDITS_MAX) : []) {
      const color = cleanHex(it && it.color);
      const name = String((it && it.name) || "").trim().slice(0, 40);
      if (!color || !name) continue;
      const text = (k, n) => String((it && it[k]) || "").trim().slice(0, n) || null;
      this.sql.exec("INSERT INTO credits(pos, color, name, role, note) VALUES(?,?,?,?,?)",
        pos++, color, name, text("role", 60), text("note", 160));
    }
    this.sql.exec("UPDATE devices SET ver = ver + 1");
    return { ok: true };
  }

  /**
   * One call per request from a phone, so checking its key costs no extra request.
   * op: me, servers (args = address list), sessions (args = cursor), usage, chatGet (args = {after, fast, every}),
   * chatSend (args = body).
   */
  asDevice(hash, op, args, now, app) {
    this.bump(now);
    const d = this.device(hash, now, app);
    if (!d) return { error: "This access was removed. Request access again in the app.", status: 401, gone: true };
    const mod = d.client === "mod";
    // Old app versions (MC Status before BlockPulse 2.5.1) are cut off, even with a working key. The chat mod isn't.
    if (!mod && !versionAtLeast(app, MIN_REQUEST_APP))
      return { error: "This version is no longer supported. Install BlockPulse from Google Play.", status: 426 };
    // Usage is counted per user (phone + chat mod together); "mod" = posts from the chat mod.
    const kind = mod ? "mod" : op.startsWith("chat") ? "chat" : op === "sessions" ? "sync" : "other";
    this.countDevice(d.id, kind, now);
    const used = this.deviceToday(d.id, now);
    if (op === "me") return Tracker.me(d, used);
    if (op === "deleteMe") return this.removeDevice(d.id, now);
    if (d.paused) return { error: "The owner paused this access.", status: 403 };
    // A paid user past the end of the paid time: ask Google again (renewals move the end date), at most every 30 min.
    if (!mod && d.plan === "sub" && now > (d.sub_until || 0)) {
      const ask = now - (d.sub_checked || 0) >= SUB_RECHECK_MS && d.sub_token;
      if (ask) this.sql.exec("UPDATE devices SET sub_checked=? WHERE id=?", now, d.id);
      return { error: "Your subscription has ended. Subscribe again in Settings.", status: 402,
        recheck: ask ? { id: d.id, token: d.sub_token } : null };
    }
    if (d.daily_limit > 0 && used > d.daily_limit)
      return { error: "This phone reached its daily request limit. It resets at midnight UTC.", status: 429 };
    // The chat mod may only post chat (needs chat access); the phone may never post chat as the mod.
    if (mod !== (op === "chatPost")) return { error: mod ? "A chat mod key can only send chat." : "Not allowed with this key.", status: 403 };
    if (mod) {
      if (d.level === "play") return { error: "This access doesn't include game chat. Ask the owner for chat access.", status: 403 };
      const r = this.chatPost(args, now, true, d.level === "full", d.id);
      // The owner's overrides for this mod's switches ride along with every answer (no extra requests).
      return { ...r, force: Tracker.modForce(d) };
    }
    if (op === "servers") {
      if (args.length > d.max_servers)
        return { error: `This phone can track at most ${d.max_servers} server(s). Turn off history for some.`, status: 400 };
      return this.setServers(args, d.id, true);
    }
    if (op === "sessions") {
      const r = this.sessions(args.cursor, this.serversOf(d.id), true);
      // Owner changed something since this phone last synced: hand over the new access and settings once.
      const have = Number(args.ver) || 0;
      if (have !== (d.ver || 1)) r.access = { ...Tracker.me(d, used), credits: this.credits() };
      else if (have !== d.acked) this.sql.exec("UPDATE devices SET acked=? WHERE id=?", have, d.id);
      return r;
    }
    if (op === "usage") return this.usage(now, true);
    if (op === "modCode") return this.modCode(d, now);
    if (op === "chatGet") {
      if (d.level === "play") return { error: CHAT_NOT_ALLOWED, status: 403 };
      return this.chatGet(args.after, now, args.fast, args.every, true, d.id);
    }
    if (op === "chatSend") {
      if (d.level !== "full") return { error: "This access can read chat but not send.", status: 403 };
      if (!d.mod_hash) return { error: "Your chat mod isn't linked yet. In the app, tap Link chat mod.", status: 400 };
      const r = this.chatSend(args, now, true, d.id);
      return r.error ? { ...r, status: 400 } : r;
    }
    return { error: "Not found", status: 404 };
  }

  serversOf(id) {
    return new Set(this.sql.exec("SELECT address FROM device_servers WHERE device=?", id).toArray().map((r) => r.address));
  }

  /**
   * Swaps a code for a key. Each code works once for the phone app and once for the chat mod (client "mod");
   * both keys belong to the same user, so the dashboard shows one entry with their usage together.
   */
  redeem(code, keyHash, name, now, app, client) {
    this.bump(now);
    const isMod = client === "mod";
    const c = cleanCode(code);
    const inv = c ? this.sql.exec("SELECT * FROM invites WHERE replace(code,'-','')=?", c).toArray()[0] : null;
    if (!inv || inv.note !== "(mod link)") return { error: "That code doesn't work. In the app, tap Link chat mod for a new one.", status: 403 };
    const where = isMod ? "the chat mod" : "an app";
    if (isMod ? inv.mod_used : inv.used)
      return { error: `That code was already used by ${where}. Ask the owner for a new one.`, status: 403 };
    if (inv.expires < now) return { error: "That code has expired. Ask the owner for a new one.", status: 403 };
    let d = inv.device ? this.sql.exec("SELECT * FROM devices WHERE id=?", inv.device).toArray()[0] : null;
    if (inv.device && !d) return { error: "That code was cancelled. Ask the owner for a new one.", status: 403 };
    if (isMod && (d ? d.level : inv.level) === "play")
      return { error: "This access code is for playtime only, not game chat. Ask the owner for chat access.", status: 403 };
    if (!d) {
      if (this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n >= DEVICE_MAX)
        return { error: "The tracker is full. Ask the owner to remove an old user.", status: 403 };
      const id = "d" + b64url(crypto.getRandomValues(new Uint8Array(6)));
      const label = inv.note || (!isMod && String(name || "").slice(0, 40)) || (isMod ? "PC" : "Phone");
      this.sql.exec("INSERT INTO devices(id, key_hash, name, level, max_servers, daily_limit, created, seen, app) VALUES(?,?,?,?,?,?,?,?,?)",
        id, isMod ? noKey() : keyHash, label, inv.level, inv.max_servers, inv.daily_limit, now, isMod ? null : now, isMod ? null : app || null);
      d = { id };
    } else if (!isMod) {
      this.sql.exec("UPDATE devices SET key_hash=?, seen=?, app=? WHERE id=?", keyHash, now, app || null, d.id);
    }
    if (isMod) {
      this.sql.exec("UPDATE devices SET mod_hash=?, mod_seen=?, mod_app=? WHERE id=?", keyHash, now, app || null, d.id);
      this.sql.exec("UPDATE invites SET mod_used=?, device=? WHERE code=?", now, d.id, inv.code);
    } else {
      this.sql.exec("UPDATE invites SET used=?, device=? WHERE code=?", now, d.id, inv.code);
    }
    d = this.sql.exec("SELECT * FROM devices WHERE id=?", d.id).one();
    return { ok: true, ...Tracker.me(d, this.deviceToday(d.id, now)), credits: isMod ? [] : this.credits() };
  }

  // ---------- access requests (no code: the phone asks, the owner approves) ----------

  requestAccess(pollHash, name, now, app, appId) {
    this.bump(now);
    this.sql.exec("DELETE FROM access_requests WHERE status='denied' AND created < ?", now - REQUEST_DAYS * 86_400_000);
    this.sql.exec("DELETE FROM access_requests WHERE status='pending' AND COALESCE(seen, created) < ?", now - REQUEST_IDLE_DAYS * 86_400_000);
    // One waiting request per App ID: asking again replaces the old one.
    if (appId) this.sql.exec("DELETE FROM access_requests WHERE app_id=? AND status='pending'", appId);
    const open = this.sql.exec("SELECT COUNT(*) AS n FROM access_requests WHERE status='pending'").one().n;
    if (open >= REQUEST_MAX) return { error: "The tracker has too many requests waiting. Try again later.", status: 429 };
    const id = "r" + b64url(crypto.getRandomValues(new Uint8Array(9)));
    this.sql.exec("INSERT INTO access_requests(id, poll_hash, name, app, created, seen, app_id) VALUES(?,?,?,?,?,?,?)",
      id, pollHash, String(name || "").trim().slice(0, 40) || "Phone", app || null, now, now, appId || null);
    return { id, status: "pending" };
  }

  /** The phone checking on its request. Approved: makes the device and returns its key hash slot (key made by the caller). */
  requestStatus(id, pollHash, keyHash, now, app) {
    this.bump(now);
    const r = this.sql.exec("SELECT * FROM access_requests WHERE id=?", String(id || "")).toArray()[0];
    if (!r || r.poll_hash !== pollHash) return { error: "No such request. Ask again.", status: 404, gone: true };
    if (r.status === "denied") {
      this.sql.exec("DELETE FROM access_requests WHERE id=?", r.id);
      return { status: "denied" };
    }
    if (r.status !== "approved") {
      this.sql.exec("UPDATE access_requests SET seen=?, app=? WHERE id=?", now, app || r.app, r.id);
      return { status: "pending" };
    }
    if (this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n >= DEVICE_MAX)
      return { status: "pending" }; // tracker full: stays approved, picked up once there's room
    const did = "d" + b64url(crypto.getRandomValues(new Uint8Array(6)));
    this.sql.exec("INSERT INTO devices(id, key_hash, name, level, max_servers, daily_limit, created, seen, app, app_id) VALUES(?,?,?,?,?,?,?,?,?,?)",
      did, keyHash, r.name || "Phone", r.level || "play", r.max_servers ?? DEVICE_SERVERS, r.daily_limit || 0, now, now, app || r.app || null, r.app_id || null);
    this.sql.exec("DELETE FROM access_requests WHERE id=?", r.id); // the key is handed over once only
    const d = this.sql.exec("SELECT * FROM devices WHERE id=?", did).one();
    return { status: "approved", ...Tracker.me(d, 0), credits: this.credits() };
  }

  /** The phone drops its own waiting request (Delete my cloud data). */
  cancelRequest(id, pollHash, now) {
    this.bump(now);
    const r = this.sql.exec("SELECT id, poll_hash FROM access_requests WHERE id=?", String(id || "")).toArray()[0];
    if (r && r.poll_hash === pollHash) this.sql.exec("DELETE FROM access_requests WHERE id=?", r.id);
    return { ok: true };
  }

  // ---------- Google Play subscriptions ----------

  /** Room for one more user? (Subscribe is greyed out otherwise, so nobody pays for nothing.) */
  plan(now) {
    this.bump(now);
    const n = this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n;
    // Also room for a new user's servers: the free Cloudflare plan pings at most TOTAL_SERVERS servers a minute.
    const watched = this.sql.exec("SELECT COUNT(DISTINCT address) AS n FROM device_servers").one().n;
    return { open: n < DEVICE_MAX && watched + DEVICE_SERVERS <= TOTAL_SERVERS };
  }

  /**
   * A purchase Google confirmed as paid up (checked by the caller). Finds the user it belongs to (same purchase,
   * the older purchase it replaces, or the phone's current key), else makes a new user. The phone gets a new key
   * each time (the old one stops working), so a reinstalled phone takes its subscription with it.
   * v = {active, until, linked, test} from play.js; hashes are SHA-256 of the tokens.
   */
  subscribe(v, token, tokenHash, linkedHash, keyHash, currentHash, appId, name, now, app) {
    this.bump(now);
    if (!v.active) return { error: "This subscription isn't active. Check Google Play > Subscriptions.", status: 402 };
    const find = (sql, ...args) => this.sql.exec(sql, ...args).toArray()[0] || null;
    let d = find("SELECT * FROM devices WHERE sub_hash=?", tokenHash) ||
      (linkedHash && find("SELECT * FROM devices WHERE sub_hash=?", linkedHash)) ||
      (currentHash && find("SELECT * FROM devices WHERE key_hash=?", currentHash));
    if (d) {
      this.sql.exec("UPDATE devices SET plan='sub', sub_hash=?, sub_token=?, sub_until=?, sub_checked=?, key_hash=?, seen=?, " +
        "app=COALESCE(?, app), app_id=COALESCE(?, app_id), ver=ver+1 WHERE id=?",
        tokenHash, token, v.until, now, keyHash, now, app || null, appId || null, d.id);
    } else {
      if (this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n >= DEVICE_MAX)
        return { error: "The tracker is full right now. Cancel in Google Play for a refund, or try again later.", status: 503 };
      const did = "d" + b64url(crypto.getRandomValues(new Uint8Array(6)));
      // Subscribers get playtime + game chat (full), on the usual number of servers. The owner can change it per user.
      this.sql.exec("INSERT INTO devices(id, key_hash, name, level, max_servers, daily_limit, created, seen, app, app_id, " +
        "plan, sub_hash, sub_token, sub_until, sub_checked) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        did, keyHash, String(name || "").trim().slice(0, 40) || "Phone", "full", DEVICE_SERVERS, 0, now, now, app || null,
        appId || null, "sub", tokenHash, token, v.until, now);
      d = { id: did };
    }
    if (appId) this.sql.exec("DELETE FROM access_requests WHERE app_id=? AND status<>'approved'", appId); // no need to wait any more
    const fresh = this.sql.exec("SELECT * FROM devices WHERE id=?", d.id).one();
    return { ok: true, ...Tracker.me(fresh, this.deviceToday(fresh.id, now)), credits: this.credits() };
  }

  /** Google answered again for a subscription past its end: renewed (new end date) or really over. */
  renewed(id, v, now) {
    this.bump(now);
    if (v.active) this.sql.exec("UPDATE devices SET sub_until=?, sub_checked=?, ver=ver+1 WHERE id=? AND plan='sub'", v.until, now, id);
    return { ok: true, active: !!v.active };
  }

  decideRequest(id, body, now) {
    this.bump(now);
    const r = this.sql.exec("SELECT * FROM access_requests WHERE id=?", id).toArray()[0];
    if (!r) return { error: "That request is gone.", status: 404 };
    if (!body.approve) {
      this.sql.exec("UPDATE access_requests SET status='denied', decided=? WHERE id=?", now, id);
      return { ok: true };
    }
    const level = LEVELS.includes(body.level) ? body.level : "play";
    const max = clampInt(body.maxServers, 0, TOTAL_SERVERS, level === "full" ? MAX_SERVERS : DEVICE_SERVERS);
    const limit = clampInt(body.dailyLimit, 0, DAILY_LIMIT, 0);
    const name = String(body.name || "").trim().slice(0, 40) || r.name;
    this.sql.exec("UPDATE access_requests SET status='approved', level=?, max_servers=?, daily_limit=?, name=?, decided=? WHERE id=?",
      level, max, limit, name, now, id);
    return { ok: true };
  }

  /** A one-time code the user types into their chat mod (/mcserverstatus key ...), so no code is made by hand. */
  modCode(d, now) {
    if (d.level === "play") return { error: "This access doesn't include game chat.", status: 403 };
    this.sql.exec("DELETE FROM invites WHERE device=? AND mod_used IS NULL AND note='(mod link)'", d.id);
    for (let i = 0; i < 5; i++) {
      const code = newCode();
      if (this.sql.exec("SELECT 1 FROM invites WHERE code=?", code).toArray().length) continue;
      const expires = now + 86_400_000;
      // Already "used" by the app, so it only works for the chat mod, and only for this user.
      this.sql.exec("INSERT INTO invites(code, note, level, max_servers, daily_limit, created, expires, used, device) VALUES(?,?,?,?,?,?,?,?,?)",
        code, "(mod link)", d.level, d.max_servers, d.daily_limit, now, expires, now, d.id);
      return { code, expires };
    }
    return { error: "Try again.", status: 500 };
  }

  // ---------- owner's dashboard (ADMIN secret) ----------

  adminList(now) {
    this.bump(now);
    this.sql.exec("DELETE FROM invites WHERE used IS NULL AND expires < ?", now - 30 * 86_400_000);
    const servers = this.sql.exec("SELECT device, address FROM device_servers ORDER BY address").toArray();
    const days = [...Array(7)].map((_, i) => dayOf(now - (6 - i) * 86_400_000));
    const sum = (o) => Object.values(o || {}).reduce((a, b) => a + b, 0);
    return {
      now,
      usage: this.usage(now, true),
      maxServers: TOTAL_SERVERS,
      watched: [...new Set(servers.map((s) => s.address))].length,
      ownerServers: servers.filter((s) => s.device === OWNER).map((s) => s.address),
      requests: this.sql.exec(
        "SELECT id, name, app, app_id AS appId, created, seen, status FROM access_requests WHERE status<>'denied' ORDER BY created DESC").toArray(),
      devices: this.sql.exec("SELECT * FROM devices ORDER BY created").toArray().map((d) => {
        const per = this.deviceDays(d.id);
        const daily = days.map((day) => sum(per[day]));
        const today = per[days[6]] || {};
        return {
          id: d.id, appId: d.app_id || null, name: d.name, level: d.level, maxServers: d.max_servers, dailyLimit: d.daily_limit,
          paused: !!d.paused, created: d.created, plan: d.plan || "free", subUntil: d.plan === "sub" ? d.sub_until || 0 : null,
          hasApp: !String(d.key_hash).startsWith("none:"), seen: d.seen, app: d.app,
          hasMod: !!d.mod_hash, modSeen: d.mod_seen, modApp: d.mod_app, modToday: today.mod || 0,
          modRead: Tracker.modForce(d).read, modReply: Tracker.modForce(d).reply,
          delivered: (d.acked || 0) === (d.ver || 1), // the phone has the latest changes (settings are never sent back)
          servers: servers.filter((s) => s.device === d.id).map((s) => s.address),
          today: sum(today), chatToday: today.chat || 0, syncToday: today.sync || 0,
          week: daily.reduce((a, b) => a + b, 0), days: daily,
        };
      }),
    };
  }

  /** Changes one phone: {name, level, maxServers, dailyLimit, paused, resetCount}. Lowering max drops extra servers. */
  /**
   * Changes one phone: {name, level, maxServers, dailyLimit, paused, resetCount, settings}.
   * settings = values the phone must use ({sync, chatSpeed, chatIdle}; null = the phone chooses). The dashboard
   * never reads them back; the phone gets them with its next sync. Lowering max drops extra servers.
   */
  editDevice(id, body, now) {
    this.bump(now);
    const d = this.sql.exec("SELECT * FROM devices WHERE id=?", id).toArray()[0];
    if (!d) return { error: "That phone is gone.", status: 404 };
    const name = body.name !== undefined ? String(body.name || "").trim().slice(0, 40) || d.name : d.name;
    const level = LEVELS.includes(body.level) ? body.level : d.level;
    const max = clampInt(body.maxServers, 0, TOTAL_SERVERS, d.max_servers);
    const limit = clampInt(body.dailyLimit, 0, DAILY_LIMIT, d.daily_limit);
    const paused = body.paused !== undefined ? (body.paused ? 1 : 0) : d.paused;
    const push = body.settings !== undefined ? cleanSettings(body.settings) : d.push;
    // Overrides for the chat mod's switches: modRead / modReply = true, false, or null (the player decides).
    if (body.modRead !== undefined || body.modReply !== undefined) {
      const f = Tracker.modForce(d);
      const pick = (v, old) => (v === undefined ? old : typeof v === "boolean" ? v : null);
      const next = { read: pick(body.modRead, f.read), reply: pick(body.modReply, f.reply) };
      this.sql.exec("UPDATE devices SET mod_force=? WHERE id=?", JSON.stringify(next), id);
    }
    // The owner can make any user free (no subscription needed any more). Making someone a subscriber only happens
    // through a real Google Play purchase.
    if (body.plan === "free" && d.plan !== "free") {
      this.sql.exec("UPDATE devices SET plan='free', sub_hash=NULL, sub_token=NULL, sub_until=NULL, ver=ver+1 WHERE id=?", id);
    }
    const changed = name !== d.name || level !== d.level || max !== d.max_servers || limit !== d.daily_limit ||
      paused !== d.paused || push !== d.push;
    this.sql.exec("UPDATE devices SET name=?, level=?, max_servers=?, daily_limit=?, paused=?, push=?, ver=ver+? WHERE id=?",
      name, level, max, limit, paused, push, changed ? 1 : 0, id);
    const mine = [...this.serversOf(id)].sort();
    if (mine.length > max) {
      for (const a of mine.slice(max)) this.sql.exec("DELETE FROM device_servers WHERE device=? AND address=?", id, a);
      this.applyServers();
    }
    if (body.unlink === "mod" || body.unlink === "app") {
      const fresh = this.sql.exec("SELECT key_hash, mod_hash FROM devices WHERE id=?", id).one();
      const appLeft = body.unlink === "mod" && !String(fresh.key_hash).startsWith("none:");
      const modLeft = body.unlink === "app" && !!fresh.mod_hash;
      if (!appLeft && !modLeft) return this.removeDevice(id, now); // nothing left: remove the user
      if (body.unlink === "mod") {
        this.sql.exec("UPDATE devices SET mod_hash=NULL, mod_seen=NULL, mod_app=NULL WHERE id=?", id);
        this.sql.exec("DELETE FROM chat_games WHERE ch=?", id);                       // game no longer connected
        this.sql.exec("UPDATE chat_out SET status='failed', note='Chat mod removed' WHERE ch=? AND status='pending'", id);
      }
      else {
        this.sql.exec("UPDATE devices SET key_hash=?, seen=NULL, app=NULL WHERE id=?", noKey(), id);
        this.sql.exec("DELETE FROM device_servers WHERE device=?", id); // servers belong to the phone
        this.applyServers();
      }
    }
    if (body.resetCount) {
      const day = dayOf(now);
      this.sql.exec("DELETE FROM device_usage WHERE day=? AND device=?", day, id);
      for (const k of [...this.devPending.keys()]) if (k.startsWith(`${id}|${day}|`)) this.devPending.delete(k);
    }
    return { ok: true };
  }

  removeDevice(id, now) {
    this.bump(now);
    this.sql.exec("DELETE FROM devices WHERE id=?", id);
    this.sql.exec("DELETE FROM device_servers WHERE device=?", id);
    this.sql.exec("DELETE FROM device_usage WHERE device=?", id);
    for (const t of ["chat", "chat_out", "chat_games"]) this.sql.exec(`DELETE FROM ${t} WHERE ch=?`, id);
    for (const k of [...this.devPending.keys()]) if (k.startsWith(`${id}|`)) this.devPending.delete(k);
    this.applyServers();
    return { ok: true };
  }

  // ---------- owner's dashboard: one user's game chat (through that user's own chat mod) ----------

  /** The user's chat, as their own app sees it. Only what their mod chose to share (allowread on the PC). */
  adminChatGet(id, after, now, fast) {
    this.bump(now);
    const d = this.sql.exec("SELECT id, mod_hash FROM devices WHERE id=?", id).toArray()[0];
    if (!d) return { error: "That user is gone.", status: 404 };
    if (!d.mod_hash) return { error: "This user has no chat mod linked.", status: 400 };
    return this.chatGet(after, now, fast, 2000, true, id);
  }

  /**
   * Sends a line or /command in game through this user's mod, marked as from the owner: the mod shows the
   * player a note each time. The player's own allowreply switch on the PC still decides if it is sent.
   */
  adminChatSend(id, body, now) {
    this.bump(now);
    const d = this.sql.exec("SELECT id, mod_hash FROM devices WHERE id=?", id).toArray()[0];
    if (!d) return { error: "That user is gone.", status: 404 };
    if (!d.mod_hash) return { error: "This user has no chat mod linked.", status: 400 };
    const r = this.chatSend(body, now, true, id, "owner");
    return r.error ? { ...r, status: 400 } : r;
  }

  // ---------- game chat ----------

  // ---------- daily usage (every RPC call into this object is one billed request) ----------

  bump(now = Date.now()) {
    const day = new Date(now).toISOString().slice(0, 10);
    if (this.usageDay && this.usageDay !== day) this.flushUsage(now);
    this.usageDay = day;
    this.usagePending++;
    if (this.devPending && this.devPending.size && now - this.devFlushed >= 60_000) this.flushDevices(now);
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

  usage(now, counted = false) {
    if (!counted) this.bump(now);
    const today = new Date(now).toISOString().slice(0, 10);
    const yest = new Date(now - 86_400_000).toISOString().slice(0, 10);
    const get = (d) => (this.sql.exec("SELECT requests FROM usage WHERE day=?", d).toArray()[0] || { requests: 0 }).requests
      + (this.usageDay === d ? this.usagePending : 0);
    const reset = Date.UTC(new Date(now).getUTCFullYear(), new Date(now).getUTCMonth(), new Date(now).getUTCDate() + 1);
    return { today: get(today), yesterday: get(yest), limit: DAILY_LIMIT, resetsAt: reset, now };
  }

  /** From the chat mod. send = it may pick up app messages (owner token, or a mod key at level full). */
  chatPost(body, now, counted = false, send = true, ch = OWNER) {
    if (!counted) this.bump(now);
    const server = String((body && body.server) || "").slice(0, 255) || null;
    const player = String((body && body.player) || "").slice(0, 32) || null;
    const lines = Array.isArray(body && body.lines) ? body.lines.slice(-CHAT_MAX_BATCH) : [];
    for (const l of lines) {
      const text = String((l && l.text) || "").slice(0, CHAT_MAX_TEXT);
      if (!text.trim()) continue;
      const t = Number.isFinite(l.t) && Math.abs(l.t - now) < 86_400_000 ? Math.round(l.t) : now;
      const sender = l.from ? String(l.from).slice(0, 32) : null;
      this.sql.exec("INSERT INTO chat(ch, t, server, sender, text) VALUES(?,?,?,?,?)", ch, t, server, sender, text);
    }
    const g = this.sql.exec("SELECT seen, server, player, app_seen, app_every FROM chat_games WHERE ch=?", ch).toArray()[0];
    if (!g || g.server !== server || g.player !== player || now - (g.seen || 0) >= TOUCH_MS) this.sql.exec(
      "INSERT INTO chat_games(ch, seen, server, player) VALUES(?,?,?,?) " +
      "ON CONFLICT(ch) DO UPDATE SET seen=excluded.seen, server=excluded.server, player=excluded.player",
      ch, now, server, player);
    const watching = !!(g && g.app_seen && now - g.app_seen < WATCH_MS);
    // Keep this user's newest CHAT_KEEP lines (by index, reading only the rows it deletes).
    if (lines.length) {
      const cut = this.sql.exec("SELECT id FROM chat WHERE ch=? ORDER BY id DESC LIMIT 1 OFFSET ?", ch, CHAT_KEEP).toArray()[0];
      if (cut) this.sql.exec("DELETE FROM chat WHERE ch=? AND id <= ?", ch, cut.id);
    }
    // Results for app messages the mod handled.
    const done = Array.isArray(body && body.done) ? body.done.slice(0, 20) : [];
    for (const d of done) {
      if (!d || !Number.isInteger(d.id)) continue;
      this.sql.exec("UPDATE chat_out SET status=?, done_t=?, note=? WHERE id=? AND ch=? AND status='pending'",
        d.ok ? "sent" : "failed", now, d.note ? String(d.note).slice(0, 200) : null, d.id, ch);
    }
    this.expireOut(now);
    if (!send) // the user's own app can't send at this level: tell it straight away instead of letting it time out
      this.sql.exec("UPDATE chat_out SET status='failed', done_t=?, note=? WHERE ch=? AND status='pending' AND by IS NULL", now, MOD_NO_SEND, ch);
    // "by" = "owner" for messages typed in the owner's dashboard: the mod shows the player a note when it sends one.
    const outbox = this.sql.exec(
      "SELECT id, server, text, by FROM chat_out WHERE ch=? AND status='pending' ORDER BY id LIMIT ?", ch, OUT_MAX_PENDING).toArray()
      .map((o) => (o.by ? o : { id: o.id, server: o.server, text: o.text }));
    return { ok: true, outbox, watching, every: watching ? g.app_every || 1000 : null };
  }

  expireOut(now) {
    this.sql.exec("UPDATE chat_out SET status='expired', done_t=? WHERE status='pending' AND t < ?", now, now - OUT_EXPIRE_MS);
  }

  /** A chat line or /command from the app, to be sent in game by the mod. */
  chatSend(body, now, counted = false, ch = OWNER, by = null) {
    if (!counted) this.bump(now);
    // Drop control characters and the section sign: Minecraft kicks players who send them.
    const text = String((body && body.text) || "").replace(/\u00a7./g, "").replace(/[\u0000-\u001f\u007f\u00a7]/g, "").trim();
    const server = String((body && body.server) || "").trim().toLowerCase().slice(0, 255);
    if (!text) return { error: "Type a message first." };
    if (text.length > OUT_MAX_TEXT) return { error: `Messages can be at most ${OUT_MAX_TEXT} characters.` };
    if (!server) return { error: "The game isn't in a server right now." };
    this.expireOut(now);
    const pending = this.sql.exec("SELECT COUNT(*) AS n FROM chat_out WHERE ch=? AND status='pending'", ch).one().n;
    if (pending >= OUT_MAX_PENDING) return { error: "Still sending your earlier messages. Wait a moment." };
    this.sql.exec("INSERT INTO chat_out(ch, t, server, text, status, by) VALUES(?,?,?,?,'pending',?)", ch, now, server, text, by);
    const id = this.sql.exec("SELECT MAX(id) AS m FROM chat_out WHERE ch=?", ch).one().m;
    const cut = this.sql.exec("SELECT id FROM chat_out WHERE ch=? ORDER BY id DESC LIMIT 1 OFFSET ?", ch, OUT_KEEP).toArray()[0];
    if (cut) this.sql.exec("DELETE FROM chat_out WHERE ch=? AND id <= ?", ch, cut.id);
    return { ok: true, id };
  }

  chatGet(after, now, fast, every, counted = false, ch = OWNER) {
    if (!counted) this.bump(now);
    const a = Number(after) || 0;
    const lines = this.sql.exec(
      "SELECT id, t, server, sender, text FROM chat WHERE ch=? AND id > ? ORDER BY id DESC LIMIT ?", ch, a, CHAT_KEEP)
      .toArray().reverse()
      .map((r) => ({ id: r.id, t: r.t, server: r.server, from: r.sender, text: r.text }));
    const g = this.sql.exec("SELECT seen, server, player, app_seen, app_every FROM chat_games WHERE ch=?", ch).toArray()[0] || null;
    const ev = Math.min(10_000, Math.max(1_000, Number(every) || 1_000));
    // Tell the mod the Chat screen is open, so it checks in every second.
    if (fast && !g) this.sql.exec("INSERT INTO chat_games(ch, app_seen, app_every) VALUES(?,?,?)", ch, now, ev);
    else if (fast && (now - (g.app_seen || 0) >= TOUCH_MS || g.app_every !== ev))
      this.sql.exec("UPDATE chat_games SET app_seen=?, app_every=? WHERE ch=?", now, ev, ch);
    this.expireOut(now);
    const outbox = this.sql.exec(
      "SELECT id, t, text, status, done_t, note, by FROM chat_out WHERE ch=? ORDER BY id DESC LIMIT 5", ch).toArray()
      .map((r) => ({ id: r.id, t: r.t, text: r.text, status: r.status, doneT: r.done_t, note: r.note, by: r.by || null }));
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
  setServers(addresses, device = OWNER, counted = false) {
    if (!counted) this.bump();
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
  sessions(cursor, only = null, counted = false) {
    if (!counted) this.bump();
    const [cs, ci] = String(cursor || "0.0").split(".").map((x) => Number(x) || 0);
    const servers = new Map(this.sql.exec("SELECT * FROM servers").toArray().map((s) => [s.address, s]));
    const rows = this.sql.exec(
      "SELECT * FROM sessions WHERE seq > ? OR (seq = ? AND id > ?) ORDER BY seq, id LIMIT ?", cs, cs, ci, PAGE,
    ).toArray();
    const open = this.sql.exec("SELECT * FROM sessions WHERE open=1").toArray();
    const out = new Map();
    // A phone only gets the servers it asked for. Everyone shares one copy of each server's data.
    for (const r of [...rows, ...open]) if (!only || only.has(r.address)) out.set(r.id, r);
    const last = rows[rows.length - 1];
    return {
      now: Date.now(),
      cursor: last ? `${last.seq}.${last.id}` : `${cs}.${ci}`,
      more: rows.length === PAGE,
      servers: [...servers.values()].filter((s) => !only || only.has(s.address)).map((s) => ({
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
  new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json", "cache-control": "no-store" } });

function bearer(req) {
  return (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "").trim();
}

/** Constant-time compare with a secret. False if the secret isn't set or is too short. */
function same(got, secret) {
  if (!secret || secret.length < 16 || !got) return false;
  const enc = new TextEncoder();
  const a = enc.encode(got), b = enc.encode(secret);
  return a.byteLength === b.byteLength && crypto.subtle.timingSafeEqual(a, b);
}

/** Answer from a Durable Object call: {error, status} becomes an error response. */
const reply = (r) => (r && r.error ? json({ error: r.error, gone: !!r.gone }, r.status || 400) : json(r));

/** App version the phone reports (shown in the dashboard). Short and plain only. */
/** "2.5.1" >= "2.5"? Compares number by number; anything that isn't a plain version counts as too old. */
export function versionAtLeast(v, min) {
  if (!v || !/^\d+(\.\d+)*$/.test(v)) return false;
  const a = v.split(".").map(Number), b = min.split(".").map(Number);
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const x = a[i] || 0, y = b[i] || 0;
    if (x !== y) return x > y;
  }
  return true;
}

const appVersion = (req) => (req.headers.get("x-app-version") || "").replace(/[^0-9A-Za-z.\- ]/g, "").slice(0, 20) || null;

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const path = url.pathname;
    if (path === "/") return new Response("Tracker is running.\n");
    if (path === "/privacy") return new Response(privacyHtml(env), { headers: { "content-type": "text/html; charset=utf-8" } });
    if (!path.startsWith("/api/")) return new Response("Not found\n", { status: 404 });
    const now = Date.now();

    // Swap a one-time access code for this phone's own key. No token needed (that's the point).
    if (path === "/api/redeem" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      if (!body || !cleanCode(body.code)) return json({ error: "Type the access code." }, 400);
      // Phones never type codes any more (they ask, the owner approves). Only the chat mod uses a code:
      // the one-time link code its own user's phone made (Link chat mod).
      if (body.client !== "mod") return json({ error: "Access codes are no longer used. Update the app and request access." }, 410);
      const key = newDeviceKey();
      const r = await stub(env).redeem(body.code, await sha256(key), body.name, now, appVersion(req), body.client === "mod" ? "mod" : "app");
      return r.error ? reply(r) : json({ ...r, key });
    }

    // A new phone asking for access (no code). The owner approves it in the dashboard; only then does the phone
    // get a key, the next time it checks with its own secret "poll".
    if ((path === "/api/request" || path === "/api/request/status" || path === "/api/request/cancel") && req.method === "POST") {
      const body = await req.json().catch(() => null);
      const poll = String((body && body.poll) || "");
      if (poll.length < 24 || poll.length > 100) return json({ error: "Bad request." }, 400);
      // Old app versions (MC Status before BlockPulse 2.5.1) can no longer ask for access or pick up a key.
      if (path !== "/api/request/cancel" && !versionAtLeast(appVersion(req), MIN_REQUEST_APP))
        return json({ error: "This version can't request access any more. Install BlockPulse from Google Play." }, 426);
      const pollHash = await sha256(poll);
      if (path === "/api/request")
        return reply(await stub(env).requestAccess(pollHash, body.name, now, appVersion(req), cleanAppId(body.appId)));
      if (path === "/api/request/cancel") return reply(await stub(env).cancelRequest(body.id, pollHash, now));
      const key = newDeviceKey();
      const r = await stub(env).requestStatus(body.id, pollHash, await sha256(key), now, appVersion(req));
      return r.status === "approved" ? json({ ...r, key }) : reply(r);
    }

    const got = bearer(req);

    // Room for new subscribers? (The app greys out Subscribe when the tracker is full.)
    if (path === "/api/plan" && req.method === "GET") return reply(await stub(env).plan(now));

    // A Google Play subscription: checked with Google here, never trusted from the phone.
    if (path === "/api/subscribe" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      const token = String((body && body.purchaseToken) || "");
      if (token.length < 20 || token.length > 2000) return json({ error: "Bad request." }, 400);
      if (body.product && body.product !== PRODUCT) return json({ error: "Unknown subscription." }, 400);
      let v;
      try { v = await checkPurchase(env, token, now); } catch (e) { return json({ error: e.message }, e.status || 502); }
      const key = newDeviceKey();
      const current = got.startsWith("dk_") && got.length < 100 ? await sha256(got) : null;
      const r = await stub(env).subscribe(v, token, await sha256(token), v.linked ? await sha256(v.linked) : null,
        await sha256(key), current, cleanAppId(body.appId), body.name, now, appVersion(req));
      return r.error ? reply(r) : json({ ...r, key });
    }

    // Owner's dashboard app: only the ADMIN secret. It can't read sessions or chat, only manage access.
    if (path === "/api/admin" || path.startsWith("/api/admin/")) {
      if (!env.ADMIN || env.ADMIN.length < 16) return json({ error: "ADMIN secret is not set (use 16+ characters)." }, 503);
      if (!same(got, env.ADMIN)) return json({ error: "Wrong admin password." }, 401);
      const body = req.method === "POST" || req.method === "PATCH" ? (await req.json().catch(() => null)) || {} : {};
      const edit = req.method === "PATCH" || req.method === "POST"; // POST too: Android's HttpURLConnection can't send PATCH
      if (path === "/api/admin" && req.method === "GET") return reply(await stub(env).adminList(now));
      if (path === "/api/admin/credits" && req.method === "POST") return reply(await stub(env).setCredits(body.items, now));
      const cm = path.match(/^\/api\/admin\/chat\/([A-Za-z0-9_-]{1,40})$/);
      if (cm && req.method === "GET")
        return reply(await stub(env).adminChatGet(cm[1], url.searchParams.get("after"), now, url.searchParams.get("fast") === "1"));
      if (cm && req.method === "POST") return reply(await stub(env).adminChatSend(cm[1], body, now));
      const rq = path.match(/^\/api\/admin\/requests\/([A-Za-z0-9_-]{1,40})$/);
      if (rq && req.method === "POST") return reply(await stub(env).decideRequest(rq[1], body, now));
      const m = path.match(/^\/api\/admin\/(invites|devices)\/([A-Za-z0-9_-]{1,40})$/);
      if (m && m[1] === "devices" && edit) return reply(await stub(env).editDevice(m[2], body, now));
      if (m && m[1] === "devices" && req.method === "DELETE") return reply(await stub(env).removeDevice(m[2], now));
      return json({ error: "Not found" }, 404);
    }

    let addrs = null;
    if (path === "/api/servers" && req.method === "PUT") {
      const body = await req.json().catch(() => null);
      const list = Array.isArray(body && body.servers) ? body.servers : null;
      if (!list) return json({ error: "Send {\"servers\": [\"host:port\", ...]}" }, 400);
      addrs = [...new Set(list.map(normalizeAddress).filter(Boolean))];
      if (addrs.length > TOTAL_SERVERS) return json({ error: `At most ${TOTAL_SERVERS} servers.` }, 400);
    }

    // A phone with an access key: checked and answered in one Durable Object call.
    if (got.startsWith("dk_") && got.length < 100) {
      const hash = await sha256(got);
      const ask = async (op, args) => {
        let r = await stub(env).asDevice(hash, op, args, now, appVersion(req));
        // Paid time is over on our side: ask Google whether it renewed, then try once more.
        if (r && r.recheck) {
          const v = await checkPurchase(env, r.recheck.token, now).catch(() => null);
          if (v && (await stub(env).renewed(r.recheck.id, v, now)).active)
            r = await stub(env).asDevice(hash, op, args, now, appVersion(req));
        }
        return r && r.status === 402 ? json({ error: r.error, ended: true }, 402) : reply(r);
      };
      if (path === "/api/me" && req.method === "GET") return ask("me", null);
      if (path === "/api/me" && req.method === "DELETE") return ask("deleteMe", null);
      if (addrs) return ask("servers", addrs);
      if (path === "/api/sessions" && req.method === "GET")
        return ask("sessions", { cursor: url.searchParams.get("cursor"), ver: url.searchParams.get("v") });
      if (path === "/api/usage" && req.method === "GET") return ask("usage", null);
      if (path === "/api/mod-code" && req.method === "POST") return ask("modCode", null);
      if (path === "/api/chat" && req.method === "GET")
        return ask("chatGet", { after: url.searchParams.get("after"), fast: url.searchParams.get("fast") === "1", every: url.searchParams.get("every") });
      if (path === "/api/chat/send" && req.method === "POST") return ask("chatSend", (await req.json().catch(() => null)) || {});
      if (path === "/api/chat" && req.method === "POST") {
        const body = await req.json().catch(() => null);
        if (!body) return json({ error: "Send JSON." }, 400);
        return ask("chatPost", body);
      }
      return json({ error: "Not allowed with this key." }, 403);
    }

    // Owner token (MC_TRACKER_TOKEN): the chat mod on the owner's PC, and older app versions.
    if (!same(got, env.TOKEN)) return json({ error: "Wrong token." }, 401);
    // Only the chat mod may still use the owner token. Apps never do since access requests replaced it, so anything
    // else here is an old app version, which is no longer supported.
    if (!(path === "/api/chat" && req.method === "POST"))
      return json({ error: "This version is no longer supported. Install BlockPulse from Google Play." }, 426);
    if (addrs) {
      if (addrs.length > MAX_SERVERS) return json({ error: `At most ${MAX_SERVERS} servers.` }, 400);
      return reply(await stub(env).setServers(addrs));
    }
    if (path === "/api/sessions" && req.method === "GET")
      return json(await stub(env).sessions(url.searchParams.get("cursor")));
    if (path === "/api/chat" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      if (!body) return json({ error: "Send JSON." }, 400);
      return json(await stub(env).chatPost(body, now));
    }
    if (path === "/api/usage" && req.method === "GET") return json(await stub(env).usage(now));
    if (path === "/api/chat/send" && req.method === "POST") {
      const body = await req.json().catch(() => null);
      const r = await stub(env).chatSend(body, now);
      return json(r, r.error ? 400 : 200);
    }
    if (path === "/api/chat" && req.method === "GET")
      return json(await stub(env).chatGet(url.searchParams.get("after"), now,
        url.searchParams.get("fast") === "1", url.searchParams.get("every")));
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

// The privacy policy (Google Play needs a public link). Plain words, no tracking, no cookies.
// DEVELOPER_NAME and CONTACT_EMAIL are Worker secrets set by the deploy workflow from GitHub secrets of the same
// name (kept out of git history): Play needs the developer named on the store
// listing and a privacy contact, and Singapore's PDPA needs the Data Protection Officer's business contact published.
const esc = (t) => String(t).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[c]);
function privacyHtml(env) {
  const who = esc(env.DEVELOPER_NAME || "The BlockPulse developer");
  const mail = env.CONTACT_EMAIL ? `<a href="mailto:${esc(env.CONTACT_EMAIL)}">${esc(env.CONTACT_EMAIL)}</a>`
    : "the contact email on the BlockPulse Google Play listing";
  return `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>BlockPulse privacy policy</title>
<style>body{font:16px/1.55 system-ui,sans-serif;max-width:680px;margin:40px auto;padding:0 20px;color:#111}h1{font-size:26px}h2{font-size:18px;margin-top:28px}</style>
</head><body>
<h1>BlockPulse privacy policy</h1>
<p>Last updated: 18 December 2026. BlockPulse is made by ${who} ("we"), based in Singapore. We follow Singapore's
Personal Data Protection Act 2012 (PDPA) and Google Play's User Data policy.</p>
<p>BlockPulse shows who is online on game servers you add, and can keep playtime history. BlockPulse is not an official
Minecraft product and is not approved by or associated with Mojang or Microsoft.</p>
<h2>On your phone</h2>
<p>Your server list, settings, alerts and playtime history are stored on your phone only. The app contacts the servers you
add to check who is online, and Mojang's public profile service only when you tap "Refresh name". Backups are files on
your own phone. The app has no ads, no analytics and no tracking.</p>
<h2>What the cloud tracker receives, and why</h2>
<ul>
<li><b>Access request</b> (only after you tap Allow or Request free access): the app's random App ID (for example
MC-7K2P-QX9D), the phone's maker and model, and the app version. Purpose: to show your request to the developer, who
may give you free access.</li>
<li><b>Subscription</b> (only if you subscribe): your Google Play purchase token and the same App ID, maker and model.
Purpose: to check with Google that the subscription is paid. We never see your card or Google account details.</li>
<li><b>While you have access</b>: the addresses of the servers you ask the tracker to watch, the player names and play
times it sees on them, how many requests your app makes per day, and when it was last seen. Purpose: to record playtime
and to keep the service within its limits.</li>
<li><b>Game chat</b> (only if you link the optional chat mod): chat lines your own mod sends (newest 500 kept). The
developer can read your game chat in the dashboard and send a message through your mod; your mod shows you a note in
game each time, and your mod settings decide whether chat is shared and whether replies are sent.</li>
</ul>
<h2>Who sees it, and where it is stored</h2>
<p>Only the developer, through a private dashboard protected by a password. Data is never sold, never used for
advertising and never shared with anyone else, except our hosting provider Cloudflare, which stores it on our behalf and
may keep it in data centres outside Singapore. We rely on Cloudflare's data processing terms, which give protection
comparable to the PDPA. All connections use HTTPS.</p>
<h2>How long we keep it</h2>
<ul>
<li>Play sessions: up to 400 days.</li>
<li>Daily request counts: 30 days.</li>
<li>A waiting access request: until it is answered, or 180 days after your app last checked in. A declined request: 14 days.</li>
<li>Your access record (and purchase token): until you delete it, or the developer removes it.</li>
</ul>
<h2>Your choices</h2>
<p>You can say Not now to the access request. In the app, Settings &gt; Playtime tracker &gt; "Delete my cloud data"
deletes your access and everything the tracker keeps about you straight away; this also withdraws your consent. Cancel a
subscription separately in Google Play. Uninstalling the app removes everything on the phone. You can also email us to ask
what data we hold about you, to correct it, or to delete it; we reply within 30 days.</p>
<h2>Security and data breaches</h2>
<p>Access keys are stored encrypted on your phone and only as one-way hashes on the tracker. If a data breach is likely to
cause significant harm, we will tell Singapore's Personal Data Protection Commission within 3 days of confirming it, and
tell affected users.</p>
<h2>Children</h2>
<p>BlockPulse is not directed at children under 13, and we do not knowingly collect their data.</p>
<h2>Contact and Data Protection Officer</h2>
<p>Questions, access or deletion requests: ${mail}. This is also the contact for our Data Protection Officer.</p>
</body></html>`;
}
