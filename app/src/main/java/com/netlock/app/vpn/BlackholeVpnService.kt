package com.netlock.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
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
import java.io.IOException
import java.net.InetAddress

class BlackholeVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private var activeAllowlist: Set<String>? = null
    private var activeAllowLan: Boolean? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBlackhole()
            stopSelf()
            return START_NOT_STICKY
        }

        val repo = PolicyRepository.getInstance(applicationContext)
        val clock = PolicyEnforcer.createClockSnapshot(applicationContext)
        val eval = PolicyEvaluator.evaluate(repo.getCurrent(), clock)

        // Always enter foreground before possibly calling stopSelf() so startForegroundService()
        // never throws ForegroundServiceDidNotStartInTimeException on Android 12+.
        enterForeground(
            endsAtEpochMs = eval.internetBlockEndsAtEpochMs,
            allowedAppsCount = eval.effectiveAllowedInternetPackages.size,
            allowLan = eval.effectiveAllowLan
        )

        if (!eval.blockAllInternet) {
            stopBlackhole()
            stopSelf()
            return START_NOT_STICKY
        }

        startOrUpdateBlackhole(
            allowedPackages = eval.effectiveAllowedInternetPackages,
            allowLan = eval.effectiveAllowLan
        )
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

    private fun enterForeground(endsAtEpochMs: Long?, allowedAppsCount: Int, allowLan: Boolean) {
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

        val lanSuffix = if (allowLan) " • LAN allowed" else ""
        val statusText = if (allowedAppsCount > 0) {
            "Internet locked ($allowedAppsCount essential app(s) allowed)$lanSuffix."
        } else {
            "All IPv4 and IPv6 traffic is locked$lanSuffix."
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_netlock)
            .setContentTitle("NetLock Internet Lock Active")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)

        if (endsAtEpochMs != null) {
            builder
                .setWhen(endsAtEpochMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        }

        val notification: Notification = builder.build()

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
    private fun startOrUpdateBlackhole(allowedPackages: Set<String>, allowLan: Boolean) {
        if (tunInterface != null && activeAllowlist == allowedPackages && activeAllowLan == allowLan) return

        val builder = Builder()
            .setSession("NetLock Blackhole")
            .setMtu(1500)
            // RFC 2544 / RFC 3849 benchmark & docs ranges — never collide with RFC 1918 / fc00::/7 LAN routes.
            .addAddress("198.18.0.1", 32)
            .addAddress("2001:db8::1", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("198.18.0.2")
            .addDnsServer("2001:db8::2")
            .setBlocking(true)

        if (allowLan && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for ((addr, prefixLen) in LAN_EXCLUDED_ROUTES) {
                runCatching {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefixLen))
                }.onFailure {
                    Log.w(TAG, "Could not exclude LAN route $addr/$prefixLen", it)
                }
            }
        }

        for (pkg in allowedPackages) {
            runCatching { builder.addDisallowedApplication(pkg) }
                .onFailure { Log.w(TAG, "Could not exclude $pkg from blackhole VPN", it) }
        }

        // Seamless handover: establish the new TUN before closing the old one so traffic never leaks.
        val established = runCatching { builder.establish() }
            .onFailure { Log.e(TAG, "Failed to establish blackhole TUN interface", it) }
            .getOrNull() ?: return

        val oldThread = drainThread
        val oldTun = tunInterface

        tunInterface = established
        activeAllowlist = allowedPackages
        activeAllowLan = allowLan
        val worker = Thread({
            val buffer = ByteArray(32768)
            try {
                ParcelFileDescriptor.AutoCloseInputStream(established).use { input ->
                    while (!Thread.currentThread().isInterrupted) {
                        val read = input.read(buffer)
                        if (read < 0) break
                    }
                }
            } catch (_: IOException) {
                // Closed on stop or handover
            } catch (e: Exception) {
                Log.w(TAG, "Blackhole drain loop ended", e)
            }
        }, "NetLock-Blackhole-Drain").apply {
            isDaemon = true
            start()
        }
        drainThread = worker

        oldThread?.interrupt()
        runCatching { oldTun?.close() }
    }

    @Synchronized
    private fun stopBlackhole() {
        drainThread?.interrupt()
        drainThread = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        activeAllowlist = null
        activeAllowLan = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "BlackholeVpnService"
        const val CHANNEL_ID = "netlock_vpn_status"
        private const val NOTIFICATION_ID = 4041
        const val ACTION_START = "com.netlock.app.vpn.START"
        const val ACTION_STOP = "com.netlock.app.vpn.STOP"

        private val LAN_EXCLUDED_ROUTES = listOf(
            "10.0.0.0" to 8,
            "172.16.0.0" to 12,
            "192.168.0.0" to 16,
            "169.254.0.0" to 16,
            "224.0.0.0" to 4,
            "255.255.255.255" to 32,
            "fc00::" to 7,
            "fe80::" to 10,
            "ff00::" to 8
        )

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
