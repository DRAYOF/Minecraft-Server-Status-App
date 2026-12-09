package com.example.mcstatus

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Foreground service that watches every server with alerts turned on. */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val nextId = AtomicInteger(100)

    private class Track {
        var prev: Set<String>? = null
        var count = -1
        var lastFull = false
        var loops = 0
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        val active = ServerStore.load(this).filter { it.notify }
        ServiceCompat.startForeground(
            this, 1, ongoing(active, null),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (active.isEmpty()) { stopSelf(); return START_NOT_STICKY }
        if (job?.isActive != true) job = scope.launch { monitor() }
        return START_STICKY
    }

    private suspend fun monitor() {
        val tracks = ConcurrentHashMap<String, Track>()
        var shown = ""
        while (currentCoroutineContext().isActive) {
            val active = ServerStore.load(this).filter { it.notify }
            if (active.isEmpty()) { stopSelf(); return }
            val cfg = SettingsStore.load(this)
            val note = pauseReason(cfg)
            val label = active.joinToString { it.name } + (note?.let { " · $it" } ?: "")
            if (label != shown) { shown = label; nm().notify(1, ongoing(active, note)) }
            if (note == null) {
                tracks.keys.retainAll(active.map { it.id }.toSet())
                coroutineScope {
                    active.map { sv -> async { check(sv, tracks.getOrPut(sv.id) { Track() }) } }.awaitAll()
                }
            } else {
                tracks.clear() // re-baseline after a pause so nothing is announced late
            }
            sleepInterval(if (note != null) 60_000L else Long.MAX_VALUE)
        }
    }

    /** Why checking is paused right now, or null if it should run. */
    private fun pauseReason(cfg: AppSettings): String? {
        if (cfg.quietOn) {
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val s = cfg.quietStart
            val e = cfg.quietEnd
            val quiet = if (s == e) false else if (s < e) h in s until e else (h >= s || h < e)
            if (quiet) return "quiet hours"
        }
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "no connection"
        if (cfg.wifiOnly && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            return "waiting for Wi-Fi"
        return null
    }

    /** Sleeps for the configured interval, re-reading settings so changes apply quickly. */
    private suspend fun sleepInterval(capMs: Long) {
        var waited = 0L
        while (true) {
            val cfg = SettingsStore.load(this)
            val saver = (getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
            val factor = if (cfg.slowOnSaver && saver) 4 else 1
            val target = minOf(cfg.intervalSec * 1000L * factor, capMs)
            if (waited >= target) return
            delay(5_000)
            waited += 5_000
        }
    }

    private fun check(sv: Server, t: Track) {
        val (host, port) = parseAddress(sv.address)
        runCatching { McPing.fetch(host, port, t.lastFull || t.loops % 20 == 0) }.onSuccess { s ->
            t.lastFull = s.fullPlayerList
            // Names are reliable only with the full list (query) or when the sample covers everyone.
            val complete = s.fullPlayerList || s.players.size >= s.online
            val tail = "${sv.name} · ${s.online}/${s.max} online"
            if (complete) {
                val now = s.players.toSet()
                t.prev?.let { p ->
                    (now - p).forEach { alert(sv, "$it joined", tail) }
                    (p - now).forEach { alert(sv, "$it left", tail) }
                }
                t.prev = now
            } else {
                if (t.count >= 0 && s.online != t.count)
                    alert(sv, "Player count changed", "${sv.name}: ${t.count} → ${s.online} online")
                t.prev = null
            }
            t.count = s.online
        }
        t.loops++
    }

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun ongoing(active: List<Server>, note: String?) = Notification.Builder(this, "monitor")
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(
            when (active.size) { 0 -> "Monitoring"; 1 -> "Watching 1 server"; else -> "Watching ${active.size} servers" }
        )
        .setContentText(active.joinToString { it.name } + (note?.let { " · $it" } ?: ""))
        .setContentIntent(open())
        .setOngoing(true)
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
        nm().createNotificationChannel(NotificationChannel("monitor", "Monitoring status", NotificationManager.IMPORTANCE_LOW))
        nm().createNotificationChannel(NotificationChannel("alerts", "Player joins & leaves", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
