package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DEFAULT_SCHEDULE_EXPIRY_MS
import com.netlock.app.model.MAX_SCHEDULE_EXPIRY_MS
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.Schedule
import java.time.ZoneId

internal object ScheduleMutations {

    private fun validateSchedule(schedule: Schedule): String? = when {
        schedule.name.isBlank() -> "Name required"
        schedule.daysOfWeek.isEmpty() -> "Pick at least 1 day"
        !schedule.blockAllInternet && !schedule.suspendNonEssential && schedule.blockedPackages.isEmpty() ->
            "Pick a lock mode"
        else -> null
    }

    fun requestAddSchedule(
        policy: NetLockPolicy,
        schedule: Schedule,
        clock: ClockSnapshot? = null
    ): MutationOutcome {
        validateSchedule(schedule)?.let { return MutationOutcome.Rejected(it) }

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
        val cleaned = DelayClassifier.cancelByDedupKey(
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
            val cleaned = DelayClassifier.cancelByDedupKey(
                policy = policy.copy(schedules = policy.schedules.filterNot { it.id == scheduleId }),
                dedupKey = "schedule:$scheduleId",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Deleted"
            )
        }

        return DelayClassifier.queueChange(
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
            val cleaned = DelayClassifier.cancelByDedupKey(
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
            val cleaned = DelayClassifier.cancelByDedupKey(
                policy = policy.copy(schedules = updated),
                dedupKey = "schedule:$scheduleId",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return DelayClassifier.queueChange(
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
        validateSchedule(updated)?.let { return MutationOutcome.Rejected(it) }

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
        val isSuperset = PolicyStrictness.isScheduleStrictSuperset(old, stamped)
        val lockedIn = PolicyEvaluator.hasActiveLockIn(policy, action, clock)

        if (isSuperset || (policy.effectiveDelayMinutes() == 0 && !lockedIn)) {
            val newSchedules = policy.schedules.map {
                if (it.id == stamped.id) stamped else it
            }
            val cleaned = DelayClassifier.cancelByDedupKey(
                policy = policy.copy(schedules = newSchedules),
                dedupKey = "schedule:${stamped.id}",
                clock = clock
            )
            return MutationOutcome.AppliedImmediately(
                policy = cleaned,
                message = "Saved"
            )
        }

        return DelayClassifier.queueChange(
            policy = policy,
            summary = "Edit ${stamped.name}",
            action = action,
            clock = clock,
            dedupKey = "schedule:${stamped.id}"
        )
    }
}
