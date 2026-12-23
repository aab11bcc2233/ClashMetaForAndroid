package com.github.kr328.clash.recovery

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.github.kr328.clash.ExternalControlActivity
import com.github.kr328.clash.R
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.registerReceiverCompat
import com.github.kr328.clash.common.constants.Authorities
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.constants.Permissions
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.service.RemoteService
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.unbindServiceSilent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Automatic VPN recovery after unexpected stops (LOW_MEMORY kill of
 * the :background process, core/runtime failure, native crash).
 *
 * Two layers, both event-driven / system-scheduled (no polling):
 *  1. Main-process watchdog: binds RemoteService in :background and
 *     reacts to binder death, plus the CLASH_STOPPED /
 *     SERVICE_RECREATED broadcasts for in-process service deaths.
 *     Seconds-level recovery while the main process lives.
 *  2. WorkManager periodic check (15 min, the platform minimum):
 *     survives both processes dying; the worker wakes the main
 *     process and restarts if intent is set but nothing runs.
 *
 * Gated on [StatusProvider.vpnIntended]: set on start, cleared only
 * by explicit stop or system onRevoke, so manual stops and another
 * VPN taking over are never fought. Crash-loop protection: more
 * than [MAX_ATTEMPTS] restarts inside [ATTEMPT_WINDOW_MS] pauses
 * recovery for [BACKOFF_MS] and notifies. Every step is written to
 * DiagLog; notifications use their own low-importance channel.
 *
 * Android 12+ may refuse a background foreground-service start
 * (ForegroundServiceStartNotAllowedException) when neither layer
 * runs in an exempt context; that degrades to a tap-to-restore
 * notification (the tap is an exempt user interaction) instead of
 * a crash or a silent failure.
 */
object VpnRecovery {
    private const val CHANNEL_ID = "vpn_recovery"
    private const val WORK_NAME = "vpn_recovery_check"
    private const val PREFS = "vpn_recovery"
    private const val KEY_ATTEMPTS = "attempts"
    private const val KEY_BACKOFF_UNTIL = "backoff_until"
    private const val KEY_LAST_TAP_NOTIFY = "last_tap_notify"
    private const val KEY_LAST_MANUAL_START = "last_manual_start"

    private const val MAX_ATTEMPTS = 3
    private const val ATTEMPT_WINDOW_MS = 10 * 60 * 1000L
    private const val BACKOFF_MS = 30 * 60 * 1000L
    private const val RESTART_DELAY_MS = 3_000L
    private const val CONNECT_CHECK_DELAY_MS = 5_000L
    private const val VERIFY_DELAY_MS = 10_000L
    private const val TAP_NOTIFY_THROTTLE_MS = 60 * 60 * 1000L

    // A check landing inside this window after a user-initiated
    // start must not claim the start as a recovery: no attempt
    // counted, no notification. The service may simply still be
    // coming up (isServiceRunning lags the start dispatch).
    private const val MANUAL_START_SUPPRESS_MS = 30_000L

    // Inside the suppress window, only silently re-dispatch once
    // the manual start has had this long to bring the service up.
    private const val MANUAL_START_SETTLE_MS = 10_000L

    @Volatile
    private var appContext: Context? = null

    /** Mirror of KEY_LAST_MANUAL_START; prefs copy survives process death. */
    @Volatile
    private var lastManualStartAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var bound = false
    private var receiverRegistered = false
    private var pendingCheck: Runnable? = null

