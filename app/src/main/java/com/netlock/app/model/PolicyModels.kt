package com.netlock.app.model

import com.netlock.app.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.ZoneId

val DEFAULT_DELAY_MINUTES:          Int  = if (BuildConfig.DEBUG) 1 else 15
val MIN_SELECTABLE_DELAY_MINUTES:   Int  = if (BuildConfig.DEBUG) 1 else 15
const val MAX_KILL_SWITCH_MS:       Long = MAX_KILL_SWITCH_MINUTES.toLong() * 60_000L
const val RELEASE_DPC_WINDOW_MS:    Long = 15 * 60_000L

@Serializable
data class SyncConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val authToken: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val lastSyncEpochMs: Long? = null,
    val lastSyncStatus: String = "Not configured",
    val lastKnownGroupId: String = "",
    val lastKnownRevision: Long = 0L
)

@Serializable
data class NetLockPolicy(
    val delayMinutes: Int = DEFAULT_DELAY_MINUTES,
    val killSwitch: KillSwitchState? = null,
    val schedules: List<Schedule> = emptyList(),
    val hardening: Hardening = Hardening(),
    val dns: DnsConfig = DnsConfig(),
    val allowedPackages: Set<String> = emptySet(),
    val suspendMode: SuspendMode = SuspendMode.NON_ESSENTIAL,
    val suspendedPackages: Set<String> = emptySet(),
    val allowLan: Boolean = false,
    val pendingChanges: List<PendingChange> = emptyList(),
    val groupSnapshot: GroupSnapshot? = null,
    val syncConfig: SyncConfig = SyncConfig(),
    val releaseDeviceOwnerMaturedAtEpochMs: Long? = null,
    val lastSuspendedPackages: Set<String> = emptySet()
) {
    fun effectiveDelayMinutes(): Int {
        return maxOf(delayMinutes, groupSnapshot?.policy?.delayMinutes ?: 0)
    }
}

@Serializable
data class KillSwitchState(
    val startedAtEpochMs: Long,
    val endsAtEpochMs: Long,
    val durationMs: Long,
    val startedAtElapsedMs: Long,
    val bootCount: Int,
    val reason: String = "Kill Switch",
    val blockAllInternet: Boolean = true,
    val allowEssentialApps: Boolean = true,
    val suspendNonEssential: Boolean = false,
    val suspendScope: SuspendMode = SuspendMode.CUSTOM
)

@Serializable
data class PendingChange(
    val id: String,
    val summary: String,
    val createdAtMs: Long,
    val status: PendingStatus = PendingStatus.ACTIVE,
    val startedAtMs: Long? = null,
    val effectiveAtMs: Long? = null,
    val durationMs: Long = 0L,
    val createdAtElapsedMs: Long = 0L,
    val bootCount: Int = 0,
    val action: PendingAction,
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
    @SerialName("loosen_suspend_policy")
    data class LoosenSuspendPolicy(
        val mode: SuspendMode,
        val packages: Set<String>
    ) : PendingAction

    @Serializable
    @SerialName("loosen_lan")
    data class LoosenLan(val allowLan: Boolean) : PendingAction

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

enum class EffectiveMode { UNLOCKED, FREEZE, LOCK, FOCUS, BLACKOUT }

data class EvaluationResult(
    val updatedPolicy: NetLockPolicy,
    val policyChanged: Boolean,
    val killSwitchActive: Boolean,
    val killSwitchRemainingMs: Long,
    val activeScheduleIds: Set<String>,
    val activeGroupScheduleIds: Set<String> = emptySet(),
    val blockAllInternet: Boolean,
    val effectiveAllowLan: Boolean = false,
    val effectiveSuspendMode: SuspendMode = updatedPolicy.suspendMode,
    val suspendNonEssential: Boolean = false,
    val suspendAllUserApps: Boolean = false,
    val effectiveMode: EffectiveMode = EffectiveMode.UNLOCKED,
    val desiredSuspendedPackages: Set<String>,
    val effectiveEssentialPackages: Set<String> = emptySet(),
    val effectiveAllowedInternetPackages: Set<String>,
    val effectiveHardening: Hardening = updatedPolicy.hardening,
    val effectiveDns: DnsConfig = updatedPolicy.dns,
    val effectiveDelayMinutes: Int = updatedPolicy.effectiveDelayMinutes(),
    val internetBlockEndsAtEpochMs: Long?,
    val freezeEndsAtEpochMs: Long? = null,
    val nextTransitionEpochMs: Long?
)
