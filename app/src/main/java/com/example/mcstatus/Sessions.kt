package com.example.mcstatus

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** The phone's own internet connection. */
object Net {
    /** True when the phone has a network that Android has confirmed really reaches the internet. */
    fun phoneOnline(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)
}

/** A UUID in lower-case dashed form, or null if [raw] isn't one (or is the all-zero fake). */
internal fun cleanUuid(raw: String?): String? {
    val m = Regex("^([0-9a-fA-F]{8})-?([0-9a-fA-F]{4})-?([0-9a-fA-F]{4})-?([0-9a-fA-F]{4})-?([0-9a-fA-F]{12})$")
        .matchEntire(raw?.trim() ?: return null) ?: return null
    val u = m.groupValues.drop(1).joinToString("-").lowercase()
    return if (u.all { it == '0' || it == '-' }) null else u
}

/** Short form of a UUID for the screen, e.g. "069a79f4…1d4b". */
fun shortUuid(u: String): String = u.take(8) + "…" + u.takeLast(4)

/**
 * A UUID the phone saw in the server list, with every name it was shown with (newest first).
 * [owner] = in-game name of the player it was assigned to; [answered] = the user assigned or skipped it.
 */
class SeenUuid(val uuid: String, val names: List<String>, val firstSeen: Long, val owner: String?, val answered: Boolean)

/** Per-member summary built from recorded sessions. */
class MemberStats(
    val name: String,           // the member's key (an in-game name, or the name picked when merging)
    val usernames: List<String>, // every in-game name of this member: merged by hand or seen with its UUID
    val manual: Boolean,        // merged by hand, so it can be split again
    val uuid: String?,          // the UUID the user assigned to this member
    val accountName: String?,   // name Mojang gave for [uuid] the last time the user pressed Refresh name
    val nameCheckedAt: Long?,
    val sessions: Int,          // play sessions (switching between merged usernames doesn't start a new one)
    val totalMs: Long,
    val lastStart: Long,        // start of the latest session
    val lastEnd: Long,
    val online: Boolean,
    val hours: LongArray,       // ms spent online in each hour of the day (local time)
    val windowStart: Int?,      // start hour of the busiest 3-hour window
    val activeDays: Int,
    val log: PlayLog,           // every day's playtime, for browsing past weeks and months
    val cloudOnline: Boolean?,  // what the Cloudflare tracker says right now; null when it doesn't watch this server
) {
    /** The current week. */
    val week: WeekStats = log.week(0)
    /** Name shown on the card: the account name from the UUID lookup, once there is one. */
    val shown: String get() = accountName ?: name
}

/**
 * Playtime for the current week (Monday to Sunday, local time).
 * [dayMs] is time played on each day; [avgMs] is the member's average for each weekday, counted over
 * every full day since they were first seen (days they didn't play count as zero). [avgMs] is null
 * until [AVG_MIN_DAYS] days have been collected.
 */
class WeekStats(
    val dayStarts: LongArray, // local midnight of Monday..Sunday
    val today: Int,           // 0 = Monday; 7 when the whole week is in the past
    val dayMs: LongArray,
    val daySessions: IntArray, // sessions started on each day
    val avgMs: LongArray?,
    val avgCounts: IntArray,  // how many of each weekday went into the average
    val daysCollected: Int,
    val daySpans: List<List<PlaySession>>, // sessions started on each day (Mon..Sun), earliest first
)

/**
 * One play session. [playedMs] is the time actually seen online: for a merged member who switched
 * accounts, the short gap between accounts is not counted. [open] = still playing.
 */
class PlaySession(val start: Long, val end: Long, val playedMs: Long, val open: Boolean)

