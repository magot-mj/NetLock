package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.MAX_KILL_SWITCH_MS
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.RemoteKillSwitch

data class GroupSyncResult(
    val updatedPolicy: NetLockPolicy,
    val changed: Boolean,
    val switchedGroup: Boolean,
    val groupId: String,
    val groupName: String,
    val groupRevision: Long
)

object GroupSyncEngine {

    private const val MIN_REMOTE_KILL_SWITCH_MS = 60_000L
    private const val EXTEND_JITTER_TOLERANCE_MS = 1_000L

    /**
     * Checks the `(groupId, groupRevision)` pair rather than revision alone so moving
     * from a high-revision group (e.g. phones rev 10) to a fresh group (default rev 0)
     * is never treated as stale.
     */
    fun needsPolicyPull(
        policy: NetLockPolicy,
        heartbeat: DeviceHeartbeatResponse
    ): Boolean {
        val snapshot = policy.groupSnapshot ?: return true
        if (policy.syncConfig.lastKnownGroupId != heartbeat.groupId) return true
        if (policy.syncConfig.lastKnownRevision != heartbeat.groupRevision) return true
        if (snapshot.pendingQueue.isNotEmpty()) return true
        return false
    }

    /**
     * Applies a pulled v2 group policy snapshot directly (single 1x delay trusting
     * the authoritative Fedora server, without creating duplicate local pending items)
     * and merges any active group-wide RemoteKillSwitch monotonically.
     */
    fun applyPulledPolicy(
        policy: NetLockPolicy,
        response: DevicePolicyResponse,
        clock: ClockSnapshot
    ): GroupSyncResult {
        val previousSnapshot = policy.groupSnapshot
        val switchedGroup = previousSnapshot != null && previousSnapshot.groupId != response.groupId
        val nextSnapshot = GroupSnapshot(
            groupId = response.groupId,
            groupName = response.groupName,
            timezone = response.timezone,
            groupRevision = response.groupRevision,
            pulledAtEpochMs = clock.epochMs,
            policy = response.policy,
            pendingQueue = response.pendingQueue
        )

        val snapshotChanged = previousSnapshot == null ||
            previousSnapshot.groupId != nextSnapshot.groupId ||
            previousSnapshot.groupName != nextSnapshot.groupName ||
            previousSnapshot.timezone != nextSnapshot.timezone ||
            previousSnapshot.groupRevision != nextSnapshot.groupRevision ||
            previousSnapshot.policy != nextSnapshot.policy ||
            previousSnapshot.pendingQueue != nextSnapshot.pendingQueue

        val statusText = "${response.groupName} · ${response.groupRevision}"

        val withSnapshot = policy.copy(
            groupSnapshot = nextSnapshot,
            syncConfig = policy.syncConfig.copy(
                lastSyncEpochMs = clock.epochMs,
                lastKnownGroupId = response.groupId,
                lastKnownRevision = response.groupRevision,
                lastSyncStatus = statusText
            )
        )

        val updated = mergeRemoteKillSwitch(
            policy = withSnapshot,
            remoteKs = response.policy.remoteKillSwitch,
            serverTimeMs = response.serverTimeMs,
            clock = clock
        )
        val killSwitchChanged = updated.killSwitch != policy.killSwitch

        return GroupSyncResult(
            updatedPolicy = updated,
            changed = snapshotChanged || killSwitchChanged,
            switchedGroup = switchedGroup,
            groupId = response.groupId,
            groupName = response.groupName,
            groupRevision = response.groupRevision
        )
    }

    private fun mergeRemoteKillSwitch(
        policy: NetLockPolicy,
        remoteKs: RemoteKillSwitch,
        serverTimeMs: Long,
        clock: ClockSnapshot
    ): NetLockPolicy {
        if (remoteKs.expiresAtMs <= 0L || serverTimeMs <= 0L) return policy
        val remainingMs = (remoteKs.expiresAtMs - serverTimeMs).coerceAtLeast(0L)
        if (remainingMs < MIN_REMOTE_KILL_SWITCH_MS) return policy
        val targetRem = remainingMs.coerceAtMost(MAX_KILL_SWITCH_MS)

        // Expire any elapsed local kill switch before merging.
        var working = policy
        val existing = working.killSwitch
        val currentRem = if (existing != null) {
            PolicyEvaluator.remainingMs(
                targetEpochMs = existing.endsAtEpochMs,
                durationMs = existing.durationMs,
                createdElapsedMs = existing.startedAtElapsedMs,
                createdBootCount = existing.bootCount,
                clock = clock
            )
        } else {
            0L
        }
        if (existing != null && currentRem == 0L) {
            working = working.copy(killSwitch = null)
        }

        val active = working.killSwitch
        if (active == null) {
            val res = DelayClassifier.engageOrExtendKillSwitch(
                policy = working,
                durationMs = targetRem,
                isExtension = false,
                clock = clock,
                reason = remoteKs.reason.ifBlank { "Remote Kill Switch" },
                allowEssentialApps = remoteKs.allowEssentialApps,
                suspendNonEssential = remoteKs.suspendNonEssential,
                blockAllInternet = remoteKs.blockAllInternet,
                suspendScope = remoteKs.suspendScope
            )
            return if (res is MutationOutcome.AppliedImmediately) res.policy else working
        }

        // One-way tighten flags even when the remote deadline does not extend.
        if (remoteKs.blockAllInternet && !active.blockAllInternet) {
            val res = DelayClassifier.tightenKillSwitchBlockInternet(working)
            if (res is MutationOutcome.AppliedImmediately) working = res.policy
        }
        val latestActive = working.killSwitch ?: return working
        if (remoteKs.blockAllInternet && !remoteKs.allowEssentialApps && latestActive.allowEssentialApps) {
            val res = DelayClassifier.tightenKillSwitchDisableEssentialApps(working)
            if (res is MutationOutcome.AppliedImmediately) working = res.policy
        }
        if (remoteKs.suspendNonEssential && !latestActive.suspendNonEssential) {
            val res = DelayClassifier.tightenKillSwitchSuspendNonEssential(working)
            if (res is MutationOutcome.AppliedImmediately) working = res.policy
        }
        if (remoteKs.suspendNonEssential) {
            val res = DelayClassifier.tightenKillSwitchSuspendScope(working, remoteKs.suspendScope)
            if (res is MutationOutcome.AppliedImmediately) working = res.policy
        }

        // Only extend if remote deadline meaningfully exceeds current local remaining time.
        if (targetRem > currentRem + EXTEND_JITTER_TOLERANCE_MS) {
            val res = DelayClassifier.engageOrExtendKillSwitch(
                policy = working,
                durationMs = targetRem,
                isExtension = false,
                clock = clock,
                reason = remoteKs.reason.ifBlank { latestActive.reason },
                allowEssentialApps = remoteKs.allowEssentialApps,
                suspendNonEssential = remoteKs.suspendNonEssential,
                blockAllInternet = remoteKs.blockAllInternet,
                suspendScope = remoteKs.suspendScope
            )
            if (res is MutationOutcome.AppliedImmediately) working = res.policy
        }

        return working
    }
}
