package com.example.mcstatus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Optional always-on playtime tracker: a Cloudflare Worker checks the servers once a minute even
 * when the phone is off or the app was force-stopped. This downloads its sessions; [Sessions.history]
 * combines them with the phone's own, counting overlapping time once.
 *
 * Joining: the phone asks for access by itself ([AccessRequest]); once the owner approves it in the
 * dashboard, the phone gets its own access key ("dk_..."), kept encrypted in [Vault]. No codes are typed. The app itself holds no password or token:
 * the tracker address below is public and useless without a key.
 * Sync status and what this phone may do live in "cloud" prefs (not in backups, and writing them
 * doesn't wake the background watcher, which listens to "mc").
 */
/** Requests the tracker counted today (UTC day) against the free daily limit. */
data class CloudUsage(val today: Int, val yesterday: Int, val limit: Int, val resetsAt: Long)

/** What the owner allows this phone: playtime only, + read game chat, or full (+ send chat). */
data class Access(
    val name: String, val level: String, val maxServers: Int, val dailyLimit: Int, val usedToday: Int, val paused: Boolean,
    /** "sub" = paid with the monthly subscription, "free" = the owner gave free access. */
    val plan: String = "free",
) {
    val chat get() = level == "read" || level == "full"
    val send get() = level == "full"
    val label get() = when (level) { "full" -> "Full"; "read" -> "+ Read chat"; else -> "Playtime only" }
}

object Cloud {
    /** The tracker built into the app. Not a secret: every call needs this phone's own access key. */
    const val URL = "https://mc-status-tracker.draydenler.workers.dev"
    private const val KEY = "access_key"
    private const val PAUSED_MSG = "The owner paused this phone's access." // same text as the Worker
    @Volatile private var lastTry = 0L

    /** Same key the Worker uses for a server: lower-case host and port, e.g. "play.example.com:25565". */
    fun key(address: String): String {
        val (h, p) = parseAddress(address)
        return "${h.lowercase()}:$p"
    }

    private fun cloud(ctx: Context) = ctx.getSharedPreferences("cloud", 0)

    fun url(ctx: Context): String = URL
    fun token(ctx: Context): String = Vault.get(ctx, KEY)
    fun enabled(ctx: Context) = token(ctx).startsWith("dk_")

    /** Joined AND has synced at least once. Cloudflare-only options show only then. */
    fun synced(ctx: Context) = enabled(ctx) && cloud(ctx).getBoolean("ok", false)

    /** Servers the owner lets this phone have the tracker watch. */
    fun maxServers(ctx: Context) = cloud(ctx).getInt("max", 2)

    fun access(ctx: Context): Access? {
        val c = cloud(ctx)
        if (!enabled(ctx) || !c.contains("level")) return null
        return Access(c.getString("name", "") ?: "", c.getString("level", "play") ?: "play", c.getInt("max", 2),
            c.getInt("limit", 0), c.getInt("used", 0), c.getBoolean("paused", false), c.getString("plan", "free") ?: "free")
    }

    /** Connected through a subscription that has run out (cancelled and past its end, or the payment failed). */
    fun subEnded(ctx: Context) = enabled(ctx) && cloud(ctx).getBoolean("ended", false)
    /** Chat button and Game chat settings: only for codes that include chat. */
    fun chatAllowed(ctx: Context) = synced(ctx) && access(ctx)?.chat == true
    fun sendAllowed(ctx: Context) = synced(ctx) && access(ctx)?.send == true

    /**
     * Access and owner-set settings. They arrive with redeem, and then only with a normal sync when the owner
     * changed something in the dashboard (the phone sends the change number it has; no extra requests).
     */
    internal fun saveAccess(ctx: Context, r: JSONObject) {
        cloud(ctx).edit().putString("name", r.optString("name")).putString("level", r.optString("level", "play"))
            .putInt("max", r.optInt("maxServers", 2)).putInt("limit", r.optInt("dailyLimit", 0))
            .putInt("used", r.optInt("usedToday", 0)).putBoolean("paused", r.optBoolean("paused"))
            .putInt("ver", r.optInt("ver", 0))
            .putString("plan", r.optString("plan", "free")).putBoolean("ended", false)
            .putString("forced", (r.optJSONObject("settings") ?: JSONObject()).toString())
            .apply { r.optJSONArray("credits")?.let { putString("credits", it.toString()) } }.apply()
    }

    /** A setting the owner set for this phone (sync, chatSpeed, chatIdle), or null if the phone chooses. */
    fun forced(ctx: Context, name: String): Int? {
        // No key check here (that needs the Keystore): disconnecting clears these prefs anyway.
        val o = runCatching { JSONObject(cloud(ctx).getString("forced", "{}") ?: "{}") }.getOrNull() ?: return null
        return if (o.has(name)) o.optInt(name) else null
    }

    /** How often the open app syncs with the tracker: the owner's choice, else every 2 minutes. */
    fun syncEveryMs(ctx: Context): Long = (forced(ctx, "sync")?.times(60_000L)) ?: 120_000L

    /**
     * One-time cleanup: older versions kept a tracker address and token in the "mc" prefs (and so in
     * backup files). Those are removed; this version gets its key by asking the owner.
     */
    fun scrubOld(ctx: Context) {
        val mc = ctx.getSharedPreferences("mc", 0)
        if (mc.contains("cloud_url") || mc.contains("cloud_token") || mc.contains("chat_url") || mc.contains("chat_token"))
            mc.edit().remove("cloud_url").remove("cloud_token").remove("chat_url").remove("chat_token").apply()
    }

    /** Saves a key the owner approved for this phone (no code typed), then syncs. */
    fun connectWithKey(ctx: Context, key: String, r: JSONObject) {
        Vault.put(ctx, KEY, key)
        cloud(ctx).edit().clear().apply()
        saveAccess(ctx, r)
        runCatching { sync(ctx) }
    }

    /**
     * Hands a Google Play purchase to the tracker. The tracker checks it with Google and answers with this phone's key.
     * Sends the phone's current key too (if any), so a renewed or restarted subscription keeps the same user.
     */
    fun subscribe(ctx: Context, purchaseToken: String) {
        val name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL).filter { it.isNotBlank() }
            .distinct().joinToString(" ").take(40)
        val body = JSONObject().put("purchaseToken", purchaseToken).put("product", Billing.PRODUCT)
            .put("appId", AppId.get(ctx)).put("name", name)
        val r = JSONObject(call("POST", "$URL/api/subscribe", if (enabled(ctx)) token(ctx) else "", body.toString()))
        val key = r.optString("key")
        if (key.startsWith("dk_")) connectWithKey(ctx, key, r) else saveAccess(ctx, r)
        AccessRequest.cancel(ctx) // no need to wait for the owner any more
    }

    /** False when the tracker has no room for new subscribers right now (so nobody pays for nothing). */
    fun openForSubscribers(): Boolean = runCatching {
        JSONObject(call("GET", "$URL/api/plan", "", null)).optBoolean("open", true)
    }.getOrDefault(true)

    /**
     * Deletes everything the tracker keeps for this phone (its access, its servers' link to it, its chat, usage counts)
     * and forgets the key. Saved history on the phone stays.
     */
    fun deleteCloudData(ctx: Context) {
        if (enabled(ctx)) {
            try { call("DELETE", "$URL/api/me", token(ctx), null) } catch (e: AccessGone) { /* already gone */ }
        }
        AccessRequest.forget(ctx)
        disconnect(ctx)
    }

    /** A one-time code for this user's chat mod (typed in game: /mcserverstatus key CODE). */
    fun modCode(ctx: Context): String =
        JSONObject(call("POST", "$URL/api/mod-code", token(ctx), "{}")).getString("code")

    /** Forgets this phone's access key. A new code is needed to join again. */
    fun disconnect(ctx: Context) {
        Vault.put(ctx, KEY, null)
        cloud(ctx).edit().clear().putString("status", "Disconnected.").apply()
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
            require(token.startsWith("dk_")) { "Request access first." }
            // Servers with "Record history" on are the ones the tracker watches.
            // Bedrock servers answer over UDP only, which Cloudflare Workers can't send, so the phone tracks those itself.
            val watch = ServerStore.load(ctx).filter { it.record && !it.isBedrock }.map { key(it.address) }.distinct()
            val max = maxServers(ctx)
            require(watch.size <= max) {
                "This phone can have the tracker watch $max server(s). Turn off history for some."
            }
            call("PUT", "$base/api/servers", token, JSONObject().put("servers", JSONArray(watch)).toString())
            var changed = false
            var notes = listOf<String>()
            var pages = 0
            do {
                val cursor = Sessions.cloudCursor(ctx, base)
                val ver = cloud(ctx).getInt("ver", 0)
                val r = JSONObject(call("GET", "$base/api/sessions?cursor=" + URLEncoder.encode(cursor, "UTF-8") + "&v=$ver", token, null))
                // The owner changed this phone's access or settings: apply them now.
                r.optJSONObject("access")?.let { saveAccess(ctx, it) }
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
            cloud(ctx).edit().putBoolean("ok", true).apply()
            return changed
        } catch (e: Exception) {
            // The owner revoked this phone: forget the key so the code box shows again.
            if (e is AccessGone) disconnect(ctx)
            if (e is SubscriptionEnded) cloud(ctx).edit().putBoolean("ended", true).apply()
            if (e.message == PAUSED_MSG) cloud(ctx).edit().putBoolean("paused", true).apply()
            setStatus(ctx, "Sync failed: " + explain(e))
            throw e
        }
    }

    /** Plain-English reason with what to do about it. */
    internal fun explain(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "Can't reach the tracker. Check that the phone is online."
        is java.net.SocketTimeoutException -> "The tracker didn't answer in time. Check your internet and try again."
        is javax.net.ssl.SSLException, is java.net.ConnectException ->
            "Couldn't connect to the tracker. Check your internet, then try again."
        is org.json.JSONException -> "The tracker answered strangely. Try again later."
        else -> e.message ?: e.javaClass.simpleName
    }

    internal fun call(method: String, url: String, token: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.instanceFollowRedirects = false
            if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("X-App-Version", BuildConfig.VERSION_NAME)
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val o = runCatching { JSONObject(text) }.getOrNull()
                val msg = o?.optString("error")?.ifBlank { null }
                if (code == 401 && o?.optBoolean("gone") == true) throw AccessGone(msg ?: "This phone's access was removed.")
                if (code == 402) throw SubscriptionEnded(msg ?: "Your subscription has ended.")
                throw IllegalStateException(
                    when {
                        msg != null -> msg
                        code == 401 -> "The tracker didn't accept this phone. Request access again in Settings."
                        else -> "The tracker answered with error $code. Try again later."
                    }
                )
            }
            return text
        } finally {
            c.disconnect()
        }
    }
}

/** The owner revoked this phone's access key. */
class AccessGone(message: String) : IllegalStateException(message)

/** This phone's subscription ran out. The key is kept, so subscribing again reconnects the same user. */
class SubscriptionEnded(message: String) : IllegalStateException(message)
