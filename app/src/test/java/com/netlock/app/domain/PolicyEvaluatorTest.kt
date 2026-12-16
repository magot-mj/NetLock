package com.netlock.app.domain

import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingChange
import com.netlock.app.model.PendingChangeAction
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
        // 2026-12-14 is Monday (ISO 1)
        val schedule = BlackoutSchedule(
            id = "work",
            name = "Focus",
            enabled = true,
            daysOfWeek = setOf(1),
            startMinuteOfDay = 9 * 60,
            endMinuteOfDay = 17 * 60
        )

        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 8, 59)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 9, 0)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 16, 59)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 17, 0)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 15, 10, 0)))
    }

    @Test
    fun `overnight schedule spans from Monday evening to Tuesday morning`() {
        // Monday 22:30 -> Tuesday 07:00
        val schedule = BlackoutSchedule(
            id = "bedtime",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1),
            startMinuteOfDay = 22 * 60 + 30,
            endMinuteOfDay = 7 * 60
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
        val schedule = BlackoutSchedule(
            id = "full-sun",
            name = "Offline Sunday",
            enabled = true,
            daysOfWeek = setOf(7),
            startMinuteOfDay = 0,
            endMinuteOfDay = 0
        )

        // 2026-12-13 is Sunday (ISO 7), 2026-12-14 is Monday (ISO 1)
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 13, 0, 0)))
        assertTrue(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 13, 23, 59)))
        assertFalse(PolicyEvaluator.isScheduleActive(schedule, zdt(2026, 12, 14, 0, 0)))
    }

    @Test
    fun `kill switch resists wall-clock forward tampering via monotonic elapsed time`() {
        val startEpoch = zdt(2026, 12, 14, 12, 0).toInstant().toEpochMilli()
        val durationMs = 60 * 60_000L // 1 hour
        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = startEpoch,
                endsAtEpochMs = startEpoch + durationMs,
                durationMs = durationMs,
                startedAtElapsedMs = 1_000_000L,
                bootCount = 5
            )
        )

        // Attacker jumps system clock +2 hours forward, while monotonic elapsed only advanced 5 minutes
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

        // Rebooted 20 minutes into the lockout; new elapsedRealtime is 15_000ms, bootCount = 6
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
    fun `matured pending changes apply in order and ReleaseDeviceOwner unlocks flag`() {
        val t0 = zdt(2026, 12, 14, 10, 0).toInstant().toEpochMilli()
        val schedule = BlackoutSchedule(
            id = "s1",
            name = "Morning",
            enabled = true,
            daysOfWeek = setOf(1),
            startMinuteOfDay = 8 * 60,
            endMinuteOfDay = 12 * 60
        )
        val policy = NetLockPolicy(
            delayMinutes = 60,
            schedules = listOf(schedule),
            pendingChanges = listOf(
                PendingChange(
                    id = "c1",
                    summary = "Decrease delay",
                    createdAtEpochMs = t0,
                    effectiveAtEpochMs = t0 + 3_600_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = 10_000L,
                    bootCount = 1,
                    action = PendingChangeAction.DecreaseDelay(15)
                ),
                PendingChange(
                    id = "c2",
                    summary = "Delete s1",
                    createdAtEpochMs = t0 + 1_000L,
                    effectiveAtEpochMs = t0 + 3_601_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = 11_000L,
                    bootCount = 1,
                    action = PendingChangeAction.DeleteSchedule("s1")
                ),
                PendingChange(
                    id = "c3",
                    summary = "Release DPC",
                    createdAtEpochMs = t0 + 2_000L,
                    effectiveAtEpochMs = t0 + 3_602_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = 12_000L,
                    bootCount = 1,
                    action = PendingChangeAction.ReleaseDeviceOwner
                )
            )
        )

        val maturedClock = ClockSnapshot(
            epochMs = t0 + 4_000_000L,
            elapsedMs = 10_000L + 4_000_000L,
            bootCount = 1,
            zoneId = utc
        )

        val result = PolicyEvaluator.evaluate(policy, maturedClock)
        assertEquals(15, result.updatedPolicy.delayMinutes)
        assertTrue(result.updatedPolicy.schedules.isEmpty())
        assertTrue(result.updatedPolicy.pendingChanges.isEmpty())
        assertNotNull(result.updatedPolicy.releaseDeviceOwnerMaturedAtEpochMs)
        assertNull(result.nextTransitionEpochMs)
    }

    @Test
    fun `nextTransitionEpochMs picks earliest upcoming boundary`() {
        val nowZdt = zdt(2026, 12, 14, 21, 0) // Monday 21:00
        val nowEpoch = nowZdt.toInstant().toEpochMilli()

        val scheduleStartEpoch = zdt(2026, 12, 14, 22, 0).toInstant().toEpochMilli()
        val ksEndEpoch = nowEpoch + 10 * 60_000L // 21:10 (earliest)

        val policy = NetLockPolicy(
            killSwitch = KillSwitchState(
                startedAtEpochMs = nowEpoch,
                endsAtEpochMs = ksEndEpoch,
                durationMs = 10 * 60_000L,
                startedAtElapsedMs = 50_000L,
                bootCount = 2
            ),
            schedules = listOf(
                BlackoutSchedule(
                    id = "night",
                    name = "Night",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMinuteOfDay = 22 * 60,
                    endMinuteOfDay = 23 * 60
                )
            )
        )

        val clock = ClockSnapshot(nowEpoch, 50_000L, 2, utc)
        val result = PolicyEvaluator.evaluate(policy, clock)
        assertEquals(ksEndEpoch, result.nextTransitionEpochMs)
        assertTrue(scheduleStartEpoch > ksEndEpoch)
    }

    @Test
    fun `strict kill switch overrides allowedInternetPackages while allowEssentialApps passes them through`() {
        val nowZdt = zdt(2026, 12, 14, 22, 30)
        val nowEpoch = nowZdt.toInstant().toEpochMilli()
        val clock = ClockSnapshot(nowEpoch, 100_000L, 1, utc)
        val essential = setOf("com.maps", "com.transit")

        // Schedule active -> essential apps allowed
        val schedOnlyPolicy = NetLockPolicy(
            allowedInternetPackages = essential,
            schedules = listOf(
                BlackoutSchedule(
                    id = "night",
                    name = "Night",
                    enabled = true,
                    daysOfWeek = setOf(1),
                    startMinuteOfDay = 22 * 60,
                    endMinuteOfDay = 23 * 60,
                    blockAllInternet = true
                )
            )
        )
        val schedEval = PolicyEvaluator.evaluate(schedOnlyPolicy, clock)
        assertEquals(essential, schedEval.effectiveAllowedInternetPackages)

        // Strict Kill Switch active alongside schedule -> overrides to emptySet()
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
        assertEquals(nowEpoch + 600_000L, strictEval.internetBlockEndsAtEpochMs)

        // Kill Switch with allowEssentialApps = true -> keeps essential apps
        val essentialKsPolicy = strictKsPolicy.copy(
            killSwitch = strictKsPolicy.killSwitch!!.copy(allowEssentialApps = true)
        )
        val essentialKsEval = PolicyEvaluator.evaluate(essentialKsPolicy, clock)
        assertEquals(essential, essentialKsEval.effectiveAllowedInternetPackages)
    }
}
