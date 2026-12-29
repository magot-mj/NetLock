package com.netlock.app.sync

import android.content.Context
import android.os.Build
import com.netlock.app.BuildConfig
import com.netlock.app.data.PolicyRepository
import com.netlock.app.domain.GroupSyncEngine
import com.netlock.app.dpc.ProtectedPackages
import com.netlock.app.model.DeviceHeartbeatRequest
import com.netlock.app.model.SyncConfig
import com.netlock.app.scheduler.PolicyEnforcer
import java.util.UUID

sealed interface SyncRunResult {
    data class Success(
        val groupId: String,
        val groupName: String,
        val revision: Long,
        val updated: Boolean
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

    fun syncNow(context: Context, forceFullPull: Boolean = false): SyncRunResult {
        val appContext = context.applicationContext
        synchronized(syncLock) {
            val repo = PolicyRepository.getInstance(appContext)
            val eval = PolicyEnforcer.reconcile(appContext)
            var policy = eval.updatedPolicy
            var cfg = ensureDeviceIdentity(policy.syncConfig)
            if (cfg != policy.syncConfig) {
                policy = repo.update { current ->
                    val latestCfg = ensureDeviceIdentity(current.syncConfig)
                    if (latestCfg != current.syncConfig) {
                        current.copy(syncConfig = latestCfg)
                    } else {
                        current
                    }
                }
                cfg = policy.syncConfig
            }

            if (!cfg.enabled || cfg.serverUrl.isBlank()) {
                return SyncRunResult.Skipped("Sync disabled or server URL not configured.")
            }

            if (eval.blockAllInternet) {
                repo.update { current ->
                    val status = "Paused (Blackhole VPN active)"
                    if (current.syncConfig.lastSyncStatus != status) {
                        current.copy(syncConfig = current.syncConfig.copy(lastSyncStatus = status))
                    } else {
                        current
                    }
                }
                return SyncRunResult.Skipped("Paused while internet is locked.")
            }

            val existingSnapshot = policy.groupSnapshot
            if (!forceFullPull && existingSnapshot != null) {
                val hbRequest = DeviceHeartbeatRequest(
                    deviceId = cfg.deviceId,
                    deviceName = cfg.deviceName,
                    appVersion = BuildConfig.VERSION_NAME,
                    lastPulledRevision = cfg.lastKnownRevision,
                    installedApps = ProtectedPackages.getInstalledAppInfos(appContext)
                )
                val hbResult = TailscaleSyncClient.sendHeartbeat(cfg.serverUrl, hbRequest)
                if (hbResult.isFailure) {
                    val err = hbResult.exceptionOrNull()!!
                    val msg = err.message ?: err.javaClass.simpleName
                    recordError(repo, msg)
                    return SyncRunResult.Failed(msg)
                }

                val hb = hbResult.getOrThrow()
                if (!GroupSyncEngine.needsPolicyPull(policy, hb)) {
                    val nowMs = PolicyEnforcer.createClockSnapshot(appContext).epochMs
                    repo.update { current ->
                        current.copy(
                            syncConfig = current.syncConfig.copy(
                                lastSyncEpochMs = nowMs,
                                lastSyncStatus = "${existingSnapshot.groupName} • rev ${hb.groupRevision}"
                            )
                        )
                    }
                    return SyncRunResult.Success(
                        groupId = hb.groupId,
                        groupName = existingSnapshot.groupName,
                        revision = hb.groupRevision,
                        updated = false
                    )
                }
            }

            val pullResult = TailscaleSyncClient.fetchDevicePolicy(
                serverUrl = cfg.serverUrl,
                deviceId = cfg.deviceId,
                deviceName = cfg.deviceName,
                appVersion = BuildConfig.VERSION_NAME
            )
            return pullResult.fold(
                onSuccess = { response ->
                    val clock = PolicyEnforcer.createClockSnapshot(appContext)
                    var captured: SyncRunResult.Success? = null
                    repo.update { current ->
                        val syncResult = GroupSyncEngine.applyPulledPolicy(current, response, clock)
                        captured = SyncRunResult.Success(
                            groupId = syncResult.groupId,
                            groupName = syncResult.groupName,
                            revision = syncResult.groupRevision,
                            updated = syncResult.changed
                        )
                        syncResult.updatedPolicy
                    }
                    PolicyEnforcer.reconcile(appContext)
                    captured ?: SyncRunResult.Failed("Group sync produced no result.")
                },
                onFailure = { err ->
                    val msg = err.message ?: err.javaClass.simpleName
                    recordError(repo, msg)
                    SyncRunResult.Failed(msg)
                }
            )
        }
    }

    private fun recordError(repo: PolicyRepository, message: String) {
        repo.update { current ->
            current.copy(
                syncConfig = current.syncConfig.copy(
                    lastSyncStatus = "Error: $message"
                )
            )
        }
    }
}
