package com.netlock.app.model

import kotlinx.serialization.Serializable

@Serializable
data class SyncedPendingIntent(
    val id: String,
    val summary: String,
    val createdAtEpochMs: Long,
    val action: PendingChangeAction
)

@Serializable
data class SyncPushPayload(
    val deviceId: String,
    val deviceName: String,
    val pushedAtEpochMs: Long,
    val schedules: List<BlackoutSchedule> = emptyList(),
    val deletedScheduleIds: Map<String, Long> = emptyMap(),
    val delayMinutes: Int? = null,
    val delayUpdatedAtEpochMs: Long? = null,
    val hardening: HardeningConfig? = null,
    val hardeningUpdatedAtEpochMs: Long? = null,
    val privateDns: PrivateDnsConfig? = null,
    val privateDnsUpdatedAtEpochMs: Long? = null,
    val allowedInternetPackages: Set<String>? = null,
    val allowedInternetAppsUpdatedAtEpochMs: Long? = null,
    val pendingIntents: List<SyncedPendingIntent> = emptyList(),
    val cancelledPendingIds: Map<String, Long> = emptyMap()
)

@Serializable
data class SyncedPolicyBundle(
    val revision: Long = 0L,
    val serverTimeEpochMs: Long = 0L,
    val schedules: List<BlackoutSchedule> = emptyList(),
    val deletedScheduleIds: Map<String, Long> = emptyMap(),
    val delayMinutes: Int? = null,
    val delayUpdatedAtEpochMs: Long = 0L,
    val hardening: HardeningConfig? = null,
    val hardeningUpdatedAtEpochMs: Long = 0L,
    val privateDns: PrivateDnsConfig? = null,
    val privateDnsUpdatedAtEpochMs: Long = 0L,
    val allowedInternetPackages: Set<String>? = null,
    val allowedInternetAppsUpdatedAtEpochMs: Long = 0L,
    val pendingIntents: List<SyncedPendingIntent> = emptyList(),
    val cancelledPendingIds: Map<String, Long> = emptyMap(),
    val knownDevices: Map<String, Long> = emptyMap()
)

@Serializable
data class HealthResponse(
    val ok: Boolean,
    val serverTimeEpochMs: Long = 0L,
    val revision: Long = 0L
)
