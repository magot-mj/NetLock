package com.netlock.app.domain

import com.netlock.app.BuildConfig
import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.HardeningConfig
import com.netlock.app.model.MIN_SELECTABLE_DELAY_MINUTES
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PrivateDnsConfig
import com.netlock.app.model.PrivateDnsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class DelayClassifierTest {

    private val clock = ClockSnapshot(
        epochMs = 1_700_000_000_000L,
        elapsedMs = 500_000L,
        bootCount = 3,
        zoneId = ZoneId.of("UTC")
    )

    @Test
    fun `increasing delay applies immediately while decreasing delay queues`() {
        val policy = NetLockPolicy(delayMinutes = 60)

        val inc = DelayClassifier.requestDelayChange(policy, 120, clock)
        assertTrue(inc is MutationOutcome.AppliedImmediately)
        assertEquals(120, (inc as MutationOutcome.AppliedImmediately).policy.delayMinutes)

        val dec = DelayClassifier.requestDelayChange(policy, 15, clock)
        assertTrue(dec is MutationOutcome.QueuedWithDelay)
        val queued = dec as MutationOutcome.QueuedWithDelay
        assertEquals(60, queued.policy.delayMinutes)
        assertEquals(1, queued.policy.pendingChanges.size)
    }

    @Test
    fun `active kill switch can be extended immediately but cannot be shortened`() {
        val initial = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = 60 * 60_000L,
            isExtension = false,
            clock = clock
        ) as MutationOutcome.AppliedImmediately

        val shorten = DelayClassifier.engageOrExtendKillSwitch(
            policy = initial.policy,
            durationMs = 30 * 60_000L,
            isExtension = false,
            clock = clock
        )
        assertTrue(shorten is MutationOutcome.Rejected)

        val extend = DelayClassifier.engageOrExtendKillSwitch(
            policy = initial.policy,
            durationMs = 30 * 60_000L,
            isExtension = true,
            clock = clock
        )
        assertTrue(extend is MutationOutcome.AppliedImmediately)
        assertEquals(90 * 60_000L, (extend as MutationOutcome.AppliedImmediately).policy.killSwitch!!.durationMs)
    }

    @Test
    fun `adding schedule is immediate while deleting or disabling queues`() {
        val sched = BlackoutSchedule(
            id = "s1",
            name = "Night",
            enabled = true,
            daysOfWeek = setOf(1, 2),
            startMinuteOfDay = 22 * 60,
            endMinuteOfDay = 6 * 60
        )
        val added = DelayClassifier.requestAddSchedule(NetLockPolicy(delayMinutes = 60), sched)
        assertTrue(added is MutationOutcome.AppliedImmediately)

        val policyWithSched = (added as MutationOutcome.AppliedImmediately).policy

        val disabled = DelayClassifier.requestToggleSchedule(policyWithSched, "s1", false, clock)
        assertTrue(disabled is MutationOutcome.QueuedWithDelay)

        val deleted = DelayClassifier.requestDeleteSchedule(policyWithSched, "s1", clock)
        assertTrue(deleted is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `editing schedule detects tightening vs loosening including overnight bounds`() {
        val base = BlackoutSchedule(
            id = "s1",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5),
            startMinuteOfDay = 22 * 60,
            endMinuteOfDay = 6 * 60,
            blockAllInternet = false,
            blockedPackages = setOf("com.example.a")
        )
        val policy = NetLockPolicy(delayMinutes = 60, schedules = listOf(base))

        // Adding another app and extending end time from 06:00 to 07:00 is strict tightening
        val tightened = base.copy(
            endMinuteOfDay = 7 * 60,
            blockedPackages = setOf("com.example.a", "com.example.b")
        )
        val tightenOutcome = DelayClassifier.requestEditSchedule(policy, tightened, clock)
        assertTrue(tightenOutcome is MutationOutcome.AppliedImmediately)

        // Removing one app queues behind delay
        val removedApp = base.copy(
            blockAllInternet = true,
            blockedPackages = emptySet()
        )
        val loosenAppOutcome = DelayClassifier.requestEditSchedule(policy, removedApp, clock)
        assertTrue(loosenAppOutcome is MutationOutcome.QueuedWithDelay)

        // Shrinking overnight window by 1 minute (22:01 instead of 22:00) queues behind delay
        val narrowedWindow = base.copy(startMinuteOfDay = 22 * 60 + 1)
        val loosenTimeOutcome = DelayClassifier.requestEditSchedule(policy, narrowedWindow, clock)
        assertTrue(loosenTimeOutcome is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `hardening and private dns follow tightening-immediate loosening-delayed rule`() {
        val policy = NetLockPolicy(
            delayMinutes = 60,
            hardening = HardeningConfig(blockDebugging = false),
            privateDns = PrivateDnsConfig(PrivateDnsMode.SYSTEM_DEFAULT)
        )

        // Enabling blockDebugging is tightening -> immediate
        val tightenHardening = DelayClassifier.requestHardeningChange(
            policy,
            policy.hardening.copy(blockDebugging = true),
            clock
        )
        assertTrue(tightenHardening is MutationOutcome.AppliedImmediately)

        // Disabling lockSafeBoot is loosening -> queued
        val loosenHardening = DelayClassifier.requestHardeningChange(
            policy,
            policy.hardening.copy(blockSafeBoot = false),
            clock
        )
        assertTrue(loosenHardening is MutationOutcome.QueuedWithDelay)

        // Locking Private DNS hostname is tightening -> immediate
        val lockDns = DelayClassifier.requestPrivateDnsChange(
            policy,
            PrivateDnsConfig(PrivateDnsMode.LOCKED_HOST, "family.cloudflare-dns.com"),
            clock
        )
        assertTrue(lockDns is MutationOutcome.AppliedImmediately)

        // Reverting locked Private DNS back to system default -> queued
        val lockedPolicy = (lockDns as MutationOutcome.AppliedImmediately).policy
        val unlockDns = DelayClassifier.requestPrivateDnsChange(
            lockedPolicy,
            PrivateDnsConfig(PrivateDnsMode.SYSTEM_DEFAULT, ""),
            clock
        )
        assertTrue(unlockDns is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `cancelling pending change is immediate and release DPC is rejected during kill switch`() {
        val ksPolicy = (DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(delayMinutes = 60),
            durationMs = 30 * 60_000L,
            isExtension = false,
            clock = clock
        ) as MutationOutcome.AppliedImmediately).policy

        val releaseAttempt = DelayClassifier.requestReleaseDeviceOwner(ksPolicy, clock)
        assertTrue(releaseAttempt is MutationOutcome.Rejected)

        val queued = DelayClassifier.requestDelayChange(NetLockPolicy(delayMinutes = 60), 10, clock)
            as MutationOutcome.QueuedWithDelay
        val changeId = queued.change.id
        val cancelled = DelayClassifier.cancelPendingChange(queued.policy, changeId)
        assertTrue(cancelled is MutationOutcome.AppliedImmediately)
        assertTrue((cancelled as MutationOutcome.AppliedImmediately).policy.pendingChanges.isEmpty())
    }

    @Test
    fun `debug defaults use 1 minute delay and keep dangerous hardening options off`() {
        val defaultPolicy = NetLockPolicy()
        assertTrue(BuildConfig.DEBUG)
        assertEquals(1, defaultPolicy.delayMinutes)
        assertEquals(1, MIN_SELECTABLE_DELAY_MINUTES)
        assertFalse(defaultPolicy.hardening.blockDebugging)
        assertFalse(defaultPolicy.hardening.blockFactoryReset)
    }

    @Test
    fun `removing essential internet apps is immediate while adding queues behind delay`() {
        val initial = NetLockPolicy(
            delayMinutes = 30,
            allowedInternetPackages = setOf("com.maps", "com.banking")
        )

        // Removing com.banking -> immediate tightening
        val removeRes = DelayClassifier.requestAllowedInternetAppsChange(
            initial,
            setOf("com.maps"),
            clock
        )
        assertTrue(removeRes is MutationOutcome.AppliedImmediately)
        assertEquals(setOf("com.maps"), (removeRes as MutationOutcome.AppliedImmediately).policy.allowedInternetPackages)

        // Adding com.signal while removing com.banking -> removal immediate, addition queued
        val mixedRes = DelayClassifier.requestAllowedInternetAppsChange(
            initial,
            setOf("com.maps", "com.signal"),
            clock
        )
        assertTrue(mixedRes is MutationOutcome.QueuedWithDelay)
        val queued = mixedRes as MutationOutcome.QueuedWithDelay
        assertEquals(setOf("com.maps"), queued.policy.allowedInternetPackages)
        assertEquals(1, queued.policy.pendingChanges.size)
    }
}
