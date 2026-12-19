package com.netlock.app.model

import kotlinx.serialization.Serializable

@Serializable
data class SyncedPendingIntent(
    val id: String,
    val summary: String,
    val createdAtMs: Long,
    val action: PendingAction
)

@Serializable
data class SyncPushPayload(
    val deviceId: String,
    val deviceName: String,
    val pushedAtEpochMs: Long,
    val schedules: List<Schedule> = emptyList(),
    val deletedScheduleIds: Map<String, Long> = emptyMap(),
    val delayMinutes: Int? = null,
    val delayUpdatedAtEpochMs: Long? = null,
    val hardening: Hardening? = null,
    val hardeningUpdatedAtEpochMs: Long? = null,
    val dns: DnsConfig? = null,
    val privateDnsUpdatedAtEpochMs: Long? = null,
    val allowedPackages: Set<String>? = null,
    val allowedInternetAppsUpdatedAtEpochMs: Long? = null,
    val pendingIntents: List<SyncedPendingIntent> = emptyList(),
    val cancelledPendingIds: Map<String, Long> = emptyMap()
)

@Serializable
data class SyncedPolicyBundle(
    val revision: Long = 0L,
    val serverTimeMs: Long = 0L,
    val schedules: List<Schedule> = emptyList(),
    val deletedScheduleIds: Map<String, Long> = emptyMap(),
    val delayMinutes: Int? = null,
    val delayUpdatedAtEpochMs: Long = 0L,
    val hardening: Hardening? = null,
    val hardeningUpdatedAtEpochMs: Long = 0L,
    val dns: DnsConfig? = null,
    val privateDnsUpdatedAtEpochMs: Long = 0L,
    val allowedPackages: Set<String>? = null,
    val allowedInternetAppsUpdatedAtEpochMs: Long = 0L,
    val pendingIntents: List<SyncedPendingIntent> = emptyList(),
    val cancelledPendingIds: Map<String, Long> = emptyMap(),
    val knownDevices: Map<String, Long> = emptyMap()
)

@Serializable
data class HealthResponse(
    val ok: Boolean,
    val serverTimeMs: Long = 0L,
    val revision: Long = 0L
)
