package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DAY_MS
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.EffectiveMode
import com.netlock.app.model.GroupPolicy
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.Hardening
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.RELEASE_DPC_WINDOW_MS
import com.netlock.app.model.Schedule
import com.netlock.app.model.SuspendMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class PolicyEvaluatorTest {

    private val utc = ZoneId.of("UTC")

    private fun zdt(year: Int, month: Int, day: Int, hour: Int, minute: Int): ZonedDateTime {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, utc)
    }

    @Test
    fun `same-day schedule is inclusive at start and exclusive at end`() {
        val schedule = Schedule(
            id = "work",
            name = "Focus",
            enabled = true,
            daysOfWeek = setOf(1),
            startMin = 9 * 60,
            endMin = 17 * 60
        )

        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 8, 59)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 9, 0)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 16, 59)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 17, 0)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 15, 10, 0)))
    }

    @Test
    fun `overnight schedule spans from Monday evening to Tuesday morning`() {
        val schedule = Schedule(
            id = "bedtime",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1),
            startMin = 22 * 60 + 30,
            endMin = 7 * 60
        )

        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 6, 0)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 22, 29)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 22, 30)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 23, 45)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 15, 0, 0)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 15, 6, 59)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 15, 7, 0)))
    }

    @Test
    fun `24h schedule when start equals end covers entire selected day`() {
        val schedule = Schedule(
            id = "full-sun",
            name = "Offline Sunday",
            enabled = true,
            daysOfWeek = setOf(7),
            startMin = 0,
            endMin = 0
        )

        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 13, 0, 0)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 13, 23, 59)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 0, 0)))
    }

    @Test
    fun `kill switch resists wall-clock forward tampering via monotonic elapsed time`() {
        val startEpoch = zdt(2026, 12, 14, 12, 0).toInstant().toEpochMilli()
        val durationMs = 60 * 60_000L
        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = startEpoch,
                endsAtEpochMs = startEpoch + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = 1_000_000L,
                bootCount = 5
            )
        )

        val tamperedClock = ClockSnapshot(
            epochMs = startEpoch + 2 * 60 * 60_000L,
            elapsedMs = 1_000_000L + 5 * 60_000L,
            bootCount = 5,
            zoneId = utc
        )

        val result = PolicyEvaluator.evaluate(policy, tamperedClock)
        assertTrue(result.killSwitchActive)
        assertTrue(result.blockAllInternet)
        assertEquals(55 * 60_000L, result.killSwitchRemainingMs)
    }

    @Test
    fun `reboot re-anchors monotonic baseline when bootCount increments`() {
        val startEpoch = zdt(2026, 12, 14, 12, 0).toInstant().toEpochMilli()
        val durationMs = 60 * 60_000L
        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = startEpoch,
                endsAtEpochMs = startEpoch + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = 900_000L,
                bootCount = 5
            )
        )

        val postRebootClock = ClockSnapshot(
            epochMs = startEpoch + 20 * 60_000L,
            elapsedMs = 15_000L,
            bootCount = 6,
            zoneId = utc
        )

        val result = PolicyEvaluator.evaluate(policy, postRebootClock)
        assertTrue(result.killSwitchActive)
        assertEquals(40 * 60_000L, result.killSwitchRemainingMs)
        assertTrue(result.policyChanged)
        val reanchored = result.updatedPolicy.killSwitch!!
        assertEquals(6, reanchored.bootCount)
        assertEquals(15_000L, reanchored.startedAtElapsedMs)
        assertEquals(40 * 60_000L, reanchored.durationMs)
    }

    @Test
    fun `pending queue matures strictly FIFO and starts next item fresh with updated delay`() {
        val t0 = zdt(2026, 12, 14, 10, 0).toInstant().toEpochMilli()
        val schedule = Schedule(
            id = "s1",
            name = "Morning",
            enabled = true,
            daysOfWeek = setOf(2), // Tuesday (inactive on Monday 11:05 so pure FIFO runs)
            startMin = 8 * 60,
            endMin = 12 * 60
        )
        val policy = NetLockPolicy(
            delayMinutes = 60,
            schedules = listOf(schedule),
            pendingChanges = listOf(
                PendingChange(
                    id = "c1",
                    summary = "Decrease delay",
                    createdAtMs = t0,
                    status = PendingStatus.ACTIVE,
                    startedAtMs = t0,
                    effectiveAtMs = t0 + 3_600_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = 10_000L,
                    bootCount = 1,
                    action = PendingAction.DecreaseDelay(15),
                    dedupKey = "delay"
                ),
                PendingChange(
                    id = "c2",
                    summary = "Delete s1",
                    createdAtMs = t0 + 1_000L,
                    status = PendingStatus.QUEUED,
                    action = PendingAction.DeleteSchedule("s1"),
                    dedupKey = "schedule:s1"
                ),
                PendingChange(
                    id = "c3",
                    summary = "Release DPC",
                    createdAtMs = t0 + 2_000L,
                    status = PendingStatus.QUEUED,
                    action = PendingAction.ReleaseDeviceOwner,
                    dedupKey = "release_device_owner"
                )
            )
        )

        // At t0 + 65m: ONLY c1 matures (delay drops 60 -> 15).
        // c2 starts fresh at t0 + 65m with the updated 15m delay, c3 stays QUEUED.
        val t1 = t0 + 65 * 60_000L
        val clock1 = ClockSnapshot(t1, 10_000L + 65 * 60_000L, 1, utc)
        val eval1 = PolicyEvaluator.evaluate(policy, clock1)
        assertEquals(15, eval1.updatedPolicy.delayMinutes)
        assertEquals(1, eval1.updatedPolicy.schedules.size)
        assertEquals(2, eval1.updatedPolicy.pendingChanges.size)
        val c2Active = eval1.updatedPolicy.pendingChanges[0]
        val c3Queued = eval1.updatedPolicy.pendingChanges[1]
        assertEquals(PendingStatus.ACTIVE, c2Active.status)
        assertEquals(t1 + 15 * 60_000L, c2Active.effectiveAtMs)
        assertEquals(PendingStatus.QUEUED, c3Queued.status)
        assertNull(c3Queued.effectiveAtMs)

        // At t1 + 20m: c2 matures, c3 starts fresh with the updated 15m delay.
        val t2 = t1 + 20 * 60_000L
        val clock2 = ClockSnapshot(t2, 10_000L + (t2 - t0), 1, utc)
        val eval2 = PolicyEvaluator.evaluate(eval1.updatedPolicy, clock2)
        assertTrue(eval2.updatedPolicy.schedules.isEmpty())
        assertEquals(1, eval2.updatedPolicy.pendingChanges.size)
        val c3Active = eval2.updatedPolicy.pendingChanges[0]
        assertEquals(PendingStatus.ACTIVE, c3Active.status)
        assertEquals(t2 + 15 * 60_000L, c3Active.effectiveAtMs)
        assertNull(eval2.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)

        // At t2 + 15m: c3 matures and schedules exact 15m expiry transition.
        val t3 = t2 + 15 * 60_000L
        val clock3 = ClockSnapshot(t3, 10_000L + (t3 - t0), 1, utc)
        val eval3 = PolicyEvaluator.evaluate(eval2.updatedPolicy, clock3)
        assertTrue(eval3.updatedPolicy.pendingChanges.isEmpty())
        assertNotNull(eval3.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertEquals(t3 + RELEASE_DPC_WINDOW_MS, eval3.nextTransitionEpochMs)
    }

    @Test
    fun `nextTransitionEpochMs picks earliest upcoming boundary`() {
        val nowZdt = zdt(2026, 12, 14, 21, 0)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val scheduleStartEpoch = zdt(2026, 12, 14, 22, 0).toInstant().toEpochMilli()
        val ksEndEpoch = nowEpoch + 10 * 60_000L

        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = nowEpoch,
                endsAtEpochMs = ksEndEpoch,
                durationMs = 10 * 60_000L,
                startedAtElapsedMs = 50_000L,
                bootCount = 2
            ),
            schedules = listOf(
                Schedule(
                    id = "night",
                    name = "Night",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 22 * 60,
                    endMin = 23 * 60
                )
            )
        )

        val clock = ClockSnapshot(nowEpoch, 50_000L, 2, utc)
        val result = PolicyEvaluator.evaluate(policy, clock)
        assertEquals(ksEndEpoch, result.nextTransitionEpochMs)
        assertTrue(scheduleStartEpoch > ksEndEpoch)
    }

    @Test
    fun `strict kill switch overrides allowedPackages while allowEssentialApps passes them through`() {
        val nowZdt = zdt(2026, 12, 14, 22, 30)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 100_000L, 1, utc)
        val essential = setOf("com.maps", "com.transit")

        val schedOnlyPolicy = NetLockPolicy(
            allowedPackages = essential,
            schedules = listOf(
                Schedule(
                    id = "night",
                    name = "Night",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 22 * 60,
                    endMin = 23 * 60,
                    blockAllInternet = true
                )
            )
        )
        val schedEval = PolicyEvaluator.evaluate(schedOnlyPolicy, clock)
        assertEquals(essential, schedEval.effectiveAllowedInternetPackages)

        val strictKsPolicy = schedOnlyPolicy.copy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = nowEpoch,
                endsAtEpochMs = nowEpoch + 600_000L,
                durationMs = 600_000L,
                startedAtElapsedMs = 100_000L,
                bootCount = 1,
                allowEssentialApps = false
            )
        )
        val strictEval = PolicyEvaluator.evaluate(strictKsPolicy, clock)
        assertEquals(emptySet<String>(), strictEval.effectiveAllowedInternetPackages)
        // Active schedule 22:00..23:00 outlasts 10m KS at 22:30, so block ends at 23:00 (+30m).
        assertEquals(nowEpoch + 30 * 60_000L, strictEval.internetBlockEndsAtEpochMs)

        val essentialKsPolicy = strictKsPolicy.copy(
            killSwitch = strictKsPolicy.killSwitch!!.copy(allowEssentialApps = true)
        )
        val essentialKsEval = PolicyEvaluator.evaluate(essentialKsPolicy, clock)
        assertEquals(essential, essentialKsEval.effectiveAllowedInternetPackages)
    }

    @Test
    fun `cold boot with RTC reset clamps remaining time to previous durationMs`() {
        val startEpoch = zdt(2026, 12, 14, 12, 0).toInstant().toEpochMilli()
        val durationMs = 60 * 60_000L
        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = startEpoch,
                endsAtEpochMs = startEpoch + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = 900_000L,
                bootCount = 5
            )
        )

        val oneYearMs = 365L * 24L * 60L * 60_000L
        val rtcResetClock = ClockSnapshot(
            epochMs = startEpoch - oneYearMs,
            elapsedMs = 10_000L,
            bootCount = 6,
            zoneId = utc
        )
        val afterReboot = PolicyEvaluator.evaluate(policy, rtcResetClock)
        assertTrue(afterReboot.killSwitchActive)
        assertEquals(durationMs, afterReboot.killSwitchRemainingMs)
        assertEquals(durationMs, afterReboot.updatedPolicy.killSwitch!!.durationMs)
        assertEquals(6, afterReboot.updatedPolicy.killSwitch!!.bootCount)

        val sameBootBackClock = ClockSnapshot(
            epochMs = startEpoch - oneYearMs,
            elapsedMs = 900_000L + 5 * 60_000L,
            bootCount = 5,
            zoneId = utc
        )
        val sameBootRem = PolicyEvaluator.remainingMs(
            targetEpochMs = startEpoch + durationMs,
            durationMs = durationMs,
            createdElapsedMs = 900_000L,
            createdBootCount = 5,
            clock = sameBootBackClock
        )
        assertEquals(durationMs, sameBootRem)
    }

    @Test
    fun `matured device owner release expires automatically after 15 minutes`() {
        val t0 = zdt(2026, 12, 14, 12, 0).toInstant().toEpochMilli()
        val policy = NetLockPolicy(releaseDeviceOwnerMaturedAtEpochMs = t0)

        val clock14 = ClockSnapshot(t0 + 14 * 60_000L, 100_000L, 1, utc)
        val eval14 = PolicyEvaluator.evaluate(policy, clock14)
        assertEquals(t0, eval14.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertEquals(t0 + RELEASE_DPC_WINDOW_MS, eval14.nextTransitionEpochMs)
        assertFalse(eval14.policyChanged)

        val clock15 = ClockSnapshot(t0 + RELEASE_DPC_WINDOW_MS, 160_000L, 1, utc)
        val eval15 = PolicyEvaluator.evaluate(policy, clock15)
        assertNull(eval15.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertTrue(eval15.policyChanged)
    }

    @Test
    fun `active kill switch or active schedule clears matured device owner release`() {
        val nowZdt = zdt(2026, 12, 14, 22, 30)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 100_000L, 1, utc)

        val withKs = NetLockPolicy(
            releaseDeviceOwnerMaturedAtEpochMs = nowEpoch - 60_000L,
            killSwitch = KillSwitchState(
                startedAtEpochMs = nowEpoch,
                endsAtEpochMs = nowEpoch + 600_000L,
                durationMs = 600_000L,
                startedAtElapsedMs = 100_000L,
                bootCount = 1
            )
        )
        val ksEval = PolicyEvaluator.evaluate(withKs, clock)
        assertNull(ksEval.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertTrue(ksEval.policyChanged)

        val withSched = NetLockPolicy(
            releaseDeviceOwnerMaturedAtEpochMs = nowEpoch - 60_000L,
            schedules = listOf(
                Schedule(
                    id = "bed",
                    name = "Bedtime",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 22 * 60,
                    endMin = 23 * 60
                )
            )
        )
        val schedEval = PolicyEvaluator.evaluate(withSched, clock)
        assertNull(schedEval.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertTrue(schedEval.policyChanged)
    }

    @Test
    fun `local schedule auto-disables on expiry and wakes at expiresAtMs`() {
        val nowZdt = zdt(2026, 12, 14, 10, 0)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val expAt = nowEpoch + 10 * 60_000L
        val policy = NetLockPolicy(
            schedules = listOf(
                Schedule(
                    id = "temp",
                    name = "Sprint",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 9 * 60,
                    endMin = 17 * 60,
                    expiresAtMs = expAt
                )
            )
        )

        val beforeEval = PolicyEvaluator.evaluate(policy, ClockSnapshot(nowEpoch, 1_000L, 1, utc))
        assertTrue("temp" in beforeEval.activeScheduleIds)
        assertEquals(expAt, beforeEval.nextTransitionEpochMs)

        val atExpiry = PolicyEvaluator.evaluate(policy, ClockSnapshot(expAt, 601_000L, 1, utc))
        assertTrue(atExpiry.policyChanged)
        assertFalse(atExpiry.updatedPolicy.schedules[0].enabled)
        assertTrue(atExpiry.activeScheduleIds.isEmpty())
    }

    @Test
    fun `activeWindowEnd handles same-day, overnight, multi-day 24h, and 24x7 schedules`() {
        // Mon 2026-12-14 10:00 UTC
        val mon10 = zdt(2026, 12, 14, 10, 0)
        val sameDay = Schedule("s", "S", true, setOf(1), 9 * 60, 17 * 60)
        assertEquals(
            ActiveWindow(true, zdt(2026, 12, 14, 17, 0).toInstant().toEpochMilli()),
            PolicyEvaluator.activeWindowEnd(sameDay, mon10, mon10.toInstant().toEpochMilli())
        )

        val overnight = Schedule("o", "O", true, setOf(1), 22 * 60, 6 * 60)
        val mon23 = zdt(2026, 12, 14, 23, 0)
        assertEquals(
            ActiveWindow(true, zdt(2026, 12, 15, 6, 0).toInstant().toEpochMilli()),
            PolicyEvaluator.activeWindowEnd(overnight, mon23, mon23.toInstant().toEpochMilli())
        )

        // Multi-day 24h Mon+Tue ends Wed 00:00
        val monTue24 = Schedule("m", "M", true, setOf(1, 2), 0, 0)
        assertEquals(
            ActiveWindow(true, zdt(2026, 12, 16, 0, 0).toInstant().toEpochMilli()),
            PolicyEvaluator.activeWindowEnd(monTue24, mon10, mon10.toInstant().toEpochMilli())
        )

        // Continuous 24/7 returns unbounded (null endEpochMs)
        val allWeek = Schedule("a", "A", true, setOf(1, 2, 3, 4, 5, 6, 7), 0, 0)
        assertTrue(PolicyEvaluator.is24x7(allWeek))
        assertEquals(
            ActiveWindow(true, null),
            PolicyEvaluator.activeWindowEnd(allWeek, mon10, mon10.toInstant().toEpochMilli())
        )
    }

    @Test
    fun `schedule allowEssentialApps false blocks essentials and suspendNonEssential preserves them`() {
        val nowZdt = zdt(2026, 12, 14, 10, 0)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 1_000L, 1, utc)
        val essentials = setOf("com.maps", "com.bank")

        val strictInternet = NetLockPolicy(
            allowedPackages = essentials,
            schedules = listOf(
                Schedule(
                    id = "deep",
                    name = "Deep",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 9 * 60,
                    endMin = 17 * 60,
                    blockAllInternet = true,
                    allowEssentialApps = false
                )
            )
        )
        val strictEval = PolicyEvaluator.evaluate(strictInternet, clock)
        assertEquals(emptySet<String>(), strictEval.effectiveAllowedInternetPackages)
        // allowEssentialApps is internet-only: Essential apps remain exempt from NON_ESSENTIAL suspension.
        assertEquals(essentials, strictEval.effectiveEssentialPackages)

        val suspendOnly = NetLockPolicy(
            allowedPackages = essentials,
            schedules = listOf(
                Schedule(
                    id = "focus",
                    name = "Focus",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMin = 9 * 60,
                    endMin = 17 * 60,
                    blockAllInternet = false,
                    allowEssentialApps = true,
                    suspendNonEssential = true
                )
            )
        )
        val suspendEval = PolicyEvaluator.evaluate(suspendOnly, clock)
        assertFalse(suspendEval.blockAllInternet)
        assertTrue(suspendEval.suspendNonEssential)
        assertEquals(essentials, suspendEval.effectiveEssentialPackages)
        assertEquals(emptySet<String>(), suspendEval.effectiveAllowedInternetPackages)
    }

    @Test
    fun `group snapshot evaluates schedules in group timezone and merges effective fields`() {
        // 2026-12-15 06:30 UTC == 2026-12-14 22:30 America/Vancouver (PST, UTC-8)
        val utcNow = zdt(2026, 12, 15, 6, 30).toInstant().toEpochMilli()
        val clock = ClockSnapshot(utcNow, 10_000L, 1, utc)

        val groupBed = Schedule(
            id = "bed",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1), // Monday in Vancouver!
            startMin = 22 * 60,
            endMin = 6 * 60,
            blockAllInternet = true,
            suspendNonEssential = true,
            expiresAtMs = utcNow + 10 * DAY_MS
        )

        val policy = NetLockPolicy(
            delayMinutes = 30,
            allowLan = false,
            hardening = Hardening(lockVpn = false, blockDebugging = false),
            dns = DnsConfig(DnsMode.OFF),
            allowedPackages = setOf("com.local.app", "com.blocked.by.group"),
            groupSnapshot = GroupSnapshot(
                groupId = "phones",
                groupName = "Phones",
                timezone = "America/Vancouver",
                groupRevision = 4,
                pulledAtEpochMs = utcNow - 60_000L,
                policy = GroupPolicy(
                    delayMinutes = 90,
                    schedules = mapOf("bed" to groupBed),
                    hardening = Hardening(lockVpn = false, blockDebugging = true),
                    dns = DnsConfig(DnsMode.LOCKED_HOST, "dns.quad9.net"),
                    restrictedPackages = setOf("com.blocked.by.group"),
                    allowLan = true
                )
            )
        )

        val eval = PolicyEvaluator.evaluate(policy, clock)
        assertEquals(setOf("bed"), eval.activeGroupScheduleIds)
        assertTrue(eval.blockAllInternet)
        assertTrue(eval.suspendNonEssential)
        assertEquals(90, eval.effectiveDelayMinutes)
        assertTrue(eval.effectiveHardening.blockDebugging)
        assertEquals(DnsConfig(DnsMode.LOCKED_HOST, "dns.quad9.net"), eval.effectiveDns)
        assertFalse(eval.effectiveAllowLan)
        assertEquals(setOf("com.local.app"), eval.effectiveAllowedInternetPackages)
        assertEquals(setOf("com.local.app", "com.blocked.by.group"), eval.effectiveEssentialPackages)
    }

    @Test
    fun `suspendMode ALL, NON_ESSENTIAL, CUSTOM, and LoosenSuspendPolicy maturation evaluate correctly`() {
        val nowEpoch = zdt(2026, 12, 14, 10, 0).toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 10_000L, 1, utc)
        val ks = KillSwitchState(
            startedAtEpochMs = nowEpoch,
            endsAtEpochMs = nowEpoch + 60 * 60_000L,
            durationMs = 60 * 60_000L,
            startedAtElapsedMs = 10_000L,
            bootCount = 1,
            allowEssentialApps = true,
            suspendNonEssential = true
        )

        val allEval = PolicyEvaluator.evaluate(NetLockPolicy(killSwitch = ks, suspendMode = SuspendMode.ALL), clock)
        assertTrue(allEval.suspendAllUserApps)
        assertFalse(allEval.suspendNonEssential)

        val nonEssEval = PolicyEvaluator.evaluate(NetLockPolicy(killSwitch = ks, suspendMode = SuspendMode.NON_ESSENTIAL), clock)
        assertFalse(nonEssEval.suspendAllUserApps)
        assertTrue(nonEssEval.suspendNonEssential)

        val customEval = PolicyEvaluator.evaluate(
            NetLockPolicy(
                killSwitch = ks,
                suspendMode = SuspendMode.CUSTOM,
                suspendedPackages = setOf("com.x", "com.y")
            ),
            clock
        )
        assertFalse(customEval.suspendAllUserApps)
        assertFalse(customEval.suspendNonEssential)
        assertEquals(setOf("com.x", "com.y"), customEval.desiredSuspendedPackages)

        // Maturing LoosenSuspendPolicy updates suspendMode and suspendedPackages
        val pending = NetLockPolicy(
            suspendMode = SuspendMode.ALL,
            pendingChanges = listOf(
                PendingChange(
                    id = "p-susp",
                    summary = "Suspend",
                    createdAtMs = nowEpoch - 120_000L,
                    status = PendingStatus.ACTIVE,
                    startedAtMs = nowEpoch - 120_000L,
                    effectiveAtMs = nowEpoch - 1_000L,
                    durationMs = 60_000L,
                    createdAtElapsedMs = 1_000L,
                    bootCount = 1,
                    action = PendingAction.LoosenSuspendPolicy(SuspendMode.CUSTOM, setOf("com.z")),
                    dedupKey = "suspend_policy"
                )
            )
        )
        val matured = PolicyEvaluator.evaluate(pending, ClockSnapshot(nowEpoch, 70_000L, 1, utc))
        assertEquals(SuspendMode.CUSTOM, matured.updatedPolicy.suspendMode)
        assertEquals(setOf("com.z"), matured.updatedPolicy.suspendedPackages)
        assertTrue(matured.updatedPolicy.pendingChanges.isEmpty())
    }

    @Test
    fun `LOCKED_IN schedule runs independently, re-anchors on reboot, and contributes to nextTransitionEpochMs`() {
        val midnight = zdt(2026, 12, 15, 0, 0).toInstant().toEpochMilli()
        val sixAm = zdt(2026, 12, 15, 6, 0).toInstant().toEpochMilli()
        val clock0 = ClockSnapshot(midnight, 10_000L, 1, utc)
        val bed = Schedule(
            id = "bed",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
            startMin = 22 * 60,
            endMin = 6 * 60
        )
        val policy = NetLockPolicy(
            delayMinutes = 60,
            schedules = listOf(bed),
            pendingChanges = listOf(
                PendingChange(
                    id = "lock-1",
                    summary = "Disable Bedtime",
                    createdAtMs = midnight,
                    status = PendingStatus.LOCKED_IN,
                    startedAtMs = midnight,
                    effectiveAtMs = sixAm,
                    durationMs = sixAm - midnight,
                    createdAtElapsedMs = 10_000L,
                    bootCount = 1,
                    action = PendingAction.DisableSchedule("bed"),
                    dedupKey = "schedule:bed"
                ),
                PendingChange(
                    id = "lan-1",
                    summary = "LAN → On",
                    createdAtMs = midnight + 1_000L,
                    status = PendingStatus.QUEUED,
                    action = PendingAction.LoosenLan(true),
                    dedupKey = "lan"
                )
            )
        )

        // syncQueueHead promotes lan-1 to ACTIVE while keeping lock-1 LOCKED_IN
        val eval0 = PolicyEvaluator.evaluate(policy, clock0)
        assertEquals(PendingStatus.LOCKED_IN, eval0.updatedPolicy.pendingChanges[0].status)
        assertEquals(PendingStatus.ACTIVE, eval0.updatedPolicy.pendingChanges[1].status)
        assertEquals(midnight + 60 * 60_000L, eval0.nextTransitionEpochMs)

        // Reboot at 01:00: lan-1 matures and lock-1 re-anchors to bootCount = 2
        val oneAm = midnight + 60 * 60_000L
        val eval1 = PolicyEvaluator.evaluate(eval0.updatedPolicy, ClockSnapshot(oneAm, 5_000L, 2, utc))
        assertTrue(eval1.updatedPolicy.allowLan)
        assertTrue(eval1.updatedPolicy.schedules[0].enabled)
        assertEquals(1, eval1.updatedPolicy.pendingChanges.size)
        val lockAfterReboot = eval1.updatedPolicy.pendingChanges[0]
        assertEquals(PendingStatus.LOCKED_IN, lockAfterReboot.status)
        assertEquals(2, lockAfterReboot.bootCount)
        assertEquals(5 * 60 * 60_000L, lockAfterReboot.durationMs)
        assertEquals(sixAm, eval1.nextTransitionEpochMs)

        // At 06:00: lock-1 matures and disables Bedtime
        val eval2 = PolicyEvaluator.evaluate(eval1.updatedPolicy, ClockSnapshot(sixAm, 5_000L + 5 * 60 * 60_000L, 2, utc))
        assertFalse(eval2.updatedPolicy.schedules[0].enabled)
        assertTrue(eval2.updatedPolicy.pendingChanges.isEmpty())
    }

    @Test
    fun `group suspendedPackages apply only during active suspend locks and group schedule honors device SuspendMode`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli() // Tuesday 12:00 UTC
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)

        // Unlocked: group suspendedPackages must NOT freeze apps 24/7.
        val unlockedPolicy = NetLockPolicy(
            suspendMode = SuspendMode.CUSTOM,
            suspendedPackages = setOf("com.local"),
            groupSnapshot = GroupSnapshot(
                groupId = "default",
                groupName = "Default",
                policy = GroupPolicy(
                    suspendedPackages = setOf("com.video", "com.social")
                )
            )
        )
        val unlockedEval = PolicyEvaluator.evaluate(unlockedPolicy, clock)
        assertFalse(unlockedEval.blockAllInternet)
        assertFalse(unlockedEval.suspendNonEssential)
        assertFalse(unlockedEval.suspendAllUserApps)
        assertEquals(emptySet<String>(), unlockedEval.desiredSuspendedPackages)

        // Active group schedule with suspendNonEssential=true honors CUSTOM, NON_ESSENTIAL, and ALL.
        val groupSched = Schedule(
            id = "focus",
            name = "Focus",
            enabled = true,
            daysOfWeek = setOf(2), // Tuesday
            startMin = 10 * 60,
            endMin = 14 * 60,
            blockAllInternet = true,
            allowEssentialApps = false,
            suspendNonEssential = true
        )
        val activeGroupSnapshot = GroupSnapshot(
            groupId = "default",
            groupName = "Default",
            timezone = "UTC",
            policy = GroupPolicy(
                schedules = mapOf("focus" to groupSched),
                suspendedPackages = setOf("com.video"),
                restrictedPackages = setOf("com.maps")
            )
        )

        val customActive = PolicyEvaluator.evaluate(
            unlockedPolicy.copy(
                allowedPackages = setOf("com.maps", "com.notes"),
                suspendMode = SuspendMode.CUSTOM,
                suspendedPackages = setOf("com.local"),
                groupSnapshot = activeGroupSnapshot
            ),
            clock
        )
        assertFalse(customActive.suspendNonEssential)
        assertFalse(customActive.suspendAllUserApps)
        assertEquals(setOf("com.local", "com.video"), customActive.desiredSuspendedPackages)
        // allowEssentialApps=false denies internet without stripping Essential suspension exemption.
        assertEquals(emptySet<String>(), customActive.effectiveAllowedInternetPackages)
        assertEquals(setOf("com.maps", "com.notes"), customActive.effectiveEssentialPackages)

        val nonEssActive = PolicyEvaluator.evaluate(
            unlockedPolicy.copy(suspendMode = SuspendMode.NON_ESSENTIAL, groupSnapshot = activeGroupSnapshot),
            clock
        )
        assertTrue(nonEssActive.suspendNonEssential)
        assertFalse(nonEssActive.suspendAllUserApps)
        assertEquals(setOf("com.video"), nonEssActive.desiredSuspendedPackages)

        val allActive = PolicyEvaluator.evaluate(
            unlockedPolicy.copy(suspendMode = SuspendMode.ALL, groupSnapshot = activeGroupSnapshot),
            clock
        )
        assertFalse(allActive.suspendNonEssential)
        assertTrue(allActive.suspendAllUserApps)
    }

    @Test
    fun `freeze kill switch suspends apps without blocking internet`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli()
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)
        val policy = NetLockPolicy(
            suspendMode = SuspendMode.CUSTOM,
            suspendedPackages = setOf("com.local"),
            groupSnapshot = GroupSnapshot(
                groupId = "default",
                groupName = "Default",
                policy = GroupPolicy(suspendedPackages = setOf("com.video"))
            ),
            killSwitch = KillSwitchState(
                startedAtEpochMs = t0,
                endsAtEpochMs = t0 + 30 * 60_000L,
                durationMs = 30 * 60_000L,
                startedAtElapsedMs = 10_000L,
                bootCount = 1,
                reason = "Freeze",
                blockAllInternet = false,
                allowEssentialApps = true,
                suspendNonEssential = true
            )
        )

        val eval = PolicyEvaluator.evaluate(policy, clock)
        assertTrue(eval.killSwitchActive)
        assertFalse(eval.blockAllInternet)
        assertNull(eval.internetBlockEndsAtEpochMs)
        assertEquals(setOf("com.local", "com.video"), eval.desiredSuspendedPackages)
        assertEquals(emptySet<String>(), eval.effectiveAllowedInternetPackages)
    }

    @Test
    fun `time-bound suspendScope upgrades effective suspend ceiling without mutating local suspendMode or loosening stricter local mode`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli() // Tuesday 12:00 UTC
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)
        val localPolicy = NetLockPolicy(
            suspendMode = SuspendMode.CUSTOM,
            suspendedPackages = setOf("com.local")
        )

        // Active kill switch with NON_ESSENTIAL upgrades local CUSTOM without mutating policy.
        val ksNE = KillSwitchState(
            startedAtEpochMs = t0,
            endsAtEpochMs = t0 + 30 * 60_000L,
            durationMs = 30 * 60_000L,
            startedAtElapsedMs = 10_000L,
            bootCount = 1,
            reason = "Focus NE",
            blockAllInternet = true,
            allowEssentialApps = true,
            suspendNonEssential = true,
            suspendScope = SuspendMode.NON_ESSENTIAL
        )
        val evalNE = PolicyEvaluator.evaluate(localPolicy.copy(killSwitch = ksNE), clock)
        assertTrue(evalNE.suspendNonEssential)
        assertFalse(evalNE.suspendAllUserApps)
        assertEquals(SuspendMode.CUSTOM, evalNE.updatedPolicy.suspendMode)
        assertEquals(setOf("com.local"), evalNE.updatedPolicy.suspendedPackages)

        // Active kill switch with ALL upgrades local CUSTOM to ALL without mutating policy.
        val evalAll = PolicyEvaluator.evaluate(
            localPolicy.copy(killSwitch = ksNE.copy(suspendScope = SuspendMode.ALL)),
            clock
        )
        assertTrue(evalAll.suspendAllUserApps)
        assertFalse(evalAll.suspendNonEssential)
        assertEquals(SuspendMode.CUSTOM, evalAll.updatedPolicy.suspendMode)

        // After kill switch expires, local CUSTOM policy stays completely intact.
        val expiredClock = ClockSnapshot(t0 + 31 * 60_000L, 10_000L + 31 * 60_000L, 1, utc)
        val evalAfter = PolicyEvaluator.evaluate(
            localPolicy.copy(killSwitch = ksNE.copy(suspendScope = SuspendMode.ALL)),
            expiredClock
        )
        assertFalse(evalAfter.killSwitchActive)
        assertFalse(evalAfter.suspendAllUserApps)
        assertFalse(evalAfter.suspendNonEssential)
        assertEquals(SuspendMode.CUSTOM, evalAfter.updatedPolicy.suspendMode)
        assertEquals(setOf("com.local"), evalAfter.updatedPolicy.suspendedPackages)

        // Local ALL ignores looser incoming kill switch (CUSTOM) and group schedule (NON_ESSENTIAL).
        val groupSchedNE = Schedule(
            id = "g-ne",
            name = "Group NE",
            enabled = true,
            daysOfWeek = setOf(2),
            startMin = 10 * 60,
            endMin = 14 * 60,
            blockAllInternet = false,
            suspendNonEssential = true,
            suspendScope = SuspendMode.NON_ESSENTIAL
        )
        val localAllEval = PolicyEvaluator.evaluate(
            NetLockPolicy(
                suspendMode = SuspendMode.ALL,
                killSwitch = ksNE.copy(suspendScope = SuspendMode.CUSTOM),
                groupSnapshot = GroupSnapshot(
                    groupId = "default",
                    groupName = "Default",
                    timezone = "UTC",
                    policy = GroupPolicy(schedules = mapOf("g-ne" to groupSchedNE))
                )
            ),
            clock
        )
        assertTrue(localAllEval.suspendAllUserApps)
        assertFalse(localAllEval.suspendNonEssential)

        // Group schedule with ALL overrides local CUSTOM only during active window.
        val groupSchedAll = groupSchedNE.copy(suspendScope = SuspendMode.ALL)
        val groupAllSnapshot = GroupSnapshot(
            groupId = "default",
            groupName = "Default",
            timezone = "UTC",
            policy = GroupPolicy(schedules = mapOf("g-ne" to groupSchedAll))
        )
        val schedActiveEval = PolicyEvaluator.evaluate(
            localPolicy.copy(groupSnapshot = groupAllSnapshot),
            clock
        )
        assertTrue(schedActiveEval.suspendAllUserApps)
        assertEquals(SuspendMode.CUSTOM, schedActiveEval.updatedPolicy.suspendMode)

        val outsideClock = ClockSnapshot(zdt(2026, 12, 15, 15, 0).toInstant().toEpochMilli(), 20_000L, 1, utc)
        val schedInactiveEval = PolicyEvaluator.evaluate(
            localPolicy.copy(groupSnapshot = groupAllSnapshot),
            outsideClock
        )
        assertFalse(schedInactiveEval.suspendAllUserApps)
        assertFalse(schedInactiveEval.suspendNonEssential)
    }

    @Test
    fun `allowLan uses strictest-wins merge when synced and local when unsynced`() {
        val nowEpoch = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 10_000L, 1, utc)

        assertTrue(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = true, groupSnapshot = null), clock).effectiveAllowLan)
        assertFalse(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = false, groupSnapshot = null), clock).effectiveAllowLan)

        val grpOn = GroupSnapshot("default", "Default", policy = GroupPolicy(allowLan = true))
        val grpOff = GroupSnapshot("default", "Default", policy = GroupPolicy(allowLan = false))

        assertTrue(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = true, groupSnapshot = grpOn), clock).effectiveAllowLan)
        assertFalse(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = false, groupSnapshot = grpOn), clock).effectiveAllowLan)
        assertFalse(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = true, groupSnapshot = grpOff), clock).effectiveAllowLan)
        assertFalse(PolicyEvaluator.evaluate(NetLockPolicy(allowLan = false, groupSnapshot = grpOff), clock).effectiveAllowLan)
    }

    @Test
    fun `internetBlockEndsAtEpochMs returns max active internet window, ignores pending queue, and returns null for 24x7`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli() // Tuesday 12:00 UTC
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)

        // Pending change matures in 5m, active schedule runs 12:00..14:00 (+120m).
        val sched2h = Schedule(
            id = "s2h",
            name = "Work",
            enabled = true,
            daysOfWeek = setOf(2),
            startMin = 12 * 60,
            endMin = 14 * 60,
            blockAllInternet = true
        )
        val pending5m = PendingChange(
            id = "p1",
            summary = "Delay → 15m",
            createdAtMs = t0,
            status = PendingStatus.ACTIVE,
            startedAtMs = t0,
            effectiveAtMs = t0 + 5 * 60_000L,
            durationMs = 5 * 60_000L,
            createdAtElapsedMs = 10_000L,
            bootCount = 1,
            action = PendingAction.DecreaseDelay(15)
        )
        val schedEval = PolicyEvaluator.evaluate(
            NetLockPolicy(schedules = listOf(sched2h), pendingChanges = listOf(pending5m)),
            clock
        )
        assertEquals(t0 + 120 * 60_000L, schedEval.internetBlockEndsAtEpochMs)

        // 24x7 internet-blocking schedule overrides finite kill switch -> null.
        val sched24x7 = Schedule(
            id = "s247",
            name = "Always",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
            startMin = 0,
            endMin = 0,
            blockAllInternet = true
        )
        val ks30m = KillSwitchState(
            startedAtEpochMs = t0,
            endsAtEpochMs = t0 + 30 * 60_000L,
            durationMs = 30 * 60_000L,
            startedAtElapsedMs = 10_000L,
            bootCount = 1,
            blockAllInternet = true
        )
        assertNull(
            PolicyEvaluator.evaluate(NetLockPolicy(schedules = listOf(sched24x7), killSwitch = ks30m), clock)
                .internetBlockEndsAtEpochMs
        )

        // Finite kill switch longer than finite schedule -> kill switch end.
        assertEquals(
            t0 + 180 * 60_000L,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    schedules = listOf(sched2h),
                    killSwitch = ks30m.copy(endsAtEpochMs = t0 + 180 * 60_000L, durationMs = 180 * 60_000L)
                ),
                clock
            ).internetBlockEndsAtEpochMs
        )
    }

    @Test
    fun `effectiveMode classifies all five modes and keeps empty-allowlist Lock as LOCK`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli()
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)

        assertEquals(EffectiveMode.UNLOCKED, PolicyEvaluator.evaluate(NetLockPolicy(), clock).effectiveMode)

        val ksBase = KillSwitchState(
            startedAtEpochMs = t0,
            endsAtEpochMs = t0 + 30 * 60_000L,
            durationMs = 30 * 60_000L,
            startedAtElapsedMs = 10_000L,
            bootCount = 1
        )
        assertEquals(
            EffectiveMode.FREEZE,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ksBase.copy(blockAllInternet = false, suspendNonEssential = true)
                ),
                clock
            ).effectiveMode
        )
        assertEquals(
            EffectiveMode.FREEZE,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.CUSTOM,
                    suspendedPackages = setOf("com.foo"),
                    killSwitch = ksBase.copy(blockAllInternet = false, suspendNonEssential = true)
                ),
                clock
            ).effectiveMode
        )
        assertEquals(
            EffectiveMode.LOCK,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    allowedPackages = emptySet(),
                    killSwitch = ksBase.copy(blockAllInternet = true, allowEssentialApps = true, suspendNonEssential = false)
                ),
                clock
            ).effectiveMode
        )
        assertEquals(
            EffectiveMode.FOCUS,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ksBase.copy(blockAllInternet = true, allowEssentialApps = true, suspendNonEssential = true)
                ),
                clock
            ).effectiveMode
        )
        assertEquals(
            EffectiveMode.BLACKOUT,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ksBase.copy(blockAllInternet = true, allowEssentialApps = false, suspendNonEssential = true)
                ),
                clock
            ).effectiveMode
        )
    }

    @Test
    fun `freezeEndsAtEpochMs tracks active Freeze windows only and returns null when non-Freeze or 24x7`() {
        val t0 = zdt(2026, 12, 15, 12, 0).toInstant().toEpochMilli() // Tuesday 12:00 UTC
        val clock = ClockSnapshot(t0, 10_000L, 1, utc)

        // UNLOCKED -> null
        assertNull(PolicyEvaluator.evaluate(NetLockPolicy(), clock).freezeEndsAtEpochMs)

        val ks30m = KillSwitchState(
            startedAtEpochMs = t0,
            endsAtEpochMs = t0 + 30 * 60_000L,
            durationMs = 30 * 60_000L,
            startedAtElapsedMs = 10_000L,
            bootCount = 1
        )

        // LOCK, FOCUS, and BLACKOUT block internet -> freezeEndsAtEpochMs stays null.
        assertNull(
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ks30m.copy(blockAllInternet = true, allowEssentialApps = true, suspendNonEssential = false)
                ),
                clock
            ).freezeEndsAtEpochMs
        )
        assertNull(
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ks30m.copy(blockAllInternet = true, allowEssentialApps = true, suspendNonEssential = true)
                ),
                clock
            ).freezeEndsAtEpochMs
        )
        assertNull(
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    killSwitch = ks30m.copy(blockAllInternet = true, allowEssentialApps = false, suspendNonEssential = true)
                ),
                clock
            ).freezeEndsAtEpochMs
        )

        // 30m FREEZE Kill Switch -> t0 + 30m.
        val freezeKs = ks30m.copy(blockAllInternet = false, suspendNonEssential = true)
        assertEquals(
            t0 + 30 * 60_000L,
            PolicyEvaluator.evaluate(
                NetLockPolicy(suspendMode = SuspendMode.NON_ESSENTIAL, killSwitch = freezeKs),
                clock
            ).freezeEndsAtEpochMs
        )

        // 2h FREEZE schedule + 30m FREEZE Kill Switch + 5m pending queue -> max active freeze window (t0 + 120m).
        val sched2h = Schedule(
            id = "f2h",
            name = "Freeze 2h",
            enabled = true,
            daysOfWeek = setOf(2),
            startMin = 12 * 60,
            endMin = 14 * 60,
            blockAllInternet = false,
            suspendNonEssential = true
        )
        val pending5m = PendingChange(
            id = "p5m",
            summary = "Delay -> 15m",
            createdAtMs = t0,
            status = PendingStatus.ACTIVE,
            startedAtMs = t0,
            effectiveAtMs = t0 + 5 * 60_000L,
            durationMs = 5 * 60_000L,
            createdAtElapsedMs = 10_000L,
            bootCount = 1,
            action = PendingAction.DecreaseDelay(15)
        )
        assertEquals(
            t0 + 120 * 60_000L,
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    schedules = listOf(sched2h),
                    killSwitch = freezeKs,
                    pendingChanges = listOf(pending5m)
                ),
                clock
            ).freezeEndsAtEpochMs
        )

        // 24/7 FREEZE schedule overrides finite Kill Switch -> null.
        val sched24x7 = Schedule(
            id = "f247",
            name = "Always Freeze",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
            startMin = 0,
            endMin = 0,
            blockAllInternet = false,
            suspendNonEssential = true
        )
        assertNull(
            PolicyEvaluator.evaluate(
                NetLockPolicy(
                    suspendMode = SuspendMode.NON_ESSENTIAL,
                    schedules = listOf(sched24x7),
                    killSwitch = freezeKs
                ),
                clock
            ).freezeEndsAtEpochMs
        )
    }
}
