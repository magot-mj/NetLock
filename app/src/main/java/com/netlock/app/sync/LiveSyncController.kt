package com.netlock.app.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.model.EvaluationResult
import com.netlock.app.scheduler.PolicyEnforcer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

object LiveSyncController {

    private const val TAG = "LiveSyncController"
    private const val SCREEN_OFF_GRACE_MS = 25_000L

    private val initialized = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var screenInteractive: Boolean = false

    @Volatile
    private var inGracePeriod: Boolean = false

    @Volatile
    private var syncConfigured: Boolean = false

    @Volatile
    private var lastObservedUrl: String = ""

    @Volatile
    private var internetBlocked: Boolean = false

    @Volatile
    private var serviceRunning: Boolean = false

    private var graceJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = appContext ?: context?.applicationContext ?: return
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    inGracePeriod = false
                    cancelGraceTimer()
                    updateServiceState(ctx)
                }

                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    scheduleGraceStop(ctx)
                }
            }
        }
    }

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        appContext = ctx

        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenInteractive = pm?.isInteractive ?: false

        val repo = PolicyRepository.getInstance(ctx)
        val current = repo.getCurrent()
        lastObservedUrl = current.syncConfig.serverUrl.trim()
        syncConfigured = current.syncConfig.enabled && lastObservedUrl.isNotBlank()
        internetBlocked = PolicyEvaluator.evaluate(current, PolicyEnforcer.createClockSnapshot(ctx)).blockAllInternet

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(ctx, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        scope.launch {
            repo.policyFlow
                .map { it.syncConfig.enabled to it.syncConfig.serverUrl.trim() }
                .distinctUntilChanged()
                .collect { (enabled, url) ->
                    val configured = enabled && url.isNotBlank()
                    val urlChanged = url != lastObservedUrl
                    lastObservedUrl = url
                    syncConfigured = configured
                    if (urlChanged && configured && serviceRunning) {
                        LiveSyncService.abortActiveConnection()
                    }
                    updateServiceState(ctx)
                }
        }

        updateServiceState(ctx)
    }

    fun onPolicyEvaluated(context: Context, eval: EvaluationResult) {
        val appCtx = context.applicationContext
        if (internetBlocked != eval.blockAllInternet) {
            internetBlocked = eval.blockAllInternet
            updateServiceState(appCtx)
        }
        if (!eval.blockAllInternet && serviceRunning) {
            LiveSyncService.refreshNotificationIfRunning(appCtx, eval)
        }
    }

    internal fun computeShouldStream(
        screenInteractive: Boolean,
        inGracePeriod: Boolean,
        syncConfigured: Boolean,
        internetBlocked: Boolean
    ): Boolean = (screenInteractive || inGracePeriod) && syncConfigured && !internetBlocked

    fun shouldStream(): Boolean {
        return computeShouldStream(screenInteractive, inGracePeriod, syncConfigured, internetBlocked)
    }

    internal fun markServiceStopped() {
        serviceRunning = false
    }

    @Synchronized
    private fun cancelGraceTimer() {
        graceJob?.cancel()
        graceJob = null
    }

    @Synchronized
    private fun scheduleGraceStop(ctx: Context) {
        cancelGraceTimer()
        if (!serviceRunning || !syncConfigured || internetBlocked) {
            inGracePeriod = false
            updateServiceState(ctx)
            return
        }
        inGracePeriod = true
        graceJob = scope.launch {
            delay(SCREEN_OFF_GRACE_MS)
            inGracePeriod = false
            updateServiceState(ctx)
        }
    }

    @Synchronized
    private fun updateServiceState(ctx: Context) {
        if (!syncConfigured || internetBlocked) {
            inGracePeriod = false
        }
        if (shouldStream()) {
            if (screenInteractive) {
                cancelGraceTimer()
            }
            if (!serviceRunning) {
                startService(ctx)
            }
        } else {
            cancelGraceTimer()
            if (serviceRunning) {
                stopService(ctx)
            }
        }
    }

    private fun startService(ctx: Context) {
        runCatching {
            val intent = Intent(ctx, LiveSyncService::class.java).apply {
                action = LiveSyncService.ACTION_START
            }
            ContextCompat.startForegroundService(ctx, intent)
            serviceRunning = true
        }.onFailure {
            serviceRunning = false
            Log.w(TAG, "Failed to start LiveSyncService", it)
        }
    }

    private fun stopService(ctx: Context) {
        serviceRunning = false
        LiveSyncService.abortActiveConnection()
        runCatching {
            ctx.stopService(Intent(ctx, LiveSyncService::class.java))
        }.onFailure {
            Log.w(TAG, "Failed to stop LiveSyncService", it)
        }
    }
}
