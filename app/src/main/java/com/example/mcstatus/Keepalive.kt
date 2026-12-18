package com.example.mcstatus

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Keeps checks going while the phone is in deep sleep (Doze).
 *
 * A foreground service alone is not enough: once the screen is off the CPU sleeps, and a
 * coroutine timer simply stops counting. So each round:
 *  1. an alarm that is allowed to fire in Doze wakes the phone,
 *  2. a partial wake lock keeps the CPU on only while the servers are checked,
 *  3. the next alarm is set and the wake lock is released so the phone can sleep again.
 */
object Keepalive {
    private const val REQ = 4201
    private const val HOLD_MS = 3 * 60_000L // safety cap; a round normally takes a few seconds

    private var lock: PowerManager.WakeLock? = null

    @Synchronized
    fun hold(ctx: Context) {
        val l = lock ?: (ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mcstatus:poll")
            .apply { setReferenceCounted(false) }
            .also { lock = it }
        runCatching { l.acquire(HOLD_MS) }
    }

    @Synchronized
    fun release() {
        lock?.let { if (it.isHeld) runCatching { it.release() } }
    }

    /** True when Android lets this app set exact alarms (always true below Android 12). */
    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()

    private fun pending(ctx: Context) = PendingIntent.getBroadcast(
        ctx, REQ, Intent(ctx, PollAlarmReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Wake the phone for the next round in [delayMs], even in Doze. Replaces any earlier alarm. */
    fun schedule(ctx: Context, delayMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = SystemClock.elapsedRealtime() + delayMs
        val pi = pending(ctx)
        runCatching {
            if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }.onFailure {
            // e.g. exact permission revoked between the check and the call
            runCatching { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }
        }
    }

    fun cancel(ctx: Context) {
        runCatching { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(ctx)) }
    }

    fun anyActive(ctx: Context) = ServerStore.load(ctx).any { it.notify || it.record }

    /** Start the watcher if any server needs it. Safe to call from receivers. */
    fun startIfNeeded(ctx: Context) {
        if (!anyActive(ctx)) return
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java)) }
    }
}

/** Fired by the Doze-safe alarm: keep the CPU awake and tell the watcher to check now. */
class PollAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (!Keepalive.anyActive(ctx)) return
        Keepalive.hold(ctx) // Android's own wake lock ends when onReceive returns
        if (!MonitorService.poke()) {
            // The system killed the watcher while the phone slept: bring it back.
            Keepalive.startIfNeeded(ctx)
        }
    }
}

/** Restarts the watcher after the phone reboots or the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> { Keepalive.startIfNeeded(ctx); AutoBackup.schedule(ctx) }
        }
    }
}

/** Phone-brand specific steps, since some makers kill background apps beyond stock Android. */
fun oemBatteryTip(): String? {
    val m = Build.MANUFACTURER.lowercase()
    return when {
        "samsung" in m -> "Samsung: Settings > Apps > BlockPulse > Battery > Unrestricted. Then in Settings > Battery > Background usage limits, make sure BlockPulse is not under Sleeping or Deep sleeping apps."
        "xiaomi" in m || "redmi" in m || "poco" in m -> "Xiaomi: App info > Battery saver > No restrictions, and turn on Autostart. In Recents, pull down on BlockPulse to lock it."
        "oneplus" in m || "oppo" in m || "realme" in m -> "${Build.MANUFACTURER}: App info > Battery usage > Allow background activity, and turn on Allow auto launch."
        "huawei" in m || "honor" in m -> "${Build.MANUFACTURER}: Settings > Battery > App launch > BlockPulse > Manage manually, with all three switches on."
        "vivo" in m || "iqoo" in m -> "vivo: Settings > Battery > Background power consumption > BlockPulse > Allow."
        "google" in m -> null // stock Android: the switches above are enough
        else -> null
    }
}
