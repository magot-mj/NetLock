package com.netlock.app.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.netlock.app.MainActivity
import com.netlock.app.R
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.model.EffectiveMode
import com.netlock.app.model.EvaluationResult
import com.netlock.app.scheduler.PolicyEnforcer
import com.netlock.app.vpn.BlackholeVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LiveSyncService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)

    private var streamJob: Job? = null
    private var syncJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter foreground before stopping so startForegroundService() never times out on Android 12+.
        enterForeground()

        if (intent?.action == ACTION_STOP || !LiveSyncController.shouldStream()) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }

        startWorkersIfNeeded()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardown()
        LiveSyncController.markServiceStopped()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startWorkersIfNeeded() {
        if (syncJob == null || syncJob?.isActive != true) {
            syncJob = serviceScope.launch {
                for (ignored in syncRequests) {
                    if (!LiveSyncController.shouldStream()) break
                    runCatching {
                        SyncManager.syncNow(applicationContext)
                    }.onFailure {
                        Log.w(TAG, "syncNow failed during live sync", it)
                    }
                }
            }
        }

        if (streamJob != null && streamJob?.isActive == true) return
        streamJob = serviceScope.launch {
            // Immediate catch-up pull on screen-on / resume before waiting on SSE.
            syncRequests.trySend(Unit)

            var attempt = 0
            while (isActive && LiveSyncController.shouldStream()) {
                val repo = PolicyRepository.getInstance(applicationContext)
                var cfg = SyncManager.ensureDeviceIdentity(repo.getCurrent().syncConfig)
                if (cfg != repo.getCurrent().syncConfig) {
                    cfg = repo.update { current ->
                        val ensured = SyncManager.ensureDeviceIdentity(current.syncConfig)
                        if (ensured != current.syncConfig) current.copy(syncConfig = ensured) else current
                    }.syncConfig
                }
                if (!cfg.enabled || cfg.serverUrl.isBlank()) {
                    break
                }

                val handle = TailscaleSyncClient.SseConnectionHandle()
                activeHandle = handle
                var connected = false
                val result = TailscaleSyncClient.streamDeviceEvents(
                    serverUrl = cfg.serverUrl,
                    deviceId = cfg.deviceId,
                    handle = handle,
                    onConnected = {
                        connected = true
                        attempt = 0
                    },
                    onSyncEvent = {
                        syncRequests.trySend(Unit)
                    }
                )
                if (activeHandle === handle) {
                    activeHandle = null
                }
                if (!LiveSyncController.shouldStream()) break

                if (result.isFailure) {
                    Log.d(TAG, "SSE stream ended: ${result.exceptionOrNull()?.message}")
                }
                val waitMs = if (connected) SseEventParser.backoffDelayMs(0) else SseEventParser.backoffDelayMs(attempt++)
                delay(waitMs)
            }

            if (!LiveSyncController.shouldStream()) {
                stopSelf()
            }
        }
    }

    private fun enterForeground() {
        val eval = PolicyEvaluator.evaluate(
            PolicyRepository.getInstance(applicationContext).getCurrent(),
            PolicyEnforcer.createClockSnapshot(applicationContext)
        )
        val state = computeNotificationState(eval)
        val notification = buildNotification(applicationContext, state)

        synchronized(notificationLock) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            foregroundActive = true
            lastNotificationState = state
        }
    }

    private fun teardown() {
        abortActiveConnection()
        streamJob?.cancel()
        streamJob = null
        syncJob?.cancel()
        syncJob = null
        synchronized(notificationLock) {
            foregroundActive = false
            lastNotificationState = null
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    internal data class NotificationState(
        val isFreeze: Boolean,
        val contentText: String?,
        val endsAtEpochMs: Long?
    )

    companion object {
        private const val TAG = "LiveSyncService"
        const val CHANNEL_ID = "netlock_live_sync"
        private const val NOTIFICATION_ID = 4042
        const val ACTION_START = "com.netlock.app.sync.LIVE_START"
        const val ACTION_STOP = "com.netlock.app.sync.LIVE_STOP"

        private val notificationLock = Any()
        private var foregroundActive: Boolean = false
        private var lastNotificationState: NotificationState? = null

        @Volatile
        private var activeHandle: TailscaleSyncClient.SseConnectionHandle? = null

        fun abortActiveConnection() {
            val h = activeHandle
            activeHandle = null
            h?.close()
        }

        internal fun computeNotificationState(eval: EvaluationResult): NotificationState {
            if (eval.effectiveMode != EffectiveMode.FREEZE) {
                return NotificationState(isFreeze = false, contentText = null, endsAtEpochMs = null)
            }
            val text = when {
                eval.suspendAllUserApps -> "All"
                eval.suspendNonEssential -> "Non-essential"
                eval.desiredSuspendedPackages.size == 1 -> "1 app"
                eval.desiredSuspendedPackages.size > 1 -> "${eval.desiredSuspendedPackages.size} apps"
                else -> null
            }
            return NotificationState(
                isFreeze = true,
                contentText = text,
                endsAtEpochMs = eval.freezeEndsAtEpochMs
            )
        }

        private fun buildNotification(context: Context, state: NotificationState): Notification {
            ensureNotificationChannel(context)
            // One UI collapses IMPORTANCE_MIN into a single-line view that hides chronometer countdowns.
            // Switch silently to BlackholeVpnService's IMPORTANCE_LOW channel during Freeze so the countdown shows.
            val channelId = if (state.isFreeze) {
                BlackholeVpnService.ensureNotificationChannel(context)
                BlackholeVpnService.CHANNEL_ID
            } else {
                CHANNEL_ID
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPendingIntent = PendingIntent.getActivity(
                context,
                1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_netlock)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPendingIntent)

            if (state.isFreeze) {
                builder
                    .setContentTitle("Freeze")
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                if (state.contentText != null) {
                    builder.setContentText(state.contentText)
                }
                if (state.endsAtEpochMs != null) {
                    builder
                        .setWhen(state.endsAtEpochMs)
                        .setShowWhen(true)
                        .setUsesChronometer(true)
                        .setChronometerCountDown(true)
                } else {
                    builder.setShowWhen(false)
                }
            } else {
                builder
                    .setContentTitle("Live sync")
                    .setShowWhen(false)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
            }

            return builder.build()
        }

        fun refreshNotificationIfRunning(context: Context, eval: EvaluationResult) {
            val appCtx = context.applicationContext
            val state = computeNotificationState(eval)
            synchronized(notificationLock) {
                if (!foregroundActive || !LiveSyncController.shouldStream()) return
                if (state == lastNotificationState) return
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(appCtx, state))
                lastNotificationState = state
            }
        }

        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.live_sync_channel_name),
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = context.getString(R.string.live_sync_channel_description)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