/** Sets [cal] to local midnight of the day holding [t] and returns it. */
internal fun midnight(cal: Calendar, t: Long): Long {
    cal.timeInMillis = t
    cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

/** 0 = Monday .. 6 = Sunday. */
internal fun weekday(cal: Calendar): Int = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7

/** One week's row in the month view: its Monday, playtime per day, and the week's total. */
class MonthWeek(val weekOffset: Int, val dayStarts: LongArray, val dayMs: LongArray, val inMonth: BooleanArray) {
    val totalMs: Long get() = dayMs.sum()
}

/** A calendar month as rows of Monday-to-Sunday weeks. [monthStart] = local midnight of the 1st. */
class MonthStats(val monthStart: Long, val weeks: List<MonthWeek>, val totalMs: Long, val sessions: Int)

/**
 * A member's whole play record, by day. Weeks and months are counted back from [now]:
 * offset 0 = this week / this month, -1 = the one before, and so on.
 */
class PlayLog(
    private val daily: Map<Long, Long>,      // local midnight -> ms played that day
    private val dailyCount: Map<Long, Int>,  // local midnight -> sessions started that day
    val spans: List<PlaySession>,             // every play session, earliest first
    private val firstStart: Long,
    private val now: Long,
) {
    /** Offset of the oldest week with any data (0 if all data is from this week). */
    val firstWeek: Int = -weeksBetween(mondayOf(firstStart), mondayOf(now))

    /** Offset of the oldest month with any data. */
    val firstMonth: Int = run {
        val a = Calendar.getInstance().apply { timeInMillis = firstStart }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        -((b.get(Calendar.YEAR) - a.get(Calendar.YEAR)) * 12 + b.get(Calendar.MONTH) - a.get(Calendar.MONTH))
    }

    private fun mondayOf(t: Long): Long {
        val cal = Calendar.getInstance()
        midnight(cal, t)
        cal.add(Calendar.DAY_OF_MONTH, -weekday(cal))
        return cal.timeInMillis
    }

    /** Whole weeks from Monday [a] to Monday [b], safe across daylight-saving changes. */
    private fun weeksBetween(a: Long, b: Long): Int = Math.round((b - a) / (7 * 86_400_000.0)).toInt()

    fun week(offset: Int): WeekStats {
        val cal = Calendar.getInstance()
        val todayStart = midnight(cal, now)
        val todayIdx = weekday(cal)
        cal.add(Calendar.DAY_OF_MONTH, -todayIdx + 7 * offset)
        val starts = LongArray(7)
        for (i in 0 until 7) { starts[i] = cal.timeInMillis; cal.add(Calendar.DAY_OF_MONTH, 1) }
        val weekEnd = cal.timeInMillis
        val daySpans = List(7) { i ->
            val to = if (i < 6) starts[i + 1] else weekEnd
            spans.filter { it.start >= starts[i] && it.start < to }
        }
        val dayMs = LongArray(7) { daily[starts[it]] ?: 0L }
        val daySessions = IntArray(7) { dailyCount[starts[it]] ?: 0 }
        // Average each weekday over the days from first seen up to yesterday (today isn't over yet).
        val sum = LongArray(7)
        val cnt = IntArray(7)
        var n = 0
        var d = midnight(cal, firstStart)
        while (d < todayStart) {
            val w = weekday(cal)
            sum[w] += daily[d] ?: 0L
            cnt[w]++
            n++
            cal.add(Calendar.DAY_OF_MONTH, 1)
            d = cal.timeInMillis
        }
        val avg = if (n >= AVG_MIN_DAYS) LongArray(7) { if (cnt[it] > 0) sum[it] / cnt[it] else 0L } else null
        val today = when { offset == 0 -> todayIdx; offset < 0 -> 7; else -> -1 }
        return WeekStats(starts, today, dayMs, daySessions, avg, cnt, n, daySpans)
    }

    fun month(offset: Int): MonthStats {
        val cal = Calendar.getInstance()
        midnight(cal, now)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.add(Calendar.MONTH, offset)
        val monthStart = cal.timeInMillis
        val month = cal.get(Calendar.MONTH)
        cal.add(Calendar.MONTH, 1)
        val monthEnd = cal.timeInMillis
        val thisMonday = mondayOf(now)
        val weeks = mutableListOf<MonthWeek>()
        var monday = mondayOf(monthStart)
        while (monday < monthEnd) {
            cal.timeInMillis = monday
            val starts = LongArray(7)
            val inMonth = BooleanArray(7)
            for (i in 0 until 7) {
                starts[i] = cal.timeInMillis
                inMonth[i] = cal.get(Calendar.MONTH) == month
                cal.add(Calendar.DAY_OF_MONTH, 1)
            }
            weeks.add(MonthWeek(weeksBetween(thisMonday, monday), starts, LongArray(7) { daily[starts[it]] ?: 0L }, inMonth))
            monday = cal.timeInMillis
        }
        val total = daily.filterKeys { it in monthStart until monthEnd }.values.sum()
        val sessions = dailyCount.filterKeys { it in monthStart until monthEnd }.values.sum()
        return MonthStats(monthStart, weeks, total, sessions)
    }
}

/** The orange weekday average shows once this many full days of data exist for a member. */
const val AVG_MIN_DAYS = 14

class History(
    val since: Long?, val sessionCount: Int, val members: List<MemberStats>,
    val uuids: List<SeenUuid> = emptyList(), // every UUID seen in the server list, newest first
) {
    /** UUIDs the user hasn't been asked about yet, oldest first. */
    val newUuids: List<SeenUuid> get() = uuids.filter { !it.answered }.sortedBy { it.firstSeen }
}

/**
 * UUIDs seen by the phone's ping and the player the user said each one belongs to, for one server.
 * Sessions stay recorded by name; a name seen with an assigned UUID counts toward that UUID's player.
 */
internal class UuidBook(seen: List<Seen>, val owners: Map<String, String>) {
    class Seen(val name: String, val uuid: String, val first: Long, val last: Long)

    /** lower-case name -> the UUIDs it was seen with, oldest first. */
    private val byName: Map<String, List<Seen>> =
        seen.groupBy { it.name.lowercase() }.mapValues { (_, l) -> l.sortedBy { it.first } }
    val byUuid: Map<String, List<Seen>> = seen.groupBy { it.uuid }

    /**
     * The UUID [name] had at time [t]: the newest one first seen by then. Sessions from before the name
     * was ever seen with a UUID go to the first one, so if a name later passes to someone else, the older
     * sessions stay with the first person.
     */
    fun uuidAt(name: String, t: Long): String? {
        val l = byName[name.lowercase()] ?: return null
        return (l.lastOrNull { it.first <= t } ?: l.first()).uuid
    }
}

internal class SessionDb(ctx: Context) : SQLiteOpenHelper(ctx, "sessions.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, server_id TEXT NOT NULL, " +
                "player TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, " +
                "open INTEGER NOT NULL DEFAULT 1)"
        )
        db.execSQL("CREATE INDEX idx_sessions_server ON sessions(server_id, player)")
        db.execSQL("CREATE TABLE meta (server_id TEXT PRIMARY KEY, last_obs INTEGER NOT NULL)")
        createMerges(db)
        createCloud(db)
        createUuids(db)
    }

    /**
     * uuid_seen: each name + UUID pair the phone's ping saw in the server list.
     * uuid_owner: which player the user said a UUID belongs to ([member] is one of that player's
     * in-game names, so merges carry it along; '' = skipped), plus the name from the last Mojang lookup.
     */
    private fun createUuids(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS uuid_seen (server_id TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, " +
                "uuid TEXT NOT NULL, first_ms INTEGER NOT NULL, last_ms INTEGER NOT NULL, PRIMARY KEY(server_id, name, uuid))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS uuid_owner (server_id TEXT NOT NULL, uuid TEXT NOT NULL, member TEXT NOT NULL, " +
                "mojang_name TEXT, checked_ms INTEGER, PRIMARY KEY(server_id, uuid))"
        )
    }

    /** Maps an in-game username to the member (real person) it belongs to, per server. */
    private fun createMerges(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE IF NOT EXISTS merges (server_id TEXT NOT NULL, player TEXT NOT NULL, " +
            "member TEXT NOT NULL, PRIMARY KEY(server_id, player))"
    )

    /**
     * Sessions downloaded from the cloud tracker, keyed by server address (not app server id), so a
     * server added to the app later still matches. cloud_cut hides tracker time before a "Clear history".
     */
    private fun createCloud(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS cloud_sessions (id INTEGER PRIMARY KEY, address TEXT NOT NULL, " +
                "player TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, open INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cloud_addr ON cloud_sessions(address)")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_cut (address TEXT PRIMARY KEY, cut_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createMerges(db)
        if (oldVersion < 3) createCloud(db)
        if (oldVersion < 4) createUuids(db)  // old history is kept; it joins a UUID once the user assigns one
    }

    // All history is kept on the phone for good (nothing is deleted by age), so past weeks and
    // months can always be browsed. "Clear history" is the only thing that removes it.
}

/**
 * Records who is online. A session starts when a member is first seen and runs until the last
 * check that still saw them, so lengths are accurate to about the check interval.
 */
object Sessions {
    private var helper: SessionDb? = null

    private fun db(ctx: Context): SQLiteDatabase {
        val h = helper ?: SessionDb(ctx.applicationContext).also { helper = it }
        return h.writableDatabase
    }

    /** If checks are further apart than this, nobody is assumed to have stayed online across the gap. */
    private fun gapMs(ctx: Context): Long {
        val c = SettingsStore.load(ctx)
        return maxOf(300_000L, 3000L * maxOf(c.intervalSec, c.uiRefreshSec))
    }

    /** Call with the COMPLETE list of players online at [now]. */
    @Synchronized
    fun observe(ctx: Context, serverId: String, players: Collection<String>, now: Long = System.currentTimeMillis()) {
        val db = db(ctx)
        val gap = gapMs(ctx)
        db.beginTransaction()
        try {
            val last = db.rawQuery("SELECT last_obs FROM meta WHERE server_id=?", arrayOf(serverId)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            val open = HashMap<String, Long>() // player -> session id
            db.rawQuery("SELECT id, player FROM sessions WHERE server_id=? AND open=1 ORDER BY start_ms", arrayOf(serverId)).use { c ->
                while (c.moveToNext()) {
                    // A player can only be in one session at a time: close any older duplicate.
                    open.put(c.getString(1), c.getLong(0))?.let { old ->
                        db.execSQL("UPDATE sessions SET open=0 WHERE id=?", arrayOf<Any>(old))
                    }
                }
            }
            if (last != null && now - last > gap) {
                db.execSQL("UPDATE sessions SET open=0 WHERE server_id=? AND open=1", arrayOf<Any>(serverId))
                open.clear()
            }
            val cur = players.toSet()
            for ((p, id) in open) {
                if (p in cur) db.execSQL("UPDATE sessions SET end_ms=? WHERE id=?", arrayOf<Any>(now, id))
                else db.execSQL("UPDATE sessions SET open=0 WHERE id=?", arrayOf<Any>(id))
            }
            for (p in cur) if (p !in open) db.execSQL(
                "INSERT INTO sessions(server_id, player, start_ms, end_ms, open) VALUES(?,?,?,?,1)",
                arrayOf<Any>(serverId, p, now, now)
            )
            db.execSQL("INSERT OR REPLACE INTO meta(server_id, last_obs) VALUES(?,?)", arrayOf<Any>(serverId, now))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Failed pings in a row, per server (shared by the app screen and the background watcher). */
    private val fails = HashMap<String, Int>()

    /** Pings must fail this many times in a row before a server counts as turned off. */
    const val OFFLINE_AFTER_FAILS = 2

    /**
     * Call after every ping. When the server stops answering ([ok] false) [OFFLINE_AFTER_FAILS] times
     * in a row, it is treated as turned off: every open session ends at the last time its player was seen.
     * One retry avoids splitting sessions over a single dropped ping.
     *
     * A failed ping only means "the server is off" when the phone's own connection is good. If the phone
     * has no working internet, the failure is ignored. If the Cloudflare tracker is set up, the phone
     * never closes sessions on failed pings at all: the tracker checks from a steady connection and
     * decides (see [history]), so a weak phone signal can't split one session into two.
     */
    @Synchronized
    fun pingResult(ctx: Context, serverId: String, ok: Boolean) {
        if (ok) { fails.remove(serverId); return }
        if (!Net.phoneOnline(ctx)) return
        val n = (fails[serverId] ?: 0) + 1
        fails[serverId] = n
        // The tracker decides only for servers it watches; Bedrock ones it can't reach, so the phone does.
        val cloudWatches = Cloud.synced(ctx) && ServerStore.load(ctx).find { it.id == serverId }?.isBedrock != true
        if (n == OFFLINE_AFTER_FAILS && !cloudWatches)
            db(ctx).execSQL("UPDATE sessions SET open=0 WHERE server_id=? AND open=1", arrayOf<Any>(serverId))
    }

    /** Refresh a seen UUID's "last seen" at most this often (the phone checks every few seconds). */
    private const val SEEN_TOUCH_MS = 10 * 60_000L
    private val seenAt = HashMap<String, Long>()

    /** Saves the name -> UUID pairs from one ping of the server list. */
    @Synchronized
    fun seeUuids(ctx: Context, serverId: String, ids: Map<String, String>, now: Long = System.currentTimeMillis()) {
        if (ids.isEmpty()) return
        val db = db(ctx)
        for ((name, raw) in ids) {
            val u = cleanUuid(raw) ?: continue
            if (name.isBlank() || name.length > 32) continue
            val k = "$serverId|${name.lowercase()}|$u"
            val prev = seenAt[k]
            if (prev != null && now - prev < SEEN_TOUCH_MS) continue
            seenAt[k] = now
            putSeen(db, serverId, name, u, now, now)
        }
    }

    private fun putSeen(db: SQLiteDatabase, serverId: String, name: String, uuid: String, first: Long, last: Long) {
        db.execSQL(
            "INSERT OR IGNORE INTO uuid_seen(server_id, name, uuid, first_ms, last_ms) VALUES(?,?,?,?,?)",
            arrayOf<Any>(serverId, name, uuid, first, last)
        )
        db.execSQL(
            "UPDATE uuid_seen SET first_ms=MIN(first_ms, ?), last_ms=MAX(last_ms, ?) WHERE server_id=? AND name=? AND uuid=?",
            arrayOf<Any>(first, last, serverId, name, uuid)
        )
    }

    private fun book(db: SQLiteDatabase, serverId: String): UuidBook {
        val seen = mutableListOf<UuidBook.Seen>()
        db.rawQuery("SELECT name, uuid, first_ms, last_ms FROM uuid_seen WHERE server_id=?", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) seen.add(UuidBook.Seen(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3)))
        }
        val owners = HashMap<String, String>()
        db.rawQuery("SELECT uuid, member FROM uuid_owner WHERE server_id=?", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) owners[c.getString(0)] = c.getString(1)
        }
        return UuidBook(seen, owners)
    }

    /**
     * Who a recorded name is. A name merged by hand goes to that member. Otherwise, a name seen with a
     * UUID the user assigned goes to that UUID's player. Anything else stays its own member, as before.
     */
    private class Who(val book: UuidBook, val alias: Map<String, String>) {
        fun of(name: String, t: Long): String {
            alias[name]?.let { return it }
            val owner = book.uuidAt(name, t)?.let { book.owners[it] }?.ifEmpty { null } ?: return name
            return alias[owner] ?: owner
        }
    }

    private fun who(db: SQLiteDatabase, serverId: String) = Who(book(db, serverId), merges(db, serverId))

    /**
     * Says [uuid] belongs to the player with in-game name [member] ('' = skip it, don't ask again).
     * The UUID's earlier owner loses it; the Mojang name is kept only if the UUID stays the same.
     */
    @Synchronized
    fun assignUuid(ctx: Context, serverId: String, uuid: String, member: String) {
        val db = db(ctx)
        // (No UPSERT: Android before 11 has an SQLite without it.)
        db.execSQL("INSERT OR IGNORE INTO uuid_owner(server_id, uuid, member) VALUES(?,?,?)", arrayOf<Any>(serverId, uuid, member))
        db.execSQL("UPDATE uuid_owner SET member=? WHERE server_id=? AND uuid=?", arrayOf<Any>(member, serverId, uuid))
    }

    /** Edits a player's UUID: [uuid] null = none. Any UUID the player had before goes back to skipped. */
    @Synchronized
    fun setMemberUuid(ctx: Context, serverId: String, m: MemberStats, uuid: String?) {
        val db = db(ctx)
        db.beginTransaction()
        try {
            if (m.uuid != null && m.uuid != uuid)
                db.execSQL("UPDATE uuid_owner SET member='' WHERE server_id=? AND uuid=?", arrayOf<Any>(serverId, m.uuid))
            if (uuid != null) assignUuid(ctx, serverId, uuid, ownerName(m))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** The in-game name a UUID owner row points at for [m]: its key if that is an in-game name, else its first one. */
    fun ownerName(m: MemberStats): String = if (m.name in m.usernames) m.name else m.usernames.firstOrNull() ?: m.name

    /** Saves the account name Mojang gave for [uuid]. */
    @Synchronized
    fun saveAccountName(ctx: Context, serverId: String, uuid: String, name: String, now: Long = System.currentTimeMillis()) {
        db(ctx).execSQL(
            "UPDATE uuid_owner SET mojang_name=?, checked_ms=? WHERE server_id=? AND uuid=?",
            arrayOf<Any>(name, now, serverId, uuid)
        )
    }

    /** Every UUID seen on this server, newest first, with its names and current owner (null = none). */
    @Synchronized
    fun seenUuids(ctx: Context, serverId: String): List<SeenUuid> = seenList(book(db(ctx), serverId))

    private fun seenList(b: UuidBook): List<SeenUuid> = b.byUuid.map { (u, l) ->
        SeenUuid(u, l.sortedByDescending { it.last }.map { it.name }.distinctBy { it.lowercase() },
            l.minOf { it.first }, b.owners[u]?.ifEmpty { null }, u in b.owners)
    }.sortedByDescending { s -> b.byUuid.getValue(s.uuid).maxOf { it.last } }

    /** All recorded history, for a backup file. */
    @Synchronized
    fun exportTables(ctx: Context): JSONObject {
        val db = db(ctx)
        val sessions = JSONArray()
        db.rawQuery("SELECT server_id, player, start_ms, end_ms, open FROM sessions", null).use { c ->
            while (c.moveToNext()) sessions.put(
                JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getLong(2)).put(c.getLong(3)).put(c.getInt(4))
            )
        }
        val meta = JSONArray()
        db.rawQuery("SELECT server_id, last_obs FROM meta", null).use { c ->
            while (c.moveToNext()) meta.put(JSONArray().put(c.getString(0)).put(c.getLong(1)))
        }
        val merges = JSONArray()
        db.rawQuery("SELECT server_id, player, member FROM merges", null).use { c ->
            while (c.moveToNext()) merges.put(JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getString(2)))
        }
        val seen = JSONArray()
        db.rawQuery("SELECT server_id, name, uuid, first_ms, last_ms FROM uuid_seen", null).use { c ->
            while (c.moveToNext()) seen.put(
                JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getString(2)).put(c.getLong(3)).put(c.getLong(4))
            )
        }
        val owners = JSONArray()
        db.rawQuery("SELECT server_id, uuid, member, mojang_name, checked_ms FROM uuid_owner", null).use { c ->
            while (c.moveToNext()) owners.put(
                JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getString(2))
                    .put(if (c.isNull(3)) JSONObject.NULL else c.getString(3))
                    .put(if (c.isNull(4)) JSONObject.NULL else c.getLong(4))
            )
        }
        return JSONObject().put("sessions", sessions).put("meta", meta).put("merges", merges)
            .put("uuidSeen", seen).put("uuidOwners", owners)
    }

    /** Replaces all recorded history with the contents of a backup file. */
    @Synchronized
    fun importTables(ctx: Context, o: JSONObject) {
        val db = db(ctx)
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM sessions"); db.execSQL("DELETE FROM meta"); db.execSQL("DELETE FROM merges")
            db.execSQL("DELETE FROM uuid_seen"); db.execSQL("DELETE FROM uuid_owner"); seenAt.clear()
            // Tracker sessions aren't in backups; the next sync downloads them again.
            db.execSQL("DELETE FROM cloud_sessions"); db.execSQL("DELETE FROM cloud_meta")
            val s = o.optJSONArray("sessions") ?: JSONArray()
            for (i in 0 until s.length()) {
                val r = s.getJSONArray(i)
                db.execSQL(
                    "INSERT INTO sessions(server_id, player, start_ms, end_ms, open) VALUES(?,?,?,?,?)",
                    arrayOf<Any>(r.getString(0), r.getString(1), r.getLong(2), r.getLong(3), r.getInt(4))
                )
            }
            val m = o.optJSONArray("meta") ?: JSONArray()
            for (i in 0 until m.length()) {
                val r = m.getJSONArray(i)
                db.execSQL("INSERT OR REPLACE INTO meta(server_id, last_obs) VALUES(?,?)", arrayOf<Any>(r.getString(0), r.getLong(1)))
            }
            val g = o.optJSONArray("merges") ?: JSONArray()
            for (i in 0 until g.length()) {
                val r = g.getJSONArray(i)
                db.execSQL(
                    "INSERT OR REPLACE INTO merges(server_id, player, member) VALUES(?,?,?)",
                    arrayOf<Any>(r.getString(0), r.getString(1), r.getString(2))
                )
            }
            // Backups from before UUIDs simply have none.
            val us = o.optJSONArray("uuidSeen") ?: JSONArray()
            for (i in 0 until us.length()) {
                val r = us.getJSONArray(i)
                val u = cleanUuid(r.optString(2)) ?: continue
                putSeen(db, r.getString(0), r.getString(1), u, r.getLong(3), r.getLong(4))
            }
            val uo = o.optJSONArray("uuidOwners") ?: JSONArray()
            for (i in 0 until uo.length()) {
                val r = uo.getJSONArray(i)
                val u = cleanUuid(r.optString(1)) ?: continue
                db.execSQL(
                    "INSERT OR REPLACE INTO uuid_owner(server_id, uuid, member, mojang_name, checked_ms) VALUES(?,?,?,?,?)",
                    arrayOf<Any?>(r.getString(0), u, r.getString(2),
                        if (r.isNull(3)) null else r.getString(3), if (r.isNull(4)) null else r.getLong(4))
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Deletes a server's history. Tracker sessions before now are hidden too (the tracker keeps its copy). */
    @Synchronized
    fun clear(ctx: Context, serverId: String, address: String?) {
        val db = db(ctx)
        db.execSQL("DELETE FROM sessions WHERE server_id=?", arrayOf<Any>(serverId))
        db.execSQL("DELETE FROM meta WHERE server_id=?", arrayOf<Any>(serverId))
        if (address != null) {
            val now = System.currentTimeMillis()
            db.execSQL("INSERT OR REPLACE INTO cloud_cut(address, cut_ms) VALUES(?,?)", arrayOf<Any>(Cloud.key(address), now))
            // Tracker sessions before the cut are hidden for good, so free their space too.
            db.execSQL("DELETE FROM cloud_sessions WHERE address=? AND open=0 AND end_ms <= ?", arrayOf<Any>(Cloud.key(address), now))
        }
        // Give the freed space back to the phone so the storage figure drops.
        db.execSQL("VACUUM")
    }

    /** Removes everything stored for a deleted server, including its merged members. */
    @Synchronized
    fun forget(ctx: Context, serverId: String, address: String?) {
        clear(ctx, serverId, address)
        db(ctx).execSQL("DELETE FROM merges WHERE server_id=?", arrayOf<Any>(serverId))
        db(ctx).execSQL("DELETE FROM uuid_seen WHERE server_id=?", arrayOf<Any>(serverId))
        db(ctx).execSQL("DELETE FROM uuid_owner WHERE server_id=?", arrayOf<Any>(serverId))
    }

    /** Where the next tracker download starts. Pointing the app at another tracker starts over. */
    @Synchronized
    fun cloudCursor(ctx: Context, url: String): String {
        val db = db(ctx)
        fun meta(k: String) = db.rawQuery("SELECT v FROM cloud_meta WHERE k=?", arrayOf(k)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (meta("url") != url) {
            db.execSQL("DELETE FROM cloud_sessions"); db.execSQL("DELETE FROM cloud_meta")
            db.execSQL("INSERT INTO cloud_meta(k, v) VALUES('url', ?)", arrayOf<Any>(url))
        }
        return meta("cursor") ?: "0.0"
    }

    /** Saves sessions downloaded from the tracker. Returns true if anything was received. */
    @Synchronized
    fun storeCloud(ctx: Context, url: String, rows: JSONArray, cursor: String, servers: JSONArray, at: Long): Boolean {
        val db = db(ctx)
        db.beginTransaction()
        try {
            // When the tracker last checked each server: up to then, the tracker is the source of truth.
            for (i in 0 until servers.length()) {
                val sv = servers.getJSONObject(i)
                val a = sv.optString("address")
                val t = if (sv.isNull("lastCheck")) 0L else minOf(sv.optLong("lastCheck"), at)
                if (a.isNotBlank() && t > 0)
                    db.execSQL("INSERT OR REPLACE INTO cloud_meta(k, v) VALUES(?, ?)", arrayOf<Any>("at:$a", t.toString()))
            }
            for (i in 0 until rows.length()) {
                val r = rows.getJSONObject(i)
                db.execSQL(
                    "INSERT OR REPLACE INTO cloud_sessions(id, address, player, start_ms, end_ms, open) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(r.getLong("id"), r.getString("address"), r.getString("player"),
                        r.getLong("start"), r.getLong("end"), if (r.optBoolean("open")) 1 else 0)
                )
            }
            db.execSQL("INSERT OR REPLACE INTO cloud_meta(k, v) VALUES('url', ?)", arrayOf<Any>(url))
            db.execSQL("INSERT OR REPLACE INTO cloud_meta(k, v) VALUES('cursor', ?)", arrayOf<Any>(cursor))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return rows.length() > 0
    }

    /** When the tracker last checked [address], or null if it doesn't watch it (or isn't set up). */
    private fun cloudCheckedAt(ctx: Context, db: SQLiteDatabase, address: String?): Long? {
        if (address == null || !Cloud.synced(ctx)) return null
        return db.rawQuery("SELECT v FROM cloud_meta WHERE k=?", arrayOf("at:$address")).use {
            if (it.moveToFirst()) it.getString(0).toLongOrNull() else null
        }
    }

    private fun addressOf(ctx: Context, serverId: String): String? =
        ServerStore.load(ctx).find { it.id == serverId }?.let { Cloud.key(it.address) }

    /** Tracker sessions for a server as (player, [start, end, open]), minus anything before a Clear. */
    private fun cloudRows(db: SQLiteDatabase, address: String?): List<Pair<String, LongArray>> {
        if (address == null) return emptyList()
        val cut = db.rawQuery("SELECT cut_ms FROM cloud_cut WHERE address=?", arrayOf(address)).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val out = mutableListOf<Pair<String, LongArray>>()
        db.rawQuery(
            "SELECT player, start_ms, end_ms, open FROM cloud_sessions WHERE address=? AND end_ms > ?",
            arrayOf(address, cut.toString())
        ).use { c ->
            while (c.moveToNext())
                out.add(c.getString(0) to longArrayOf(maxOf(c.getLong(1), cut), c.getLong(2), c.getLong(3)))
        }
        return out
    }

    /** username -> member name, for usernames that have been merged. */
    private fun merges(db: SQLiteDatabase, serverId: String): Map<String, String> {
        val m = HashMap<String, String>()
        db.rawQuery("SELECT player, member FROM merges WHERE server_id=?", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) m[c.getString(0)] = c.getString(1)
        }
        return m
    }

    /**
     * username -> name to show for its player, when different (merged by hand, a name seen with an
     * assigned UUID, or a Mojang account name), e.g. to label join/leave alerts. Ignores letter case.
     */
    @Synchronized
    fun aliases(ctx: Context, serverId: String, now: Long = System.currentTimeMillis()): Map<String, String> {
        val db = db(ctx)
        val w = who(db, serverId)
        val account = HashMap<String, String>() // member -> Mojang name
        db.rawQuery("SELECT member, mojang_name FROM uuid_owner WHERE server_id=? AND mojang_name IS NOT NULL", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) if (c.getString(0).isNotEmpty()) account[w.of(c.getString(0), now)] = c.getString(1)
        }
        val out = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        for (n in w.alias.keys + w.book.byUuid.values.flatten().map { it.name } + w.book.owners.values) {
            if (n.isEmpty()) continue
            val m = w.of(n, now)
            val shown = account[m] ?: m
            if (!shown.equals(n, ignoreCase = true)) out[n] = shown
        }
        return out
    }

    /** Member names currently in use and the usernames behind each one. */
    private fun groups(db: SQLiteDatabase, serverId: String, address: String?): Map<String, Set<String>> {
        val w = who(db, serverId)
        val g = HashMap<String, MutableSet<String>>()
        db.rawQuery("SELECT player, MIN(start_ms), MAX(start_ms) FROM sessions WHERE server_id=? GROUP BY player", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                // A name that passed from one player to another belongs to both.
                g.getOrPut(w.of(p, c.getLong(1))) { mutableSetOf() }.add(p)
                g.getOrPut(w.of(p, c.getLong(2))) { mutableSetOf() }.add(p)
            }
        }
        for ((p, s) in cloudRows(db, address)) g.getOrPut(w.of(p, s[0])) { mutableSetOf() }.add(p)
        for ((p, m) in w.alias) g.getOrPut(m) { mutableSetOf() }.add(p)
        return g
    }

    /**
     * Merges the given members into one member called [name]. Every username behind them (including
     * ones merged earlier) now counts toward [name], for past and future sessions.
     * Returns an error message, or null on success.
     */
    @Synchronized
    fun merge(ctx: Context, serverId: String, members: Collection<String>, name: String): String? {
        val target = name.trim()
        if (target.isEmpty()) return "Enter a name for the member."
        val db = db(ctx)
        val g = groups(db, serverId, addressOf(ctx, serverId))
        // A name already used by someone outside this merge would mix two people together.
        if (target in g && target !in members) return "\"$target\" is already another member. Pick a different name."
        val usernames = members.flatMap { g[it] ?: setOf(it) }.toSet()
        db.beginTransaction()
        try {
            for (p in usernames) {
                if (p == target) db.execSQL("DELETE FROM merges WHERE server_id=? AND player=?", arrayOf<Any>(serverId, p))
                else db.execSQL("INSERT OR REPLACE INTO merges(server_id, player, member) VALUES(?,?,?)",
                    arrayOf<Any>(serverId, p, target))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return null
    }

    /** Splits a merged member back into its separate usernames. */
    @Synchronized
    fun split(ctx: Context, serverId: String, member: String) {
        db(ctx).execSQL("DELETE FROM merges WHERE server_id=? AND member=?", arrayOf<Any>(serverId, member))
    }

    /** Bytes the player history takes on the phone (the database and its journal files). */
    fun storageBytes(ctx: Context): Long {
        val f = ctx.getDatabasePath("sessions.db")
        return listOf("", "-journal", "-wal", "-shm").sumOf { java.io.File(f.path + it).length() }
    }

    @Synchronized
    fun history(ctx: Context, serverId: String, now: Long = System.currentTimeMillis()): History {
        val db = db(ctx)
        val gap = gapMs(ctx)
        val address = addressOf(ctx, serverId)
        val w = who(db, serverId)
        val alias = w.alias
        // Cloudflare is the source of truth up to its last check of this server. The phone's own
        // "still open" only counts when it is newer than that (e.g. someone joined a minute ago).
        val cloudAt = cloudCheckedAt(ctx, db, address)
        val rows = LinkedHashMap<String, MutableList<LongArray>>() // member -> [start, end, open, source: 0 phone, 1 cloud, 2 phone older than cloud]
        val names = HashMap<String, MutableSet<String>>()          // member -> usernames seen
        db.rawQuery(
            "SELECT player, start_ms, end_ms, open FROM sessions WHERE server_id=? ORDER BY start_ms",
            arrayOf(serverId)
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                val m = w.of(p, c.getLong(1))
                names.getOrPut(m) { mutableSetOf() }.add(p)
                val end = c.getLong(2)
                // Last seen by the phone before the tracker's latest check: the phone has no say on
                // whether it is still going (marked 2), only on the time it covers.
                val stale = cloudAt != null && end <= cloudAt
                val open = if (c.getLong(3) == 1L && !stale) 1L else 0L
                rows.getOrPut(m) { mutableListOf() }.add(longArrayOf(c.getLong(1), end, open, if (stale) 2L else 0L))
            }
        }
        // Sessions from the cloud tracker. The phone and the tracker often saw the same play time;
        // the fold below counts it once.
        val cloudOpen = HashSet<String>() // members the tracker says are online right now
        for ((p, s) in cloudRows(db, address)) {
            val m = w.of(p, s[0])
            names.getOrPut(m) { mutableSetOf() }.add(p)
            rows.getOrPut(m) { mutableListOf() }.add(longArrayOf(s[0], s[1], s[2], 1L))
            if (s[2] == 1L && now - s[1] <= gap) cloudOpen.add(m)
        }
        // Merged usernames not seen yet still show on the member's card.
        for ((p, m) in alias) if (m in names) names.getValue(m).add(p)
        // Fold overlapping sessions (phone + tracker, or one person on two accounts at once) so
        // time is counted once. If the tracker still had someone online when it last checked and the
        // phone sees them again within the gap, they never left: the phone just lost its connection
        // (or the tracker's data is a minute behind), so it is one session, not two.
        for (e in rows.entries) {
            val list = e.value.sortedBy { it[0] }
            val out = mutableListOf<LongArray>()
            for (s in list) {
                val cur = out.lastOrNull()
                val cloudStillOn = cur != null && cur[3] == 1L && cur[2] == 1L && s[0] - cur[1] <= gap
                if (cur != null && (s[0] <= cur[1] || cloudStillOn)) {
                    if (s[1] >= cur[1]) {
                        cur[1] = s[1]
                        if (s[3] != 2L) { cur[2] = s[2]; cur[3] = s[3] }
                    }
                    else if (s[2] == 1L) cur[2] = 1L
                } else out.add(s.copyOf())
            }
            // Only the latest session can still be going.
            for (i in 0 until out.size - 1) out[i][2] = 0L
            e.setValue(out)
        }
        val manual = alias.values.toSet()
        // The UUID the user gave each player, and its Mojang name: uuid, name, checked at.
        val ids = HashMap<String, Triple<String, String?, Long?>>()
        db.rawQuery("SELECT uuid, member, mojang_name, checked_ms FROM uuid_owner WHERE server_id=? AND member != ''", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) ids.putIfAbsent(w.of(c.getString(1), now),
                Triple(c.getString(0), if (c.isNull(2)) null else c.getString(2), if (c.isNull(3)) null else c.getLong(3)))
        }
        var minStart = Long.MAX_VALUE
        var total = 0
        val cal = Calendar.getInstance()
        val tz = TimeZone.getDefault()
        val members = rows.map { (name, list) ->
            // Group intervals into play sessions. For a merged member, one username leaving and another
            // joining within the check gap is an account switch: the same session continues. Only the
            // time actually seen online is counted, never the gap itself.
            val merged = names[name]!!.size > 1
            val sessionStarts = mutableListOf<Long>()
            val spans = mutableListOf<LongArray>() // [start, end, played ms, open] of each play session
            var prevEnd = Long.MIN_VALUE
            for (s in list) {
                val open = if (s[2] == 1L && now - s[1] <= gap) 1L else 0L
                if (!(merged && sessionStarts.isNotEmpty() && s[0] - prevEnd <= gap)) {
                    sessionStarts.add(s[0]); spans.add(longArrayOf(s[0], s[1], s[1] - s[0], open))
                } else spans.last().let {
                    it[1] = maxOf(it[1], s[1]); it[2] += s[1] - s[0]; it[3] = maxOf(it[3], open)
                }
                prevEnd = maxOf(prevEnd, s[1])
            }
            total += sessionStarts.size
            val dailyCount = HashMap<Long, Int>() // local midnight -> sessions started that day
            for (st in sessionStarts) { val d = midnight(cal, st); dailyCount[d] = (dailyCount[d] ?: 0) + 1 }
            val hours = LongArray(24)
            val days = HashSet<Long>()
            val daily = HashMap<Long, Long>() // local midnight -> ms played that day
            var totalMs = 0L
            for (s in list) {
                val start = s[0]
                val end = s[1]
                if (start < minStart) minStart = start
                totalMs += end - start
                days.add((start + tz.getOffset(start)) / 86_400_000L)
                // Split the session at local midnights so each day gets its own share.
                var d = start
                while (d < end) {
                    val ds = midnight(cal, d)
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                    val next = minOf(cal.timeInMillis, end)
                    daily[ds] = (daily[ds] ?: 0L) + (next - d)
                    d = next
                }
                // Spread the session across the clock hours it covers (at least a minute so brief visits count).
                var t = start
                val stop = maxOf(end, start + 60_000L)
                while (t < stop) {
                    cal.timeInMillis = t
                    val h = cal.get(Calendar.HOUR_OF_DAY)
                    cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
                    cal.add(Calendar.HOUR_OF_DAY, 1)
                    val next = minOf(cal.timeInMillis, stop)
                    hours[h] += next - t
                    t = next
                }
            }
            var best = -1
            var bestSum = 0L
            for (h in 0 until 24) {
                val sum = hours[h] + hours[(h + 1) % 24] + hours[(h + 2) % 24]
                if (sum > bestSum) { bestSum = sum; best = h }
            }
            val last = list.last()
            MemberStats(
                name, names[name]!!.sortedWith(String.CASE_INSENSITIVE_ORDER), name in manual,
                ids[name]?.first, ids[name]?.second, ids[name]?.third, sessionStarts.size, totalMs,
                sessionStarts.last(), last[1],
                last[2] == 1L && now - last[1] <= gap,
                hours, if (best >= 0) best else null, maxOf(daily.count { it.value > 0 }, 1),
                PlayLog(daily, dailyCount, spans.map { PlaySession(it[0], it[1], it[2], it[3] == 1L) }, list.first()[0], now),
                if (cloudAt == null) null else name in cloudOpen,
            )
        }.sortedWith(compareByDescending<MemberStats> { it.online }.thenByDescending { it.lastEnd })
        return History(if (minStart == Long.MAX_VALUE) null else minStart, total, members, seenList(w.book))
    }
}
