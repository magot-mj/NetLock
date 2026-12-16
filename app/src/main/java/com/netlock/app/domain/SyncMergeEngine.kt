package com.netlock.app.domain

import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.HardeningConfig
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingChangeAction
import com.netlock.app.model.PolicyScope
import com.netlock.app.model.PrivateDnsConfig
import com.netlock.app.model.PrivateDnsMode
import com.netlock.app.model.SyncPushPayload
import com.netlock.app.model.SyncedPendingIntent
import com.netlock.app.model.SyncedPolicyBundle

data class SyncMergeResult(
    val mergedPolicy: NetLockPolicy,
    val immediateChanges: Int,
    val queuedChanges: Int,
    val cancelledPending: Int
)

object SyncMergeEngine {

    private const val TOMBSTONE_RETENTION_MS = 90L * 24 * 60 * 60_000L

    fun buildPushPayload(policy: NetLockPolicy, nowEpochMs: Long): SyncPushPayload {
        val syncedSchedules = policy.schedules.filter { it.scope == PolicyScope.ALL_DEVICES }
        val syncedIntents = policy.pendingChanges
            .filter {
                it.scope == PolicyScope.ALL_DEVICES &&
                    it.action !is PendingChangeAction.ReleaseDeviceOwner &&
                    it.action !is PendingChangeAction.LoosenPolicyScope
            }
            .map {
                SyncedPendingIntent(
                    id = it.id,
                    summary = it.summary,
                    createdAtEpochMs = it.createdAtEpochMs,
                    action = it.action
                )
            }

        return SyncPushPayload(
            deviceId = policy.syncConfig.deviceId,
            deviceName = policy.syncConfig.deviceName,
            pushedAtEpochMs = nowEpochMs,
            schedules = syncedSchedules,
            deletedScheduleIds = policy.deletedSyncedScheduleIds,
            delayMinutes = if (policy.delayScope == PolicyScope.ALL_DEVICES) policy.delayMinutes else null,
            delayUpdatedAtEpochMs = if (policy.delayScope == PolicyScope.ALL_DEVICES) policy.delayUpdatedAtEpochMs else null,
            hardening = if (policy.hardeningScope == PolicyScope.ALL_DEVICES) policy.hardening else null,
            hardeningUpdatedAtEpochMs = if (policy.hardeningScope == PolicyScope.ALL_DEVICES) policy.hardeningUpdatedAtEpochMs else null,
            privateDns = if (policy.privateDnsScope == PolicyScope.ALL_DEVICES) policy.privateDns else null,
            privateDnsUpdatedAtEpochMs = if (policy.privateDnsScope == PolicyScope.ALL_DEVICES) policy.privateDnsUpdatedAtEpochMs else null,
            allowedInternetPackages = if (policy.allowedInternetAppsScope == PolicyScope.ALL_DEVICES) policy.allowedInternetPackages else null,
            allowedInternetAppsUpdatedAtEpochMs = if (policy.allowedInternetAppsScope == PolicyScope.ALL_DEVICES) policy.allowedInternetAppsUpdatedAtEpochMs else null,
            pendingIntents = syncedIntents,
            cancelledPendingIds = policy.cancelledSyncedPendingIds
        )
    }

