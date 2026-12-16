package com.netlock.app.sync

import android.content.Context
import android.os.Build
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.SyncMergeEngine
import com.netlock.app.model.SyncConfig
import com.netlock.app.scheduler.PolicyEnforcer
import java.util.UUID

sealed interface SyncRunResult {
    data class Success(
        val revision: Long,
        val immediateChanges: Int,
        val queuedChanges: Int,
        val cancelledPending: Int
    ) : SyncRunResult

    data class Skipped(val reason: String) : SyncRunResult
    data class Failed(val error: String) : SyncRunResult
}

object SyncManager {

    private val syncLock = Any()

    fun ensureDeviceIdentity(config: SyncConfig): SyncConfig {
        var updated = config
        if (updated.deviceId.isBlank()) {
            updated = updated.copy(deviceId = UUID.randomUUID().toString())
        }
        if (updated.deviceName.isBlank()) {
            updated = updated.copy(deviceName = Build.MODEL.ifBlank { "Android" })
        }
        return updated
    }

    fun syncNow(context: Context): SyncRunResult {
        val appContext = context.applicationContext
        synchronized(syncLock) {
            val repo = PolicyRepository.getInstance(appContext)
            val eval = PolicyEnforcer.reconcile(appContext)
            var policy = eval.updatedPolicy
            val cfg = ensureDeviceIdentity(policy.syncConfig)
            if (cfg != policy.syncConfig) {
                policy = policy.copy(syncConfig = cfg)
                repo.save(policy)
            }

            if (!cfg.enabled || cfg.serverUrl.isBlank()) {
                return SyncRunResult.Skipped("Sync disabled or server URL not configured.")
            }

            if (eval.blockAllInternet) {
                val updated = policy.copy(
                    syncConfig = cfg.copy(lastSyncStatus = "Paused (Blackhole VPN active)")
                )
                if (updated != policy) repo.save(updated)
                return SyncRunResult.Skipped("Paused while internet is locked.")
            }

            val clock = PolicyEnforcer.createClockSnapshot(appContext)
            val payload = SyncMergeEngine.buildPushPayload(policy, clock.epochMs)

            val response = TailscaleSyncClient.sync(cfg.serverUrl, cfg.authToken, payload)
            return response.fold(
                onSuccess = { remoteBundle ->
                    val mergeClock = PolicyEnforcer.createClockSnapshot(appContext)
                    val latestLocal = PolicyEnforcer.reconcile(appContext).updatedPolicy
                    val mergeResult = SyncMergeEngine.mergeRemote(latestLocal, remoteBundle, mergeClock)

                    val statusText = buildString {
                        append("Synced rev ${remoteBundle.revision}")
                        if (mergeResult.immediateChanges > 0) {
                            append(" (+${mergeResult.immediateChanges} applied)")
                        }
                        if (mergeResult.queuedChanges > 0) {
                            append(" (+${mergeResult.queuedChanges} queued)")
                        }
                        if (mergeResult.cancelledPending > 0) {
                            append(" (${mergeResult.cancelledPending} cancelled)")
                        }
                    }

                    val finalPolicy = mergeResult.mergedPolicy.copy(
                        syncConfig = mergeResult.mergedPolicy.syncConfig.copy(
                            deviceId = cfg.deviceId,
                            deviceName = cfg.deviceName,
                            lastSyncEpochMs = mergeClock.epochMs,
                            lastKnownRevision = remoteBundle.revision,
                            lastSyncStatus = statusText
                        )
                    )
                    repo.save(finalPolicy)
                    PolicyEnforcer.reconcile(appContext)

                    SyncRunResult.Success(
                        revision = remoteBundle.revision,
                        immediateChanges = mergeResult.immediateChanges,
                        queuedChanges = mergeResult.queuedChanges,
                        cancelledPending = mergeResult.cancelledPending
                    )
                },
                onFailure = { err ->
                    val msg = err.message ?: err.javaClass.simpleName
                    repo.update { current ->
                        current.copy(
                            syncConfig = current.syncConfig.copy(
                                lastSyncStatus = "Error: $msg"
                            )
                        )
                    }
                    SyncRunResult.Failed(msg)
                }
            )
        }
    }
}
