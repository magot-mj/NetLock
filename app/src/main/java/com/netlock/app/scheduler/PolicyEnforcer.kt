package com.netlock.app.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.dpc.DpcController
import com.netlock.app.dpc.ProtectedPackages
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.EvaluationResult
import com.netlock.app.sync.LiveSyncController
import com.netlock.app.vpn.BlackholeVpnService
import java.time.ZoneId

object PolicyEnforcer {

    private const val TAG = "PolicyEnforcer"
    const val ACTION_RECONCILE = "com.netlock.app.ACTION_RECONCILE"
    private const val ALARM_REQUEST_CODE = 9001

    private val reconcileLock = Any()

    fun createClockSnapshot(context: Context): ClockSnapshot {
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        }.getOrDefault(0)
        return ClockSnapshot(
            epochMs = System.currentTimeMillis(),
            elapsedMs = SystemClock.elapsedRealtime(),
            bootCount = bootCount,
            zoneId = ZoneId.systemDefault()
        )
    }

    fun reconcile(context: Context): EvaluationResult {
        val appContext = context.applicationContext
        synchronized(reconcileLock) {
            val repo = PolicyRepository.getInstance(appContext)
            val dpc = DpcController(appContext)
            val clock = createClockSnapshot(appContext)

            var capturedEval: EvaluationResult? = null
            val evaluatedPolicy = repo.update { current ->
                val result = PolicyEvaluator.evaluate(current, clock)
                capturedEval = result
                result.updatedPolicy
            }
            val eval = capturedEval ?: PolicyEvaluator.evaluate(evaluatedPolicy, clock)
            var nextPolicy = evaluatedPolicy
            var suspendedChanged = false

            if (dpc.isDeviceOwner()) {
                dpc.applyUninstallBlock(true)
                dpc.applyHardening(
                    config = eval.effectiveHardening,
                    forceVpnAndDnsLock = eval.blockAllInternet
                )
                dpc.applyInternetBlock(
                    blockAllInternet = eval.blockAllInternet,
                    lockdownAllowlist = eval.effectiveAllowedInternetPackages,
                    privateDnsWhenAllowed = eval.effectiveDns,
                    allowLan = eval.effectiveAllowLan
                )

                syncVpnService(appContext, eval.blockAllInternet)

                val desiredSuspended = buildSet {
                    addAll(eval.desiredSuspendedPackages)
                    if (eval.suspendAllUserApps) {
                        addAll(ProtectedPackages.getNonEssentialSuspendablePackages(appContext, emptySet()))
                    } else if (eval.suspendNonEssential) {
                        addAll(
                            ProtectedPackages.getNonEssentialSuspendablePackages(
                                appContext,
                                eval.effectiveEssentialPackages
                            )
                        )
                    }
                }

                val actualSuspended = dpc.syncSuspendedPackages(
                    desired = desiredSuspended,
                    previouslySuspended = nextPolicy.lastSuspendedPackages
                )
                if (actualSuspended != nextPolicy.lastSuspendedPackages) {
                    nextPolicy = repo.update { current ->
                        current.copy(lastSuspendedPackages = actualSuspended)
                    }
                    suspendedChanged = true
                }
            }

            scheduleNextAlarm(appContext, eval.nextTransitionEpochMs)
            LiveSyncController.onBlockInternetChanged(appContext, eval.blockAllInternet)
            return eval.copy(
                updatedPolicy = nextPolicy,
                policyChanged = eval.policyChanged || suspendedChanged
            )
        }
    }

    private fun syncVpnService(context: Context, shouldBlockInternet: Boolean) {
        runCatching {
            if (shouldBlockInternet) {
                val startIntent = Intent(context, BlackholeVpnService::class.java).apply {
                    action = BlackholeVpnService.ACTION_START
                }
                ContextCompat.startForegroundService(context, startIntent)
            } else {
                val stopIntent = Intent(context, BlackholeVpnService::class.java).apply {
                    action = BlackholeVpnService.ACTION_STOP
                }
                context.stopService(stopIntent)
            }
        }.onFailure {
            Log.w(TAG, "syncVpnService(shouldBlock=$shouldBlockInternet) failed", it)
        }
    }

    private fun scheduleNextAlarm(context: Context, triggerAtEpochMs: Long?) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReconcileReceiver::class.java).apply {
            action = ACTION_RECONCILE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.cancel(pendingIntent)
        if (triggerAtEpochMs == null) return

        val safeTrigger = maxOf(triggerAtEpochMs, System.currentTimeMillis() + 500L)
        val canExact = alarmManager.canScheduleExactAlarms()

        runCatching {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    safeTrigger,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    safeTrigger,
                    pendingIntent
                )
            }
        }.onFailure {
            Log.w(TAG, "Failed to schedule reconcile alarm", it)
        }
    }
}
