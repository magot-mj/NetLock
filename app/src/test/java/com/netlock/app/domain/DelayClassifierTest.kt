package com.netlock.app.domain

import com.netlock.app.BuildConfig
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DAY_MS
import com.netlock.app.model.DEFAULT_SCHEDULE_EXPIRY_MS
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.GroupPolicy
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.Hardening
import com.netlock.app.model.MAX_DELAY_MINUTES
import com.netlock.app.model.MAX_KILL_SWITCH_MS
import com.netlock.app.model.MAX_SCHEDULE_EXPIRY_MS
import com.netlock.app.model.MIN_SELECTABLE_DELAY_MINUTES
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.PendingStatus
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

class DelayClassifierTest {

    private val utc = ZoneId.of("UTC")
    private val clock = ClockSnapshot(
        epochMs = ZonedDateTime.of(2026, 12, 14, 10, 0, 0, 0, utc).toInstant().toEpochMilli(), // Monday 10:00
        elapsedMs = 500_000L,
        bootCount = 3,
        zoneId = utc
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
        assertEquals(PendingStatus.ACTIVE, queued.policy.pendingChanges[0].status)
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
    fun `adding schedule is immediate with 30d default expiry while deleting or disabling queues`() {
        val sched = Schedule(
            id = "s1",
            name = "Night",
            enabled = true,
            daysOfWeek = setOf(1, 2),
            startMin = 22 * 60,
            endMin = 6 * 60
        )
        val added = DelayClassifier.requestAddSchedule(NetLockPolicy(delayMinutes = 60), sched, clock)
        assertTrue(added is MutationOutcome.AppliedImmediately)

        val policyWithSched = (added as MutationOutcome.AppliedImmediately).policy
        assertEquals(clock.epochMs + DEFAULT_SCHEDULE_EXPIRY_MS, policyWithSched.schedules[0].expiresAtMs)

        val disabled = DelayClassifier.requestToggleSchedule(policyWithSched, "s1", false, clock)
        assertTrue(disabled is MutationOutcome.QueuedWithDelay)

        val deleted = DelayClassifier.requestDeleteSchedule(policyWithSched, "s1", clock)
        assertTrue(deleted is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `editing schedule detects tightening vs loosening including overnight bounds`() {
        val base = Schedule(
            id = "s1",
            name = "Bedtime",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5),
            startMin = 22 * 60,
            endMin = 6 * 60,
            blockAllInternet = false,
            blockedPackages = setOf("com.example.a"),
            expiresAtMs = clock.epochMs + 30 * DAY_MS
        )
        val policy = NetLockPolicy(delayMinutes = 60, schedules = listOf(base))

        val tightened = base.copy(
            endMin = 7 * 60,
            blockedPackages = setOf("com.example.a", "com.example.b")
        )
        val tightenOutcome = DelayClassifier.requestEditSchedule(policy, tightened, clock)
        assertTrue(tightenOutcome is MutationOutcome.AppliedImmediately)

        val removedApp = base.copy(
            blockAllInternet = true,
            blockedPackages = emptySet()
        )
        val loosenAppOutcome = DelayClassifier.requestEditSchedule(policy, removedApp, clock)
        assertTrue(loosenAppOutcome is MutationOutcome.QueuedWithDelay)

        val narrowedWindow = base.copy(startMin = 22 * 60 + 1)
        val loosenTimeOutcome = DelayClassifier.requestEditSchedule(policy, narrowedWindow, clock)
        assertTrue(loosenTimeOutcome is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `hardening splits mixed edits and private dns follows tightening-immediate loosening-delayed`() {
        val policy = NetLockPolicy(
            delayMinutes = 60,
            hardening = Hardening(blockDebugging = false, blockSafeBoot = true),
            dns = DnsConfig(DnsMode.SYSTEM_DEFAULT)
        )

        // Mixed edit: enabling blockDebugging applies NOW; disabling blockSafeBoot queues!
        val mixed = DelayClassifier.requestHardeningChange(
            policy,
            policy.hardening.copy(blockDebugging = true, blockSafeBoot = false),
            clock
        ) as MutationOutcome.QueuedWithDelay
        assertTrue(mixed.policy.hardening.blockDebugging)
        assertTrue(mixed.policy.hardening.blockSafeBoot)
        assertEquals(1, mixed.policy.pendingChanges.size)
        val action = mixed.policy.pendingChanges[0].action as PendingAction.LoosenHardening
        assertFalse(action.updatedHardening.blockSafeBoot)
        assertTrue(action.updatedHardening.blockDebugging)

        // Locking Private DNS hostname is tightening -> immediate
        val lockDns = DelayClassifier.requestPrivateDnsChange(
            policy,
            DnsConfig(DnsMode.LOCKED_HOST, "family.cloudflare-dns.com"),
            clock
        )
        assertTrue(lockDns is MutationOutcome.AppliedImmediately)

        val lockedPolicy = (lockDns as MutationOutcome.AppliedImmediately).policy
        val unlockDns = DelayClassifier.requestPrivateDnsChange(
            lockedPolicy,
            DnsConfig(DnsMode.SYSTEM_DEFAULT, ""),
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
        val cancelled = DelayClassifier.cancelPendingChange(queued.policy, changeId, clock)
        assertTrue(cancelled is MutationOutcome.AppliedImmediately)
        assertTrue((cancelled as MutationOutcome.AppliedImmediately).policy.pendingChanges.isEmpty())
    }

    @Test
    fun `debug defaults use 1 minute delay and keep lockVpn and dangerous hardening options off`() {
        val defaultPolicy = NetLockPolicy()
        assertTrue(BuildConfig.DEBUG)
        assertEquals(1, defaultPolicy.delayMinutes)
        assertEquals(1, MIN_SELECTABLE_DELAY_MINUTES)
        assertFalse(defaultPolicy.hardening.lockVpn)
        assertFalse(defaultPolicy.hardening.blockDebugging)
        assertFalse(defaultPolicy.hardening.blockFactoryReset)
    }

    @Test
    fun `removing essential internet apps is immediate while adding queues behind delay`() {
        val initial = NetLockPolicy(
            delayMinutes = 30,
            allowedPackages = setOf("com.maps", "com.banking")
        )

        val removeRes = DelayClassifier.requestAllowedInternetAppsChange(
            initial,
            setOf("com.maps"),
            clock
        )
        assertTrue(removeRes is MutationOutcome.AppliedImmediately)
        assertEquals(setOf("com.maps"), (removeRes as MutationOutcome.AppliedImmediately).policy.allowedPackages)

        val mixedRes = DelayClassifier.requestAllowedInternetAppsChange(
            initial,
            setOf("com.maps", "com.signal"),
            clock
        )
        assertTrue(mixedRes is MutationOutcome.QueuedWithDelay)
        val queued = mixedRes as MutationOutcome.QueuedWithDelay
        assertEquals(setOf("com.maps"), queued.policy.allowedPackages)
        assertEquals(1, queued.policy.pendingChanges.size)
    }

    @Test
    fun `delay change rejects values above 24 hours and accepts 1440 minutes`() {
        val policy = NetLockPolicy(delayMinutes = 60)

        val tooHigh = DelayClassifier.requestDelayChange(policy, MAX_DELAY_MINUTES + 1, clock)
        assertTrue(tooHigh is MutationOutcome.Rejected)

        val maxOk = DelayClassifier.requestDelayChange(policy, MAX_DELAY_MINUTES, clock)
        assertTrue(maxOk is MutationOutcome.AppliedImmediately)
        assertEquals(MAX_DELAY_MINUTES, (maxOk as MutationOutcome.AppliedImmediately).policy.delayMinutes)
    }

    @Test
    fun `kill switch enforces 30-day maximum on engage and extend`() {
        val overEngage = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = MAX_KILL_SWITCH_MS + 60_000L,
            isExtension = false,
            clock = clock
        )
        assertTrue(overEngage is MutationOutcome.Rejected)

        val maxEngage = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = MAX_KILL_SWITCH_MS,
            isExtension = false,
            clock = clock
        )
        assertTrue(maxEngage is MutationOutcome.AppliedImmediately)

        val twentyDays = (DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = 20L * DAY_MS,
            isExtension = false,
            clock = clock
        ) as MutationOutcome.AppliedImmediately).policy

        val overExtend = DelayClassifier.engageOrExtendKillSwitch(
            policy = twentyDays,
            durationMs = 11L * DAY_MS,
            isExtension = true,
            clock = clock
        )
        assertTrue(overExtend is MutationOutcome.Rejected)

        val exactExtend = DelayClassifier.engageOrExtendKillSwitch(
            policy = twentyDays,
            durationMs = 10L * DAY_MS,
            isExtension = true,
            clock = clock
        )
        assertTrue(exactExtend is MutationOutcome.AppliedImmediately)
        assertEquals(MAX_KILL_SWITCH_MS, (exactExtend as MutationOutcome.AppliedImmediately).policy.killSwitch!!.durationMs)
    }

    @Test
    fun `private dns strictness matches Go server order OFF less than SYSTEM_DEFAULT less than LOCKED_HOST`() {
        val off = DnsConfig(DnsMode.OFF)
        val sys = DnsConfig(DnsMode.SYSTEM_DEFAULT)
        val hostA = DnsConfig(DnsMode.LOCKED_HOST, "family.cloudflare-dns.com")
        val hostB = DnsConfig(DnsMode.LOCKED_HOST, "dns.quad9.net")
        val delay = 60

        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = off), sys, clock) is MutationOutcome.AppliedImmediately)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = off), hostA, clock) is MutationOutcome.AppliedImmediately)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = sys), hostA, clock) is MutationOutcome.AppliedImmediately)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = sys), off, clock) is MutationOutcome.QueuedWithDelay)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = hostA), off, clock) is MutationOutcome.QueuedWithDelay)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = hostA), sys, clock) is MutationOutcome.QueuedWithDelay)
        assertTrue(DelayClassifier.requestPrivateDnsChange(NetLockPolicy(delayMinutes = delay, dns = hostA), hostB, clock) is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `kill switch defaults allowEssentialApps true and suspendNonEssential false with one-way tightening`() {
        val engaged = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = 60 * 60_000L,
            isExtension = false,
            clock = clock
        ) as MutationOutcome.AppliedImmediately
        assertTrue(engaged.policy.killSwitch!!.allowEssentialApps)
        assertFalse(engaged.policy.killSwitch!!.suspendNonEssential)

        val noEssential = DelayClassifier.tightenKillSwitchDisableEssentialApps(engaged.policy) as MutationOutcome.AppliedImmediately
        assertFalse(noEssential.policy.killSwitch!!.allowEssentialApps)

        val suspended = DelayClassifier.tightenKillSwitchSuspendNonEssential(noEssential.policy) as MutationOutcome.AppliedImmediately
        assertTrue(suspended.policy.killSwitch!!.suspendNonEssential)

        // Extending with looser flags must NOT flip back
        val extended = DelayClassifier.engageOrExtendKillSwitch(
            policy = suspended.policy,
            durationMs = 30 * 60_000L,
            isExtension = true,
            clock = clock,
            allowEssentialApps = true,
            suspendNonEssential = false
        ) as MutationOutcome.AppliedImmediately
        assertFalse(extended.policy.killSwitch!!.allowEssentialApps)
        assertTrue(extended.policy.killSwitch!!.suspendNonEssential)
    }

    @Test
    fun `expired device owner release allows requesting a fresh delayed release`() {
        val expiredPolicy = NetLockPolicy(
            delayMinutes = 60,
            releaseDeviceOwnerMaturedAtEpochMs = clock.epochMs - 16 * 60_000L
        )
        val outcome = DelayClassifier.requestReleaseDeviceOwner(expiredPolicy, clock)
        assertTrue(outcome is MutationOutcome.QueuedWithDelay)
        val queued = outcome as MutationOutcome.QueuedWithDelay
        assertNull(queued.policy.releaseDeviceOwnerMaturedAtEpochMs)
        assertEquals(1, queued.policy.pendingChanges.size)
    }

    @Test
    fun `strict FIFO dedups in place, cancels on tightening, and promotes index 1 on cancel`() {
        var policy = NetLockPolicy(delayMinutes = 60)
        val q1 = DelayClassifier.requestDelayChange(policy, 30, clock) as MutationOutcome.QueuedWithDelay
        policy = q1.policy
        assertEquals(PendingStatus.ACTIVE, policy.pendingChanges[0].status)
        val origEff = policy.pendingChanges[0].effectiveAtMs

        val q2 = DelayClassifier.requestAllowLanChange(policy, true, clock) as MutationOutcome.QueuedWithDelay
        policy = q2.policy
        assertEquals(2, policy.pendingChanges.size)
        assertEquals(PendingStatus.QUEUED, policy.pendingChanges[1].status)
        assertNull(policy.pendingChanges[1].effectiveAtMs)

        // Dedup same key ("delay") keeps position and timer without resetting
        val laterClock = clock.copy(epochMs = clock.epochMs + 10 * 60_000L, elapsedMs = clock.elapsedMs + 10 * 60_000L)
        val q1Updated = DelayClassifier.requestDelayChange(policy, 15, laterClock) as MutationOutcome.QueuedWithDelay
        policy = q1Updated.policy
        assertEquals(2, policy.pendingChanges.size)
        assertEquals(q1.change.id, policy.pendingChanges[0].id)
        assertEquals(origEff, policy.pendingChanges[0].effectiveAtMs)
        assertEquals(15, (policy.pendingChanges[0].action as PendingAction.DecreaseDelay).newDelayMinutes)

        // Tightening delay cancels index 0 and starts index 1 fresh from laterClock
        val inc = DelayClassifier.requestDelayChange(policy, 90, laterClock) as MutationOutcome.AppliedImmediately
        assertEquals(1, inc.policy.pendingChanges.size)
        assertEquals(q2.change.id, inc.policy.pendingChanges[0].id)
        assertEquals(PendingStatus.ACTIVE, inc.policy.pendingChanges[0].status)
        assertEquals(laterClock.epochMs + 90 * 60_000L, inc.policy.pendingChanges[0].effectiveAtMs)
    }

    @Test
    fun `active schedule lock-in applies even at zero delay while 24x7 remains editable`() {
        val activeBounded = Schedule(
            id = "work",
            name = "Work",
            enabled = true,
            daysOfWeek = setOf(1),
            startMin = 9 * 60,
            endMin = 17 * 60,
            expiresAtMs = clock.epochMs + 30 * DAY_MS
        )
        val zeroDelayPolicy = NetLockPolicy(delayMinutes = 0, schedules = listOf(activeBounded))
        val disableRes = DelayClassifier.requestToggleSchedule(zeroDelayPolicy, "work", false, clock)
        assertTrue(disableRes is MutationOutcome.QueuedWithDelay)
        val queued = disableRes as MutationOutcome.QueuedWithDelay
        assertEquals(
            ZonedDateTime.of(2026, 12, 14, 17, 0, 0, 0, utc).toInstant().toEpochMilli(),
            queued.change.effectiveAtMs
        )

        val allWeek = Schedule(
            id = "always",
            name = "Always",
            enabled = true,
            daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
            startMin = 0,
            endMin = 0,
            expiresAtMs = clock.epochMs + 30 * DAY_MS
        )
        val editable = DelayClassifier.requestToggleSchedule(
            NetLockPolicy(delayMinutes = 0, schedules = listOf(allWeek)),
            "always",
            false,
            clock
        )
        assertTrue(editable is MutationOutcome.AppliedImmediately)
    }

    @Test
    fun `schedule expiry bounds, classification, and reactivation work properly`() {
        val base = Schedule(
            id = "s",
            name = "Focus",
            enabled = true,
            daysOfWeek = setOf(1),
            startMin = 9 * 60,
            endMin = 12 * 60,
            blockAllInternet = false,
            suspendNonEssential = true
        )
        // > 90 days rejected
        val tooLong = DelayClassifier.requestAddSchedule(
            NetLockPolicy(delayMinutes = 60),
            base.copy(expiresAtMs = clock.epochMs + MAX_SCHEDULE_EXPIRY_MS + DAY_MS),
            clock
        )
        assertTrue(tooLong is MutationOutcome.Rejected)

        val added = DelayClassifier.requestAddSchedule(NetLockPolicy(delayMinutes = 60), base, clock)
            as MutationOutcome.AppliedImmediately
        val stored = added.policy.schedules[0]

        // Extending expiry is immediate
        val extended = DelayClassifier.requestEditSchedule(
            added.policy,
            stored.copy(expiresAtMs = clock.epochMs + 60 * DAY_MS),
            clock
        )
        assertTrue(extended is MutationOutcome.AppliedImmediately)

        // Shortening expiry queues
        val shortened = DelayClassifier.requestEditSchedule(
            added.policy,
            stored.copy(expiresAtMs = clock.epochMs + 7 * DAY_MS),
            clock
        )
        assertTrue(shortened is MutationOutcome.QueuedWithDelay)

        // Turning off suspendNonEssential queues
        val loosenSuspend = DelayClassifier.requestEditSchedule(
            added.policy,
            stored.copy(suspendNonEssential = false, blockedPackages = setOf("com.a")),
            clock
        )
        assertTrue(loosenSuspend is MutationOutcome.QueuedWithDelay)

        // Reactivating an expired disabled schedule refreshes expiry to +30d
        val expiredPolicy = NetLockPolicy(
            delayMinutes = 60,
            schedules = listOf(stored.copy(enabled = false, expiresAtMs = clock.epochMs - DAY_MS))
        )
        val reactivated = DelayClassifier.requestToggleSchedule(expiredPolicy, "s", true, clock)
            as MutationOutcome.AppliedImmediately
        assertTrue(reactivated.policy.schedules[0].enabled)
        assertEquals(clock.epochMs + DEFAULT_SCHEDULE_EXPIRY_MS, reactivated.policy.schedules[0].expiresAtMs)
    }

    @Test
    fun `allowLan delays enable, applies disable immediately, and respects group delay floor`() {
        val policy = NetLockPolicy(delayMinutes = 30, allowLan = false)
        val enableRes = DelayClassifier.requestAllowLanChange(policy, true, clock)
        assertTrue(enableRes is MutationOutcome.QueuedWithDelay)
        val queuedPolicy = (enableRes as MutationOutcome.QueuedWithDelay).policy

        // Disabling immediately cancels pending enable
        val disableRes = DelayClassifier.requestAllowLanChange(
            queuedPolicy.copy(allowLan = true),
            false,
            clock
        ) as MutationOutcome.AppliedImmediately
        assertFalse(disableRes.policy.allowLan)
        assertTrue(disableRes.policy.pendingChanges.isEmpty())

        // Group delay floor (90m) gates local loosening even when local delay is 0m
        val withGroupDelay = NetLockPolicy(
            delayMinutes = 0,
            groupSnapshot = GroupSnapshot(
                groupId = "phones",
                groupName = "Phones",
                groupRevision = 1,
                policy = GroupPolicy(delayMinutes = 90)
            )
        )
        val gated = DelayClassifier.requestAllowLanChange(withGroupDelay, true, clock)
        assertTrue(gated is MutationOutcome.QueuedWithDelay)
        assertEquals(clock.epochMs + 90 * 60_000L, (gated as MutationOutcome.QueuedWithDelay).change.effectiveAtMs)
        assertNotNull((gated).change.effectiveAtMs)
    }

    @Test
    fun `suspend policy change tightens immediately, loosens with delay, and splits mixed custom edits`() {
        val customBase = NetLockPolicy(
            delayMinutes = 60,
            suspendMode = SuspendMode.CUSTOM,
            suspendedPackages = setOf("com.a", "com.b")
        )

        // Mixed custom edit: adding com.c applies NOW, removing com.b queues behind delay
        val mixed = DelayClassifier.requestSuspendPolicyChange(
            customBase,
            SuspendMode.CUSTOM,
            setOf("com.a", "com.c"),
            clock
        ) as MutationOutcome.QueuedWithDelay
        assertEquals(setOf("com.a", "com.b", "com.c"), mixed.policy.suspendedPackages)
        assertEquals("Suspend", mixed.change.summary)
        assertEquals(1, mixed.policy.pendingChanges.size)

        // Escalating CUSTOM -> NON_ESSENTIAL -> ALL applies immediately and supersedes pending item
        val nonEss = DelayClassifier.requestSuspendPolicyChange(
            mixed.policy,
            SuspendMode.NON_ESSENTIAL,
            setOf("com.a", "com.c"),
            clock
        ) as MutationOutcome.AppliedImmediately
        assertEquals(SuspendMode.NON_ESSENTIAL, nonEss.policy.suspendMode)
        assertTrue(nonEss.policy.pendingChanges.isEmpty())

        val all = DelayClassifier.requestSuspendPolicyChange(
            nonEss.policy,
            SuspendMode.ALL,
            setOf("com.a", "com.c"),
            clock
        ) as MutationOutcome.AppliedImmediately
        assertEquals(SuspendMode.ALL, all.policy.suspendMode)

        // Loosening ALL -> CUSTOM queues behind delay
        val loosen = DelayClassifier.requestSuspendPolicyChange(
            all.policy,
            SuspendMode.CUSTOM,
            setOf("com.a"),
            clock
        ) as MutationOutcome.QueuedWithDelay
        assertEquals(SuspendMode.ALL, loosen.policy.suspendMode)
        assertEquals("Suspend", loosen.change.summary)
        assertTrue(loosen.change.action is PendingAction.LoosenSuspendPolicy)
    }

    @Test
    fun `lock-in dominated schedule disable becomes LOCKED_IN without blocking FIFO while delay dominated stays ACTIVE`() {
        val work = Schedule(
            id = "work",
            name = "Work",
            enabled = true,
            daysOfWeek = setOf(1),
            startMin = 9 * 60,
            endMin = 17 * 60,
            expiresAtMs = clock.epochMs + 30 * DAY_MS
        )
        val policy = NetLockPolicy(delayMinutes = 60, schedules = listOf(work))

        // At 10:00 (7h left vs 60m delay): LOCKED_IN, does NOT block subsequent LAN change.
        val dis = DelayClassifier.requestToggleSchedule(policy, "work", false, clock) as MutationOutcome.QueuedWithDelay
        assertEquals(PendingStatus.LOCKED_IN, dis.change.status)
        val lan = DelayClassifier.requestAllowLanChange(dis.policy, true, clock) as MutationOutcome.QueuedWithDelay
        assertEquals(PendingStatus.ACTIVE, lan.change.status)
        assertEquals(clock.epochMs + 60 * 60_000L, lan.change.effectiveAtMs)

        // At 16:30 (30m left vs 60m delay): delay-dominated, enters serial FIFO as ACTIVE.
        val lateClock = clock.copy(
            epochMs = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, utc).toInstant().toEpochMilli(),
            elapsedMs = clock.elapsedMs + 390 * 60_000L
        )
        val lateDis = DelayClassifier.requestToggleSchedule(policy, "work", false, lateClock) as MutationOutcome.QueuedWithDelay
        assertEquals(PendingStatus.ACTIVE, lateDis.change.status)
        assertEquals(lateClock.epochMs + 60 * 60_000L, lateDis.change.effectiveAtMs)
    }

    @Test
    fun `freeze kill switch rejects no-op, preserves internet on extend, and tightens one-way to lock or blackout`() {
        val noOp = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = 30 * 60_000L,
            isExtension = false,
            clock = clock,
            blockAllInternet = false,
            suspendNonEssential = false
        )
        assertTrue(noOp is MutationOutcome.Rejected)

        val freeze = DelayClassifier.engageOrExtendKillSwitch(
            policy = NetLockPolicy(),
            durationMs = 30 * 60_000L,
            isExtension = false,
            clock = clock,
            blockAllInternet = false,
            allowEssentialApps = false,
            suspendNonEssential = true
        ) as MutationOutcome.AppliedImmediately
        assertFalse(freeze.policy.killSwitch!!.blockAllInternet)
        assertTrue(freeze.policy.killSwitch!!.allowEssentialApps)
        assertTrue(freeze.policy.killSwitch!!.suspendNonEssential)

        // Disable essential must reject while internet is not blocked.
        assertTrue(DelayClassifier.tightenKillSwitchDisableEssentialApps(freeze.policy) is MutationOutcome.Rejected)

        // Extending active Freeze preserves blockAllInternet=false.
        val extended = DelayClassifier.engageOrExtendKillSwitch(
            policy = freeze.policy,
            durationMs = 15 * 60_000L,
            isExtension = true,
            clock = clock
        ) as MutationOutcome.AppliedImmediately
        assertFalse(extended.policy.killSwitch!!.blockAllInternet)
        assertTrue(extended.policy.killSwitch!!.suspendNonEssential)
        assertEquals(45 * 60_000L, extended.policy.killSwitch!!.durationMs)

        // One-way tighten to block internet allows disabling essential afterward.
        val blocked = DelayClassifier.tightenKillSwitchBlockInternet(extended.policy) as MutationOutcome.AppliedImmediately
        assertTrue(blocked.policy.killSwitch!!.blockAllInternet)
        assertTrue(blocked.policy.killSwitch!!.suspendNonEssential)

        val blackout = DelayClassifier.tightenKillSwitchDisableEssentialApps(blocked.policy) as MutationOutcome.AppliedImmediately
        assertFalse(blackout.policy.killSwitch!!.allowEssentialApps)
    }
}