    fun mergeRemote(
        localPolicy: NetLockPolicy,
        remote: SyncedPolicyBundle,
        clock: ClockSnapshot
    ): SyncMergeResult {
        var working = localPolicy
        var immediateChanges = 0
        var queuedChanges = 0
        var cancelledPending = 0

        // 1. Merge cancelled pending tombstones and cancel matching local pending changes immediately
        val mergedCancelled = mergeAndPruneTombstones(
            working.cancelledSyncedPendingIds,
            remote.cancelledPendingIds,
            clock.epochMs
        )
        val filteredPending = working.pendingChanges.filterNot { change ->
            val shouldCancel = change.id in mergedCancelled
            if (shouldCancel) cancelledPending++
            shouldCancel
        }
        working = working.copy(
            pendingChanges = filteredPending,
            cancelledSyncedPendingIds = mergedCancelled
        )

        // 2. Merge deleted schedule tombstones
        val mergedDeletedSchedules = mergeAndPruneTombstones(
            working.deletedSyncedScheduleIds,
            remote.deletedScheduleIds,
            clock.epochMs
        )
        working = working.copy(deletedSyncedScheduleIds = mergedDeletedSchedules)

        // 3. Merge ALL_DEVICES schedules (LOCAL schedules and killSwitch remain untouched)
        val updatedSchedules = working.schedules.toMutableList()
        val pendingList = working.pendingChanges.toMutableList()

        // 3a. Handle local ALL_DEVICES schedules deleted remotely
        val toRemoveImmediately = mutableSetOf<String>()
        for (localSched in updatedSchedules) {
            if (localSched.scope != PolicyScope.ALL_DEVICES) continue
            val deletedAt = mergedDeletedSchedules[localSched.id] ?: continue
            if (deletedAt >= localSched.updatedAtEpochMs) {
                if (!localSched.enabled || working.delayMinutes == 0) {
                    toRemoveImmediately += localSched.id
                    immediateChanges++
                } else {
                    val dedupKey = "delete_schedule:${localSched.id}"
                    if (enqueueOrReplaceDeduped(
                            pendingList = pendingList,
                            id = null,
                            summary = "Synced: Delete schedule '${localSched.name}'",
                            action = PendingChangeAction.DeleteSchedule(localSched.id),
                            dedupKey = dedupKey,
                            delayMinutes = working.delayMinutes,
                            clock = clock
                        )
                    ) {
                        queuedChanges++
                    }
                }
            }
        }
        if (toRemoveImmediately.isNotEmpty()) {
            updatedSchedules.removeAll { it.id in toRemoveImmediately }
        }

        // 3b. Handle remote ALL_DEVICES schedules (additions & updates)
        for (rawRemoteSched in remote.schedules) {
            val remoteSched = rawRemoteSched.copy(scope = PolicyScope.ALL_DEVICES)
            val deletedAt = mergedDeletedSchedules[remoteSched.id]
            if (deletedAt != null && deletedAt >= remoteSched.updatedAtEpochMs) {
                continue
            }

            val localIndex = updatedSchedules.indexOfFirst { it.id == remoteSched.id }
            if (localIndex < 0) {
                updatedSchedules += remoteSched
                immediateChanges++
                continue
            }

            val localSched = updatedSchedules[localIndex]
            if (localSched.scope == PolicyScope.LOCAL) {
                // User explicitly kept this schedule local on this device
                continue
            }
            if (localSched == remoteSched) {
                continue
            }

            val isTightening = DelayClassifier.isScheduleStrictSuperset(localSched, remoteSched)
            if (isTightening) {
                updatedSchedules[localIndex] = remoteSched.copy(
                    updatedAtEpochMs = maxOf(localSched.updatedAtEpochMs, remoteSched.updatedAtEpochMs)
                )
                immediateChanges++
            } else if (remoteSched.updatedAtEpochMs > localSched.updatedAtEpochMs) {
                if (working.delayMinutes == 0) {
                    updatedSchedules[localIndex] = remoteSched
                    immediateChanges++
                } else {
                    val dedupKey = "edit_schedule:${remoteSched.id}"
                    if (enqueueOrReplaceDeduped(
                            pendingList = pendingList,
                            id = null,
                            summary = "Synced: Loosen schedule '${remoteSched.name}'",
                            action = PendingChangeAction.LoosenSchedule(remoteSched),
                            dedupKey = dedupKey,
                            delayMinutes = working.delayMinutes,
                            clock = clock
                        )
                    ) {
                        queuedChanges++
                    }
                }
            }
        }
        working = working.copy(schedules = updatedSchedules)

        // 4. Merge delayMinutes if local delayScope == ALL_DEVICES
        val remoteDelay = remote.delayMinutes
        if (working.delayScope == PolicyScope.ALL_DEVICES && remoteDelay != null && remoteDelay >= 0) {
            if (remoteDelay > working.delayMinutes) {
                working = working.copy(
                    delayMinutes = remoteDelay,
                    delayUpdatedAtEpochMs = maxOf(working.delayUpdatedAtEpochMs, remote.delayUpdatedAtEpochMs)
                )
                immediateChanges++
            } else if (remoteDelay < working.delayMinutes &&
                remote.delayUpdatedAtEpochMs > working.delayUpdatedAtEpochMs
            ) {
                val dedupKey = "decrease_delay"
                if (enqueueOrReplaceDeduped(
                        pendingList = pendingList,
                        id = null,
                        summary = "Synced: Reduce delay to ${DelayClassifier.formatMinutes(remoteDelay)}",
                        action = PendingChangeAction.DecreaseDelay(remoteDelay),
                        dedupKey = dedupKey,
                        delayMinutes = working.delayMinutes,
                        clock = clock
                    )
                ) {
                    queuedChanges++
                }
            }
        }

        // 5. Merge hardening if local hardeningScope == ALL_DEVICES
        val remoteHardening = remote.hardening
        if (working.hardeningScope == PolicyScope.ALL_DEVICES && remoteHardening != null) {
            val tightened = mergeTightenedHardening(working.hardening, remoteHardening)
            if (tightened != working.hardening) {
                working = working.copy(
                    hardening = tightened,
                    hardeningUpdatedAtEpochMs = maxOf(working.hardeningUpdatedAtEpochMs, remote.hardeningUpdatedAtEpochMs)
                )
                immediateChanges++
            }
            if (remoteHardening != working.hardening &&
                remote.hardeningUpdatedAtEpochMs > working.hardeningUpdatedAtEpochMs
            ) {
                if (working.delayMinutes == 0) {
                    working = working.copy(
                        hardening = remoteHardening,
                        hardeningUpdatedAtEpochMs = remote.hardeningUpdatedAtEpochMs
                    )
                    immediateChanges++
                } else {
                    if (enqueueOrReplaceDeduped(
                            pendingList = pendingList,
                            id = null,
                            summary = "Synced: Loosen Device Owner hardening",
                            action = PendingChangeAction.LoosenHardening(remoteHardening),
                            dedupKey = "loosen_hardening",
                            delayMinutes = working.delayMinutes,
                            clock = clock
                        )
                    ) {
                        queuedChanges++
                    }
                }
            }
        }

        // 6. Merge privateDns if local privateDnsScope == ALL_DEVICES
        val remoteDns = remote.privateDns
        if (working.privateDnsScope == PolicyScope.ALL_DEVICES && remoteDns != null) {
            if (remoteDns != working.privateDns) {
                val isTightening = isDnsTightening(working.privateDns, remoteDns)
                if (isTightening || working.delayMinutes == 0) {
                    working = working.copy(
                        privateDns = remoteDns,
                        privateDnsUpdatedAtEpochMs = maxOf(working.privateDnsUpdatedAtEpochMs, remote.privateDnsUpdatedAtEpochMs)
                    )
                    immediateChanges++
                } else if (remote.privateDnsUpdatedAtEpochMs > working.privateDnsUpdatedAtEpochMs) {
                    if (enqueueOrReplaceDeduped(
                            pendingList = pendingList,
                            id = null,
                            summary = "Synced: Change Private DNS policy",
                            action = PendingChangeAction.LoosenPrivateDns(remoteDns),
                            dedupKey = "loosen_private_dns",
                            delayMinutes = working.delayMinutes,
                            clock = clock
                        )
                    ) {
                        queuedChanges++
                    }
                }
            }
        }

        // 6b. Merge allowedInternetPackages if local allowedInternetAppsScope == ALL_DEVICES
        val remoteAllowed = remote.allowedInternetPackages
        if (working.allowedInternetAppsScope == PolicyScope.ALL_DEVICES &&
            remoteAllowed != null &&
            remote.allowedInternetAppsUpdatedAtEpochMs > working.allowedInternetAppsUpdatedAtEpochMs
        ) {
            val intersected = working.allowedInternetPackages.intersect(remoteAllowed)
            if (intersected != working.allowedInternetPackages) {
                working = working.copy(
                    allowedInternetPackages = intersected,
                    allowedInternetAppsUpdatedAtEpochMs = remote.allowedInternetAppsUpdatedAtEpochMs
                )
                immediateChanges++
            }
            val added = remoteAllowed - working.allowedInternetPackages
            if (added.isNotEmpty()) {
                if (working.delayMinutes == 0) {
                    working = working.copy(
                        allowedInternetPackages = remoteAllowed,
                        allowedInternetAppsUpdatedAtEpochMs = remote.allowedInternetAppsUpdatedAtEpochMs
                    )
                    immediateChanges++
                } else {
                    if (enqueueOrReplaceDeduped(
                            pendingList = pendingList,
                            id = null,
                            summary = "Synced: Allow ${added.size} essential internet app(s)",
                            action = PendingChangeAction.LoosenAllowedInternetApps(remoteAllowed),
                            dedupKey = "loosen_allowed_internet_apps",
                            delayMinutes = working.delayMinutes,
                            clock = clock
                        )
                    ) {
                        queuedChanges++
                    }
                }
            }
        }

        // 7. Merge remote pending intents (starts local delay timer on this device!)
        for (intent in remote.pendingIntents) {
            if (intent.id in mergedCancelled) continue
            if (pendingList.any { it.id == intent.id }) continue
            if (!intentAppliesLocally(working, intent.action)) continue

            val dedupKey = dedupKeyForAction(intent.action)
            if (dedupKey != null && pendingList.any { it.dedupKey == dedupKey }) {
                continue
            }

            if (enqueueOrReplaceDeduped(
                    pendingList = pendingList,
                    id = intent.id,
                    summary = intent.summary,
                    action = intent.action,
                    dedupKey = dedupKey,
                    delayMinutes = working.delayMinutes,
                    clock = clock
                )
            ) {
                queuedChanges++
            }
        }

        working = working.copy(pendingChanges = pendingList)
        return SyncMergeResult(
            mergedPolicy = working,
            immediateChanges = immediateChanges,
            queuedChanges = queuedChanges,
            cancelledPending = cancelledPending
        )
    }

