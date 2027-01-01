package com.netlock.app.sync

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
        ensureNotificationChannel(applicationContext)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_netlock)
            .setContentTitle("Live sync")
            .setShowWhen(false)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(contentPendingIntent)
            .build()

        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun teardown() {
        abortActiveConnection()
        streamJob?.cancel()
        streamJob = null
        syncJob?.cancel()
        syncJob = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "LiveSyncService"
        const val CHANNEL_ID = "netlock_live_sync"
        private const val NOTIFICATION_ID = 4042
        const val ACTION_START = "com.netlock.app.sync.LIVE_START"
        const val ACTION_STOP = "com.netlock.app.sync.LIVE_STOP"

        @Volatile
        private var activeHandle: TailscaleSyncClient.SseConnectionHandle? = null

        fun abortActiveConnection() {
            val h = activeHandle
            activeHandle = null
            h?.close()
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
