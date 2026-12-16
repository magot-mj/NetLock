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
import com.netlock.app.model.SyncConfig
import com.netlock.app.model.SyncedPendingIntent
import com.netlock.app.model.SyncedPolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class SyncMergeEngineTest {

    private val clock = ClockSnapshot(
        epochMs = 2_000_000_000_000L,
        elapsedMs = 500_000L,
        bootCount = 4,
        zoneId = ZoneId.of("UTC")
    )

    @Test
    fun `buildPushPayload excludes kill switch, local schedules, and local-scoped settings`() {
        val localSched = BlackoutSchedule(
            id = "local-1",
            name = "Local Focus",
            daysOfWeek = setOf(1, 2),
            startMinuteOfDay = 540,
            endMinuteOfDay = 1020,
            scope = PolicyScope.LOCAL
        )
        val syncedSched = BlackoutSchedule(
            id = "sync-1",
            name = "Bedtime",
            daysOfWeek = setOf(1, 2, 3),
            startMinuteOfDay = 1320,
            endMinuteOfDay = 420,
            scope = PolicyScope.ALL_DEVICES
        )
        val policy = NetLockPolicy(
            delayMinutes = 90,
            delayScope = PolicyScope.LOCAL,
            hardeningScope = PolicyScope.ALL_DEVICES,
            privateDnsScope = PolicyScope.LOCAL,
            killSwitch = KillSwitchState(
                startedAtEpochMs = clock.epochMs,
                endsAtEpochMs = clock.epochMs + 3_600_000L,
                durationMs = 3_600_000L,
                startedAtElapsedMs = clock.elapsedMs,
                bootCount = clock.bootCount
            ),
            schedules = listOf(localSched, syncedSched),
            pendingChanges = listOf(
                PendingChange(
                    id = "p-release",
                    summary = "Release DPC",
                    createdAtEpochMs = clock.epochMs,
                    effectiveAtEpochMs = clock.epochMs + 3_600_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = clock.elapsedMs,
                    bootCount = clock.bootCount,
                    action = PendingChangeAction.ReleaseDeviceOwner,
                    scope = PolicyScope.ALL_DEVICES
                ),
                PendingChange(
                    id = "p-hardening",
                    summary = "Loosen hardening",
                    createdAtEpochMs = clock.epochMs,
                    effectiveAtEpochMs = clock.epochMs + 3_600_000L,
                    durationMs = 3_600_000L,
                    createdAtElapsedMs = clock.elapsedMs,
                    bootCount = clock.bootCount,
                    action = PendingChangeAction.LoosenHardening(HardeningConfig(blockSafeBoot = false)),
                    scope = PolicyScope.ALL_DEVICES
                )
            ),
            syncConfig = SyncConfig(deviceId = "d1", deviceName = "S24")
        )

        val payload = SyncMergeEngine.buildPushPayload(policy, clock.epochMs)
        assertEquals(listOf("sync-1"), payload.schedules.map { it.id })
        assertNull(payload.delayMinutes)
        assertNotNull(payload.hardening)
        assertNull(payload.privateDns)
        assertEquals(listOf("p-hardening"), payload.pendingIntents.map { it.id })
    }

    @Test
    fun `remote tightening applies immediately while remote loosening is delay-gated from local clock`() {
        val local = NetLockPolicy(
            delayMinutes = 60,
            delayScope = PolicyScope.ALL_DEVICES,
            delayUpdatedAtEpochMs = 1_900_000_000_000L,
            privateDns = PrivateDnsConfig(PrivateDnsMode.LOCKED_HOST, "dns.quad9.net"),
            privateDnsScope = PolicyScope.ALL_DEVICES,
            privateDnsUpdatedAtEpochMs = 1_900_000_000_000L,
            schedules = listOf(
                BlackoutSchedule(
                    id = "s-local",
                    name = "Local Only",
                    daysOfWeek = setOf(1),
                    startMinuteOfDay = 600,
                    endMinuteOfDay = 700,
                    scope = PolicyScope.LOCAL
                )
            )
        )

        val remote = SyncedPolicyBundle(
            revision = 5,
            schedules = listOf(
                BlackoutSchedule(
                    id = "s-new",
                    name = "Synced Night",
                    daysOfWeek = setOf(1, 2, 3, 4, 5),
                    startMinuteOfDay = 1320,
                    endMinuteOfDay = 420,
                    scope = PolicyScope.ALL_DEVICES,
                    updatedAtEpochMs = 1_999_000_000_000L
                )
            ),
            delayMinutes = 15,
            delayUpdatedAtEpochMs = 1_999_000_000_000L,
            privateDns = PrivateDnsConfig(PrivateDnsMode.SYSTEM_DEFAULT, ""),
            privateDnsUpdatedAtEpochMs = 1_999_000_000_000L
        )

        val res = SyncMergeEngine.mergeRemote(local, remote, clock)
        assertEquals(2, res.mergedPolicy.schedules.size)
        assertTrue(res.mergedPolicy.schedules.any { it.id == "s-local" })
        assertTrue(res.mergedPolicy.schedules.any { it.id == "s-new" })

        // Delay and Private DNS loosening MUST remain queued for full local 60 minutes
        assertEquals(60, res.mergedPolicy.delayMinutes)
        assertEquals(PrivateDnsMode.LOCKED_HOST, res.mergedPolicy.privateDns.mode)
        assertEquals(2, res.mergedPolicy.pendingChanges.size)
        assertTrue(res.mergedPolicy.pendingChanges.all { it.effectiveAtEpochMs == clock.epochMs + 60 * 60_000L })

        // Repeated sync with same loosening does NOT duplicate pending items
        val res2 = SyncMergeEngine.mergeRemote(res.mergedPolicy, remote, clock)
        assertEquals(2, res2.mergedPolicy.pendingChanges.size)
        assertEquals(0, res2.queuedChanges)
    }

    @Test
    fun `remote pending intent cancellation cancels local pending change and switching scope to LOCAL waits delay`() {
        val local = NetLockPolicy(
            delayMinutes = 30,
            delayScope = PolicyScope.ALL_DEVICES,
            schedules = listOf(
                BlackoutSchedule(
                    id = "s-sync",
                    name = "Synced",
                    daysOfWeek = setOf(1),
                    startMinuteOfDay = 600,
                    endMinuteOfDay = 700,
                    scope = PolicyScope.ALL_DEVICES,
                    updatedAtEpochMs = 1_000L
                )
            )
        )

        // Remote phone queued a pending intent
        val intent = SyncedPendingIntent(
            id = "intent-del-1",
            summary = "Delete Synced",
            createdAtEpochMs = clock.epochMs - 1_000_000L, // Even if older remotely, local starts full 30m!
            action = PendingChangeAction.DeleteSchedule("s-sync")
        )
        val merged1 = SyncMergeEngine.mergeRemote(
            local,
            SyncedPolicyBundle(revision = 1, schedules = local.schedules, pendingIntents = listOf(intent)),
            clock
        )
        assertEquals(1, merged1.mergedPolicy.pendingChanges.size)
        assertEquals(clock.epochMs + 30 * 60_000L, merged1.mergedPolicy.pendingChanges.first().effectiveAtEpochMs)

        // Other phone cancelled intent-del-1
        val merged2 = SyncMergeEngine.mergeRemote(
            merged1.mergedPolicy,
            SyncedPolicyBundle(
                revision = 2,
                schedules = local.schedules,
                cancelledPendingIds = mapOf("intent-del-1" to clock.epochMs)
            ),
            clock
        )
        assertEquals(0, merged2.mergedPolicy.pendingChanges.size)
        assertEquals(1, merged2.cancelledPending)

        // Switching delay scope from ALL_DEVICES -> LOCAL waits out delay
        val scopeChange = DelayClassifier.requestScopeChange(
            local,
            ScopedSetting.DELAY,
            PolicyScope.LOCAL,
            clock
        )
        assertTrue(scopeChange is MutationOutcome.QueuedWithDelay)
    }

    @Test
    fun `syncing allowedInternetPackages applies remote removals immediately and queues additions`() {
        val local = NetLockPolicy(
            delayMinutes = 30,
            allowedInternetPackages = setOf("com.maps", "com.banking"),
            allowedInternetAppsScope = PolicyScope.ALL_DEVICES,
            allowedInternetAppsUpdatedAtEpochMs = 1_900_000_000_000L
        )

        val remote = SyncedPolicyBundle(
            revision = 4,
            allowedInternetPackages = setOf("com.maps", "com.signal"),
            allowedInternetAppsUpdatedAtEpochMs = 1_999_000_000_000L
        )

        val res = SyncMergeEngine.mergeRemote(local, remote, clock)
        assertEquals(setOf("com.maps"), res.mergedPolicy.allowedInternetPackages)
        assertEquals(1, res.immediateChanges)
        assertEquals(1, res.queuedChanges)
        assertEquals(1, res.mergedPolicy.pendingChanges.size)
        val action = res.mergedPolicy.pendingChanges.first().action
        assertTrue(action is PendingChangeAction.LoosenAllowedInternetApps)
        assertEquals(
            setOf("com.maps", "com.signal"),
            (action as PendingChangeAction.LoosenAllowedInternetApps).updatedPackages
        )
    }
}
