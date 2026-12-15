package com.example.mcstatus

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Foreground service that watches every server with alerts turned on. */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val nextId = AtomicInteger(100)

    // Lets the sleep end early when settings change, instead of waking up on a timer to check.
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> wake.trySend(Unit) }
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { wake.trySend(Unit) }
    }

    private class Track {
        var prev: Set<String>? = null
        var count = -1
        var lastFull = false
        var lastQueryTry = 0L
        var queryWorks = false // the query answered before: a miss is a lost packet, so retry next round
        var fails = 0          // missed pings in a row
        var everOk = false     // answered at least once since watching started (no alert at startup)
        var down = false       // announced as offline
    }

    companion object {
        @Volatile private var running: MonitorService? = null

        /** Ask the running watcher to check now. Returns false if it isn't running. */
        fun poke(): Boolean = running?.wake?.trySend(Unit)?.isSuccess ?: false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        getSharedPreferences("mc", 0).registerOnSharedPreferenceChangeListener(prefsListener)
        ContextCompat.registerReceiver(
            this, powerReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        val active = ServerStore.load(this).filter { it.notify || it.record }
        ServiceCompat.startForeground(
            this, 1, ongoing(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (active.isEmpty()) { stopSelf(); return START_NOT_STICKY }
        if (job?.isActive != true) job = scope.launch { monitor() }
        return START_STICKY
    }

    private suspend fun monitor() {
        val tracks = ConcurrentHashMap<String, Track>()
        while (currentCoroutineContext().isActive) {
            // Keep the CPU on for this round only, so checks finish even if the screen is off.
            Keepalive.hold(this)
            val active = ServerStore.load(this).filter { it.notify || it.record }
            if (active.isEmpty()) { Keepalive.cancel(this); Keepalive.release(); stopSelf(); return }
            val cfg = SettingsStore.load(this)
            val cloudOnly = cloudOnly(cfg)
            showMode(cloudOnly)
            val paused = cloudOnly || pauseReason(cfg) != null
            if (!paused) {
                tracks.keys.retainAll(active.map { it.id }.toSet())
                // All servers are checked together so the radio wakes once per round.
                coroutineScope {
                    active.map { sv -> async { check(sv, tracks.getOrPut(sv.id) { Track() }) } }.awaitAll()
                }
            } else {
                tracks.clear() // re-baseline after a pause so nothing is announced late
            }
            // Cloud-only: no need to wake the phone; the Battery Saver broadcast ends the wait early.
            sleepInterval(if (cloudOnly) 15 * 60_000L else if (paused) 60_000L else Long.MAX_VALUE)
        }
    }

    private fun saverOn() = (getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode

    /**
     * Battery Saver with the Cloudflare tracker set up: the phone stops checking in the background
     * (no alerts, no phone history) and the tracker records playtime instead.
     */
    private fun cloudOnly(cfg: AppSettings) = cfg.slowOnSaver && saverOn() && Cloud.enabled(this)

    private var shownCloudOnly: Boolean? = null
    private fun showMode(cloudOnly: Boolean) {
        if (shownCloudOnly == cloudOnly) return
        shownCloudOnly = cloudOnly
        nm().notify(1, ongoing(if (cloudOnly) "Battery Saver: Cloudflare only, alerts paused" else "Alerts on"))
    }

    /** Why checking is paused right now, or null if it should run. */
    private fun pauseReason(cfg: AppSettings): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "no connection"
        if (cfg.wifiOnly && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            return "waiting for Wi-Fi"
        return null
    }

    /** Quiet hours only silence alerts; checking and history recording keep running. */
    private fun isQuiet(cfg: AppSettings): Boolean {
        if (!cfg.quietOn) return false
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val s = cfg.quietStart
        val e = cfg.quietEnd
        return if (s == e) false else if (s < e) h in s until e else (h >= s || h < e)
    }

    /**
     * One sleep for the whole interval; ends early if settings or Battery Saver change, or when
     * the Doze-safe alarm fires. The coroutine timer stops while the CPU sleeps, so the alarm is
     * what actually wakes the phone in deep sleep; the timer covers the screen-on case.
     */
    private suspend fun sleepInterval(capMs: Long) {
        wake.tryReceive() // drop stale signals
        val cfg = SettingsStore.load(this)
        // Without the tracker, Battery Saver falls back to checking 4x less often.
        val factor = if (cfg.slowOnSaver && saverOn() && !Cloud.enabled(this)) 4 else 1
        val target = minOf(cfg.intervalSec * 1000L * factor, capMs)
        Keepalive.schedule(this, target)
        Keepalive.release() // let the phone sleep until the next round
        withTimeoutOrNull(target) { wake.receive() }
    }

    private fun check(sv: Server, t: Track) {
        val (host, port) = parseAddress(sv.address)
        // The extra full-list (query) attempt costs a UDP timeout, so only retry it every 5 minutes.
        val now = System.currentTimeMillis()
        val tryQuery = t.lastFull || t.queryWorks || now - t.lastQueryTry > 5 * 60_000L
        if (!t.lastFull && tryQuery) t.lastQueryTry = now
        // withPing = false: skip the latency round trip, which neither alerts nor history need.
        val res = runCatching { McPing.fetch(host, port, tryQuery, withPing = false) }
        // No answer twice in a row: the server is treated as off and everyone as gone.
        if (sv.record) Sessions.pingResult(this, sv.id, res.isSuccess)
        serverAlerts(sv, t, res.getOrNull())
        res.onSuccess { s ->
            t.lastFull = s.fullPlayerList
            t.queryWorks = s.queryWorks
            // Names are reliable only with the full list (query) or when the sample covers everyone.
            val complete = s.fullPlayerList || s.players.size >= s.online
            if (sv.record) Sessions.seeUuids(this, sv.id, s.ids)
            if (sv.record && complete) Sessions.observe(this, sv.id, s.players)
            if (sv.notify) {
                val cfg = SettingsStore.load(this)
                // During quiet hours the player list is still tracked (so nothing is announced
                // late when they end), but no alerts are sent.
                val quiet = isQuiet(cfg)
                val tail = "${sv.name} · ${s.online}/${s.max} online"
                if (complete) {
                    val cur = s.players.toSet()
                    t.prev?.let { p ->
                        val joined = cur - p
                        val left = p - cur
                        if (joined.isNotEmpty() || left.isNotEmpty()) {
                            // Show the member name next to merged usernames, e.g. "Bobby (Robert) joined".
                            val alias = runCatching { Sessions.aliases(this, sv.id) }.getOrDefault(emptyMap())
                            fun label(n: String) = alias[n]?.let { "$n ($it)" } ?: n
                            if (!quiet && cfg.notifyJoin) joined.forEach { alert(sv, "${label(it)} joined", tail) }
                            if (!quiet && cfg.notifyLeave) left.forEach { alert(sv, "${label(it)} left", tail) }
                        }
                    }
                    t.prev = cur
                } else {
                    if (!quiet && cfg.notifyCount && t.count >= 0 && s.online != t.count)
                        alert(sv, "Player count changed", "${sv.name}: ${t.count} → ${s.online} online")
                    t.prev = null
                }
                t.count = s.online
            }
        }
    }

    /**
     * Server offline / back online alerts. Offline after [Sessions.OFFLINE_AFTER_FAILS] missed pings
     * in a row (the same rule that ends everyone's sessions), back online at the next answer.
     */
    private fun serverAlerts(sv: Server, t: Track, s: ServerStatus?) {
        val cfg = SettingsStore.load(this)
        val send = sv.notify && cfg.notifyServer && !isQuiet(cfg)
        if (s == null) {
            t.fails++
            if (t.fails == Sessions.OFFLINE_AFTER_FAILS && t.everOk && !t.down) {
                t.down = true
                t.prev = null // re-baseline players when it comes back, instead of a burst of joins
                if (send) alert(sv, "${sv.name} went offline", "Not answering. Everyone counted as left.")
            }
            return
        }
        if (t.down && send) alert(sv, "${sv.name} is back online", "${s.online}/${s.max} online")
        t.down = false
        t.fails = 0
        t.everOk = true
    }

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    /** Android requires a notification for background watching; this one is silent, minimized, and generic. */
    private fun ongoing(text: String = "Alerts on") = Notification.Builder(this, "monitor_min")
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("MC Status")
        .setContentText(text)
        .setContentIntent(open())
        .setOngoing(true)
        .setShowWhen(false)
        .build()

    /** Tapping an alert opens the app and turns alerts off for that server. */
    private fun alert(sv: Server, title: String, text: String) {
        val stamp = System.nanoTime()
        val tap = Intent(this, MainActivity::class.java).apply {
            // Unique data makes every notification its own PendingIntent (extras alone don't count).
            data = Uri.parse("mcstatus://alert/$stamp")
            putExtra("mute_id", sv.id)
            putExtra("nid", stamp)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val n = Notification.Builder(this, "alerts")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setSubText("Tap to turn off alerts")
            .setContentIntent(PendingIntent.getActivity(this, 0, tap, PendingIntent.FLAG_IMMUTABLE))
            .build()
        nm().notify(nextId.getAndIncrement(), n)
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannels() {
        nm().deleteNotificationChannel("monitor") // old, louder channel from earlier versions
        nm().createNotificationChannel(
            NotificationChannel("monitor_min", "Background watcher", NotificationManager.IMPORTANCE_MIN)
                .apply { setShowBadge(false) }
        )
        nm().createNotificationChannel(NotificationChannel("alerts", "Player joins & leaves", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onDestroy() {
        if (running === this) running = null
        // If alerts are still on, the next alarm stays set and restarts the watcher.
        if (!Keepalive.anyActive(this)) Keepalive.cancel(this)
        Keepalive.release()
        runCatching { getSharedPreferences("mc", 0).unregisterOnSharedPreferenceChangeListener(prefsListener) }
        runCatching { unregisterReceiver(powerReceiver) }
        scope.cancel()
        super.onDestroy()
    }
}
