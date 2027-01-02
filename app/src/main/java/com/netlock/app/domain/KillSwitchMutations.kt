package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.MAX_KILL_SWITCH_MS
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.SuspendMode

internal object KillSwitchMutations {

    private const val MIN_KILL_SWITCH_MS = 60_000L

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
                PolicyStrictness.maxSuspendMode(curScope, normalizedReqScope)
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
        val nextScope = PolicyStrictness.maxSuspendMode(curScope, targetScope)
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
}
