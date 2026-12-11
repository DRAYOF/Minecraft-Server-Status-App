package com.example.mcstatus

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** Per-member summary built from recorded sessions. */
class MemberStats(
    val name: String,
    val usernames: List<String>, // every in-game name merged into this member (just [name] if unmerged)
    val sessions: Int,
    val totalMs: Long,
    val lastStart: Long,
    val lastEnd: Long,
    val online: Boolean,
    val hours: LongArray,       // ms spent online in each hour of the day (local time)
    val windowStart: Int?,      // start hour of the busiest 3-hour window
    val activeDays: Int,
    val week: WeekStats,
)

/**
 * Playtime for the current week (Monday to Sunday, local time).
 * [dayMs] is time played on each day; [avgMs] is the member's average for each weekday, counted over
 * every full day since they were first seen (days they didn't play count as zero). [avgMs] is null
 * until [AVG_MIN_DAYS] days have been collected.
 */
class WeekStats(
    val dayStarts: LongArray, // local midnight of Monday..Sunday
    val today: Int,           // 0 = Monday
    val dayMs: LongArray,
    val avgMs: LongArray?,
    val avgCounts: IntArray,  // how many of each weekday went into the average
    val daysCollected: Int,
)

/** The blue weekday average shows once this many full days of data exist for a member. */
const val AVG_MIN_DAYS = 14

class History(val since: Long?, val sessionCount: Int, val members: List<MemberStats>)

