package com.netlock.app.domain

import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.EvaluationResult
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingChangeAction
import com.netlock.app.model.PolicyScope
import com.netlock.app.model.ScopedSetting
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

object PolicyEvaluator {

    private const val MINUTES_PER_DAY = 1440

    fun remainingMs(
        targetEpochMs: Long,
        durationMs: Long,
        createdElapsedMs: Long,
        createdBootCount: Int,
        clock: ClockSnapshot
    ): Long {
        val wallRem = targetEpochMs - clock.epochMs
        if (clock.bootCount == createdBootCount) {
            val elapsedSinceStart = (clock.elapsedMs - createdElapsedMs).coerceAtLeast(0L)
            val monoRem = durationMs - elapsedSinceStart
            return maxOf(wallRem, monoRem).coerceAtLeast(0L)
        }
        return wallRem.coerceAtLeast(0L)
    }

    fun evaluate(policy: NetLockPolicy, clock: ClockSnapshot): EvaluationResult {
        var working = policy

        // 1. Evaluate & apply matured pending changes in creation order
        val sortedPending = working.pendingChanges.sortedBy { it.createdAtEpochMs }
        val matured = mutableListOf<PendingChange>()
        val stillPending = mutableListOf<PendingChange>()

        for (change in sortedPending) {
            val rem = remainingMs(
                targetEpochMs = change.effectiveAtEpochMs,
                durationMs = change.durationMs,
                createdElapsedMs = change.createdAtElapsedMs,
                createdBootCount = change.bootCount,
                clock = clock
            )
            if (rem == 0L) {
                matured += change
            } else {
                val reanchored = if (change.bootCount != clock.bootCount) {
                    change.copy(
                        effectiveAtEpochMs = clock.epochMs + rem,
                        durationMs = rem,
                        createdAtElapsedMs = clock.elapsedMs,
                        bootCount = clock.bootCount
                    )
                } else {
                    change
                }
                stillPending += reanchored
            }
        }

        for (change in matured) {
            working = applyMaturedAction(working, change.action, clock)
        }
        if (matured.isNotEmpty() || stillPending != working.pendingChanges) {
            working = working.copy(pendingChanges = stillPending)
        }

        // 2. Evaluate kill switch (with monotonic protection & reboot re-anchoring)
        var killSwitchActive = false
        var killSwitchRemainingMs = 0L
        val currentKs = working.killSwitch
        if (currentKs != null) {
            val rem = remainingMs(
                targetEpochMs = currentKs.endsAtEpochMs,
                durationMs = currentKs.durationMs,
                createdElapsedMs = currentKs.startedAtElapsedMs,
                createdBootCount = currentKs.bootCount,
                clock = clock
            )
            if (rem == 0L) {
                working = working.copy(killSwitch = null)
            } else {
                killSwitchActive = true
                killSwitchRemainingMs = rem
                if (currentKs.bootCount != clock.bootCount) {
                    working = working.copy(
                        killSwitch = currentKs.copy(
                            endsAtEpochMs = clock.epochMs + rem,
                            durationMs = rem,
                            startedAtElapsedMs = clock.elapsedMs,
                            bootCount = clock.bootCount
                        )
                    )
                }
            }
        }

        // 3. Evaluate active blackout schedules at current local wall time
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.epochMs), clock.zoneId)
        val activeSchedules = working.schedules.filter { isScheduleActive(it, zdt) }
        val activeScheduleIds = activeSchedules.map { it.id }.toSet()

        val blockAllInternet = killSwitchActive || activeSchedules.any { it.blockAllInternet }
        val desiredSuspendedPackages = activeSchedules
            .flatMap { it.blockedPackages }
            .toSet()

        val effectiveAllowedInternetPackages = when {
            !blockAllInternet -> emptySet()
            killSwitchActive && working.killSwitch?.allowEssentialApps != true -> emptySet()
            else -> working.allowedInternetPackages
        }

        // 4. Compute earliest upcoming transition timestamp
        val nextTransitionEpochMs = computeNextTransitionEpochMs(
            policy = working,
            killSwitchRemainingMs = killSwitchRemainingMs,
            clock = clock,
            nowZdt = zdt
        )

        val internetBlockEndsAtEpochMs = when {
            !blockAllInternet -> null
            killSwitchActive -> clock.epochMs + killSwitchRemainingMs
            else -> nextTransitionEpochMs
        }

        return EvaluationResult(
            updatedPolicy = working,
            policyChanged = working != policy,
            killSwitchActive = killSwitchActive,
            killSwitchRemainingMs = killSwitchRemainingMs,
            activeScheduleIds = activeScheduleIds,
            blockAllInternet = blockAllInternet,
            desiredSuspendedPackages = desiredSuspendedPackages,
            effectiveAllowedInternetPackages = effectiveAllowedInternetPackages,
            internetBlockEndsAtEpochMs = internetBlockEndsAtEpochMs,
            nextTransitionEpochMs = nextTransitionEpochMs
        )
    }

    private fun applyMaturedAction(
        policy: NetLockPolicy,
        action: PendingChangeAction,
        clock: ClockSnapshot
    ): NetLockPolicy {
        return when (action) {
            is PendingChangeAction.DecreaseDelay -> {
                policy.copy(
                    delayMinutes = action.newDelayMinutes.coerceAtLeast(0),
                    delayUpdatedAtEpochMs = clock.epochMs
                )
            }

            is PendingChangeAction.DeleteSchedule -> {
                val target = policy.schedules.find { it.id == action.scheduleId }
                val updatedTombstones = if (target?.scope == PolicyScope.ALL_DEVICES) {
                    policy.deletedSyncedScheduleIds + (action.scheduleId to clock.epochMs)
                } else {
                    policy.deletedSyncedScheduleIds
                }
                policy.copy(
                    schedules = policy.schedules.filterNot { it.id == action.scheduleId },
                    deletedSyncedScheduleIds = updatedTombstones
                )
            }

            is PendingChangeAction.DisableSchedule -> {
                policy.copy(
                    schedules = policy.schedules.map {
                        if (it.id == action.scheduleId) {
                            it.copy(enabled = false, updatedAtEpochMs = clock.epochMs)
                        } else {
                            it
                        }
                    }
                )
            }

            is PendingChangeAction.LoosenSchedule -> {
                val stamped = action.updatedSchedule.copy(updatedAtEpochMs = clock.epochMs)
                policy.copy(
                    schedules = policy.schedules.map {
                        if (it.id == stamped.id) stamped else it
                    }
                )
            }

            is PendingChangeAction.LoosenHardening -> {
                policy.copy(
                    hardening = action.updatedHardening,
                    hardeningUpdatedAtEpochMs = clock.epochMs
                )
            }

            is PendingChangeAction.LoosenPrivateDns -> {
                policy.copy(
                    privateDns = action.updatedPrivateDns,
                    privateDnsUpdatedAtEpochMs = clock.epochMs
                )
            }

            is PendingChangeAction.LoosenAllowedInternetApps -> {
                policy.copy(
                    allowedInternetPackages = action.updatedPackages,
                    allowedInternetAppsUpdatedAtEpochMs = clock.epochMs
                )
            }

            is PendingChangeAction.LoosenPolicyScope -> {
                when (action.setting) {
                    ScopedSetting.DELAY -> policy.copy(
                        delayScope = action.newScope,
                        delayUpdatedAtEpochMs = clock.epochMs
                    )
                    ScopedSetting.HARDENING -> policy.copy(
                        hardeningScope = action.newScope,
                        hardeningUpdatedAtEpochMs = clock.epochMs
                    )
                    ScopedSetting.PRIVATE_DNS -> policy.copy(
                        privateDnsScope = action.newScope,
                        privateDnsUpdatedAtEpochMs = clock.epochMs
                    )
                    ScopedSetting.ALLOWED_INTERNET_APPS -> policy.copy(
                        allowedInternetAppsScope = action.newScope,
                        allowedInternetAppsUpdatedAtEpochMs = clock.epochMs
                    )
                }
            }

            PendingChangeAction.ReleaseDeviceOwner -> {
                policy.copy(releaseDeviceOwnerMaturedAtEpochMs = clock.epochMs)
            }
        }
    }

    fun isScheduleActive(schedule: BlackoutSchedule, zdt: ZonedDateTime): Boolean {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) return false
        val start = schedule.startMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val minuteOfDay = zdt.hour * 60 + zdt.minute
        val today = zdt.dayOfWeek.value
        val yesterday = zdt.dayOfWeek.minus(1).value

        return when {
            start == end -> today in schedule.daysOfWeek
            start < end -> today in schedule.daysOfWeek && minuteOfDay in start until end
            else -> (today in schedule.daysOfWeek && minuteOfDay >= start) ||
                (yesterday in schedule.daysOfWeek && minuteOfDay < end)
        }
    }

    fun computeNextTransitionEpochMs(
        policy: NetLockPolicy,
        killSwitchRemainingMs: Long,
        clock: ClockSnapshot,
        nowZdt: ZonedDateTime
    ): Long? {
        val candidates = mutableListOf<Long>()

        if (policy.killSwitch != null && killSwitchRemainingMs > 0L) {
            candidates += clock.epochMs + killSwitchRemainingMs
        }

        for (change in policy.pendingChanges) {
            val rem = remainingMs(
                targetEpochMs = change.effectiveAtEpochMs,
                durationMs = change.durationMs,
                createdElapsedMs = change.createdAtElapsedMs,
                createdBootCount = change.bootCount,
                clock = clock
            )
            if (rem > 0L) {
                candidates += clock.epochMs + rem
            }
        }

        for (schedule in policy.schedules) {
            if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) continue
            val nextBoundary = findNextScheduleBoundaryEpochMs(schedule, nowZdt, clock.epochMs)
            if (nextBoundary != null) {
                candidates += nextBoundary
            }
        }

        return candidates.minOrNull()
    }

    private fun findNextScheduleBoundaryEpochMs(
        schedule: BlackoutSchedule,
        nowZdt: ZonedDateTime,
        nowEpochMs: Long
    ): Long? {
        val start = schedule.startMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMinuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        val todayStart = nowZdt.truncatedTo(ChronoUnit.DAYS)

        var earliest: Long? = null
        for (dayOffset in -1L..8L) {
            val baseDate = todayStart.plusDays(dayOffset)
            val dayOfWeek = baseDate.dayOfWeek.value
            if (dayOfWeek !in schedule.daysOfWeek) continue

            if (start == end) {
                val startInstant = baseDate.toInstant().toEpochMilli()
                val endInstant = baseDate.plusDays(1).toInstant().toEpochMilli()
                if (startInstant > nowEpochMs) earliest = minNullable(earliest, startInstant)
                if (endInstant > nowEpochMs) earliest = minNullable(earliest, endInstant)
            } else if (start < end) {
                val startInstant = baseDate.plusMinutes(start.toLong()).toInstant().toEpochMilli()
                val endInstant = baseDate.plusMinutes(end.toLong()).toInstant().toEpochMilli()
                if (startInstant > nowEpochMs) earliest = minNullable(earliest, startInstant)
                if (endInstant > nowEpochMs) earliest = minNullable(earliest, endInstant)
            } else {
                val startInstant = baseDate.plusMinutes(start.toLong()).toInstant().toEpochMilli()
                val endInstant = baseDate.plusDays(1).plusMinutes(end.toLong()).toInstant().toEpochMilli()
                if (startInstant > nowEpochMs) earliest = minNullable(earliest, startInstant)
                if (endInstant > nowEpochMs) earliest = minNullable(earliest, endInstant)
            }
        }
        return earliest
    }

    private fun minNullable(current: Long?, candidate: Long): Long {
        return if (current == null || candidate < current) candidate else current
    }
}
