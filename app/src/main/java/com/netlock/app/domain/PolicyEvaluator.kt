package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.EffectiveMode
import com.netlock.app.model.EvaluationResult
import com.netlock.app.model.Hardening
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.RELEASE_DPC_WINDOW_MS
import com.netlock.app.model.Schedule
import com.netlock.app.model.SuspendMode
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

data class ActiveWindow(
    val active: Boolean,
    val endEpochMs: Long?
)

object PolicyEvaluator {

    private const val MINUTES_PER_DAY = 1440

    fun resolveZoneId(tz: String?, fallback: ZoneId): ZoneId {
        if (tz.isNullOrBlank()) return fallback
        return runCatching { ZoneId.of(tz.trim()) }.getOrDefault(fallback)
    }

    fun is24x7(schedule: Schedule): Boolean {
        if (schedule.startMin != schedule.endMin) return false
        return (1..7).all { it in schedule.daysOfWeek }
    }

    fun remainingMs(
        targetEpochMs: Long,
        durationMs: Long,
        createdElapsedMs: Long,
        createdBootCount: Int,
        clock: ClockSnapshot
    ): Long {
        val maxDuration = durationMs.coerceAtLeast(0L)
        val wallRem = (targetEpochMs - clock.epochMs).coerceIn(0L, maxDuration)
        if (clock.bootCount == createdBootCount) {
            val elapsedSinceStart = (clock.elapsedMs - createdElapsedMs).coerceAtLeast(0L)
            val monoRem = (maxDuration - elapsedSinceStart).coerceAtLeast(0L)
            return maxOf(wallRem, monoRem)
        }
        return wallRem
    }

    fun activeWindowEnd(
        schedule: Schedule,
        zdt: ZonedDateTime,
        nowEpochMs: Long
    ): ActiveWindow {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) {
            return ActiveWindow(active = false, endEpochMs = null)
        }
        if (schedule.expiresAtMs > 0L && nowEpochMs >= schedule.expiresAtMs) {
            return ActiveWindow(active = false, endEpochMs = null)
        }

        val start = schedule.startMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val minuteOfDay = zdt.hour * 60 + zdt.minute
        val today = zdt.dayOfWeek.value
        val yesterday = zdt.dayOfWeek.minus(1).value
        val todayStart = zdt.truncatedTo(ChronoUnit.DAYS)

        val window = when {
            start == end -> {
                if (today !in schedule.daysOfWeek) {
                    ActiveWindow(false, null)
                } else if (is24x7(schedule)) {
                    ActiveWindow(true, null)
                } else {
                    var foundEnd: Long? = null
                    for (offset in 1L..7L) {
                        val nextDay = ((today - 1 + offset.toInt()) % 7) + 1
                        if (nextDay !in schedule.daysOfWeek) {
                            foundEnd = todayStart.plusDays(offset).toInstant().toEpochMilli()
                            break
                        }
                    }
                    ActiveWindow(true, foundEnd)
                }
            }

            start < end -> {
                if (today in schedule.daysOfWeek && minuteOfDay in start until end) {
                    ActiveWindow(true, todayStart.plusMinutes(end.toLong()).toInstant().toEpochMilli())
                } else {
                    ActiveWindow(false, null)
                }
            }

            else -> {
                if (today in schedule.daysOfWeek && minuteOfDay >= start) {
                    ActiveWindow(true, todayStart.plusDays(1).plusMinutes(end.toLong()).toInstant().toEpochMilli())
                } else if (yesterday in schedule.daysOfWeek && minuteOfDay < end) {
                    ActiveWindow(true, todayStart.plusMinutes(end.toLong()).toInstant().toEpochMilli())
                } else {
                    ActiveWindow(false, null)
                }
            }
        }

