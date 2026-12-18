package com.example.mcstatus

import android.content.Context
import org.json.JSONObject

/**
 * Saves everything the app keeps (servers, settings, player history and merges) to one JSON file,
 * and restores it. A safety net for the rare case where the app has to be uninstalled.
 */
object Backup {
    private const val FORMAT = 1
    private val SECRET_KEYS = setOf("cloud_url", "cloud_token", "chat_url", "chat_token")

    fun export(ctx: Context): String {
        val prefs = JSONObject()
        ctx.getSharedPreferences("mc", 0).all.forEach { (k, v) ->
            if (k == "last_nid") return@forEach // per-install bookkeeping, not worth restoring
            if (k in SECRET_KEYS) return@forEach // tracker access never goes into a backup file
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
        require(o.optString("app") == "mcstatus") { "This isn't a BlockPulse backup file." }
        require(o.optInt("format", 0) in 1..FORMAT) { "This backup is from a newer version of the app. Update the app first." }
        val prefs = o.getJSONObject("prefs")
        val e = ctx.getSharedPreferences("mc", 0).edit().clear()
        prefs.keys().forEach { k ->
            if (k in SECRET_KEYS) return@forEach // old backups may hold a tracker token: never restore it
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

/**
 * Automatic backups. Each one is a dated JSON file in Downloads/MC Status (one per day, newest
 * [KEEP] kept), so it survives uninstalling the app. On Android 9 and older the files go to the
 * app's own folder on the phone storage (Android/data/com.example.mcstatus/files/MC Status) instead,
 * which needs no storage permission.
 *
 * When: every time the app is opened (default), once a day at a set hour, or every few hours.
 */
object AutoBackup {
    const val MODE_OPEN = 0
    const val MODE_DAILY = 1
    const val MODE_EVERY = 2
    const val FOLDER = "BlockPulse"
    private const val KEEP = 7
    private const val REQ = 4301

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mc", 0)
    fun mode(ctx: Context) = prefs(ctx).getInt("backup_mode", MODE_OPEN)
    fun hour(ctx: Context) = prefs(ctx).getInt("backup_hour", 3)
    fun everyHours(ctx: Context) = prefs(ctx).getInt("backup_every", 6)
    fun last(ctx: Context) = prefs(ctx).getLong("backup_last", 0L)

    fun setPlan(ctx: Context, mode: Int, hour: Int, every: Int) {
        prefs(ctx).edit().putInt("backup_mode", mode).putInt("backup_hour", hour).putInt("backup_every", every).apply()
        schedule(ctx)
    }

    /** Writes a backup now. Returns null on success, or an error message. */
    @Synchronized
    fun run(ctx: Context): String? = runCatching {
        val bytes = Backup.export(ctx).toByteArray()
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val name = "mc-status-backup-$day.json"
        if (android.os.Build.VERSION.SDK_INT >= 29) writeMediaStore(ctx, name, bytes) else writeAppFolder(ctx, name, bytes)
        prefs(ctx).edit().putLong("backup_last", System.currentTimeMillis()).apply()
    }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }

    @androidx.annotation.RequiresApi(29)
    private fun writeMediaStore(ctx: Context, name: String, bytes: ByteArray) {
        val cr = ctx.contentResolver
        val coll = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val path = android.os.Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/"
        val col = android.provider.MediaStore.MediaColumns.DISPLAY_NAME
        // Our own backups in the folder, newest first. (After a reinstall Android hides older ones from us.)
        val mine = mutableListOf<Pair<Long, String>>()
        cr.query(
            coll, arrayOf(android.provider.MediaStore.MediaColumns._ID, col),
            "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(path),
            "$col DESC",
        )?.use { c -> while (c.moveToNext()) mine.add(c.getLong(0) to c.getString(1)) }
        val existing = mine.firstOrNull { it.second == name }?.first
        val uri = if (existing != null) android.content.ContentUris.withAppendedId(coll, existing)
        else cr.insert(coll, android.content.ContentValues().apply {
            put(col, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, path)
        }) ?: error("Couldn't create the backup file")
        cr.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
        // Keep only the newest few days.
        val names = (mine.map { it.second } + name).distinct().sortedDescending()
        for ((id, n) in mine) if (n !in names.take(KEEP))
            runCatching { cr.delete(android.content.ContentUris.withAppendedId(coll, id), null, null) }
    }

    private fun appFolder(ctx: Context) = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, FOLDER)

    private fun writeAppFolder(ctx: Context, name: String, bytes: ByteArray) {
        val dir = appFolder(ctx).apply { mkdirs() }
        java.io.File(dir, name).writeBytes(bytes)
        dir.listFiles { f -> f.name.startsWith("mc-status-backup-") }
            ?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
    }

    /** Where the backups are, for the "Show backup" button (the system file picker opens there). */
    fun folderUri(): android.net.Uri = android.provider.DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:" + android.os.Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER,
    )

    /** Path shown under the buttons. */
    fun folderLabel(ctx: Context): String =
        if (android.os.Build.VERSION.SDK_INT >= 29) "Downloads/$FOLDER" else appFolder(ctx).path

    private fun pending(ctx: Context) = android.app.PendingIntent.getBroadcast(
        ctx, REQ, android.content.Intent(ctx, BackupAlarmReceiver::class.java),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Plans the next timed backup, or cancels it in "app open" mode. Safe to call any time. */
    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val pi = pending(ctx)
        val now = System.currentTimeMillis()
        val at = when (mode(ctx)) {
            MODE_DAILY -> java.util.Calendar.getInstance().run {
                set(java.util.Calendar.HOUR_OF_DAY, hour(ctx)); set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                if (timeInMillis <= now) add(java.util.Calendar.DAY_OF_MONTH, 1)
                timeInMillis
            }
            MODE_EVERY -> maxOf(now + 60_000L, last(ctx) + everyHours(ctx) * 3_600_000L)
            else -> { runCatching { am.cancel(pi) }; return }
        }
        // Inexact is fine for a backup and costs no battery; it still fires in deep sleep.
        runCatching { am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi) }
    }
}

/** Fired at the planned backup time: write the backup off the main thread, then plan the next. */
class BackupAlarmReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: android.content.Intent?) {
        val done = goAsync()
        Thread {
            try { AutoBackup.run(ctx.applicationContext); AutoBackup.schedule(ctx.applicationContext) }
            finally { done.finish() }
        }.start()
    }
}
