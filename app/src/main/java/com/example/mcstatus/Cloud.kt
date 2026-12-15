package com.example.mcstatus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Optional always-on playtime tracker: a Cloudflare Worker (see /worker in the repo) checks the
 * servers once a minute even when the phone is off or the app was force-stopped. This downloads
 * its sessions; [Sessions.history] combines them with the phone's own, counting overlapping time once.
 *
 * URL and token live in the "mc" prefs (so they are in backups). Sync status lives in "cloud" prefs,
 * so writing it doesn't wake the background watcher (which listens to "mc").
 */
/** Requests the tracker counted today (UTC day) against the free daily limit. */
data class CloudUsage(val today: Int, val yesterday: Int, val limit: Int, val resetsAt: Long)

object Cloud {
    const val MAX_SERVERS = 6
    @Volatile private var lastTry = 0L

    /** Same key the Worker uses for a server: lower-case host and port, e.g. "play.example.com:25565". */
    fun key(address: String): String {
        val (h, p) = parseAddress(address)
        return "${h.lowercase()}:$p"
    }

    fun url(ctx: Context): String = ctx.getSharedPreferences("mc", 0).getString("cloud_url", "") ?: ""
    fun token(ctx: Context): String = ctx.getSharedPreferences("mc", 0).getString("cloud_token", "") ?: ""
    fun enabled(ctx: Context) = url(ctx).isNotBlank() && token(ctx).isNotBlank()

    private fun key(ctx: Context) = url(ctx) + "|" + token(ctx).hashCode()
    /** Set up AND has synced at least once with this address and token. Cloudflare-only options show only then. */
    fun synced(ctx: Context) =
        enabled(ctx) && ctx.getSharedPreferences("cloud", 0).getString("ok_key", null) == key(ctx)

    fun save(ctx: Context, url: String, token: String) {
        var u = url.trim().trimEnd('/')
        if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        ctx.getSharedPreferences("mc", 0).edit()
            .putString("cloud_url", u).putString("cloud_token", token.trim()).apply()
    }

    /** Today's Cloudflare usage, or null if the tracker can't be reached. */
    fun usage(ctx: Context): CloudUsage? = runCatching {
        val r = JSONObject(call("GET", "${url(ctx)}/api/usage", token(ctx), null))
        CloudUsage(r.optInt("today"), r.optInt("yesterday"), r.optInt("limit", 100_000), r.optLong("resetsAt"))
    }.getOrNull()

    fun status(ctx: Context): String = ctx.getSharedPreferences("cloud", 0).getString("status", "") ?: ""
    private fun setStatus(ctx: Context, s: String) =
        ctx.getSharedPreferences("cloud", 0).edit().putString("status", s).apply()

    /** Syncs if the last attempt was over [minGapMs] ago. Returns true if new data arrived. */
    fun syncIfDue(ctx: Context, minGapMs: Long): Boolean {
        if (!enabled(ctx) || System.currentTimeMillis() - lastTry < minGapMs) return false
        return runCatching { sync(ctx) }.getOrDefault(false)
    }

    /** Tells the Worker which servers to watch, then downloads new sessions. Throws on failure. */
    @Synchronized
    fun sync(ctx: Context): Boolean {
        lastTry = System.currentTimeMillis()
        try {
            val base = url(ctx)
            val token = token(ctx)
            require(base.isNotBlank() && token.isNotBlank()) { "Enter the tracker address and token." }
            // Servers with "Record history" on are the ones the tracker watches.
            val watch = ServerStore.load(ctx).filter { it.record }.map { key(it.address) }.distinct()
            require(watch.size <= MAX_SERVERS) {
                "The tracker can watch up to $MAX_SERVERS servers. Turn off history for some."
            }
            call("PUT", "$base/api/servers", token, JSONObject().put("servers", JSONArray(watch)).toString())
            var changed = false
            var notes = listOf<String>()
            var pages = 0
            do {
                val cursor = Sessions.cloudCursor(ctx, base)
                val r = JSONObject(call("GET", "$base/api/sessions?cursor=" + URLEncoder.encode(cursor, "UTF-8"), token, null))
                val rows = r.optJSONArray("sessions") ?: JSONArray()
                val sv = r.optJSONArray("servers") ?: JSONArray()
                if (Sessions.storeCloud(ctx, base, rows, r.optString("cursor", cursor), sv, r.optLong("now", System.currentTimeMillis()))) changed = true
                notes = (0 until sv.length()).mapNotNull { i ->
                    val s = sv.getJSONObject(i)
                    val a = s.optString("address")
                    when {
                        !s.isNull("error") && s.optString("error").isNotBlank() -> "$a: can't reach (${s.optString("error")})"
                        s.optBoolean("namesHidden") -> "$a hides player names, so the tracker can't record playtime."
                        else -> null
                    }
                }
            } while (r.optBoolean("more") && ++pages < 50)
            val time = TimeFmt.dateTime(System.currentTimeMillis())
            setStatus(ctx, (listOf("Synced $time. Watching ${watch.size} server(s).") + notes).joinToString("\n"))
            ctx.getSharedPreferences("cloud", 0).edit().putString("ok_key", key(ctx)).apply()
            return changed
        } catch (e: Exception) {
            setStatus(ctx, "Sync failed: " + explain(e))
            throw e
        }
    }

    /** Plain-English reason with what to do about it. */
    internal fun explain(e: Exception): String = when (e) {
        is java.net.UnknownHostException ->
            "Can't find that address. Check the tracker address (it ends in workers.dev) and that the phone is online."
        is java.net.SocketTimeoutException -> "The tracker didn't answer in time. Check your internet and try again."
        is java.net.MalformedURLException -> "The tracker address isn't valid. It should look like mc-status-tracker.NAME.workers.dev"
        is javax.net.ssl.SSLException, is java.net.ConnectException ->
            "Couldn't connect to the tracker. Check the address and your internet, then try again."
        is org.json.JSONException ->
            "That address answered, but it isn't the tracker. Check the tracker address (it ends in workers.dev)."
        else -> e.message ?: e.javaClass.simpleName
    }

    internal fun call(method: String, url: String, token: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull()?.ifBlank { null }
                throw IllegalStateException(
                    when {
                        code == 401 -> "Wrong password. The Token here must exactly match the MC_TRACKER_TOKEN secret on GitHub. " +
                            "If you changed that secret, run \"Deploy playtime tracker\" in GitHub Actions again first."
                        code == 404 && msg == null -> "Nothing found at that address. Check the tracker address (it ends in workers.dev)."
                        code == 503 && msg != null -> "$msg Then run \"Deploy playtime tracker\" in GitHub Actions again."
                        msg != null -> msg
                        else -> "The tracker answered with error $code. Check the address and try again."
                    }
                )
            }
            return text
        } finally {
            c.disconnect()
        }
    }
}
