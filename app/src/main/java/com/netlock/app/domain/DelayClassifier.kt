package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening
import com.netlock.app.model.MAX_DELAY_MINUTES
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.Schedule
import com.netlock.app.model.SuspendMode
import java.time.ZoneId
import java.util.UUID

sealed interface MutationOutcome {
    data class AppliedImmediately(val policy: NetLockPolicy, val message: String) : MutationOutcome
    data class QueuedWithDelay(val policy: NetLockPolicy, val change: PendingChange) : MutationOutcome
    data class Rejected(val reason: String) : MutationOutcome
}

object DelayClassifier {

    fun engageOrExtendKillSwitch(
        policy: NetLockPolicy,
        durationMs: Long,
        isExtension: Boolean,
        clock: ClockSnapshot,
        reason: String = "Quick Lock",
        allowEssentialApps: Boolean = true,
        suspendNonEssential: Boolean = false,
        blockAllInternet: Boolean = true,
        suspendScope: SuspendMode = SuspendMode.CUSTOM
    ): MutationOutcome = KillSwitchMutations.engageOrExtendKillSwitch(
        policy = policy,
        durationMs = durationMs,
        isExtension = isExtension,
        clock = clock,
        reason = reason,
        allowEssentialApps = allowEssentialApps,
        suspendNonEssential = suspendNonEssential,
        blockAllInternet = blockAllInternet,
        suspendScope = suspendScope
    )

    fun tightenKillSwitchBlockInternet(policy: NetLockPolicy): MutationOutcome =
        KillSwitchMutations.tightenKillSwitchBlockInternet(policy)

    fun tightenKillSwitchDisableEssentialApps(policy: NetLockPolicy): MutationOutcome =
        KillSwitchMutations.tightenKillSwitchDisableEssentialApps(policy)

    fun tightenKillSwitchSuspendNonEssential(policy: NetLockPolicy): MutationOutcome =
        KillSwitchMutations.tightenKillSwitchSuspendNonEssential(policy)

    fun tightenKillSwitchSuspendScope(
        policy: NetLockPolicy,
        targetScope: SuspendMode
    ): MutationOutcome = KillSwitchMutations.tightenKillSwitchSuspendScope(policy, targetScope)

    fun requestAddSchedule(
        policy: NetLockPolicy,
        schedule: Schedule,
        clock: ClockSnapshot? = null
    ): MutationOutcome = ScheduleMutations.requestAddSchedule(policy, schedule, clock)