        if (window.active && window.endEpochMs != null && schedule.expiresAtMs > 0L &&
            schedule.expiresAtMs < window.endEpochMs
        ) {
            return ActiveWindow(active = true, endEpochMs = schedule.expiresAtMs)
        }
        return window
    }

    fun isScheduleActive(schedule: Schedule, zdt: ZonedDateTime): Boolean {
        return activeWindowEnd(schedule, zdt, zdt.toInstant().toEpochMilli()).active
    }

    fun activeLockInEndMs(
        policy: NetLockPolicy,
        action: PendingAction,
        clock: ClockSnapshot
    ): Long {
        val targetId = when (action) {
            is PendingAction.DisableSchedule -> action.scheduleId
            is PendingAction.DeleteSchedule -> action.scheduleId
            is PendingAction.LoosenSchedule -> action.updatedSchedule.id
            else -> return 0L
        }
        val sched = policy.schedules.find { it.id == targetId } ?: return 0L
        if (is24x7(sched)) return 0L
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.epochMs), clock.zoneId)
        val window = activeWindowEnd(sched, zdt, clock.epochMs)
        if (!window.active) return 0L
        return window.endEpochMs ?: 0L
    }

    fun isLockInDominated(
        policy: NetLockPolicy,
        action: PendingAction,
        clock: ClockSnapshot
    ): Long? {
        val normalDelayMs = policy.effectiveDelayMinutes().toLong().coerceAtLeast(0L) * 60_000L
        val lockInEnd = activeLockInEndMs(policy, action, clock)
        return if (lockInEnd > clock.epochMs + normalDelayMs) lockInEnd else null
    }

    fun hasActiveLockIn(
        policy: NetLockPolicy,
        action: PendingAction,
        clock: ClockSnapshot
    ): Boolean {
        return activeLockInEndMs(policy, action, clock) > clock.epochMs
    }

    /**
     * Enforces strict serial FIFO ordering for normal delay-gated items while keeping
     * lock-in-dominated active schedule items independent (LOCKED_IN) so they never block FIFO.
     */
    fun syncQueueHead(
        queue: List<PendingChange>,
        policy: NetLockPolicy,
        clock: ClockSnapshot
    ): List<PendingChange> {
        if (queue.isEmpty()) return queue
        val result = ArrayList<PendingChange>(queue.size)
        var haveActiveFifo = false

        for (item in queue) {
            if (item.status == PendingStatus.LOCKED_IN && item.effectiveAtMs != null) {
                result += item
                continue
            }

            if (!haveActiveFifo) {
                if (item.status == PendingStatus.ACTIVE && item.effectiveAtMs != null) {
                    result += item
                    haveActiveFifo = true
                    continue
                }
                val lockInEnd = isLockInDominated(policy, item.action, clock)
                if (lockInEnd != null) {
                    result += item.copy(
                        status = PendingStatus.LOCKED_IN,
                        startedAtMs = clock.epochMs,
                        effectiveAtMs = lockInEnd,
                        durationMs = (lockInEnd - clock.epochMs).coerceAtLeast(0L),
                        createdAtElapsedMs = clock.elapsedMs,
                        bootCount = clock.bootCount
                    )
                    continue
                }
                val normalDelayMs = policy.effectiveDelayMinutes().toLong().coerceAtLeast(0L) * 60_000L
                val eff = maxOf(clock.epochMs + normalDelayMs, activeLockInEndMs(policy, item.action, clock))
                val dur = (eff - clock.epochMs).coerceAtLeast(0L)
                result += item.copy(
                    status = PendingStatus.ACTIVE,
                    startedAtMs = clock.epochMs,
                    effectiveAtMs = eff,
                    durationMs = dur,
                    createdAtElapsedMs = clock.elapsedMs,
                    bootCount = clock.bootCount
                )
                haveActiveFifo = true
                continue
            }

            if (item.status == PendingStatus.QUEUED &&
                item.startedAtMs == null &&
                item.effectiveAtMs == null &&
                item.durationMs == 0L
            ) {
                result += item
            } else {
                result += item.copy(
                    status = PendingStatus.QUEUED,
                    startedAtMs = null,
                    effectiveAtMs = null,
                    durationMs = 0L,
                    createdAtElapsedMs = 0L
                )
            }
        }
        return result
    }

    fun evaluate(policy: NetLockPolicy, clock: ClockSnapshot): EvaluationResult {
        var working = policy

        // 0. Auto-disable expired local schedules
        val expiredUpdated = working.schedules.map { sched ->
            if (sched.enabled && sched.expiresAtMs > 0L && clock.epochMs >= sched.expiresAtMs) {
                sched.copy(enabled = false, updatedAtMs = clock.epochMs)
            } else {
                sched
            }
        }
        if (expiredUpdated != working.schedules) {
            working = working.copy(schedules = expiredUpdated)
        }

        // 1. Strict serial FIFO maturation for ACTIVE items + independent LOCKED_IN maturation
        var queue = working.pendingChanges
        var didMature = false
        while (true) {
            queue = syncQueueHead(queue, working, clock)
            val maturedIdx = queue.indexOfFirst { item ->
                (item.status == PendingStatus.ACTIVE || item.status == PendingStatus.LOCKED_IN) &&
                    item.effectiveAtMs != null &&
                    remainingMs(
                        targetEpochMs = item.effectiveAtMs,
                        durationMs = item.durationMs,
                        createdElapsedMs = item.createdAtElapsedMs,
                        createdBootCount = item.bootCount,
                        clock = clock
                    ) == 0L
            }
            if (maturedIdx < 0) break
            working = applyMaturedAction(working, queue[maturedIdx].action, clock)
            queue = queue.toMutableList().apply { removeAt(maturedIdx) }
            didMature = true
        }
        queue = queue.map { item ->
            if ((item.status == PendingStatus.ACTIVE || item.status == PendingStatus.LOCKED_IN) &&
                item.effectiveAtMs != null &&
                item.bootCount != clock.bootCount
            ) {
                val rem = remainingMs(
                    targetEpochMs = item.effectiveAtMs,
                    durationMs = item.durationMs,
                    createdElapsedMs = item.createdAtElapsedMs,
                    createdBootCount = item.bootCount,
                    clock = clock
                )
                item.copy(
                    effectiveAtMs = clock.epochMs + rem,
                    durationMs = rem,
                    createdAtElapsedMs = clock.elapsedMs,
                    bootCount = clock.bootCount
                )
            } else {
                item
            }
        }
        if (didMature || queue != working.pendingChanges) {
            working = working.copy(pendingChanges = queue)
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

        // 3. Evaluate local schedules in device timezone & group schedules in group timezone
        val localZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.epochMs), clock.zoneId)
        val activeLocalSchedules = working.schedules.filter {
            activeWindowEnd(it, localZdt, clock.epochMs).active
        }
        val activeScheduleIds = activeLocalSchedules.map { it.id }.toSet()

        val groupSnapshot = working.groupSnapshot
        val groupZone = resolveZoneId(groupSnapshot?.timezone, clock.zoneId)
        val groupZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.epochMs), groupZone)
        val groupSchedules = groupSnapshot?.policy?.schedules?.values?.toList().orEmpty()
        val activeGroupSchedules = groupSchedules.filter {
            activeWindowEnd(it, groupZdt, clock.epochMs).active
        }
        val activeGroupScheduleIds = activeGroupSchedules.map { it.id }.toSet()

        val allActiveSchedules = activeLocalSchedules + activeGroupSchedules
        val ksBlocksInternet = killSwitchActive && working.killSwitch?.blockAllInternet != false
        val blockAllInternet = ksBlocksInternet || allActiveSchedules.any { it.blockAllInternet }
        val suspendTriggered = (killSwitchActive && working.killSwitch?.suspendNonEssential == true) ||
            activeLocalSchedules.any { it.suspendNonEssential } ||
            activeGroupSchedules.any { it.suspendNonEssential }

        val ksScope = if (killSwitchActive && working.killSwitch?.suspendNonEssential == true) {
            working.killSwitch.suspendScope
        } else {
            SuspendMode.CUSTOM
        }
        val schedScope = allActiveSchedules
            .filter { it.suspendNonEssential }
            .maxByOrNull { DelayClassifier.suspendModeRank(it.suspendScope) }
            ?.suspendScope ?: SuspendMode.CUSTOM
        val effectiveSuspendMode = listOf(working.suspendMode, ksScope, schedScope)
            .maxBy { DelayClassifier.suspendModeRank(it) }

        val suspendAllUserApps = suspendTriggered && effectiveSuspendMode == SuspendMode.ALL
        val suspendNonEssential = suspendTriggered && effectiveSuspendMode == SuspendMode.NON_ESSENTIAL
        val localCustomSuspended = if (suspendTriggered && effectiveSuspendMode == SuspendMode.CUSTOM) {
            working.suspendedPackages
        } else {
            emptySet()
        }
        val groupLockSuspended = if (suspendTriggered) {
            groupSnapshot?.policy?.suspendedPackages.orEmpty()
        } else {
            emptySet()
        }
        val desiredSuspendedPackages = allActiveSchedules
            .flatMap { it.blockedPackages }
            .toSet() + localCustomSuspended + groupLockSuspended

        // Essential apps are owned per device; allowEssentialApps is internet-only and server restrictedPackages subtracts from it.
        val effectiveEssentialPackages = working.allowedPackages
        val anyActiveBlocksEssentialInternet =
            (ksBlocksInternet && working.killSwitch?.allowEssentialApps != true) ||
                allActiveSchedules.any { it.blockAllInternet && !it.allowEssentialApps }
        val groupRestricted = groupSnapshot?.policy?.restrictedPackages.orEmpty()
        val effectiveAllowedInternetPackages = if (blockAllInternet && !anyActiveBlocksEssentialInternet) {
            working.allowedPackages - groupRestricted
        } else {
            emptySet()
        }

        val effectiveAllowLan = if (groupSnapshot != null) {
            working.allowLan && groupSnapshot.policy.allowLan
        } else {
            working.allowLan
        }
        val effectiveHardening = mergeStricterHardening(working.hardening, groupSnapshot?.policy?.hardening)
        val effectiveDns = mergeStricterDns(working.dns, groupSnapshot?.policy?.dns)
        val effectiveDelayMinutes = working.effectiveDelayMinutes()

        // 4. Expire matured Device Owner release after 15m or clear whenever a lock is active
        val maturedAt = working.releaseDeviceOwnerMaturedAtEpochMs
        if (maturedAt != null) {
            val expired = clock.epochMs < maturedAt ||
                clock.epochMs - maturedAt >= RELEASE_DPC_WINDOW_MS
            if (killSwitchActive || activeScheduleIds.isNotEmpty() || activeGroupScheduleIds.isNotEmpty() || expired) {
                working = working.copy(releaseDeviceOwnerMaturedAtEpochMs = null)
            }
        }

        // 5. Compute earliest upcoming transition timestamp
        val nextTransitionEpochMs = computeNextTransitionEpochMs(
            policy = working,
            killSwitchRemainingMs = killSwitchRemainingMs,
            clock = clock,
            nowZdt = localZdt,
            groupZdt = groupZdt
        )

        val internetBlockEndsAtEpochMs = if (!blockAllInternet) {
            null
        } else {
            val activeNetWindows = buildList<Long?> {
                if (ksBlocksInternet) {
                    add(clock.epochMs + killSwitchRemainingMs)
                }
                activeLocalSchedules
                    .filter { it.blockAllInternet }
                    .forEach { add(activeWindowEnd(it, localZdt, clock.epochMs).endEpochMs) }
                activeGroupSchedules
                    .filter { it.blockAllInternet }
                    .forEach { add(activeWindowEnd(it, groupZdt, clock.epochMs).endEpochMs) }
            }
            if (activeNetWindows.any { it == null }) null else activeNetWindows.filterNotNull().maxOrNull()
        }

        val suspendActive = suspendAllUserApps || suspendNonEssential || desiredSuspendedPackages.isNotEmpty()
        val effectiveMode = when {
            blockAllInternet && suspendActive && anyActiveBlocksEssentialInternet -> EffectiveMode.BLACKOUT
            blockAllInternet && suspendActive -> EffectiveMode.FOCUS
            blockAllInternet -> EffectiveMode.LOCK
            suspendActive -> EffectiveMode.FREEZE
            else -> EffectiveMode.UNLOCKED
        }

        val freezeEndsAtEpochMs = if (effectiveMode != EffectiveMode.FREEZE) {
            null
        } else {
            val activeFreezeWindows = buildList<Long?> {
                if (killSwitchActive && working.killSwitch?.suspendNonEssential == true) {
                    add(clock.epochMs + killSwitchRemainingMs)
                }
                activeLocalSchedules
                    .filter { it.suspendNonEssential || it.blockedPackages.isNotEmpty() }
                    .forEach { add(activeWindowEnd(it, localZdt, clock.epochMs).endEpochMs) }
                activeGroupSchedules
                    .filter { it.suspendNonEssential || it.blockedPackages.isNotEmpty() }
                    .forEach { add(activeWindowEnd(it, groupZdt, clock.epochMs).endEpochMs) }
            }
            if (activeFreezeWindows.any { it == null }) null else activeFreezeWindows.filterNotNull().maxOrNull()
        }

        return EvaluationResult(
            updatedPolicy = working,
            policyChanged = working != policy,
            killSwitchActive = killSwitchActive,
            killSwitchRemainingMs = killSwitchRemainingMs,
            activeScheduleIds = activeScheduleIds,
            activeGroupScheduleIds = activeGroupScheduleIds,
            blockAllInternet = blockAllInternet,
            effectiveAllowLan = effectiveAllowLan,
            effectiveSuspendMode = effectiveSuspendMode,
            suspendNonEssential = suspendNonEssential,
            suspendAllUserApps = suspendAllUserApps,
            effectiveMode = effectiveMode,
            desiredSuspendedPackages = desiredSuspendedPackages,
            effectiveEssentialPackages = effectiveEssentialPackages,
            effectiveAllowedInternetPackages = effectiveAllowedInternetPackages,
            effectiveHardening = effectiveHardening,
            effectiveDns = effectiveDns,
            effectiveDelayMinutes = effectiveDelayMinutes,
            internetBlockEndsAtEpochMs = internetBlockEndsAtEpochMs,
            freezeEndsAtEpochMs = freezeEndsAtEpochMs,
            nextTransitionEpochMs = nextTransitionEpochMs
        )
    }

    private fun applyMaturedAction(
        policy: NetLockPolicy,
        action: PendingAction,
        clock: ClockSnapshot
    ): NetLockPolicy {
        return when (action) {
            is PendingAction.DecreaseDelay -> {
                policy.copy(delayMinutes = action.newDelayMinutes.coerceAtLeast(0))
            }

            is PendingAction.DeleteSchedule -> {
                policy.copy(schedules = policy.schedules.filterNot { it.id == action.scheduleId })
            }

            is PendingAction.DisableSchedule -> {
                policy.copy(
                    schedules = policy.schedules.map {
                        if (it.id == action.scheduleId) {
                            it.copy(enabled = false, updatedAtMs = clock.epochMs)
                        } else {
                            it
                        }
                    }
                )
            }

            is PendingAction.LoosenSchedule -> {
                val stamped = action.updatedSchedule.copy(updatedAtMs = clock.epochMs)
                policy.copy(
                    schedules = policy.schedules.map {
                        if (it.id == stamped.id) stamped else it
                    }
                )
            }

            is PendingAction.LoosenHardening -> {
                policy.copy(hardening = action.updatedHardening)
            }

            is PendingAction.LoosenDns -> {
                policy.copy(dns = action.updatedDns)
            }

            is PendingAction.LoosenAllowedApps -> {
                policy.copy(allowedPackages = action.updatedPackages)
            }

            is PendingAction.LoosenSuspendPolicy -> {
                policy.copy(
                    suspendMode = action.mode,
                    suspendedPackages = action.packages
                )
            }

            is PendingAction.LoosenLan -> {
                policy.copy(allowLan = action.allowLan)
            }

            PendingAction.ReleaseDeviceOwner -> {
                policy.copy(releaseDeviceOwnerMaturedAtEpochMs = clock.epochMs)
            }
        }
    }

    fun computeNextTransitionEpochMs(
        policy: NetLockPolicy,
        killSwitchRemainingMs: Long,
        clock: ClockSnapshot,
        nowZdt: ZonedDateTime,
        groupZdt: ZonedDateTime = nowZdt
    ): Long? {
        val candidates = mutableListOf<Long>()

        if (policy.killSwitch != null && killSwitchRemainingMs > 0L) {
            candidates += clock.epochMs + killSwitchRemainingMs
        }

        val maturedReleaseAt = policy.releaseDeviceOwnerMaturedAtEpochMs
        if (maturedReleaseAt != null) {
            val releaseExpiresAt = maturedReleaseAt + RELEASE_DPC_WINDOW_MS
            if (releaseExpiresAt > clock.epochMs) {
                candidates += releaseExpiresAt
            }
        }

        // All ACTIVE and LOCKED_IN pending items actively count down.
        for (item in policy.pendingChanges) {
            if ((item.status == PendingStatus.ACTIVE || item.status == PendingStatus.LOCKED_IN) &&
                item.effectiveAtMs != null
            ) {
                val rem = remainingMs(
                    targetEpochMs = item.effectiveAtMs,
                    durationMs = item.durationMs,
                    createdElapsedMs = item.createdAtElapsedMs,
                    createdBootCount = item.bootCount,
                    clock = clock
                )
                if (rem > 0L) {
                    candidates += clock.epochMs + rem
                }
            }
        }

        for (schedule in policy.schedules) {
            addScheduleCandidates(schedule, nowZdt, clock.epochMs, candidates)
        }
        val groupSchedules = policy.groupSnapshot?.policy?.schedules?.values.orEmpty()
        for (schedule in groupSchedules) {
            addScheduleCandidates(schedule, groupZdt, clock.epochMs, candidates)
        }

        return candidates.minOrNull()
    }

    private fun addScheduleCandidates(
        schedule: Schedule,
        zdt: ZonedDateTime,
        nowEpochMs: Long,
        candidates: MutableList<Long>
    ) {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) return
        if (schedule.expiresAtMs > nowEpochMs) {
            candidates += schedule.expiresAtMs
        }
        val nextBoundary = findNextScheduleBoundaryEpochMs(schedule, zdt, nowEpochMs)
        if (nextBoundary != null) {
            candidates += nextBoundary
        }
    }

    private fun findNextScheduleBoundaryEpochMs(
        schedule: Schedule,
        nowZdt: ZonedDateTime,
        nowEpochMs: Long
    ): Long? {
        val start = schedule.startMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val todayStart = nowZdt.truncatedTo(ChronoUnit.DAYS)

        var earliest: Long? = null
        for (dayOffset in -1L..8L) {
            val baseDate = todayStart.plusDays(dayOffset)
            val dayOfWeek = baseDate.dayOfWeek.value
            if (dayOfWeek !in schedule.daysOfWeek) continue

            val startInstant: Long
            val endInstant: Long
            when {
                start == end -> {
                    startInstant = baseDate.toInstant().toEpochMilli()
                    endInstant = baseDate.plusDays(1).toInstant().toEpochMilli()
                }

                start < end -> {
                    startInstant = baseDate.plusMinutes(start.toLong()).toInstant().toEpochMilli()
                    endInstant = baseDate.plusMinutes(end.toLong()).toInstant().toEpochMilli()
                }

                else -> {
                    startInstant = baseDate.plusMinutes(start.toLong()).toInstant().toEpochMilli()
                    endInstant = baseDate.plusDays(1).plusMinutes(end.toLong()).toInstant().toEpochMilli()
                }
            }
            if (startInstant > nowEpochMs) earliest = minNullable(earliest, startInstant)
            if (endInstant > nowEpochMs) earliest = minNullable(earliest, endInstant)
        }
        return earliest
    }

    private fun mergeStricterHardening(local: Hardening, group: Hardening?): Hardening {
        if (group == null) return local
        return Hardening(
            lockVpn = local.lockVpn || group.lockVpn,
            lockPrivateDns = local.lockPrivateDns || group.lockPrivateDns,
            lockDateTime = local.lockDateTime || group.lockDateTime,
            blockSafeBoot = local.blockSafeBoot || group.blockSafeBoot,
            blockAddUser = local.blockAddUser || group.blockAddUser,
            blockDebugging = local.blockDebugging || group.blockDebugging,
            blockFactoryReset = local.blockFactoryReset || group.blockFactoryReset
        )
    }

    private fun mergeStricterDns(local: DnsConfig, group: DnsConfig?): DnsConfig {
        if (group == null) return local
        val localRank = dnsRank(local.mode)
        val groupRank = dnsRank(group.mode)
        return when {
            groupRank > localRank -> group
            localRank > groupRank -> local
            local.mode == DnsMode.LOCKED_HOST && group.hostname.isNotBlank() -> group
            else -> local
        }
    }

    private fun dnsRank(mode: DnsMode): Int = when (mode) {
        DnsMode.OFF -> 0
        DnsMode.SYSTEM_DEFAULT -> 1
        DnsMode.LOCKED_HOST -> 2
    }

    private fun minNullable(current: Long?, candidate: Long): Long {
        return if (current == null || candidate < current) candidate else current
    }
}
