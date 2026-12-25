package com.netlock.app.domain

import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.NetLockPolicy

data class GroupSyncResult(
    val updatedPolicy: NetLockPolicy,
    val changed: Boolean,
    val switchedGroup: Boolean,
    val groupId: String,
    val groupName: String,
    val groupRevision: Long
)

object GroupSyncEngine {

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
     * the authoritative Fedora server, without creating duplicate local pending items).
     */
    fun applyPulledPolicy(
        policy: NetLockPolicy,
        response: DevicePolicyResponse,
        pulledAtEpochMs: Long
    ): GroupSyncResult {
        val previousSnapshot = policy.groupSnapshot
        val switchedGroup = previousSnapshot != null && previousSnapshot.groupId != response.groupId
        val nextSnapshot = GroupSnapshot(
            groupId = response.groupId,
            groupName = response.groupName,
            timezone = response.timezone,
            groupRevision = response.groupRevision,
            pulledAtEpochMs = pulledAtEpochMs,
            policy = response.policy,
            pendingQueue = response.pendingQueue
        )

        val changed = previousSnapshot == null ||
            previousSnapshot.groupId != nextSnapshot.groupId ||
            previousSnapshot.groupName != nextSnapshot.groupName ||
            previousSnapshot.timezone != nextSnapshot.timezone ||
            previousSnapshot.groupRevision != nextSnapshot.groupRevision ||
            previousSnapshot.policy != nextSnapshot.policy ||
            previousSnapshot.pendingQueue != nextSnapshot.pendingQueue

        val statusText = buildString {
            append("${response.groupName} • rev ${response.groupRevision}")
            if (switchedGroup) append(" (group switched)")
        }

        val updated = policy.copy(
            groupSnapshot = nextSnapshot,
            syncConfig = policy.syncConfig.copy(
                lastSyncEpochMs = pulledAtEpochMs,
                lastKnownGroupId = response.groupId,
                lastKnownRevision = response.groupRevision,
                lastSyncStatus = statusText
            )
        )

        return GroupSyncResult(
            updatedPolicy = updated,
            changed = changed,
            switchedGroup = switchedGroup,
            groupId = response.groupId,
            groupName = response.groupName,
            groupRevision = response.groupRevision
        )
    }
}
