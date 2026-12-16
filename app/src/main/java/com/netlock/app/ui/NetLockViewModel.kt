package com.netlock.app.ui

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.domain.MutationOutcome
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.dpc.DpcController
import com.netlock.app.dpc.ProtectedPackages
import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.EvaluationResult
import com.netlock.app.model.HardeningConfig
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PolicyScope
import com.netlock.app.model.PrivateDnsConfig
import com.netlock.app.model.ScopedSetting
import com.netlock.app.scheduler.PolicyEnforcer
import com.netlock.app.sync.SyncManager
import com.netlock.app.sync.SyncRunResult
import com.netlock.app.sync.TailscaleSyncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class InstalledAppItem(
    val packageName: String,
    val label: String
)

data class PendingChangeUiItem(
    val change: PendingChange,
    val remainingMs: Long
)

data class OneUiDiagnostics(
    val isDeviceOwner: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val hasNotificationPermission: Boolean = true
)

data class NetLockUiState(
    val policy: NetLockPolicy = NetLockPolicy(),
    val evaluation: EvaluationResult? = null,
    val pendingWithRemaining: List<PendingChangeUiItem> = emptyList(),
    val diagnostics: OneUiDiagnostics = OneUiDiagnostics(),
    val installedApps: List<InstalledAppItem> = emptyList()
)

class NetLockViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repo = PolicyRepository.getInstance(appContext)
    private val dpc = DpcController(appContext)

    private val _diagnostics = MutableStateFlow(readDiagnostics())
    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private var reconcileInFlight = false
    @Volatile
    private var syncInFlight = false
    private var lastAutoSyncEpochMs = 0L

    private val ticker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000L)
        }
    }

    val uiState: StateFlow<NetLockUiState> = combine(
        repo.policyFlow,
        ticker,
        _diagnostics,
        _installedApps
    ) { policy, _, diagnostics, apps ->
        val clock = PolicyEnforcer.createClockSnapshot(appContext)
        val eval = PolicyEvaluator.evaluate(policy, clock)

        if (eval.policyChanged && !reconcileInFlight) {
            triggerReconcileAsync()
        }

        val pendingItems = eval.updatedPolicy.pendingChanges.map { change ->
            val rem = PolicyEvaluator.remainingMs(
                targetEpochMs = change.effectiveAtEpochMs,
                durationMs = change.durationMs,
                createdElapsedMs = change.createdAtElapsedMs,
                createdBootCount = change.bootCount,
                clock = clock
            )
            PendingChangeUiItem(change = change, remainingMs = rem)
        }

        NetLockUiState(
            policy = eval.updatedPolicy,
            evaluation = eval,
            pendingWithRemaining = pendingItems,
            diagnostics = diagnostics,
            installedApps = apps
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = NetLockUiState(diagnostics = readDiagnostics())
    )

    init {
        loadInstalledApps()
        refreshStatus()
    }

    fun refreshStatus() {
        _diagnostics.value = readDiagnostics()
        triggerReconcileAsync()
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncEpochMs >= 30_000L) {
            lastAutoSyncEpochMs = now
            triggerSyncAsync(showToast = false)
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = appContext.packageManager
                val protected = ProtectedPackages.getProtectedSet(appContext)
                val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
                installed
                    .asSequence()
                    .filter { info ->
                        info.packageName !in protected &&
                            (pm.getLaunchIntentForPackage(info.packageName) != null ||
                                (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
                    }
                    .map { info ->
                        val label = runCatching { pm.getApplicationLabel(info).toString() }
                            .getOrDefault(info.packageName)
                        InstalledAppItem(packageName = info.packageName, label = label)
                    }
                    .sortedBy { it.label.lowercase() }
                    .toList()
            }
            _installedApps.value = apps
        }
    }

    fun engageKillSwitch(durationMinutes: Int, allowEssentialApps: Boolean = false) {
        val durationMs = durationMinutes.toLong() * 60_000L
        applyMutation(triggerSync = false) { policy, clock ->
            DelayClassifier.engageOrExtendKillSwitch(
                policy = policy,
                durationMs = durationMs,
                isExtension = false,
                clock = clock,
                allowEssentialApps = allowEssentialApps
            )
        }
    }

    fun extendKillSwitch(additionalMinutes: Int) {
        val durationMs = additionalMinutes.toLong() * 60_000L
        applyMutation(triggerSync = false) { policy, clock ->
            DelayClassifier.engageOrExtendKillSwitch(
                policy = policy,
                durationMs = durationMs,
                isExtension = true,
                clock = clock
            )
        }
    }

    fun changeDelay(newDelayMinutes: Int) {
        applyMutation { policy, clock ->
            DelayClassifier.requestDelayChange(policy, newDelayMinutes, clock)
        }
    }

    fun saveSchedule(schedule: BlackoutSchedule, isNew: Boolean) {
        applyMutation { policy, clock ->
            if (isNew) {
                DelayClassifier.requestAddSchedule(policy, schedule, clock)
            } else {
                DelayClassifier.requestEditSchedule(policy, schedule, clock)
            }
        }
    }

    fun toggleSchedule(scheduleId: String, enable: Boolean) {
        applyMutation { policy, clock ->
            DelayClassifier.requestToggleSchedule(policy, scheduleId, enable, clock)
        }
    }

    fun deleteSchedule(scheduleId: String) {
        applyMutation { policy, clock ->
            DelayClassifier.requestDeleteSchedule(policy, scheduleId, clock)
        }
    }

    fun updateHardening(updated: HardeningConfig) {
        applyMutation { policy, clock ->
            DelayClassifier.requestHardeningChange(policy, updated, clock)
        }
    }

    fun updatePrivateDns(updated: PrivateDnsConfig) {
        applyMutation { policy, clock ->
            DelayClassifier.requestPrivateDnsChange(policy, updated, clock)
        }
    }

    fun updateAllowedInternetApps(packages: Set<String>) {
        applyMutation { policy, clock ->
            DelayClassifier.requestAllowedInternetAppsChange(policy, packages, clock)
        }
    }

    fun cancelPendingChange(changeId: String) {
        applyMutation { policy, clock ->
            DelayClassifier.cancelPendingChange(policy, changeId, clock)
        }
    }

    fun changeSettingScope(setting: ScopedSetting, newScope: PolicyScope) {
        applyMutation { policy, clock ->
            DelayClassifier.requestScopeChange(policy, setting, newScope, clock)
        }
    }

    fun updateSyncConfig(
        enabled: Boolean,
        serverUrl: String,
        authToken: String,
        deviceName: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val normalizedUrl = TailscaleSyncClient.normalizeBaseUrl(serverUrl)
            repo.update { current ->
                val baseCfg = SyncManager.ensureDeviceIdentity(current.syncConfig)
                current.copy(
                    syncConfig = baseCfg.copy(
                        enabled = enabled,
                        serverUrl = normalizedUrl,
                        authToken = authToken.trim(),
                        deviceName = deviceName.trim().ifBlank { baseCfg.deviceName },
                        lastSyncStatus = if (!enabled) "Disabled" else baseCfg.lastSyncStatus
                    )
                )
            }
            _snackbarEvents.tryEmit("Tailscale sync settings saved.")
            if (enabled && normalizedUrl.isNotBlank()) {
                triggerSyncAsync(showToast = true)
            }
        }
    }

    fun testSyncConnection(serverUrl: String, authToken: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = TailscaleSyncClient.testConnection(serverUrl, authToken)
            res.fold(
                onSuccess = { health ->
                    _snackbarEvents.tryEmit(
                        "Connected to sync server (rev ${health.revision})."
                    )
                },
                onFailure = { err ->
                    _snackbarEvents.tryEmit(
                        "Connection failed: ${err.message ?: err.javaClass.simpleName}"
                    )
                }
            )
        }
    }

    fun syncNow() {
        triggerSyncAsync(showToast = true)
    }

    fun requestReleaseDeviceOwner() {
        applyMutation { policy, clock ->
            DelayClassifier.requestReleaseDeviceOwner(policy, clock)
        }
    }

    fun cancelMaturedDeviceOwnerRelease() {
        applyMutation { policy, _ ->
            DelayClassifier.cancelMaturedDeviceOwnerRelease(policy)
        }
    }

    fun confirmReleaseDeviceOwner() {
        viewModelScope.launch(Dispatchers.IO) {
            val clock = PolicyEnforcer.createClockSnapshot(appContext)
            val current = repo.getCurrent()
            val eval = PolicyEvaluator.evaluate(current, clock)

            if (eval.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs == null) {
                _snackbarEvents.tryEmit("Release delay has not matured yet.")
                return@launch
            }
            if (eval.killSwitchActive || eval.activeScheduleIds.isNotEmpty()) {
                _snackbarEvents.tryEmit("Cannot release while Kill Switch or a Blackout Schedule is active.")
                return@launch
            }

            dpc.releaseDeviceOwnerCleanly(eval.updatedPolicy.lastSuspendedPackages)
            repo.save(
                eval.updatedPolicy.copy(
                    releaseDeviceOwnerMaturedAtEpochMs = null,
                    lastSuspendedPackages = emptySet()
                )
            )
            PolicyEnforcer.reconcile(appContext)
            _diagnostics.value = readDiagnostics()
            _snackbarEvents.tryEmit("Device Owner released. NetLock can now be uninstalled normally.")
        }
    }

    private fun applyMutation(
        triggerSync: Boolean = true,
        mutate: (NetLockPolicy, com.netlock.app.model.ClockSnapshot) -> MutationOutcome
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val clock = PolicyEnforcer.createClockSnapshot(appContext)
            val current = PolicyEvaluator.evaluate(repo.getCurrent(), clock).updatedPolicy
            when (val outcome = mutate(current, clock)) {
                is MutationOutcome.AppliedImmediately -> {
                    repo.save(outcome.policy)
                    PolicyEnforcer.reconcile(appContext)
                    _diagnostics.value = readDiagnostics()
                    _snackbarEvents.tryEmit(outcome.message)
                    if (triggerSync) triggerSyncAsync(showToast = false)
                }

                is MutationOutcome.QueuedWithDelay -> {
                    repo.save(outcome.policy)
                    PolicyEnforcer.reconcile(appContext)
                    _diagnostics.value = readDiagnostics()
                    _snackbarEvents.tryEmit(
                        "Queued (${DelayClassifier.formatMinutes(current.delayMinutes)} delay): ${outcome.change.summary}"
                    )
                    if (triggerSync) triggerSyncAsync(showToast = false)
                }

                is MutationOutcome.Rejected -> {
                    _snackbarEvents.tryEmit(outcome.reason)
                }
            }
        }
    }

    private fun triggerSyncAsync(showToast: Boolean) {
        if (syncInFlight) return
        val cfg = repo.getCurrent().syncConfig
        if (!cfg.enabled || cfg.serverUrl.isBlank()) {
            if (showToast) {
                _snackbarEvents.tryEmit("Enable Tailscale Sync and enter your server URL first.")
            }
            return
        }
        syncInFlight = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (val result = SyncManager.syncNow(appContext)) {
                    is SyncRunResult.Success -> {
                        _diagnostics.value = readDiagnostics()
                        if (showToast) {
                            _snackbarEvents.tryEmit("Synced (rev ${result.revision}).")
                        }
                    }

                    is SyncRunResult.Skipped -> {
                        if (showToast) _snackbarEvents.tryEmit(result.reason)
                    }

                    is SyncRunResult.Failed -> {
                        if (showToast) _snackbarEvents.tryEmit("Sync failed: ${result.error}")
                    }
                }
            } finally {
                syncInFlight = false
            }
        }
    }

    private fun triggerReconcileAsync() {
        if (reconcileInFlight) return
        reconcileInFlight = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                PolicyEnforcer.reconcile(appContext)
                _diagnostics.value = readDiagnostics()
            } finally {
                reconcileInFlight = false
            }
        }
    }

    private fun readDiagnostics(): OneUiDiagnostics {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val ignoringBattery = pm.isIgnoringBatteryOptimizations(appContext.packageName)
        val exactAlarms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        return OneUiDiagnostics(
            isDeviceOwner = dpc.isDeviceOwner(),
            isIgnoringBatteryOptimizations = ignoringBattery,
            canScheduleExactAlarms = exactAlarms,
            hasNotificationPermission = notifications
        )
    }

    companion object {
        fun formatCountdown(remainingMs: Long): String {
            val totalSeconds = (remainingMs / 1_000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return "%02d:%02d:%02d".format(hours, minutes, seconds)
        }
    }
}
