package com.example.mcstatus

import android.content.Context
import org.json.JSONObject

/**
 * Saves everything the app keeps (servers, settings, player history and merges) to one JSON file,
 * and restores it. A safety net for the rare case where the app has to be uninstalled.
 */
object Backup {
    private const val FORMAT = 1

    fun export(ctx: Context): String {
        val prefs = JSONObject()
        ctx.getSharedPreferences("mc", 0).all.forEach { (k, v) ->
            if (k == "last_nid") return@forEach // per-install bookkeeping, not worth restoring
            val t = when (v) {
                is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is String -> "s"
                else -> return@forEach
            }
            prefs.put(k, JSONObject().put("t", t).put("v", v))
        }
        return JSONObject()
            .put("app", "mcstatus").put("format", FORMAT).put("created", System.currentTimeMillis())
            .put("prefs", prefs).put("history", Sessions.exportTables(ctx))
            .toString()
    }

    /** Replaces all current data with the backup. Throws if the file isn't an MC Status backup. */
    fun import(ctx: Context, text: String) {
        val o = JSONObject(text)
        require(o.optString("app") == "mcstatus") { "This isn't an MC Status backup file." }
        require(o.optInt("format", 0) in 1..FORMAT) { "This backup is from a newer version of the app. Update the app first." }
        val prefs = o.getJSONObject("prefs")
        val e = ctx.getSharedPreferences("mc", 0).edit().clear()
        prefs.keys().forEach { k ->
            val p = prefs.getJSONObject(k)
            when (p.getString("t")) {
                "b" -> e.putBoolean(k, p.getBoolean("v"))
                "i" -> e.putInt(k, p.getInt("v"))
                "l" -> e.putLong(k, p.getLong("v"))
                "f" -> e.putFloat(k, p.getDouble("v").toFloat())
                "s" -> e.putString(k, p.getString("v"))
            }
        }
        Sessions.importTables(ctx, o.optJSONObject("history") ?: JSONObject())
        e.commit()
        TimeFmt.init(ctx)
    }
}
