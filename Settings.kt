package com.example.mcstatus

import android.content.Context

data class AppSettings(
    val intervalSec: Int = 30,
    val wifiOnly: Boolean = false,
    val slowOnSaver: Boolean = true,
    val quietOn: Boolean = false,
    val quietStart: Int = 23,
    val quietEnd: Int = 7,
    val uiRefreshSec: Int = 10,
)

object SettingsStore {
    fun load(ctx: Context): AppSettings {
        val p = ctx.getSharedPreferences("mc", 0)
        return AppSettings(
            p.getInt("interval_sec", 30), p.getBoolean("wifi_only", false),
            p.getBoolean("slow_saver", true), p.getBoolean("quiet_on", false),
            p.getInt("quiet_start", 23), p.getInt("quiet_end", 7),
            p.getInt("ui_refresh", 10),
        )
    }

    fun save(ctx: Context, s: AppSettings) {
        ctx.getSharedPreferences("mc", 0).edit()
            .putInt("interval_sec", s.intervalSec).putBoolean("wifi_only", s.wifiOnly)
            .putBoolean("slow_saver", s.slowOnSaver).putBoolean("quiet_on", s.quietOn)
            .putInt("quiet_start", s.quietStart).putInt("quiet_end", s.quietEnd)
            .putInt("ui_refresh", s.uiRefreshSec).apply()
    }
}
