package com.netlock.app.domain

import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.HardeningConfig
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingChangeAction
import com.netlock.app.model.PolicyScope
import com.netlock.app.model.PrivateDnsConfig
import com.netlock.app.model.PrivateDnsMode
import com.netlock.app.model.ScopedSetting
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
        allowEssentialApps: Boolean = false
    ): MutationOutcome {
        if (durationMs < MIN_KILL_SWITCH_MS) {
            return MutationOutcome.Rejected("Kill switch duration must be at least 1 minute.")
        }

        val existing = policy.killSwitch
        if (existing == null) {
            val state = KillSwitchState(
                startedAtEpochMs = clock.epochMs,
                endsAtEpochMs = clock.epochMs + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = clock.elapsedMs,
                bootCount = clock.bootCount,
                reason = reason,
                allowEssentialApps = allowEssentialApps
            )
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(killSwitch = state),
                message = "Kill Switch engaged."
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
            if (durationMs <= currentRemaining) {
                return MutationOutcome.Rejected(
                    "Kill Switch is already active. You can extend it, not shorten it."
                )
            }
            val added = durationMs - currentRemaining
            val updated = existing.copy(
                endsAtEpochMs = maxOf(existing.endsAtEpochMs, clock.epochMs + currentRemaining) + added,
                durationMs = existing.durationMs + added
            )
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(killSwitch = updated),
                message = "Kill Switch extended."
            )
        }

        val extended = existing.copy(
            endsAtEpochMs = maxOf(existing.endsAtEpochMs, clock.epochMs + currentRemaining) + durationMs,
            durationMs = existing.durationMs + durationMs
        )
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(killSwitch = extended),
            message = "Kill Switch extended."
        )
    }

    fun requestDelayChange(
        policy: NetLockPolicy,
        newDelayMinutes: Int,
        clock: ClockSnapshot
    ): MutationOutcome {
        if (newDelayMinutes < 0) {
            return MutationOutcome.Rejected("Delay cannot be negative.")
        }
        if (newDelayMinutes == policy.delayMinutes) {
            return MutationOutcome.AppliedImmediately(policy, "Delay is already $newDelayMinutes min.")
        }
        if (newDelayMinutes > policy.delayMinutes || policy.delayMinutes == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(
                    delayMinutes = newDelayMinutes,
                    delayUpdatedAtEpochMs = clock.epochMs
                ),
                message = "Delay updated to ${formatMinutes(newDelayMinutes)}."
            )
        }
        return queueChange(
            policy = policy,
            summary = "Reduce delay from ${formatMinutes(policy.delayMinutes)} to ${formatMinutes(newDelayMinutes)}",
            action = PendingChangeAction.DecreaseDelay(newDelayMinutes),
            clock = clock,
            scope = policy.delayScope,
            dedupKey = "decrease_delay"
        )
    }

    fun requestAddSchedule(
        policy: NetLockPolicy,
        schedule: BlackoutSchedule,
        clock: ClockSnapshot? = null
    ): MutationOutcome {
        if (schedule.name.isBlank()) {
            return MutationOutcome.Rejected("Schedule name cannot be blank.")
        }
        if (schedule.daysOfWeek.isEmpty()) {
            return MutationOutcome.Rejected("Select at least one day of the week.")
        }
        if (!schedule.blockAllInternet && schedule.blockedPackages.isEmpty()) {
            return MutationOutcome.Rejected("Choose whole-internet blocking or at least one app.")
        }
        val stamp = clock?.epochMs ?: schedule.updatedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val stamped = schedule.copy(updatedAtEpochMs = stamp)
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(
                schedules = policy.schedules + stamped,
                deletedSyncedScheduleIds = policy.deletedSyncedScheduleIds - stamped.id
            ),
            message = "Schedule '${stamped.name}' added."
        )
    }

    fun requestDeleteSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        clock: ClockSnapshot
    ): MutationOutcome {
        val target = policy.schedules.find { it.id == scheduleId }
            ?: return MutationOutcome.Rejected("Schedule not found.")

        if (!target.enabled || policy.delayMinutes == 0) {
            val tombstones = if (target.scope == PolicyScope.ALL_DEVICES) {
                policy.deletedSyncedScheduleIds + (scheduleId to clock.epochMs)
            } else {
                policy.deletedSyncedScheduleIds
            }
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(
                    schedules = policy.schedules.filterNot { it.id == scheduleId },
                    deletedSyncedScheduleIds = tombstones
                ),
                message = "Schedule '${target.name}' deleted."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Delete schedule '${target.name}'",
            action = PendingChangeAction.DeleteSchedule(scheduleId),
            clock = clock,
            scope = target.scope,
            dedupKey = "delete_schedule:$scheduleId"
        )
    }

    fun requestToggleSchedule(
        policy: NetLockPolicy,
        scheduleId: String,
        enable: Boolean,
        clock: ClockSnapshot
    ): MutationOutcome {
        val target = policy.schedules.find { it.id == scheduleId }
            ?: return MutationOutcome.Rejected("Schedule not found.")

        if (target.enabled == enable) {
            return MutationOutcome.AppliedImmediately(policy, "No change.")
        }

        if (enable || policy.delayMinutes == 0) {
            val updated = policy.schedules.map {
                if (it.id == scheduleId) it.copy(enabled = enable, updatedAtEpochMs = clock.epochMs) else it
            }
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(schedules = updated),
                message = if (enable) "Schedule '${target.name}' enabled." else "Schedule '${target.name}' disabled."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Disable schedule '${target.name}'",
            action = PendingChangeAction.DisableSchedule(scheduleId),
            clock = clock,
            scope = target.scope,
            dedupKey = "disable_schedule:$scheduleId"
        )
    }

    fun requestEditSchedule(
        policy: NetLockPolicy,
        updated: BlackoutSchedule,
        clock: ClockSnapshot
    ): MutationOutcome {
        if (updated.name.isBlank()) {
            return MutationOutcome.Rejected("Schedule name cannot be blank.")
        }
        if (updated.daysOfWeek.isEmpty()) {
            return MutationOutcome.Rejected("Select at least one day of the week.")
        }
        if (!updated.blockAllInternet && updated.blockedPackages.isEmpty()) {
            return MutationOutcome.Rejected("Choose whole-internet blocking or at least one app.")
        }

        val old = policy.schedules.find { it.id == updated.id }
            ?: return requestAddSchedule(policy, updated, clock)

        val stamped = updated.copy(updatedAtEpochMs = clock.epochMs)

        if (isScheduleStrictSuperset(old, stamped) || policy.delayMinutes == 0) {
            val newSchedules = policy.schedules.map {
                if (it.id == stamped.id) stamped else it
            }
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(schedules = newSchedules),
                message = "Schedule '${stamped.name}' updated."
            )
        }

        val changeScope = if (old.scope == PolicyScope.ALL_DEVICES && stamped.scope == PolicyScope.ALL_DEVICES) {
            PolicyScope.ALL_DEVICES
        } else {
            PolicyScope.LOCAL
        }

        return queueChange(
            policy = policy,
            summary = "Loosen schedule '${stamped.name}'",
            action = PendingChangeAction.LoosenSchedule(stamped),
            clock = clock,
            scope = changeScope,
            dedupKey = "edit_schedule:${stamped.id}"
        )
    }

    fun requestHardeningChange(
        policy: NetLockPolicy,
        updated: HardeningConfig,
        clock: ClockSnapshot
    ): MutationOutcome {
        val old = policy.hardening
        if (old == updated) {
            return MutationOutcome.AppliedImmediately(policy, "Hardening settings unchanged.")
        }
        val loosened = (old.lockVpn && !updated.lockVpn) ||
            (old.lockPrivateDns && !updated.lockPrivateDns) ||
            (old.lockDateTime && !updated.lockDateTime) ||
            (old.blockSafeBoot && !updated.blockSafeBoot) ||
            (old.blockAddUser && !updated.blockAddUser) ||
            (old.blockDebugging && !updated.blockDebugging) ||
            (old.blockFactoryReset && !updated.blockFactoryReset)

        if (!loosened || policy.delayMinutes == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(
                    hardening = updated,
                    hardeningUpdatedAtEpochMs = clock.epochMs
                ),
                message = "Device Owner hardening updated."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Loosen Device Owner hardening restrictions",
            action = PendingChangeAction.LoosenHardening(updated),
            clock = clock,
            scope = policy.hardeningScope,
            dedupKey = "loosen_hardening"
        )
    }

    fun requestPrivateDnsChange(
        policy: NetLockPolicy,
        updated: PrivateDnsConfig,
        clock: ClockSnapshot
    ): MutationOutcome {
        val normalized = if (updated.mode == PrivateDnsMode.LOCKED_HOST) {
            val trimmed = updated.hostname.trim()
            if (trimmed.isBlank()) {
                return MutationOutcome.Rejected("Enter a valid Private DNS hostname (e.g. dns.quad9.net).")
            }
            updated.copy(hostname = trimmed)
        } else {
            updated.copy(hostname = "")
        }

        val old = policy.privateDns
        if (old == normalized) {
            return MutationOutcome.AppliedImmediately(policy, "Private DNS policy unchanged.")
        }

        val isTightening = when (old.mode) {
            PrivateDnsMode.SYSTEM_DEFAULT -> true
            PrivateDnsMode.OFF -> normalized.mode != PrivateDnsMode.SYSTEM_DEFAULT
            PrivateDnsMode.LOCKED_HOST -> false
        }

        if (isTightening || policy.delayMinutes == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(
                    privateDns = normalized,
                    privateDnsUpdatedAtEpochMs = clock.epochMs
                ),
                message = "Private DNS policy updated."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Change Private DNS from ${describeDns(old)} to ${describeDns(normalized)}",
            action = PendingChangeAction.LoosenPrivateDns(normalized),
            clock = clock,
            scope = policy.privateDnsScope,
            dedupKey = "loosen_private_dns"
        )
    }

    fun requestAllowedInternetAppsChange(
        policy: NetLockPolicy,
        updatedPackages: Set<String>,
        clock: ClockSnapshot
    ): MutationOutcome {
        val current = policy.allowedInternetPackages
        if (updatedPackages == current) {
            return MutationOutcome.AppliedImmediately(policy, "Essential internet apps unchanged.")
        }

        val added = updatedPackages - current
        if (added.isEmpty() || policy.delayMinutes == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(
                    allowedInternetPackages = updatedPackages,
                    allowedInternetAppsUpdatedAtEpochMs = clock.epochMs
                ),
                message = if (added.isEmpty()) {
                    "Removed ${current.size - updatedPackages.size} essential app(s)."
                } else {
                    "Essential internet apps updated (${updatedPackages.size} allowed)."
                }
            )
        }

        // Apply any removals immediately (tightening), queue additions behind delay (loosening)
        val tightenedNow = current.intersect(updatedPackages)
        val basePolicy = if (tightenedNow != current) {
            policy.copy(
                allowedInternetPackages = tightenedNow,
                allowedInternetAppsUpdatedAtEpochMs = clock.epochMs
            )
        } else {
            policy
        }

        return queueChange(
            policy = basePolicy,
            summary = "Allow ${added.size} new essential internet app(s)",
            action = PendingChangeAction.LoosenAllowedInternetApps(updatedPackages),
            clock = clock,
            scope = policy.allowedInternetAppsScope,
            dedupKey = "loosen_allowed_internet_apps"
        )
    }

    fun requestScopeChange(
        policy: NetLockPolicy,
        setting: ScopedSetting,
        newScope: PolicyScope,
        clock: ClockSnapshot
    ): MutationOutcome {
        val currentScope = when (setting) {
            ScopedSetting.DELAY -> policy.delayScope
            ScopedSetting.HARDENING -> policy.hardeningScope
            ScopedSetting.PRIVATE_DNS -> policy.privateDnsScope
            ScopedSetting.ALLOWED_INTERNET_APPS -> policy.allowedInternetAppsScope
        }
        if (currentScope == newScope) {
            return MutationOutcome.AppliedImmediately(policy, "Scope unchanged.")
        }

        if (newScope == PolicyScope.ALL_DEVICES || policy.delayMinutes == 0) {
            val updatedPolicy = when (setting) {
                ScopedSetting.DELAY -> policy.copy(
                    delayScope = newScope,
                    delayUpdatedAtEpochMs = clock.epochMs
                )
                ScopedSetting.HARDENING -> policy.copy(
                    hardeningScope = newScope,
                    hardeningUpdatedAtEpochMs = clock.epochMs
                )
                ScopedSetting.PRIVATE_DNS -> policy.copy(
                    privateDnsScope = newScope,
                    privateDnsUpdatedAtEpochMs = clock.epochMs
                )
                ScopedSetting.ALLOWED_INTERNET_APPS -> policy.copy(
                    allowedInternetAppsScope = newScope,
                    allowedInternetAppsUpdatedAtEpochMs = clock.epochMs
                )
            }
            return MutationOutcome.AppliedImmediately(
                policy = updatedPolicy,
                message = "${describeSetting(setting)} set to ${describeScope(newScope)}."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Switch ${describeSetting(setting)} to This Device only",
            action = PendingChangeAction.LoosenPolicyScope(setting, PolicyScope.LOCAL),
            clock = clock,
            scope = PolicyScope.LOCAL,
            dedupKey = "loosen_scope:${setting.name}"
        )
    }

    fun requestReleaseDeviceOwner(
        policy: NetLockPolicy,
        clock: ClockSnapshot
    ): MutationOutcome {
        val eval = PolicyEvaluator.evaluate(policy, clock)
        if (eval.killSwitchActive) {
            return MutationOutcome.Rejected(
                "Cannot release Device Owner while the Kill Switch is active."
            )
        }
        if (eval.activeScheduleIds.isNotEmpty()) {
            return MutationOutcome.Rejected(
                "Cannot release Device Owner while a Blackout Schedule is active."
            )
        }
        if (policy.releaseDeviceOwnerMaturedAtEpochMs != null) {
            return MutationOutcome.AppliedImmediately(
                policy = policy,
                message = "Device Owner release is already unlocked."
            )
        }
        if (policy.pendingChanges.any { it.action is PendingChangeAction.ReleaseDeviceOwner }) {
            return MutationOutcome.Rejected("A Device Owner release request is already pending.")
        }

        if (policy.delayMinutes == 0) {
            return MutationOutcome.AppliedImmediately(
                policy = policy.copy(releaseDeviceOwnerMaturedAtEpochMs = clock.epochMs),
                message = "Device Owner release unlocked. Tap Confirm Release to finish."
            )
        }

        return queueChange(
            policy = policy,
            summary = "Unlock Device Owner release",
            action = PendingChangeAction.ReleaseDeviceOwner,
            clock = clock,
            scope = PolicyScope.LOCAL,
            dedupKey = "release_device_owner"
        )
    }

    fun cancelPendingChange(
        policy: NetLockPolicy,
        changeId: String,
        clock: ClockSnapshot? = null
    ): MutationOutcome {
        val target = policy.pendingChanges.find { it.id == changeId }
            ?: return MutationOutcome.Rejected("Pending change not found.")
        val remaining = policy.pendingChanges.filterNot { it.id == changeId }
        val cancelledTombstones = if (target.scope == PolicyScope.ALL_DEVICES) {
            val stamp = clock?.epochMs ?: System.currentTimeMillis()
            policy.cancelledSyncedPendingIds + (target.id to stamp)
        } else {
            policy.cancelledSyncedPendingIds
        }
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(
                pendingChanges = remaining,
                cancelledSyncedPendingIds = cancelledTombstones
            ),
            message = "Pending change cancelled."
        )
    }

    fun cancelMaturedDeviceOwnerRelease(policy: NetLockPolicy): MutationOutcome {
        return MutationOutcome.AppliedImmediately(
            policy = policy.copy(releaseDeviceOwnerMaturedAtEpochMs = null),
            message = "Device Owner release cancelled."
        )
    }

    /**
     * Returns true iff [updated] enforces at least every restriction that [old] enforces
     * across every minute of the 7-day week and retains ALL_DEVICES sync scope if [old] had it.
     */
    fun isScheduleStrictSuperset(old: BlackoutSchedule, updated: BlackoutSchedule): Boolean {
        if (!old.enabled) return true
        if (!updated.enabled) return false
        if (old.scope == PolicyScope.ALL_DEVICES && updated.scope == PolicyScope.LOCAL) return false
        if (old.blockAllInternet && !updated.blockAllInternet) return false
        if (!updated.blockedPackages.containsAll(old.blockedPackages)) return false

        for (weekMinute in 0 until MINUTES_PER_WEEK) {
            if (isActiveAtWeekMinute(old, weekMinute) && !isActiveAtWeekMinute(updated, weekMinute)) {
                return false
            }
        }
        return true
    }

    private fun isActiveAtWeekMinute(schedule: BlackoutSchedule, weekMinute: Int): Boolean {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) return false
        val dayIndex = weekMinute / MINUTES_PER_DAY
        val minuteOfDay = weekMinute % MINUTES_PER_DAY
        val today = dayIndex + 1
        val yesterday = ((dayIndex + 6) % 7) + 1
        val start = schedule.startMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)

        return when {
            start == end -> today in schedule.daysOfWeek
            start < end -> today in schedule.daysOfWeek && minuteOfDay in start until end
            else -> (today in schedule.daysOfWeek && minuteOfDay >= start) ||
                (yesterday in schedule.daysOfWeek && minuteOfDay < end)
        }
    }

    private fun queueChange(
        policy: NetLockPolicy,
        summary: String,
        action: PendingChangeAction,
        clock: ClockSnapshot,
        scope: PolicyScope,
        dedupKey: String? = null
    ): MutationOutcome {
        val durationMs = policy.delayMinutes.toLong() * 60_000L
        val change = PendingChange(
            id = UUID.randomUUID().toString(),
            summary = summary,
            createdAtEpochMs = clock.epochMs,
            effectiveAtEpochMs = clock.epochMs + durationMs,
            durationMs = durationMs,
            createdAtElapsedMs = clock.elapsedMs,
            bootCount = clock.bootCount,
            action = action,
            scope = scope,
            dedupKey = dedupKey
        )
        return MutationOutcome.QueuedWithDelay(
            policy = policy.copy(pendingChanges = policy.pendingChanges + change),
            change = change
        )
    }

    private fun describeDns(config: PrivateDnsConfig): String = when (config.mode) {
        PrivateDnsMode.SYSTEM_DEFAULT -> "System Default"
        PrivateDnsMode.OFF -> "Off"
        PrivateDnsMode.LOCKED_HOST -> config.hostname
    }

    private fun describeSetting(setting: ScopedSetting): String = when (setting) {
        ScopedSetting.DELAY -> "Loosening delay"
        ScopedSetting.HARDENING -> "Device Owner hardening"
        ScopedSetting.PRIVATE_DNS -> "Private DNS policy"
        ScopedSetting.ALLOWED_INTERNET_APPS -> "Essential internet apps"
    }

    private fun describeScope(scope: PolicyScope): String = when (scope) {
        PolicyScope.LOCAL -> "This Device"
        PolicyScope.ALL_DEVICES -> "All Devices"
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