    private fun enqueueOrReplaceDeduped(
        pendingList: MutableList<PendingChange>,
        id: String?,
        summary: String,
        action: PendingChangeAction,
        dedupKey: String?,
        delayMinutes: Int,
        clock: ClockSnapshot
    ): Boolean {
        val existingIdx = if (dedupKey != null) {
            pendingList.indexOfFirst { it.dedupKey == dedupKey }
        } else {
            -1
        }
        if (existingIdx >= 0 && pendingList[existingIdx].action == action) {
            return false
        }

        val durationMs = delayMinutes.toLong().coerceAtLeast(0L) * 60_000L
        val change = PendingChange(
            id = id ?: java.util.UUID.randomUUID().toString(),
            summary = summary,
            createdAtEpochMs = clock.epochMs,
            effectiveAtEpochMs = clock.epochMs + durationMs,
            durationMs = durationMs,
            createdAtElapsedMs = clock.elapsedMs,
            bootCount = clock.bootCount,
            action = action,
            scope = PolicyScope.ALL_DEVICES,
            dedupKey = dedupKey
        )
        if (existingIdx >= 0) {
            pendingList[existingIdx] = change
        } else {
            pendingList += change
        }
        return true
    }

    private fun intentAppliesLocally(policy: NetLockPolicy, action: PendingChangeAction): Boolean {
        return when (action) {
            is PendingChangeAction.DecreaseDelay ->
                policy.delayScope == PolicyScope.ALL_DEVICES && action.newDelayMinutes < policy.delayMinutes

            is PendingChangeAction.DeleteSchedule ->
                policy.schedules.any { it.id == action.scheduleId && it.scope == PolicyScope.ALL_DEVICES }

            is PendingChangeAction.DisableSchedule ->
                policy.schedules.any { it.id == action.scheduleId && it.scope == PolicyScope.ALL_DEVICES && it.enabled }

            is PendingChangeAction.LoosenSchedule ->
                policy.schedules.any { it.id == action.updatedSchedule.id && it.scope == PolicyScope.ALL_DEVICES }

            is PendingChangeAction.LoosenHardening ->
                policy.hardeningScope == PolicyScope.ALL_DEVICES && action.updatedHardening != policy.hardening

            is PendingChangeAction.LoosenPrivateDns ->
                policy.privateDnsScope == PolicyScope.ALL_DEVICES && action.updatedPrivateDns != policy.privateDns

            is PendingChangeAction.LoosenAllowedInternetApps ->
                policy.allowedInternetAppsScope == PolicyScope.ALL_DEVICES &&
                    action.updatedPackages != policy.allowedInternetPackages

            is PendingChangeAction.LoosenPolicyScope,
            PendingChangeAction.ReleaseDeviceOwner -> false
        }
    }