    fun requestDeleteSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        clock: ClockSnapshot
    ): MutationOutcome = ScheduleMutations.requestDeleteSchedule(policy, scheduleId, clock)

    fun requestToggleSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        enable: Boolean,
        clock: ClockSnapshot
    ): MutationOutcome = ScheduleMutations.requestToggleSchedule(policy, scheduleId, enable, clock)

    fun requestEditSchedule(
        policy: NetLockPolicy,
        updated: Schedule,
        clock: ClockSnapshot
    ): MutationOutcome = ScheduleMutations.requestEditSchedule(policy, updated, clock)

    fun requestDelayChange(
        policy: NetLockPolicy,
        newDelayMinutes: Int,
        clock: ClockSnapshot
    ): MutationOutcome {
        if (newDelayMinutes < 0) {
            return MutationOutcome.Rejected("Min 0m")
        }
        if (newDelayMinutes > MAX_DELAY_MINUTES) {
            return MutationOutcome.Rejected("Max 24h")
        }
        if (newDelayMinutes == policy.delayMinutes) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        val effectiveDelay = policy.effectiveDelayMinutes()
        if (newDelayMinutes > policy.delayMinutes || effectiveDelay == 0) {
            val cleaned = cancelByDedupKey(policy.copy(delayMinutes = newDelayMinutes), "delay", clock)
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Delay · ${formatMinutes(newDelayMinutes)}"
            )
        }
        return queueChange(
            policy = policy,
            summary = "Delay → ${formatMinutes(newDelayMinutes)}",
            action = PendingAction.DecreaseDelay(newDelayMinutes),
            clock = clock,
            dedupKey = "delay"
        )
    }

    fun requestHardeningChange(
        policy: NetLockPolicy,
        updated: Hardening,
        clock: ClockSnapshot
    ): MutationOutcome {
        val old = policy.hardening
        if (old == updated) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }

        // Split mixed edits: apply any newly enabled flags immediately, queue only loosenings.
        val tightenedNow = Hardening(
            lockVpn = old.lockVpn || updated.lockVpn,
            lockPrivateDns = old.lockPrivateDns || updated.lockPrivateDns,
            lockDateTime = old.lockDateTime || updated.lockDateTime,
            blockSafeBoot = old.blockSafeBoot || updated.blockSafeBoot,
            blockAddUser = old.blockAddUser || updated.blockAddUser,
            blockDebugging = old.blockDebugging || updated.blockDebugging,
            blockFactoryReset = old.blockFactoryReset || updated.blockFactoryReset
        )
        val basePolicy = if (tightenedNow != old) {
            policy.copy(hardening = tightenedNow)
        } else {
            policy
        }

        if (updated == tightenedNow || policy.effectiveDelayMinutes() == 0) {
            val cleaned = cancelByDedupKey(
                policy = basePolicy.copy(hardening = updated),
                dedupKey = "hardening",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return queueChange(
            policy = basePolicy,
            summary = "Locks",
            action = PendingAction.LoosenHardening(updated),
            clock = clock,
            dedupKey = "hardening"
        )
    }

    fun requestPrivateDnsChange(
        policy: NetLockPolicy,
        updated: DnsConfig,
        clock: ClockSnapshot
    ): MutationOutcome {
        val normalized = if (updated.mode == DnsMode.LOCKED_HOST) {
            val trimmed = updated.hostname.trim()
            if (trimmed.isBlank()) {
                return MutationOutcome.Rejected("Invalid hostname")
            }
            updated.copy(hostname = trimmed)
        } else {
            updated.copy(hostname = "")
        }

        val old = policy.dns
        if (old == normalized) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }

        if (isDnsTighteningOrEqual(old, normalized) || policy.effectiveDelayMinutes() == 0) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(dns = normalized),
                dedupKey = "dns",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return queueChange(
            policy = policy,
            summary = "DNS → ${describeDns(normalized)}",
            action = PendingAction.LoosenDns(normalized),
            clock = clock,
            dedupKey = "dns"
        )
    }

    fun requestAllowedInternetAppsChange(
        policy: NetLockPolicy,
        updatedPackages: Set<String>,
        clock: ClockSnapshot
    ): MutationOutcome {
        val current = policy.allowedPackages
        if (updatedPackages == current) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }

        val added = updatedPackages - current
        if (added.isEmpty() || policy.effectiveDelayMinutes() == 0) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(allowedPackages = updatedPackages),
                dedupKey = "allowed_apps",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        // Apply removals immediately (tightening), queue additions behind delay (loosening).
        val tightenedNow = current.intersect(updatedPackages)
        val basePolicy = if (tightenedNow != current) {
            policy.copy(allowedPackages = tightenedNow)
        } else {
            policy
        }

        return queueChange(
            policy = basePolicy,
            summary = "Essential",
            action = PendingAction.LoosenAllowedApps(updatedPackages),
            clock = clock,
            dedupKey = "allowed_apps"
        )
    }

    fun requestSuspendPolicyChange(
        policy: NetLockPolicy,
        mode: SuspendMode,
        packages: Set<String>,
        clock: ClockSnapshot
    ): MutationOutcome {
        val oldMode = policy.suspendMode
        val oldPkgs = policy.suspendedPackages
        if (mode == oldMode && packages == oldPkgs) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }

        val oldRank = suspendModeRank(oldMode)
        val newRank = suspendModeRank(mode)

        // Switching to a stricter mode applies immediately (keeps union of packages when entering CUSTOM).
        if (newRank > oldRank) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(suspendMode = mode, suspendedPackages = packages),
                dedupKey = "suspend_policy",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(cleaned, "Saved")
        }

        // Same mode: package additions tighten immediately, removals queue behind delay.
        if (newRank == oldRank) {
            val removed = oldPkgs - packages
            if (removed.isEmpty() || policy.effectiveDelayMinutes() == 0) {
                val cleaned = cancelByDedupKey(
                    policy = policy.copy(suspendMode = mode, suspendedPackages = packages),
                    dedupKey = "suspend_policy",
                    clock = clock
                )
                return MutationOutcome.AppliedImmediately(cleaned, "Saved")
            }
            val tightenedNow = oldPkgs + packages
            val basePolicy = if (tightenedNow != oldPkgs) {
                policy.copy(suspendedPackages = tightenedNow)
            } else {
                policy
            }
            return queueChange(
                policy = basePolicy,
                summary = "Suspend",
                action = PendingAction.LoosenSuspendPolicy(mode, packages),
                clock = clock,
                dedupKey = "suspend_policy"
            )
        }

        // Switching to a looser mode waits behind delay (unless effective delay is 0).
        if (policy.effectiveDelayMinutes() == 0) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(suspendMode = mode, suspendedPackages = packages),
                dedupKey = "suspend_policy",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(cleaned, "Saved")
        }

        return queueChange(
            policy = policy,
            summary = "Suspend",
            action = PendingAction.LoosenSuspendPolicy(mode, packages),
            clock = clock,
            dedupKey = "suspend_policy"
        )
    }

    fun requestAllowLanChange(
        policy: NetLockPolicy,
        allowLan: Boolean,
        clock: ClockSnapshot
    ): MutationOutcome {
        if (policy.allowLan == allowLan) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        if (!allowLan) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(allowLan = false),
                dedupKey = "lan",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }
        if (policy.effectiveDelayMinutes() == 0) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(allowLan = true),
                dedupKey = "lan",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }
        return queueChange(
            policy = policy,
            summary = "LAN → On",
            action = PendingAction.LoosenLan(true),
            clock = clock,
            dedupKey = "lan"
        )
    }

    fun requestReleaseDeviceOwner(
        policy: NetLockPolicy,
        clock: ClockSnapshot
    ): MutationOutcome {
        val eval = PolicyEvaluator.evaluate(policy, clock)
        if (eval.killSwitchActive) {
            return MutationOutcome.Rejected("Active lock")
        }
        if (eval.activeScheduleIds.isNotEmpty() || eval.activeGroupScheduleIds.isNotEmpty()) {
            return MutationOutcome.Rejected("Active schedule")
        }
        val basePolicy = eval.updatedPolicy
        if (basePolicy.releaseDeviceOwnerMaturedAtEpochMs != null) {
            return MutationOutcome.AppliedImmediately(
                policy = basePolicy,
                message = "Release ready"
            )
        }
        if (basePolicy.pendingChanges.any { it.action is PendingAction.ReleaseDeviceOwner }) {
            return MutationOutcome.Rejected("Release pending")
        }

        if (basePolicy.effectiveDelayMinutes() == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = basePolicy.copy(releaseDeviceOwnerMaturedAtEpochMs = clock.epochMs),
                message = "Release ready"
            )
        }

        return queueChange(
            policy = basePolicy,
            summary = "Release",
            action = PendingAction.ReleaseDeviceOwner,
            clock = clock,
            dedupKey = "release_device_owner"
        )
    }

    fun cancelPendingChange(
        policy: NetLockPolicy,
        changeId: String,
        clock: ClockSnapshot? = null
    ): MutationOutcome {
        if (policy.pendingChanges.none { it.id == changeId }) {
            return MutationOutcome.Rejected("Not found")
        }
        val remaining = policy.pendingChanges.filterNot { it.id == changeId }
        val effectiveClock = clock ?: ClockSnapshot(
            epochMs = System.currentTimeMillis(),
            elapsedMs = 0L,
            bootCount = 0,
            zoneId = ZoneId.systemDefault()
        )
        val synced = PolicyEvaluator.syncQueueHead(remaining, policy, effectiveClock)
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(pendingChanges = synced),
            message = "Cancelled"
        )
    }

    fun cancelMaturedDeviceOwnerRelease(policy: NetLockPolicy): MutationOutcome {
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(releaseDeviceOwnerMaturedAtEpochMs = null),
            message = "Cancelled"
        )
    }

    fun suspendModeRank(mode: SuspendMode): Int = PolicyStrictness.suspendModeRank(mode)

    fun maxSuspendMode(a: SuspendMode, b: SuspendMode): SuspendMode = PolicyStrictness.maxSuspendMode(a, b)

    fun isDnsTighteningOrEqual(old: DnsConfig, updated: DnsConfig): Boolean =
        PolicyStrictness.isDnsTighteningOrEqual(old, updated)

    fun isScheduleStrictSuperset(old: Schedule, updated: Schedule): Boolean =
        PolicyStrictness.isScheduleStrictSuperset(old, updated)

    fun describeDns(config: DnsConfig): String = PolicyStrictness.describeDns(config)

    fun formatMinutes(minutes: Int): String = PolicyStrictness.formatMinutes(minutes)

    internal fun cancelByDedupKey(
        policy: NetLockPolicy,
        dedupKey: String,
        clock: ClockSnapshot
    ): NetLockPolicy {
        if (policy.pendingChanges.none { it.dedupKey == dedupKey }) return policy
        val remaining = policy.pendingChanges.filterNot { it.dedupKey == dedupKey }
        val synced = PolicyEvaluator.syncQueueHead(remaining, policy, clock)
        return policy.copy(pendingChanges = synced)
    }

    internal fun queueChange(
        policy: NetLockPolicy,
        summary: String,
        action: PendingAction,
        clock: ClockSnapshot,
        dedupKey: String? = null
    ): MutationOutcome {
        val list = policy.pendingChanges.toMutableList()
        val existingIdx = if (dedupKey != null) {
            list.indexOfFirst { it.dedupKey == dedupKey }
        } else {
            -1
        }

        val entry: PendingChange
        if (existingIdx >= 0) {
            val existing = list[existingIdx]
            var updatedStatus = existing.status
            var updatedStart = existing.startedAtMs
            var updatedEff = existing.effectiveAtMs
            var updatedDur = existing.durationMs
            var updatedElapsed = existing.createdAtElapsedMs
            var updatedBoot = existing.bootCount
            if ((existing.status == PendingStatus.ACTIVE || existing.status == PendingStatus.LOCKED_IN) &&
                updatedEff != null
            ) {
                val lockInEnd = PolicyEvaluator.activeLockInEndMs(policy, action, clock)
                if (lockInEnd > updatedEff) {
                    val extra = lockInEnd - updatedEff
                    updatedEff = lockInEnd
                    updatedDur = existing.durationMs + extra
                }
            } else if (existing.status == PendingStatus.QUEUED) {
                val lockInEnd = PolicyEvaluator.isLockInDominated(policy, action, clock)
                if (lockInEnd != null) {
                    updatedStatus = PendingStatus.LOCKED_IN
                    updatedStart = clock.epochMs
                    updatedEff = lockInEnd
                    updatedDur = (lockInEnd - clock.epochMs).coerceAtLeast(0L)
                    updatedElapsed = clock.elapsedMs
                    updatedBoot = clock.bootCount
                }
            }
            entry = existing.copy(
                summary = summary,
                action = action,
                status = updatedStatus,
                startedAtMs = updatedStart,
                effectiveAtMs = updatedEff,
                durationMs = updatedDur,
                createdAtElapsedMs = updatedElapsed,
                bootCount = updatedBoot
            )
            list[existingIdx] = entry
        } else {
            val lockInEnd = PolicyEvaluator.isLockInDominated(policy, action, clock)
            entry = if (lockInEnd != null) {
                PendingChange(
                    id = UUID.randomUUID().toString(),
                    summary = summary,
                    createdAtMs = clock.epochMs,
                    status = PendingStatus.LOCKED_IN,
                    startedAtMs = clock.epochMs,
                    effectiveAtMs = lockInEnd,
                    durationMs = (lockInEnd - clock.epochMs).coerceAtLeast(0L),
                    createdAtElapsedMs = clock.elapsedMs,
                    bootCount = clock.bootCount,
                    action = action,
                    dedupKey = dedupKey
                )
            } else {
                PendingChange(
                    id = UUID.randomUUID().toString(),
                    summary = summary,
                    createdAtMs = clock.epochMs,
                    status = PendingStatus.QUEUED,
                    startedAtMs = null,
                    effectiveAtMs = null,
                    durationMs = 0L,
                    createdAtElapsedMs = 0L,
                    bootCount = clock.bootCount,
                    action = action,
                    dedupKey = dedupKey
                )
            }
            list += entry
        }

        val synced = PolicyEvaluator.syncQueueHead(list, policy, clock)
        val syncedEntry = synced.find { it.id == entry.id } ?: entry
        return MutationOutcome.QueuedWithDelay(
            policy = policy.copy(pendingChanges = synced),
            change = syncedEntry
        )
    }
}
