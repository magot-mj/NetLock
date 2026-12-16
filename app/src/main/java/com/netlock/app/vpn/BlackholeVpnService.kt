package com.netlock.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.netlock.app.MainActivity
import com.netlock.app.R
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.scheduler.PolicyEnforcer
import java.io.FileInputStream
import java.io.IOException

class BlackholeVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBlackhole()
            stopSelf()
            return START_NOT_STICKY
        }

        // Always enter foreground before checking policy so startForegroundService()
        // never throws ForegroundServiceDidNotStartInTimeException if a timer just expired.
        enterForeground()

        val repo = PolicyRepository.getInstance(applicationContext)
        val clock = PolicyEnforcer.createClockSnapshot(applicationContext)
        val eval = PolicyEvaluator.evaluate(repo.getCurrent(), clock)

        if (!eval.blockAllInternet) {
            stopBlackhole()
            stopSelf()
            return START_NOT_STICKY
        }

        startBlackholeIfNeeded()
        return START_STICKY
    }

    override fun onRevoke() {
        stopBlackhole()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopBlackhole()
        super.onDestroy()
    }

    private fun enterForeground() {
        ensureNotificationChannel(applicationContext)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("NetLock Internet Blackhole Active")
            .setContentText("All IPv4 and IPv6 traffic is locked until timer or blackout ends.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Synchronized
    private fun startBlackholeIfNeeded() {
        if (tunInterface != null) return

        val builder = Builder()
            .setSession("NetLock Blackhole")
            .setMtu(1500)
            .addAddress("10.255.255.1", 32)
            .addAddress("fd00:dead:beef::1", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("10.255.255.2")
            .addDnsServer("fd00:dead:beef::2")
            .setBlocking(true)

        val established = runCatching { builder.establish() }
            .onFailure { Log.e(TAG, "Failed to establish blackhole TUN interface", it) }
            .getOrNull() ?: return

        tunInterface = established
        val fd = established.fileDescriptor
        val worker = Thread({
            val buffer = ByteArray(32768)
            try {
                FileInputStream(fd).use { input ->
                    while (!Thread.currentThread().isInterrupted) {
                        val read = input.read(buffer)
                        if (read < 0) break
                    }
                }
            } catch (_: IOException) {
                // Closed on stop
            } catch (e: Exception) {
                Log.w(TAG, "Blackhole drain loop ended", e)
            }
        }, "NetLock-Blackhole-Drain").apply {
            isDaemon = true
            start()
        }
        drainThread = worker
    }

    @Synchronized
    private fun stopBlackhole() {
        drainThread?.interrupt()
        drainThread = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "BlackholeVpnService"
        const val CHANNEL_ID = "netlock_vpn_status"
        private const val NOTIFICATION_ID = 4041
        const val ACTION_START = "com.netlock.app.vpn.START"
        const val ACTION_STOP = "com.netlock.app.vpn.STOP"

        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notification_channel_description)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
