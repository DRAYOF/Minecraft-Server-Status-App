package com.example.mcstatus

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject

/**
 * No codes to type: every new install asks the tracker for access by itself (with its App ID), so it shows up in the
 * Access Dashboard, where the owner can search for it and give it free access (e.g. testers). Everyone else gets access
 * by subscribing ([Billing]). Approved phones get their key the next time they check.
 *
 * The phone makes a random secret ("poll", kept in the Vault); the tracker keeps only its hash, so only this
 * phone can pick up the key. Checking happens only while the app is open.
 */
object AccessRequest {
    const val NONE = 0
    const val PENDING = 1
    const val DENIED = 2

    /** Compose state, so Settings updates as soon as the answer comes in. */
    val state = mutableStateOf(NONE)

    /**
     * True until the user has answered the first-run notice. Nothing is sent before they tap Allow
     * (Google Play's prominent disclosure rule and Singapore's PDPA consent / notification obligations).
     */
    val askConsent = mutableStateOf(false)

    private const val POLL = "req_poll"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("access_req", 0)

    fun init(ctx: Context) {
        val p = prefs(ctx)
        state.value = when {
            Cloud.enabled(ctx) -> NONE
            p.getString("id", null) != null -> PENDING
            p.getBoolean("denied", false) -> DENIED
            else -> NONE
        }
        askConsent.value = !Cloud.enabled(ctx) && !p.getBoolean("asked", false) && !p.contains("consent")
    }

    /** The user's answer to the first-run notice. Allow sends the request now; Not now sends nothing. */
    fun consent(ctx: Context, yes: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean("consent", yes).apply { if (!yes) putBoolean("asked", true) }.apply()
        askConsent.value = false
        if (yes) Thread { runCatching { ask(app) } }.start()
    }

    private fun name() = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL).filter { it.isNotBlank() }
        .distinct().joinToString(" ").take(40)

    /** Sends a request to the owner. Throws with a plain-English message. */
    fun ask(ctx: Context) {
        prefs(ctx).edit().putBoolean("consent", true).apply() // tapping Request is the user's own choice
        val poll = "p_" + java.util.UUID.randomUUID().toString().replace("-", "") +
            java.util.UUID.randomUUID().toString().replace("-", "")
        val r = JSONObject(Cloud.call("POST", "${Cloud.URL}/api/request", "",
            JSONObject().put("name", name()).put("poll", poll).put("appId", AppId.get(ctx)).toString()))
        Vault.put(ctx, POLL, poll)
        prefs(ctx).edit().putString("id", r.getString("id")).putBoolean("asked", true).remove("denied").apply()
        state.value = PENDING
    }

    /** First start: ask once by itself, so a new user never has to type anything. */
    fun askOnce(ctx: Context) {
        if (Cloud.enabled(ctx) || prefs(ctx).getBoolean("asked", false)) return
        if (!prefs(ctx).getBoolean("consent", false)) return // only after Allow on the first-run notice
        runCatching { ask(ctx) }
    }

    /** Checks a waiting request. Returns true when the key just arrived (the phone is now connected). */
    fun check(ctx: Context): Boolean {
        val id = prefs(ctx).getString("id", null) ?: return false
        if (Cloud.enabled(ctx)) { clear(ctx); return false }
        val poll = Vault.get(ctx, POLL)
        val r = try {
            JSONObject(Cloud.call("POST", "${Cloud.URL}/api/request/status", "",
                JSONObject().put("id", id).put("poll", poll).toString()))
        } catch (e: IllegalStateException) {
            // The tracker forgot the request (too old, or removed): let the user ask again.
            if (e.message?.startsWith("No such request") == true) clear(ctx)
            return false
        }
        when (r.optString("status")) {
            "approved" -> {
                val key = r.optString("key")
                if (!key.startsWith("dk_")) return false
                Cloud.connectWithKey(ctx, key, r)
                clear(ctx)
                return true
            }
            "denied" -> { clear(ctx); prefs(ctx).edit().putBoolean("denied", true).apply(); state.value = DENIED }
        }
        return false
    }

    /** Stops waiting (the request stays on the dashboard until it's answered or expires). */
    fun cancel(ctx: Context) = clear(ctx)

    /** Deletes this phone's waiting request on the tracker too (Delete my cloud data). Best effort. */
    fun forget(ctx: Context) {
        val id = prefs(ctx).getString("id", null)
        if (id != null) runCatching {
            Cloud.call("POST", "${Cloud.URL}/api/request/cancel", "",
                JSONObject().put("id", id).put("poll", Vault.get(ctx, POLL)).toString())
        }
        clear(ctx)
        // Asked once already: don't send a new request by itself after the user deleted their data.
        prefs(ctx).edit().putBoolean("asked", true).apply()
    }

    private fun clear(ctx: Context) {
        Vault.put(ctx, POLL, null)
        prefs(ctx).edit().remove("id").apply()
        state.value = if (prefs(ctx).getBoolean("denied", false)) DENIED else NONE
    }
}

/**
 * This app's own ID, e.g. "MC-7K2P-QX9D": made once, shown in Settings, and sent with the access request,
 * so the owner can match the request in the dashboard to the person. Kept in its own prefs (not in backups),
 * so a backup restored on another phone doesn't copy it.
 */
object AppId {
    private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ" // no 0/O or 1/I, easy to read out loud

    fun get(ctx: Context): String {
        val p = ctx.getSharedPreferences("ident", 0)
        p.getString("app_id", null)?.let { return it }
        val r = java.security.SecureRandom()
        val c = (1..8).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("")
        val id = "MC-${c.take(4)}-${c.drop(4)}"
        p.edit().putString("app_id", id).apply()
        return id
    }
}
