package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DEFAULT_SCHEDULE_EXPIRY_MS
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.MAX_DELAY_MINUTES
import com.netlock.app.model.MAX_KILL_SWITCH_MS
import com.netlock.app.model.MAX_SCHEDULE_EXPIRY_MS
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

    private const val MINUTES_PER_DAY = 1440
    private const val MINUTES_PER_WEEK = 7 * MINUTES_PER_DAY
    private const val MIN_KILL_SWITCH_MS = 60_000L

    fun engageOrExtendKillSwitch(
        policy: NetLockPolicy,
        durationMs: Long,
        isExtension: Boolean,
        clock: ClockSnapshot,
        reason: String = "Kill Switch",
        allowEssentialApps: Boolean = true,
        suspendNonEssential: Boolean = false,
        blockAllInternet: Boolean = true,
        suspendScope: SuspendMode = SuspendMode.CUSTOM
    ): MutationOutcome {
        if (durationMs < MIN_KILL_SWITCH_MS) {
            return MutationOutcome.Rejected("Min 1m")
        }

        val normalizedReqScope = if (suspendNonEssential) suspendScope else SuspendMode.CUSTOM
        val existing = policy.killSwitch
        if (existing == null) {
            if (!blockAllInternet && !suspendNonEssential) {
                return MutationOutcome.Rejected("Pick a lock mode")
            }
            if (durationMs > MAX_KILL_SWITCH_MS) {
                return MutationOutcome.Rejected("Max 30d")
            }
            val state = KillSwitchState(
                startedAtEpochMs = clock.epochMs,
                endsAtEpochMs = clock.epochMs + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = clock.elapsedMs,
                bootCount = clock.bootCount,
                reason = reason,
                blockAllInternet = blockAllInternet,
                allowEssentialApps = if (blockAllInternet) allowEssentialApps else true,
                suspendNonEssential = suspendNonEssential,
                suspendScope = normalizedReqScope
            )
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(killSwitch = state),
                message = "Locked"
            )
        }

        val currentRemaining = PolicyEvaluator.remainingMs(
            targetEpochMs = existing.endsAtEpochMs,
            durationMs = existing.durationMs,
            createdElapsedMs = existing.startedAtElapsedMs,
            createdBootCount = existing.bootCount,
            clock = clock
        )

        if (!isExtension) {
            if (!blockAllInternet && !suspendNonEssential) {
                return MutationOutcome.Rejected("Pick a lock mode")
            }
            if (durationMs <= currentRemaining) {
                return MutationOutcome.Rejected("Already active")
            }
            if (durationMs > MAX_KILL_SWITCH_MS) {
                return MutationOutcome.Rejected("Max 30d")
            }
            // One-way tightening while active: internet false -> true, essential blocked sticks, suspend false -> true, scope monotonic.
            val curBlocksEss = existing.blockAllInternet && !existing.allowEssentialApps
            val reqBlocksEss = blockAllInternet && !allowEssentialApps
            val nextBlockInternet = existing.blockAllInternet || blockAllInternet
            val nextAllowEssential = !(curBlocksEss || reqBlocksEss)
            val nextSuspendNonEssential = existing.suspendNonEssential || suspendNonEssential
            val curScope = if (existing.suspendNonEssential) existing.suspendScope else SuspendMode.CUSTOM
            val nextSuspendScope = if (nextSuspendNonEssential) {
                maxSuspendMode(curScope, normalizedReqScope)
            } else {
                SuspendMode.CUSTOM
            }

            val added = durationMs - currentRemaining
            val updated = existing.copy(
                endsAtEpochMs = maxOf(existing.endsAtEpochMs, clock.epochMs + currentRemaining) + added,
                durationMs = existing.durationMs + added,
                blockAllInternet = nextBlockInternet,
                allowEssentialApps = nextAllowEssential,
                suspendNonEssential = nextSuspendNonEssential,
                suspendScope = nextSuspendScope
            )
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(killSwitch = updated),
                message = "Extended"
            )
        }

        if (durationMs > MAX_KILL_SWITCH_MS - currentRemaining) {
            return MutationOutcome.Rejected("Max 30d")
        }
        val extended = existing.copy(
            endsAtEpochMs = maxOf(existing.endsAtEpochMs, clock.epochMs + currentRemaining) + durationMs,
            durationMs = existing.durationMs + durationMs,
            blockAllInternet = existing.blockAllInternet,
            allowEssentialApps = existing.allowEssentialApps,
            suspendNonEssential = existing.suspendNonEssential,
            suspendScope = existing.suspendScope
        )
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(killSwitch = extended),
            message = "Extended"
        )
    }

    fun tightenKillSwitchBlockInternet(policy: NetLockPolicy): MutationOutcome {
        val existing = policy.killSwitch
            ?: return MutationOutcome.Rejected("Not active")
        if (existing.blockAllInternet) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(killSwitch = existing.copy(blockAllInternet = true)),
            message = "Tightened"
        )
    }

    fun tightenKillSwitchDisableEssentialApps(policy: NetLockPolicy): MutationOutcome {
        val existing = policy.killSwitch
            ?: return MutationOutcome.Rejected("Not active")
        if (!existing.blockAllInternet) {
            return MutationOutcome.Rejected("Internet not locked")
        }
        if (!existing.allowEssentialApps) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(killSwitch = existing.copy(allowEssentialApps = false)),
            message = "Tightened"
        )
    }

    fun tightenKillSwitchSuspendNonEssential(policy: NetLockPolicy): MutationOutcome {
        val existing = policy.killSwitch
            ?: return MutationOutcome.Rejected("Not active")
        if (existing.suspendNonEssential) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(killSwitch = existing.copy(suspendNonEssential = true)),
            message = "Tightened"
        )
    }

    fun tightenKillSwitchSuspendScope(
        policy: NetLockPolicy,
        targetScope: SuspendMode
    ): MutationOutcome {
        val existing = policy.killSwitch
            ?: return MutationOutcome.Rejected("Not active")
        val curScope = if (existing.suspendNonEssential) existing.suspendScope else SuspendMode.CUSTOM
        val nextScope = maxSuspendMode(curScope, targetScope)
        if (existing.suspendNonEssential && nextScope == existing.suspendScope) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(
                killSwitch = existing.copy(
                    suspendNonEssential = true,
                    suspendScope = nextScope
                )
            ),
            message = "Tightened"
        )
    }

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

    fun requestAddSchedule(
        policy: NetLockPolicy,
        schedule: Schedule,
        clock: ClockSnapshot? = null
    ): MutationOutcome {
        if (schedule.name.isBlank()) {
            return MutationOutcome.Rejected("Name required")
        }
        if (schedule.daysOfWeek.isEmpty()) {
            return MutationOutcome.Rejected("Pick at least 1 day")
        }
        if (!schedule.blockAllInternet && !schedule.suspendNonEssential && schedule.blockedPackages.isEmpty()) {
            return MutationOutcome.Rejected("Pick a lock mode")
        }
        val effectiveClock = clock ?: ClockSnapshot(
            epochMs = schedule.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            elapsedMs = 0L,
            bootCount = 0,
            zoneId = ZoneId.systemDefault()
        )
        val stamp = effectiveClock.epochMs
        val expiresAt = if (schedule.expiresAtMs <= 0L) {
            stamp + DEFAULT_SCHEDULE_EXPIRY_MS
        } else {
            if (schedule.expiresAtMs <= stamp || schedule.expiresAtMs > stamp + MAX_SCHEDULE_EXPIRY_MS) {
                return MutationOutcome.Rejected("Expiry 1–90d")
            }
            schedule.expiresAtMs
        }
        val stamped = schedule.copy(expiresAtMs = expiresAt, updatedAtMs = stamp)
        val cleaned = cancelByDedupKey(
            policy = policy.copy(schedules = policy.schedules + stamped),
            dedupKey = "schedule:${stamped.id}",
            clock = effectiveClock
        )
        return MutationOutcome.AppliedImmediately(
            policy = cleaned,
            message = "Saved"
        )
    }

    fun requestDeleteSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        clock: ClockSnapshot
    ): MutationOutcome {
        val target = policy.schedules.find { it.id == scheduleId }
            ?: return MutationOutcome.Rejected("Not found")
        val action = PendingAction.DeleteSchedule(scheduleId)
        val lockedIn = PolicyEvaluator.hasActiveLockIn(policy, action, clock)

        if (!target.enabled || (policy.effectiveDelayMinutes() == 0 && !lockedIn)) {
            val cleaned = cancelByDedupKey(
                policy = policy.copy(schedules = policy.schedules.filterNot { it.id == scheduleId }),
                dedupKey = "schedule:$scheduleId",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Deleted"
            )
        }

        return queueChange(
            policy = policy,
            summary = "Delete ${target.name}",
            action = action,
            clock = clock,
            dedupKey = "schedule:$scheduleId"
        )
    }

    fun requestToggleSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        enable: Boolean,
        clock: ClockSnapshot
    ): MutationOutcome {
        val target = policy.schedules.find { it.id == scheduleId }
            ?: return MutationOutcome.Rejected("Not found")

        if (target.enabled == enable) {
            return MutationOutcome.AppliedImmediately(policy, "Unchanged")
        }

        if (enable) {
            val refreshedExpiry = if (target.expiresAtMs in 1..clock.epochMs) {
                clock.epochMs + DEFAULT_SCHEDULE_EXPIRY_MS
            } else {
                target.expiresAtMs
            }
            val updated = policy.schedules.map {
                if (it.id == scheduleId) {
                    it.copy(enabled = true, expiresAtMs = refreshedExpiry, updatedAtMs = clock.epochMs)
                } else {
                    it
                }
            }
            val cleaned = cancelByDedupKey(
                policy = policy.copy(schedules = updated),
                dedupKey = "schedule:$scheduleId",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = if (refreshedExpiry != target.expiresAtMs) {
                    "Reactivated · 30d"
                } else {
                    "Saved"
                }
            )
        }

        val action = PendingAction.DisableSchedule(scheduleId)
        val lockedIn = PolicyEvaluator.hasActiveLockIn(policy, action, clock)
        if (policy.effectiveDelayMinutes() == 0 && !lockedIn) {
            val updated = policy.schedules.map {
                if (it.id == scheduleId) it.copy(enabled = false, updatedAtMs = clock.epochMs) else it
            }
            val cleaned = cancelByDedupKey(
                policy = policy.copy(schedules = updated),
                dedupKey = "schedule:$scheduleId",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return queueChange(
            policy = policy,
            summary = "Disable ${target.name}",
            action = action,
            clock = clock,
            dedupKey = "schedule:$scheduleId"
        )
    }

    fun requestEditSchedule(
        policy: NetLockPolicy,
        updated: Schedule,
        clock: ClockSnapshot
    ): MutationOutcome {
        if (updated.name.isBlank()) {
            return MutationOutcome.Rejected("Name required")
        }
        if (updated.daysOfWeek.isEmpty()) {
            return MutationOutcome.Rejected("Pick at least 1 day")
        }
        if (!updated.blockAllInternet && !updated.suspendNonEssential && updated.blockedPackages.isEmpty()) {
            return MutationOutcome.Rejected("Pick a lock mode")
        }

        val old = policy.schedules.find { it.id == updated.id }
            ?: return requestAddSchedule(policy, updated, clock)

        val resolvedExpiry = when {
            updated.expiresAtMs == 0L -> when {
                old.expiresAtMs > clock.epochMs -> old.expiresAtMs
                old.expiresAtMs == 0L -> 0L
                else -> clock.epochMs + DEFAULT_SCHEDULE_EXPIRY_MS
            }

            updated.expiresAtMs <= clock.epochMs || updated.expiresAtMs > clock.epochMs + MAX_SCHEDULE_EXPIRY_MS -> {
                return MutationOutcome.Rejected("Expiry 1–90d")
            }

            else -> updated.expiresAtMs
        }

        val stamped = updated.copy(expiresAtMs = resolvedExpiry, updatedAtMs = clock.epochMs)
        val action = PendingAction.LoosenSchedule(stamped)
        val isSuperset = isScheduleStrictSuperset(old, stamped)
        val lockedIn = PolicyEvaluator.hasActiveLockIn(policy, action, clock)

        if (isSuperset || (policy.effectiveDelayMinutes() == 0 && !lockedIn)) {
            val newSchedules = policy.schedules.map {
                if (it.id == stamped.id) stamped else it
            }
            val cleaned = cancelByDedupKey(
                policy = policy.copy(schedules = newSchedules),
                dedupKey = "schedule:${stamped.id}",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return queueChange(
            policy = policy,
            summary = "Edit ${stamped.name}",
            action = action,
            clock = clock,
            dedupKey = "schedule:${stamped.id}"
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

    fun suspendModeRank(mode: SuspendMode): Int = when (mode) {
        SuspendMode.CUSTOM -> 0
        SuspendMode.NON_ESSENTIAL -> 1
        SuspendMode.ALL -> 2
    }

    fun maxSuspendMode(a: SuspendMode, b: SuspendMode): SuspendMode {
        return if (suspendModeRank(b) > suspendModeRank(a)) b else a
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

    fun isDnsTighteningOrEqual(old: DnsConfig, updated: DnsConfig): Boolean {
        if (old == updated) return true
        return when (old.mode) {
            DnsMode.OFF -> updated.mode == DnsMode.SYSTEM_DEFAULT || updated.mode == DnsMode.LOCKED_HOST
            DnsMode.SYSTEM_DEFAULT -> updated.mode == DnsMode.LOCKED_HOST
            DnsMode.LOCKED_HOST -> false
        }
    }

    /**
     * Returns true iff [updated] enforces at least every restriction that [old] enforces
     * across every minute of the 7-day week (including essential-app, suspend-others, and expiry rules).
     */
    fun isScheduleStrictSuperset(old: Schedule, updated: Schedule): Boolean {
        if (!old.enabled) return true
        if (!updated.enabled) return false
        if (old.blockAllInternet && !updated.blockAllInternet) return false
        if (old.blockAllInternet && !old.allowEssentialApps && updated.allowEssentialApps) return false
        if (old.suspendNonEssential && !updated.suspendNonEssential) return false
        if (old.suspendNonEssential && suspendModeRank(updated.suspendScope) < suspendModeRank(old.suspendScope)) {
            return false
        }
        if (!updated.blockedPackages.containsAll(old.blockedPackages)) return false
        if (old.expiresAtMs == 0L && updated.expiresAtMs > 0L) return false
        if (old.expiresAtMs > 0L && updated.expiresAtMs > 0L && updated.expiresAtMs < old.expiresAtMs) {
            return false
        }

        for (weekMinute in 0 until MINUTES_PER_WEEK) {
            if (isActiveAtWeekMinute(old, weekMinute) && !isActiveAtWeekMinute(updated, weekMinute)) {
                return false
            }
        }
        return true
    }

    private fun isActiveAtWeekMinute(schedule: Schedule, weekMinute: Int): Boolean {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) return false
        val dayIndex = weekMinute / MINUTES_PER_DAY
        val minuteOfDay = weekMinute % MINUTES_PER_DAY
        val today = dayIndex + 1
        val yesterday = ((dayIndex + 6) % 7) + 1
        val start = schedule.startMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMin.coerceIn(0, MINUTES_PER_DAY - 1)

        return when {
            start == end -> today in schedule.daysOfWeek
            start < end -> today in schedule.daysOfWeek && minuteOfDay in start until end
            else -> (today in schedule.daysOfWeek && minuteOfDay >= start) ||
                (yesterday in schedule.daysOfWeek && minuteOfDay < end)
        }
    }

    private fun cancelByDedupKey(
        policy: NetLockPolicy,
        dedupKey: String,
        clock: ClockSnapshot
    ): NetLockPolicy {
        if (policy.pendingChanges.none { it.dedupKey == dedupKey }) return policy
        val remaining = policy.pendingChanges.filterNot { it.dedupKey == dedupKey }
        val synced = PolicyEvaluator.syncQueueHead(remaining, policy, clock)
        return policy.copy(pendingChanges = synced)
    }

    private fun queueChange(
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

    private fun describeDns(config: DnsConfig): String = when (config.mode) {
        DnsMode.SYSTEM_DEFAULT -> "Default"
        DnsMode.OFF -> "Off"
        DnsMode.LOCKED_HOST -> config.hostname
    }

    fun formatMinutes(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}
