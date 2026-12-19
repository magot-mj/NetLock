package com.netlock.app.model

import com.netlock.app.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.ZoneId

val DEFAULT_DELAY_MINUTES: Int = if (BuildConfig.DEBUG) 1 else 60
val MIN_SELECTABLE_DELAY_MINUTES: Int = if (BuildConfig.DEBUG) 1 else 15

@Serializable
enum class PolicyScope {
    LOCAL,
    ALL_DEVICES
}

@Serializable
enum class ScopedSetting {
    DELAY,
    HARDENING,
    PRIVATE_DNS,
    ALLOWED_INTERNET_APPS
}

@Serializable
data class SyncConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val authToken: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val lastSyncEpochMs: Long? = null,
    val lastSyncStatus: String = "Not configured",
    val lastKnownRevision: Long = 0L
)

@Serializable
data class NetLockPolicy(
    val delayMinutes: Int = DEFAULT_DELAY_MINUTES,
    val delayScope: PolicyScope = PolicyScope.LOCAL,
    val delayUpdatedAtEpochMs: Long = 0L,
    val killSwitch: KillSwitchState? = null,
    val schedules: List<Schedule> = emptyList(),
    val hardening: Hardening = Hardening(),
    val hardeningScope: PolicyScope = PolicyScope.LOCAL,
    val hardeningUpdatedAtEpochMs: Long = 0L,
    val dns: DnsConfig = DnsConfig(),
    val privateDnsScope: PolicyScope = PolicyScope.LOCAL,
    val privateDnsUpdatedAtEpochMs: Long = 0L,
    val allowedPackages: Set<String> = emptySet(),
    val allowedInternetAppsScope: PolicyScope = PolicyScope.LOCAL,
    val allowedInternetAppsUpdatedAtEpochMs: Long = 0L,
    val pendingChanges: List<PendingChange> = emptyList(),
    val deletedSyncedScheduleIds: Map<String, Long> = emptyMap(),
    val cancelledSyncedPendingIds: Map<String, Long> = emptyMap(),
    val syncConfig: SyncConfig = SyncConfig(),
    val releaseDeviceOwnerMaturedAtEpochMs: Long? = null,
    val lastSuspendedPackages: Set<String> = emptySet()
)

@Serializable
data class KillSwitchState(
    val startedAtEpochMs: Long,
    val endsAtEpochMs: Long,
    val durationMs: Long,
    val startedAtElapsedMs: Long,
    val bootCount: Int,
    val reason: String = "Kill Switch",
    val allowEssentialApps: Boolean = false
)

@Serializable
data class Schedule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val daysOfWeek: Set<Int>,
    val startMin: Int,
    val endMin: Int,
    val blockAllInternet: Boolean = true,
    val blockedPackages: Set<String> = emptySet(),
    val scope: PolicyScope = PolicyScope.LOCAL,
    val updatedAtMs: Long = 0L
)

@Serializable
data class Hardening(
    val lockVpn: Boolean = true,
    val lockPrivateDns: Boolean = true,
    val lockDateTime: Boolean = true,
    val blockSafeBoot: Boolean = true,
    val blockAddUser: Boolean = true,
    val blockDebugging: Boolean = false,
    val blockFactoryReset: Boolean = false
)

@Serializable
enum class DnsMode {
    SYSTEM_DEFAULT,
    OFF,
    LOCKED_HOST
}

@Serializable
data class DnsConfig(
    val mode: DnsMode = DnsMode.SYSTEM_DEFAULT,
    val hostname: String = ""
)

@Serializable
data class PendingChange(
    val id: String,
    val summary: String,
    val createdAtMs: Long,
    val effectiveAtMs: Long,
    val durationMs: Long,
    val createdAtElapsedMs: Long,
    val bootCount: Int,
    val action: PendingAction,
    val scope: PolicyScope = PolicyScope.LOCAL,
    val dedupKey: String? = null
)

@Serializable
sealed interface PendingAction {
    @Serializable
    @SerialName("decrease_delay")
    data class DecreaseDelay(val newDelayMinutes: Int) : PendingAction

    @Serializable
    @SerialName("delete_schedule")
    data class DeleteSchedule(val scheduleId: String) : PendingAction

    @Serializable
    @SerialName("disable_schedule")
    data class DisableSchedule(val scheduleId: String) : PendingAction

    @Serializable
    @SerialName("loosen_schedule")
    data class LoosenSchedule(val updatedSchedule: Schedule) : PendingAction

    @Serializable
    @SerialName("loosen_hardening")
    data class LoosenHardening(val updatedHardening: Hardening) : PendingAction

    @Serializable
    @SerialName("loosen_dns")
    data class LoosenDns(val updatedDns: DnsConfig) : PendingAction

    @Serializable
    @SerialName("loosen_allowed_apps")
    data class LoosenAllowedApps(val updatedPackages: Set<String>) : PendingAction

    @Serializable
    @SerialName("loosen_policy_scope")
    data class LoosenPolicyScope(
        val setting: ScopedSetting,
        val newScope: PolicyScope
    ) : PendingAction

    @Serializable
    @SerialName("release_device_owner")
    data object ReleaseDeviceOwner : PendingAction
}

data class ClockSnapshot(
    val epochMs: Long,
    val elapsedMs: Long,
    val bootCount: Int,
    val zoneId: ZoneId
)

data class EvaluationResult(
    val updatedPolicy: NetLockPolicy,
    val policyChanged: Boolean,
    val killSwitchActive: Boolean,
    val killSwitchRemainingMs: Long,
    val activeScheduleIds: Set<String>,
    val blockAllInternet: Boolean,
    val desiredSuspendedPackages: Set<String>,
    val effectiveAllowedInternetPackages: Set<String>,
    val internetBlockEndsAtEpochMs: Long?,
    val nextTransitionEpochMs: Long?
)