    private val deathRecipient = IBinder.DeathRecipient {
        DiagLog.log("recovery", "watchdog: :background binder died")
        scheduleCheck("watchdog-binder-death", RESTART_DELAY_MS)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            DiagLog.log("recovery", "watchdog: bound to :background")
            runCatching { service?.linkToDeath(deathRecipient, 0) }
            // Covers main process (re)starting while the VPN is dead
            // but intended; delay lets a just-started service settle.
            scheduleCheck("watchdog-connect", CONNECT_CHECK_DELAY_MS)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            DiagLog.log("recovery", "watchdog: :background disconnected")
            scheduleCheck("watchdog-disconnect", RESTART_DELAY_MS)
        }
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.`package` != context?.packageName) return
            when (intent?.action) {
                Intents.ACTION_CLASH_STOPPED -> {
                    // Manual stops clear intent before this broadcast,
                    // so a set intent here means an unexpected stop
                    // (runtime failure, config error, ...).
                    if (StatusProvider.vpnIntended) {
                        DiagLog.log(
                            "recovery",
                            "watchdog: service stopped unexpectedly " +
                                "reason=${intent.getStringExtra(Intents.EXTRA_STOP_REASON)}"
                        )
                        scheduleCheck("watchdog-stopped", RESTART_DELAY_MS)
                    } else {
                        // Intent already cleared: manual stop (already
                        // disarmed, harmless repeat) or system onRevoke,
                        // which only clears intent. Disarm here so the
                        // watchdog bind does not keep :background alive
                        // after the VPN is gone.
                        disarm(context)
                    }
                }
                Intents.ACTION_SERVICE_RECREATED -> {
                    if (StatusProvider.vpnIntended)
                        scheduleCheck("watchdog-recreated", CONNECT_CHECK_DELAY_MS)
                }
            }
        }
    }

    /**
     * Manual WorkManager init, main process only. The default
     * androidx.startup initializer is removed in the manifest so
     * :background never opens WorkManager's database.
     */
    private fun workManager(context: Context): WorkManager {
        return try {
            WorkManager.getInstance(context)
        } catch (e: IllegalStateException) {
            WorkManager.initialize(
                context.applicationContext, Configuration.Builder().build()
            )
            WorkManager.getInstance(context)
        }
    }

    /** Main process only; called from MainApplication.onCreate. */
    fun init(context: Context) {
        appContext = context.applicationContext
        // Initialize even when intent is clear: a queued worker may
        // wake this process and needs the instance to cancel itself.
        runCatching { workManager(context) }
            .onFailure { DiagLog.log("recovery", "WorkManager init failed", it) }
        if (StatusProvider.vpnIntended) {
            DiagLog.log("recovery", "init: intent set, arming watchdog + periodic check")
            ensureWatching()
            schedulePeriodicCheck()
        }
    }

    /**
     * Start dispatched outside recovery. [manual] is a real user
     * action (UI/tile/external/access-control restart): fresh
     * backoff state + suppress window. Boot/package-replaced
     * restore passes manual=false: arm both layers only, so a
     * death right after restore still counts/notifies as recovery
     * instead of being mistaken for the user's own start.
     */
    fun onStart(context: Context, manual: Boolean) {
        appContext = context.applicationContext
        if (manual) {
            lastManualStartAt = System.currentTimeMillis()
            // commit(), not apply(): the timestamp must survive the
            // main process being killed right after a manual start.
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST_MANUAL_START, lastManualStartAt)
                .commit()
            clearAttempts(context)
        } else {
            // A manual start just before a reboot/package update
            // must not leave a suppress window over the restore:
            // a death right after restore is a real recovery.
            lastManualStartAt = 0L
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_LAST_MANUAL_START)
                .commit()
        }
        ensureWatching()
        schedulePeriodicCheck()
    }

    /** User-initiated stop: disarm. Intent is cleared by the caller. */
    fun onManualStop(context: Context) {
        appContext = context.applicationContext
        DiagLog.log("recovery", "manual stop: disarming watchdog + periodic check")
        disarm(context)
    }

    /** Idempotent: drop the :background bind and the periodic check. */
    private fun disarm(context: Context?) {
        val ctx = context?.applicationContext ?: appContext ?: return
        pendingCheck?.let { handler.removeCallbacks(it) }
        pendingCheck = null
        if (bound) {
            ctx.unbindServiceSilent(connection)
            bound = false
        }
        runCatching {
            workManager(ctx).cancelUniqueWork(WORK_NAME)
        }.onFailure { DiagLog.log("recovery", "cancel periodic check failed", it) }
    }

    private fun ensureWatching() {
        val context = appContext ?: return
        if (!receiverRegistered) {
            runCatching {
                context.registerReceiverCompat(
                    stopReceiver,
                    IntentFilter().apply {
                        addAction(Intents.ACTION_CLASH_STOPPED)
                        addAction(Intents.ACTION_SERVICE_RECREATED)
                    },
                    Permissions.RECEIVE_SELF_BROADCASTS
                )
                receiverRegistered = true
            }.onFailure { DiagLog.log("recovery", "register stop receiver failed", it) }
        }
        if (!bound) {
            runCatching {
                bound = context.bindService(
                    RemoteService::class.intent, connection, Context.BIND_AUTO_CREATE
                )
                DiagLog.log("recovery", "watchdog bind requested result=$bound")
            }.onFailure {
                bound = false
                DiagLog.log("recovery", "watchdog bind failed", it)
            }
        }
    }

    private fun schedulePeriodicCheck() {
        val context = appContext ?: return
        runCatching {
            val request = PeriodicWorkRequest.Builder(
                VpnRecoveryWorker::class.java, 15, TimeUnit.MINUTES
            ).build()
            workManager(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }.onFailure { DiagLog.log("recovery", "schedule periodic check failed", it) }
    }

    private fun scheduleCheck(source: String, delayMs: Long) {
        val context = appContext ?: return
        pendingCheck?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { checkAndRestart(context, source) }
        pendingCheck = runnable
        handler.postDelayed(runnable, delayMs)
    }

    /** Worker entry: runs on a background thread in the main process. */
    fun checkFromWorker(context: Context) {
        appContext = context.applicationContext
        if (!StatusProvider.vpnIntended) {
            // Intent cleared while work was queued; drop the series.
            runCatching {
                workManager(context).cancelUniqueWork(WORK_NAME)
            }
            return
        }
        // Re-arm the fast layer too: the main process may have been
        // dead when the VPN stopped.
        handler.post { ensureWatching() }
        checkAndRestart(context, "workmanager")
    }

    /** Age of the last user-initiated start, or -1 if none recorded. */
    private fun manualStartAgeMs(context: Context, now: Long): Long {
        val persisted = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_MANUAL_START, 0L)
        val last = maxOf(lastManualStartAt, persisted)
        return if (last == 0L) -1L else now - last
    }

    private fun checkAndRestart(context: Context, source: String) {
        if (!StatusProvider.vpnIntended) return
        if (isServiceRunning(context)) {
            maybeClearStableAttempts(context)
            return
        }

        val now = System.currentTimeMillis()

        // Recent manual start: the service is probably still coming
        // up, or the user just started it themselves. Never count
        // an attempt or notify "recovered" for their own start.
        val manualAge = manualStartAgeMs(context, now)
        if (manualAge in 0..MANUAL_START_SUPPRESS_MS) {
            DiagLog.log(
                "recovery",
                "restart suppressed reason=recent manual start " +
                    "source=$source ageMs=$manualAge"
            )
            if (manualAge < MANUAL_START_SETTLE_MS) {
                // Too early to judge; re-check once the window ends.
                // If it is still down then, that is a real failure
                // and the normal attempt/notify path applies.
                scheduleCheck(
                    "$source-after-manual",
                    MANUAL_START_SUPPRESS_MS + 500L - manualAge
                )
            } else {
                // Manual start had time to come up and did not:
                // silently re-dispatch, still no attempt/notify.
                dispatchRestart(context, source, suppressed = true)
            }
            return
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val backoffUntil = prefs.getLong(KEY_BACKOFF_UNTIL, 0L)
        if (now < backoffUntil) {
            DiagLog.log(
                "recovery",
                "restart suppressed by backoff source=$source " +
                    "until=${formatTime(backoffUntil)}"
            )
            return
        }

        val attempts = loadAttempts(context)
            .filter { now - it < ATTEMPT_WINDOW_MS }
            .toMutableList()
        if (attempts.size >= MAX_ATTEMPTS) {
            prefs.edit()
                .putLong(KEY_BACKOFF_UNTIL, now + BACKOFF_MS)
                .putString(KEY_ATTEMPTS, "")
                .apply()
            DiagLog.log(
                "recovery",
                "backoff: $MAX_ATTEMPTS restarts in ${ATTEMPT_WINDOW_MS / 60000}min, " +
                    "pausing recovery for ${BACKOFF_MS / 60000}min source=$source"
            )
            notify(
                context,
                context.getString(DesignR.string.vpn_recovery_paused_title),
                context.getString(DesignR.string.vpn_recovery_paused_text),
                tapToStart = true
            )
            return
        }

        // Re-check intent right before dispatch: the worker path can
        // spend seconds in isServiceRunning IPC, and a manual stop in
        // that window must win over this restart. Same for a manual
        // start landing in that window: it is the user's own start,
        // not a recovery, so do not count or notify it.
        if (!StatusProvider.vpnIntended) {
            DiagLog.log(
                "recovery",
                "restart aborted: intent cleared during check source=$source"
            )
            return
        }
        val manualAgeNow = manualStartAgeMs(context, System.currentTimeMillis())
        if (manualAgeNow in 0..MANUAL_START_SUPPRESS_MS) {
            DiagLog.log(
                "recovery",
                "restart suppressed reason=recent manual start " +
                    "source=$source ageMs=$manualAgeNow"
            )
            return
        }
        // The service may also have come up during the check.
        if (isServiceRunning(context)) {
            DiagLog.log(
                "recovery",
                "restart aborted: service already running source=$source"
            )
            return
        }

        attempts.add(now)
        saveAttempts(context, attempts)
        DiagLog.log(
            "recovery",
            "restart attempt source=$source attempt=${attempts.size}/$MAX_ATTEMPTS"
        )

        dispatchRestart(context, source, suppressed = false, attemptAt = now)
    }

    /**
     * Dispatch a restart and verify it. [suppressed] is the recent
     * manual start path: silent re-dispatch with no attempt counted
     * and no notification, whatever the outcome.
     */
    private fun dispatchRestart(
        context: Context,
        source: String,
        suppressed: Boolean,
        attemptAt: Long = 0L
    ) {
        if (!StatusProvider.vpnIntended) {
            DiagLog.log(
                "recovery",
                "restart aborted: intent cleared during check source=$source"
            )
            return
        }

        val vpnRequest = try {
            context.startClashService(recovery = true)
        } catch (e: Exception) {
            // Background FGS start refused (Android 12+) or similar:
            // not a crash loop, so do not count it toward backoff;
            // ask the user to tap instead.
            if (!suppressed) removeAttempt(context, attemptAt)
            DiagLog.log("recovery", "restart dispatch failed source=$source", e)
            if (!suppressed) notifyTapToRestore(context, source)
            else scheduleAfterSuppressWindow(context, source)
            return
        }
        if (vpnRequest != null) {
            if (!suppressed) removeAttempt(context, attemptAt)
            DiagLog.log(
                "recovery",
                "restart needs VPN permission again source=$source"
            )
            if (!suppressed) notifyTapToRestore(context, source)
            else scheduleAfterSuppressWindow(context, source)
            return
        }

        DiagLog.log(
            "recovery",
            "restart dispatched source=$source suppressed=$suppressed, verifying"
        )
        if (source == "workmanager") {
            Thread.sleep(VERIFY_DELAY_MS)
            verifyRestart(context, source, notifySuccess = !suppressed)
        } else {
            handler.postDelayed(
                { verifyRestart(context, source, notifySuccess = !suppressed) },
                VERIFY_DELAY_MS
            )
        }
    }

    /** Suppressed re-dispatch failed: re-check once the manual
     *  suppress window ends so the normal attempt/notify path
     *  takes over instead of waiting for the periodic check. */
    private fun scheduleAfterSuppressWindow(context: Context, source: String) {
        val age = manualStartAgeMs(context, System.currentTimeMillis())
        val delay = if (age in 0..MANUAL_START_SUPPRESS_MS) {
            MANUAL_START_SUPPRESS_MS + 500L - age
        } else {
            500L
        }
        scheduleCheck("$source-after-suppressed", delay)
    }

    private fun verifyRestart(
        context: Context,
        source: String,
        notifySuccess: Boolean = true
    ) {
        if (isServiceRunning(context)) {
            DiagLog.log(
                "recovery",
                "restart success source=$source notify=$notifySuccess"
            )
            if (!notifySuccess) return
            // User stopped+started during the verify window: the
            // running service is their own start, not a recovery.
            val manualAge = manualStartAgeMs(context, System.currentTimeMillis())
            if (manualAge in 0..MANUAL_START_SUPPRESS_MS) {
                DiagLog.log(
                    "recovery",
                    "restart success notification skipped reason=recent manual start"
                )
                return
            }
            val exit = latestBackgroundExit(context)
            val reason = exit?.let { reasonText(context, it.reason) }
                ?: context.getString(DesignR.string.vpn_stop_reason_unknown)
            val stoppedAt = exit?.let { formatTime(it.timestamp) } ?: "?"
            notify(
                context,
                context.getString(DesignR.string.vpn_recovered_title),
                context.getString(DesignR.string.vpn_recovered_text, stoppedAt, reason),
                tapToStart = false
            )
        } else {
            DiagLog.log("recovery", "restart failed: service not running source=$source")
            if (!notifySuccess) scheduleAfterSuppressWindow(context, source)
        }
    }

    private fun notifyTapToRestore(context: Context, source: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_TAP_NOTIFY, 0L) < TAP_NOTIFY_THROTTLE_MS) {
            DiagLog.log("recovery", "tap-to-restore notification throttled source=$source")
            return
        }
        prefs.edit().putLong(KEY_LAST_TAP_NOTIFY, now).apply()
        val exit = latestBackgroundExit(context)
        val reason = exit?.let { reasonText(context, it.reason) }
            ?: context.getString(DesignR.string.vpn_stop_reason_unknown)
        notify(
            context,
            context.getString(DesignR.string.vpn_recovery_tap_title),
            context.getString(DesignR.string.vpn_recovery_tap_text, reason),
            tapToStart = true
        )
    }

    private fun notify(context: Context, title: String, text: String, tapToStart: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            DiagLog.log("recovery", "notification skipped: POST_NOTIFICATIONS not granted")
            return
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            DiagLog.log("recovery", "notification skipped: notifications disabled")
            return
        }
        runCatching {
            NotificationManagerCompat.from(context).createNotificationChannel(
                NotificationChannelCompat.Builder(
                    CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(context.getString(DesignR.string.vpn_recovery_channel))
                    .setVibrationEnabled(false)
                    .setSound(null, null)
                    .build()
            )
            val intent = if (tapToStart) {
                ExternalControlActivity::class.intent
                    .setAction(Intents.ACTION_START_CLASH)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                Intent().setComponent(
                    ComponentName(context.packageName, "com.github.kr328.clash.MainActivity")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(com.github.kr328.clash.service.R.drawable.ic_logo_service)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        R.id.nf_vpn_recovery,
                        intent,
                        pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                    )
                )
                .build()
            NotificationManagerCompat.from(context)
                .notify(R.id.nf_vpn_recovery, notification)
            DiagLog.log("recovery", "notification sent title=$title")
        }.onFailure { DiagLog.log("recovery", "notification failed", it) }
    }

    private fun isServiceRunning(context: Context): Boolean {
        return try {
            val uri = Uri.Builder()
                .scheme("content")
                .authority(Authorities.STATUS_PROVIDER)
                .build()
            context.contentResolver
                .call(uri, StatusProvider.METHOD_SERVICE_RUNNING, null, null)
                ?.getBoolean("running") ?: false
        } catch (e: Exception) {
            DiagLog.log("recovery", "query service running failed", e)
            false
        }
    }

    private fun latestBackgroundExit(context: Context): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .filter { it.processName.endsWith(":background") }
                .maxByOrNull { it.timestamp }
        }.getOrNull()
    }

    private fun reasonText(context: Context, reason: Int): String {
        val id = when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY ->
                DesignR.string.vpn_stop_reason_low_memory
            ApplicationExitInfo.REASON_CRASH ->
                DesignR.string.vpn_stop_reason_crash
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_SIGNALED ->
                DesignR.string.vpn_stop_reason_native_crash
            ApplicationExitInfo.REASON_ANR ->
                DesignR.string.vpn_stop_reason_anr
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED ->
                DesignR.string.vpn_stop_reason_user
            ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
                DesignR.string.vpn_stop_reason_updated
            else -> DesignR.string.vpn_stop_reason_system
        }
        return context.getString(id)
    }

    private fun formatTime(timestamp: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))

    private fun loadAttempts(context: Context): List<Long> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ATTEMPTS, "") ?: ""
        return raw.split(",").mapNotNull { it.toLongOrNull() }
    }

    private fun saveAttempts(context: Context, attempts: List<Long>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ATTEMPTS, attempts.joinToString(","))
            .apply()
    }

    private fun removeAttempt(context: Context, timestamp: Long) {
        saveAttempts(context, loadAttempts(context) - timestamp)
    }

    private fun clearAttempts(context: Context) {
        // commit(), matching the manual-start timestamp: both must
        // survive the main process being killed right after.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ATTEMPTS, "")
            .putLong(KEY_BACKOFF_UNTIL, 0L)
            .commit()
    }

    /** Stable for a full window since the last restart: reset the loop guard. */
    private fun maybeClearStableAttempts(context: Context) {
        val attempts = loadAttempts(context)
        if (attempts.isEmpty()) return
        if (System.currentTimeMillis() - attempts.max() >= ATTEMPT_WINDOW_MS) {
            clearAttempts(context)
            DiagLog.log("recovery", "stable for ${ATTEMPT_WINDOW_MS / 60000}min, attempts cleared")
        }
    }
}

class VpnRecoveryWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {
    override fun doWork(): Result {
        VpnRecovery.checkFromWorker(applicationContext)
        return Result.success()
    }
}