internal class SessionDb(ctx: Context) : SQLiteOpenHelper(ctx, "sessions.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, server_id TEXT NOT NULL, " +
                "player TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, " +
                "open INTEGER NOT NULL DEFAULT 1)"
        )
        db.execSQL("CREATE INDEX idx_sessions_server ON sessions(server_id, player)")
        db.execSQL("CREATE TABLE meta (server_id TEXT PRIMARY KEY, last_obs INTEGER NOT NULL)")
        createMerges(db)
    }

    /** Maps an in-game username to the member (real person) it belongs to, per server. */
    private fun createMerges(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE IF NOT EXISTS merges (server_id TEXT NOT NULL, player TEXT NOT NULL, " +
            "member TEXT NOT NULL, PRIMARY KEY(server_id, player))"
    )

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createMerges(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        // Keep a year of history.
        if (!db.isReadOnly)
            db.execSQL("DELETE FROM sessions WHERE open = 0 AND end_ms < ?",
                arrayOf<Any>(System.currentTimeMillis() - 365L * 86_400_000L))
    }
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
            db.rawQuery("SELECT id, player FROM sessions WHERE server_id=? AND open=1", arrayOf(serverId)).use { c ->
                while (c.moveToNext()) open[c.getString(1)] = c.getLong(0)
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
        return JSONObject().put("sessions", sessions).put("meta", meta).put("merges", merges)
    }

    /** Replaces all recorded history with the contents of a backup file. */
    @Synchronized
    fun importTables(ctx: Context, o: JSONObject) {
        val db = db(ctx)
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM sessions"); db.execSQL("DELETE FROM meta"); db.execSQL("DELETE FROM merges")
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
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun clear(ctx: Context, serverId: String) {
        val db = db(ctx)
        db.execSQL("DELETE FROM sessions WHERE server_id=?", arrayOf<Any>(serverId))
        db.execSQL("DELETE FROM meta WHERE server_id=?", arrayOf<Any>(serverId))
    }

    /** Removes everything stored for a deleted server, including its merged members. */
    @Synchronized
    fun forget(ctx: Context, serverId: String) {
        clear(ctx, serverId)
        db(ctx).execSQL("DELETE FROM merges WHERE server_id=?", arrayOf<Any>(serverId))
    }

    /** username -> member name, for usernames that have been merged. */
    private fun merges(db: SQLiteDatabase, serverId: String): Map<String, String> {
        val m = HashMap<String, String>()
        db.rawQuery("SELECT player, member FROM merges WHERE server_id=?", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) m[c.getString(0)] = c.getString(1)
        }
        return m
    }

    /** username -> member name for merged usernames, e.g. to label join/leave alerts. */
    @Synchronized
    fun aliases(ctx: Context, serverId: String): Map<String, String> = merges(db(ctx), serverId)

    /** Member names currently in use and the usernames behind each one. */
    private fun groups(db: SQLiteDatabase, serverId: String): Map<String, Set<String>> {
        val alias = merges(db, serverId)
        val g = HashMap<String, MutableSet<String>>()
        db.rawQuery("SELECT DISTINCT player FROM sessions WHERE server_id=?", arrayOf(serverId)).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                g.getOrPut(alias[p] ?: p) { mutableSetOf() }.add(p)
            }
        }
        for ((p, m) in alias) g.getOrPut(m) { mutableSetOf() }.add(p)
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
        val g = groups(db, serverId)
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

    /** Sets [cal] to local midnight of the day holding [t] and returns it. */
    private fun midnight(cal: Calendar, t: Long): Long {
        cal.timeInMillis = t
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** 0 = Monday .. 6 = Sunday. */
    private fun weekday(cal: Calendar): Int = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7

    private fun weekStats(cal: Calendar, daily: Map<Long, Long>, firstStart: Long, now: Long): WeekStats {
        val todayStart = midnight(cal, now)
        val today = weekday(cal)
        cal.add(Calendar.DAY_OF_MONTH, -today)
        val starts = LongArray(7)
        for (i in 0 until 7) { starts[i] = cal.timeInMillis; cal.add(Calendar.DAY_OF_MONTH, 1) }
        val dayMs = LongArray(7) { daily[starts[it]] ?: 0L }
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
        return WeekStats(starts, today, dayMs, avg, cnt, n)
    }

    @Synchronized
    fun history(ctx: Context, serverId: String, now: Long = System.currentTimeMillis()): History {
        val db = db(ctx)
        val gap = gapMs(ctx)
        val alias = merges(db, serverId)
        val rows = LinkedHashMap<String, MutableList<LongArray>>() // member -> [start, end, open]
        val names = HashMap<String, MutableSet<String>>()          // member -> usernames seen
        db.rawQuery(
            "SELECT player, start_ms, end_ms, open FROM sessions WHERE server_id=? ORDER BY start_ms",
            arrayOf(serverId)
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                val m = alias[p] ?: p
                names.getOrPut(m) { mutableSetOf() }.add(p)
                rows.getOrPut(m) { mutableListOf() }.add(longArrayOf(c.getLong(1), c.getLong(2), c.getLong(3)))
            }
        }
        // Merged usernames not seen yet still show on the member's card.
        for ((p, m) in alias) if (m in names) names.getValue(m).add(p)
        // Fold overlapping sessions (one person on two accounts at once) so time is counted once.
        for (e in rows.entries) {
            val list = e.value
            if (names[e.key]!!.size < 2) continue
            val out = mutableListOf<LongArray>()
            for (s in list) {
                val cur = out.lastOrNull()
                if (cur != null && s[0] <= cur[1]) {
                    if (s[1] >= cur[1]) { cur[1] = s[1]; cur[2] = s[2] }
                    else if (s[2] == 1L) cur[2] = 1L
                } else out.add(s.copyOf())
            }
            e.setValue(out)
        }
        var minStart = Long.MAX_VALUE
        var total = 0
        val cal = Calendar.getInstance()
        val tz = TimeZone.getDefault()
        val members = rows.map { (name, list) ->
            total += list.size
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
                name, names[name]!!.sortedWith(String.CASE_INSENSITIVE_ORDER), list.size, totalMs, last[0], last[1],
                last[2] == 1L && now - last[1] <= gap,
                hours, if (best >= 0) best else null, maxOf(days.size, 1),
                weekStats(cal, daily, list.first()[0], now),
            )
        }.sortedWith(compareByDescending<MemberStats> { it.online }.thenByDescending { it.lastEnd })
        return History(if (minStart == Long.MAX_VALUE) null else minStart, total, members)
    }
}