    private fun dedupKeyForAction(action: PendingChangeAction): String? = when (action) {
        is PendingChangeAction.DecreaseDelay -> "decrease_delay"
        is PendingChangeAction.DeleteSchedule -> "delete_schedule:${action.scheduleId}"
        is PendingChangeAction.DisableSchedule -> "disable_schedule:${action.scheduleId}"
        is PendingChangeAction.LoosenSchedule -> "edit_schedule:${action.updatedSchedule.id}"
        is PendingChangeAction.LoosenHardening -> "loosen_hardening"
        is PendingChangeAction.LoosenPrivateDns -> "loosen_private_dns"
        is PendingChangeAction.LoosenAllowedInternetApps -> "loosen_allowed_internet_apps"
        is PendingChangeAction.LoosenPolicyScope -> "loosen_scope:${action.setting.name}"
        PendingChangeAction.ReleaseDeviceOwner -> "release_device_owner"
    }

    private fun mergeTightenedHardening(local: HardeningConfig, remote: HardeningConfig): HardeningConfig {
        return HardeningConfig(
            lockVpn = local.lockVpn || remote.lockVpn,
            lockPrivateDns = local.lockPrivateDns || remote.lockPrivateDns,
            lockDateTime = local.lockDateTime || remote.lockDateTime,
            blockSafeBoot = local.blockSafeBoot || remote.blockSafeBoot,
            blockAddUser = local.blockAddUser || remote.blockAddUser,
            blockDebugging = local.blockDebugging || remote.blockDebugging,
            blockFactoryReset = local.blockFactoryReset || remote.blockFactoryReset
        )
    }

    private fun isDnsTightening(old: PrivateDnsConfig, updated: PrivateDnsConfig): Boolean {
        return when (old.mode) {
            PrivateDnsMode.SYSTEM_DEFAULT -> true
            PrivateDnsMode.OFF -> updated.mode != PrivateDnsMode.SYSTEM_DEFAULT
            PrivateDnsMode.LOCKED_HOST -> false
        }
    }

    private fun mergeAndPruneTombstones(
        local: Map<String, Long>,
        remote: Map<String, Long>,
        nowEpochMs: Long
    ): Map<String, Long> {
        val cutoff = nowEpochMs - TOMBSTONE_RETENTION_MS
        val merged = mutableMapOf<String, Long>()
        for ((k, ts) in local) {
            if (ts >= cutoff) merged[k] = ts
        }
        for ((k, ts) in remote) {
            if (ts >= cutoff) {
                val prev = merged[k]
                if (prev == null || ts > prev) merged[k] = ts
            }
        }
        return merged
    }
}
