package com.example.mcstatus

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar
import java.util.TimeZone

/** Per-member summary built from recorded sessions. */
class MemberStats(
    val name: String,
    val sessions: Int,
    val totalMs: Long,
    val lastStart: Long,
    val lastEnd: Long,
    val online: Boolean,
    val hours: LongArray,       // ms spent online in each hour of the day (local time)
    val windowStart: Int?,      // start hour of the busiest 3-hour window
    val activeDays: Int,
)

class History(val since: Long?, val sessionCount: Int, val members: List<MemberStats>)

internal class SessionDb(ctx: Context) : SQLiteOpenHelper(ctx, "sessions.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, server_id TEXT NOT NULL, " +
                "player TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, " +
                "open INTEGER NOT NULL DEFAULT 1)"
        )
        db.execSQL("CREATE INDEX idx_sessions_server ON sessions(server_id, player)")
        db.execSQL("CREATE TABLE meta (server_id TEXT PRIMARY KEY, last_obs INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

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

    @Synchronized
    fun clear(ctx: Context, serverId: String) {
        val db = db(ctx)
        db.execSQL("DELETE FROM sessions WHERE server_id=?", arrayOf<Any>(serverId))
        db.execSQL("DELETE FROM meta WHERE server_id=?", arrayOf<Any>(serverId))
    }

    @Synchronized
    fun history(ctx: Context, serverId: String, now: Long = System.currentTimeMillis()): History {
        val db = db(ctx)
        val gap = gapMs(ctx)
        val rows = LinkedHashMap<String, MutableList<LongArray>>() // player -> [start, end, open]
        db.rawQuery(
            "SELECT player, start_ms, end_ms, open FROM sessions WHERE server_id=? " +
                "ORDER BY player COLLATE NOCASE, start_ms",
            arrayOf(serverId)
        ).use { c ->
            while (c.moveToNext())
                rows.getOrPut(c.getString(0)) { mutableListOf() }
                    .add(longArrayOf(c.getLong(1), c.getLong(2), c.getLong(3)))
        }
        var minStart = Long.MAX_VALUE
        var total = 0
        val cal = Calendar.getInstance()
        val tz = TimeZone.getDefault()
        val members = rows.map { (name, list) ->
            total += list.size
            val hours = LongArray(24)
            val days = HashSet<Long>()
            var totalMs = 0L
            for (s in list) {
                val start = s[0]
                val end = s[1]
                if (start < minStart) minStart = start
                totalMs += end - start
                days.add((start + tz.getOffset(start)) / 86_400_000L)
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
                name, list.size, totalMs, last[0], last[1],
                last[2] == 1L && now - last[1] <= gap,
                hours, if (best >= 0) best else null, maxOf(days.size, 1),
            )
        }.sortedWith(compareByDescending<MemberStats> { it.online }.thenByDescending { it.lastEnd })
        return History(if (minStart == Long.MAX_VALUE) null else minStart, total, members)
    }
}
