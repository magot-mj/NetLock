package com.netlock.app.model

import kotlinx.serialization.Serializable

@Serializable
data class ServerPendingItem(
    val id: String,
    val summary: String,
    val dedupKey: String = "",
    val status: PendingStatus = PendingStatus.QUEUED,
    val createdAtMs: Long = 0L,
    val startedAtMs: Long? = null,
    val effectiveAtMs: Long? = null
)

@Serializable
data class GroupSnapshot(
    val groupId: String = "",
    val groupName: String = "",
    val timezone: String = "",
    val groupRevision: Long = 0L,
    val pulledAtEpochMs: Long = 0L,
    val policy: GroupPolicy = GroupPolicy(),
    val pendingQueue: List<ServerPendingItem> = emptyList()
)

@Serializable
data class DevicePolicyResponse(
    val serverTimeMs: Long = 0L,
    val deviceId: String = "",
    val groupId: String = "default",
    val groupName: String = "Default",
    val timezone: String = "",
    val groupRevision: Long = 0L,
    val policy: GroupPolicy = GroupPolicy(),
    val pendingQueue: List<ServerPendingItem> = emptyList()
)

@Serializable
data class InstalledApp(
    val packageName: String,
    val label: String = ""
)

@Serializable
data class DeviceHeartbeatRequest(
    val deviceId: String,
    val deviceName: String,
    val appVersion: String,
    val lastPulledRevision: Long? = null,
    val installedApps: List<InstalledApp>? = null
)

@Serializable
data class ServerErrorResponse(
    val error: String = ""
)
