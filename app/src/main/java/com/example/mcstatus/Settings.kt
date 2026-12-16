package com.example.mcstatus

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AppSettings(
    val intervalSec: Int = 30,
    val wifiOnly: Boolean = false,
    val slowOnSaver: Boolean = true,
    val quietOn: Boolean = false,
    val quietStart: Int = 23,
    val quietEnd: Int = 7,
    val uiRefreshSec: Int = 10,
    // Notifications: which alert types the background watcher may send.
    val notifyJoin: Boolean = true,
    val notifyLeave: Boolean = true,
    val notifyCount: Boolean = true,
    val notifyServer: Boolean = true, // server went offline / is back online
    // UI
    val use24h: Boolean = true,
    // Game chat: how often the Chat screen (and the mod) check while Chat is open, and when to slow down.
    val chatPollSec: Int = 1,
    val chatIdleMin: Int = 10, // 0 = never slow down
)

object SettingsStore {
    fun load(ctx: Context): AppSettings {
        val p = ctx.getSharedPreferences("mc", 0)
        return AppSettings(
            p.getInt("interval_sec", 30), p.getBoolean("wifi_only", false),
            p.getBoolean("slow_saver", true), p.getBoolean("quiet_on", false),
            p.getInt("quiet_start", 23), p.getInt("quiet_end", 7),
            p.getInt("ui_refresh", 10),
            p.getBoolean("notify_join", true), p.getBoolean("notify_leave", true),
            p.getBoolean("notify_count", true), p.getBoolean("notify_server", true),
            p.getBoolean("use_24h", true),
            // The tracker's owner can set these for this phone from the dashboard; theirs wins.
            Cloud.forced(ctx, "chatSpeed") ?: p.getInt("chat_poll", 1), Cloud.forced(ctx, "chatIdle") ?: p.getInt("chat_idle", 10),
        )
    }

    fun save(ctx: Context, s: AppSettings) {
        ctx.getSharedPreferences("mc", 0).edit()
            .putInt("interval_sec", s.intervalSec).putBoolean("wifi_only", s.wifiOnly)
            .putBoolean("slow_saver", s.slowOnSaver).putBoolean("quiet_on", s.quietOn)
            .putInt("quiet_start", s.quietStart).putInt("quiet_end", s.quietEnd)
            .putInt("ui_refresh", s.uiRefreshSec)
            .putBoolean("notify_join", s.notifyJoin).putBoolean("notify_leave", s.notifyLeave)
            .putBoolean("notify_count", s.notifyCount).putBoolean("notify_server", s.notifyServer)
            .putBoolean("use_24h", s.use24h)
            // Keep the phone's own choice underneath an owner-set value, so it comes back if the owner lets go.
            .apply {
                if (Cloud.forced(ctx, "chatSpeed") == null) putInt("chat_poll", s.chatPollSec)
                if (Cloud.forced(ctx, "chatIdle") == null) putInt("chat_idle", s.chatIdleMin)
            }.apply()
        TimeFmt.use24h.value = s.use24h
    }
}

/**
 * Every clock time in the app goes through here, so the 12h / 24h choice applies everywhere.
 * [use24h] is Compose state, so screens redraw as soon as the setting changes.
 */
object TimeFmt {
    val use24h = mutableStateOf(true)

    fun init(ctx: Context) { use24h.value = SettingsStore.load(ctx).use24h }

    /** Date and time, e.g. "Fri 11 Dec, 14:05" or "Fri 11 Dec, 2:05 PM". */
    fun dateTime(ms: Long): String =
        SimpleDateFormat(if (use24h.value) "EEE d MMM, HH:mm" else "EEE d MMM, h:mm a", Locale.getDefault())
            .format(Date(ms))

    /** Minutes after midnight as a clock time, e.g. "14:05" or "2:05 PM". Wraps past midnight. */
    fun clock(min: Int): String {
        val m = ((min % 1440) + 1440) % 1440
        val h = m / 60
        if (use24h.value) return "%02d:%02d".format(h, m % 60)
        val h12 = if (h % 12 == 0) 12 else h % 12
        return "%d:%02d %s".format(h12, m % 60, if (h < 12) "AM" else "PM")
    }

    /** Time of day for a timestamp, e.g. "14:05" or "2:05 PM". */
    fun time(ms: Long): String =
        SimpleDateFormat(if (use24h.value) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(ms))

    /** A whole hour, e.g. "14:00" or "2 PM". */
    fun hour(h: Int): String {
        val x = ((h % 24) + 24) % 24
        if (use24h.value) return "%02d:00".format(x)
        val h12 = if (x % 12 == 0) 12 else x % 12
        return "$h12 ${if (x < 12) "AM" else "PM"}"
    }

    /** Short axis label for the hour chart, e.g. "06" or "6a". */
    fun axis(h: Int): String {
        if (use24h.value) return "%02d".format(h)
        val x = h % 24
        val h12 = if (x % 12 == 0) 12 else x % 12
        return "$h12${if (x < 12) "a" else "p"}"
    }
}

/**
 * The app is black and white plus one accent colour, picked in Settings from five presets.
 * The accent marks "online" and the weekday averages; warnings (like Cloudflare usage near the
 * limit) use the same colour a few shades darker. [index] is Compose state, so the whole app
 * recolours as soon as it changes.
 */
object Accent {
    val presets = listOf(
        "Green" to Color(0xFF3DDC84),
        "Blue" to Color(0xFF4D9DFF),
        "Red" to Color(0xFFFF5252),
        "Yellow" to Color(0xFFFFD43B),
        "Purple" to Color(0xFFB388FF),
    )
    val index = mutableIntStateOf(0)
    /** A colour picked on the hidden credits page (ARGB), or null to use the preset. */
    val custom = mutableStateOf<Long?>(null)

    val color: Color get() = custom.value?.let { Color(it) } ?: presets[index.intValue.coerceIn(0, presets.lastIndex)].second
    /** The accent a few shades darker, for warnings. */
    val warning: Color get() = lerp(color, Color.Black, 0.35f)
    /** A credits-page colour is in use: more of the app takes the colour (buttons, switches, headings, panels). */
    val tribute: Boolean get() = custom.value != null
    /** Black or white, whichever reads best on the accent. */
    val ink: Color get() = if (color.luminance() > 0.4f) Color.Black else Color.White

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences("mc", 0)
        index.intValue = p.getInt("accent", 0)
        custom.value = if (p.contains("accent_hex")) p.getLong("accent_hex", 0L) else null
    }
    fun set(ctx: Context, i: Int) {
        index.intValue = i
        custom.value = null
        ctx.getSharedPreferences("mc", 0).edit().putInt("accent", i).remove("accent_hex").apply()
    }
    /** Uses a credits-page colour as the accent until a preset is picked again. */
    fun setCustom(ctx: Context, argb: Long) {
        custom.value = argb
        ctx.getSharedPreferences("mc", 0).edit().putLong("accent_hex", argb).apply()
    }
}
