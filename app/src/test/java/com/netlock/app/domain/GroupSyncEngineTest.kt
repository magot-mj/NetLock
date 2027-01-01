package com.netlock.app.domain

import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DeviceHeartbeatRequest
import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.GroupPolicy
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.HealthResponse
import com.netlock.app.model.InstalledApp
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.RemoteKillSwitch
import com.netlock.app.model.SuspendMode
import com.netlock.app.model.SyncConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class GroupSyncEngineTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `needsPolicyPull tracks groupId and groupRevision pair across group switches`() {
        val synced = NetLockPolicy(
            syncConfig = SyncConfig(
                enabled = true,
                lastKnownGroupId = "phones",
                lastKnownRevision = 10L
            ),
            groupSnapshot = GroupSnapshot(
                groupId = "phones",
                groupName = "Phones",
                groupRevision = 10L,
                pendingQueue = emptyList()
            )
        )

        // Same group + same revision + empty queue -> skip full pull
        assertFalse(
            GroupSyncEngine.needsPolicyPull(
                synced,
                DeviceHeartbeatResponse(ok = true, groupId = "phones", groupRevision = 10L)
            )
        )

        // Group revision bumped -> pull
        assertTrue(
            GroupSyncEngine.needsPolicyPull(
                synced,
                DeviceHeartbeatResponse(ok = true, groupId = "phones", groupRevision = 11L)
            )
        )

        // Moved to a lower-revision group (phones rev 10 -> default rev 0) -> MUST pull!
        assertTrue(
            GroupSyncEngine.needsPolicyPull(
                synced,
                DeviceHeartbeatResponse(ok = true, groupId = "default", groupRevision = 0L)
            )
        )

        // No snapshot yet -> pull
        assertTrue(
            GroupSyncEngine.needsPolicyPull(
                NetLockPolicy(),
                DeviceHeartbeatResponse(ok = true, groupId = "default", groupRevision = 0L)
            )
        )
    }

    @Test
    fun `applyPulledPolicy trusts server snapshot directly with zero duplicate local pending items`() {
        val local = NetLockPolicy(delayMinutes = 60, pendingChanges = emptyList())
        val resp = DevicePolicyResponse(
            serverTimeMs = 1_700_000_000_000L,
            deviceId = "uuid-s23",
            groupId = "phones",
            groupName = "Phones",
            timezone = "America/Vancouver",
            groupRevision = 3L,
            policy = GroupPolicy(
                delayMinutes = 15,
                dns = DnsConfig(DnsMode.LOCKED_HOST, "dns.quad9.net"),
                allowLan = true
            )
        )

        val clock = ClockSnapshot(1_700_000_005_000L, 10_000L, 1, ZoneOffset.UTC)
        val res = GroupSyncEngine.applyPulledPolicy(local, resp, clock)
        assertTrue(res.changed)
        assertFalse(res.switchedGroup)
        assertEquals("phones", res.updatedPolicy.syncConfig.lastKnownGroupId)
        assertEquals(3L, res.updatedPolicy.syncConfig.lastKnownRevision)
        assertEquals(15, res.updatedPolicy.groupSnapshot!!.policy.delayMinutes)
        assertTrue(res.updatedPolicy.groupSnapshot!!.policy.allowLan)
        // Single 1x delay: no duplicate local pending item created
        assertTrue(res.updatedPolicy.pendingChanges.isEmpty())
        // Local delay stays untouched
        assertEquals(60, res.updatedPolicy.delayMinutes)
    }

    @Test
    fun `decodes real Go v2_1_0 JSON payloads including server-only actions cleanly`() {
        val policyJson = """
            {
              "serverTimeMs": 1797662120919,
              "deviceId": "uuid-s23",
              "groupId": "phones",
              "groupName": "Phones",
              "timezone": "America/Vancouver",
              "groupRevision": 7,
              "policy": {
                "delayMinutes": 90,
                "schedules": {
                  "bed": {
                    "id": "bed",
                    "name": "Bedtime",
                    "enabled": true,
                    "daysOfWeek": [1, 2, 3, 4, 5],
                    "startMin": 1350,
                    "endMin": 390,
                    "blockAllInternet": true,
                    "allowEssentialApps": false,
                    "suspendNonEssential": true,
                    "blockedPackages": [],
                    "expiresAtMs": 1800254120919,
                    "updatedAtMs": 1797662000000
                  }
                },
                "hardening": {
                  "lockVpn": false,
                  "lockPrivateDns": true,
                  "lockDateTime": true,
                  "blockSafeBoot": true,
                  "blockAddUser": true,
                  "blockDebugging": false,
                  "blockFactoryReset": false
                },
                "dns": { "mode": "LOCKED_HOST", "hostname": "dns.quad9.net" },
                "restrictedPackages": ["com.google.android.apps.maps"],
                "allowLan": true
              },
              "pendingQueue": [
                {
                  "id": "p-move-1",
                  "summary": "Move device s23 to default",
                  "dedupKey": "device_group:uuid-s23",
                  "status": "ACTIVE",
                  "createdAtMs": 1797662100000,
                  "startedAtMs": 1797662100000,
                  "effectiveAtMs": 1797667500000,
                  "action": {
                    "type": "loosen_device_group",
                    "deviceId": "uuid-s23",
                    "targetGroupId": "default"
                  }
                }
              ]
            }
        """.trimIndent()

        val decoded = json.decodeFromString(DevicePolicyResponse.serializer(), policyJson)
        assertEquals("phones", decoded.groupId)
        assertEquals("America/Vancouver", decoded.timezone)
        assertEquals(7L, decoded.groupRevision)
        assertTrue(decoded.policy.allowLan)
        val bed = decoded.policy.schedules["bed"]!!
        assertFalse(bed.allowEssentialApps)
        assertTrue(bed.suspendNonEssential)
        assertEquals(1800254120919L, bed.expiresAtMs)
        assertEquals(1, decoded.pendingQueue.size)
        assertEquals(PendingStatus.ACTIVE, decoded.pendingQueue[0].status)
        assertEquals(1797667500000L, decoded.pendingQueue[0].effectiveAtMs)

        val hbJson = """{"ok":true,"serverTimeMs":1797662200000,"groupId":"phones","groupRevision":7}"""
        val hb = json.decodeFromString(DeviceHeartbeatResponse.serializer(), hbJson)
        assertTrue(hb.ok)
        assertEquals(7L, hb.groupRevision)

        val healthJson = """{"ok":true,"serverTimeMs":1797662200000,"revision":12}"""
        val health = json.decodeFromString(HealthResponse.serializer(), healthJson)
        assertTrue(health.ok)
        assertEquals(12L, health.revision)
    }

    @Test
    fun `remote kill switch engages monotonically using server delta, stays idempotent, and tightens flags one-way`() {
        val serverNow = 1_700_000_000_000L
        // Phone wall clock is skewed by -1 hour; server delta must still give exact 60m.
        val skewedPhoneClock = ClockSnapshot(serverNow - 3_600_000L, 50_000L, 3, ZoneOffset.UTC)
        val resp60 = DevicePolicyResponse(
            serverTimeMs = serverNow,
            groupId = "default",
            groupName = "Default",
            groupRevision = 1L,
            policy = GroupPolicy(
                suspendedPackages = setOf("com.video"),
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-1",
                    issuedAtMs = serverNow,
                    expiresAtMs = serverNow + 60 * 60_000L,
                    allowEssentialApps = true,
                    suspendNonEssential = false,
                    reason = "Kill Switch"
                )
            )
        )

        val engaged = GroupSyncEngine.applyPulledPolicy(NetLockPolicy(), resp60, skewedPhoneClock)
        assertTrue(engaged.changed)
        val ks1 = engaged.updatedPolicy.killSwitch
        assertNotNull(ks1)
        assertEquals(60 * 60_000L, ks1!!.durationMs)
        assertEquals(3, ks1.bootCount)
        assertEquals(50_000L, ks1.startedAtElapsedMs)
        assertTrue(ks1.allowEssentialApps)
        assertFalse(ks1.suspendNonEssential)

        // Repeated pull with same deadline is idempotent (no double-extension).
        val repulled = GroupSyncEngine.applyPulledPolicy(engaged.updatedPolicy, resp60, skewedPhoneClock)
        assertEquals(ks1.endsAtEpochMs, repulled.updatedPolicy.killSwitch!!.endsAtEpochMs)
        assertEquals(ks1.durationMs, repulled.updatedPolicy.killSwitch!!.durationMs)

        // Shorter remote deadline with stricter flag (deep focus) tightens flag without shortening deadline.
        val respShortStrict = resp60.copy(
            groupRevision = 2L,
            policy = resp60.policy.copy(
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-1",
                    issuedAtMs = serverNow,
                    expiresAtMs = serverNow + 20 * 60_000L,
                    allowEssentialApps = true,
                    suspendNonEssential = true,
                    reason = "Deep Focus"
                )
            )
        )
        val tightened = GroupSyncEngine.applyPulledPolicy(engaged.updatedPolicy, respShortStrict, skewedPhoneClock)
        val ks2 = tightened.updatedPolicy.killSwitch!!
        assertEquals(ks1.endsAtEpochMs, ks2.endsAtEpochMs)
        assertTrue(ks2.suspendNonEssential)

        // Expired remote kill switch is ignored.
        val respExpired = resp60.copy(
            policy = resp60.policy.copy(
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-old",
                    issuedAtMs = serverNow - 120 * 60_000L,
                    expiresAtMs = serverNow - 1_000L
                )
            )
        )
        val ignored = GroupSyncEngine.applyPulledPolicy(NetLockPolicy(), respExpired, skewedPhoneClock)
        assertNull(ignored.updatedPolicy.killSwitch)
    }

    @Test
    fun `decodes suspendedPackages and remoteKillSwitch from Go JSON`() {
        val raw = """
            {
              "serverTimeMs": 1797662120919,
              "groupId": "default",
              "groupName": "Default",
              "groupRevision": 2,
              "policy": {
                "delayMinutes": 15,
                "suspendedPackages": ["com.social", "com.video"],
                "remoteKillSwitch": {
                  "id": "ks-abc",
                  "issuedAtMs": 1797662100000,
                  "expiresAtMs": 1797665700000,
                  "allowEssentialApps": true,
                  "suspendNonEssential": true,
                  "reason": "Deep Focus"
                }
              }
            }
        """.trimIndent()
        val decoded = json.decodeFromString(DevicePolicyResponse.serializer(), raw)
        assertEquals(setOf("com.social", "com.video"), decoded.policy.suspendedPackages)
        assertEquals("ks-abc", decoded.policy.remoteKillSwitch.id)
        assertTrue(decoded.policy.remoteKillSwitch.suspendNonEssential)
        assertTrue(decoded.policy.remoteKillSwitch.allowEssentialApps)
    }

    @Test
    fun `encodes DeviceHeartbeatRequest with installedApps catalog`() {
        val req = DeviceHeartbeatRequest(
            deviceId = "uuid-s23",
            deviceName = "s23",
            appVersion = "2.2.0",
            lastPulledRevision = 4L,
            installedApps = listOf(
                InstalledApp(packageName = "com.google.android.youtube", label = "YouTube"),
                InstalledApp(packageName = "com.example.notes", label = "Notes")
            )
        )
        val encoded = json.encodeToString(DeviceHeartbeatRequest.serializer(), req)
        assertTrue(encoded.contains(""""installedApps":[{"packageName":"com.google.android.youtube","label":"YouTube"},{"packageName":"com.example.notes","label":"Notes"}]"""))
    }

    @Test
    fun `remote freeze merges without blocking internet and chains cleanly to blackout in one pull`() {
        val serverNow = 1_700_000_000_000L
        val clock = ClockSnapshot(serverNow, 50_000L, 1, ZoneOffset.UTC)
        val respFreeze = DevicePolicyResponse(
            serverTimeMs = serverNow,
            groupId = "default",
            groupName = "Default",
            groupRevision = 1L,
            policy = GroupPolicy(
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-frz",
                    issuedAtMs = serverNow,
                    expiresAtMs = serverNow + 60 * 60_000L,
                    blockAllInternet = false,
                    allowEssentialApps = true,
                    suspendNonEssential = true,
                    reason = "Freeze"
                )
            )
        )

        val frozen = GroupSyncEngine.applyPulledPolicy(NetLockPolicy(), respFreeze, clock)
        val ks1 = frozen.updatedPolicy.killSwitch!!
        assertFalse(ks1.blockAllInternet)
        assertTrue(ks1.allowEssentialApps)
        assertTrue(ks1.suspendNonEssential)

        // Shorter remote Blackout upgrades blockAllInternet, allowEssentialApps, and suspendNonEssential in one pull without shortening.
        val respBlackout = respFreeze.copy(
            groupRevision = 2L,
            policy = GroupPolicy(
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-frz",
                    issuedAtMs = serverNow,
                    expiresAtMs = serverNow + 20 * 60_000L,
                    blockAllInternet = true,
                    allowEssentialApps = false,
                    suspendNonEssential = true,
                    reason = "Blackout"
                )
            )
        )
        val blackedOut = GroupSyncEngine.applyPulledPolicy(frozen.updatedPolicy, respBlackout, clock)
        val ks2 = blackedOut.updatedPolicy.killSwitch!!
        assertEquals(ks1.endsAtEpochMs, ks2.endsAtEpochMs)
        assertTrue(ks2.blockAllInternet)
        assertFalse(ks2.allowEssentialApps)
        assertTrue(ks2.suspendNonEssential)
    }

    @Test
    fun `remote kill switch propagates suspendScope monotonically and never downgrades`() {
        val serverNow = 1_700_000_000_000L
        val clock = ClockSnapshot(serverNow, 50_000L, 1, ZoneOffset.UTC)
        val respNE = DevicePolicyResponse(
            serverTimeMs = serverNow,
            groupId = "default",
            groupName = "Default",
            groupRevision = 1L,
            policy = GroupPolicy(
                remoteKillSwitch = RemoteKillSwitch(
                    id = "ks-sc",
                    issuedAtMs = serverNow,
                    expiresAtMs = serverNow + 60 * 60_000L,
                    blockAllInternet = true,
                    allowEssentialApps = true,
                    suspendNonEssential = true,
                    suspendScope = SuspendMode.NON_ESSENTIAL,
                    reason = "Focus NE"
                )
            )
        )

        val engaged = GroupSyncEngine.applyPulledPolicy(NetLockPolicy(), respNE, clock)
        val ks1 = engaged.updatedPolicy.killSwitch!!
        assertEquals(SuspendMode.NON_ESSENTIAL, ks1.suspendScope)

        // Shorter remote Focus with ALL upgrades scope without shortening deadline.
        val respAll = respNE.copy(
            groupRevision = 2L,
            policy = GroupPolicy(
                remoteKillSwitch = respNE.policy.remoteKillSwitch.copy(
                    expiresAtMs = serverNow + 20 * 60_000L,
                    suspendScope = SuspendMode.ALL,
                    reason = "Focus ALL"
                )
            )
        )
        val upgraded = GroupSyncEngine.applyPulledPolicy(engaged.updatedPolicy, respAll, clock)
        val ks2 = upgraded.updatedPolicy.killSwitch!!
        assertEquals(ks1.endsAtEpochMs, ks2.endsAtEpochMs)
        assertEquals(SuspendMode.ALL, ks2.suspendScope)

        // Longer remote Focus with CUSTOM extends deadline while preserving ALL.
        val respCustomLong = respNE.copy(
            groupRevision = 3L,
            policy = GroupPolicy(
                remoteKillSwitch = respNE.policy.remoteKillSwitch.copy(
                    expiresAtMs = serverNow + 120 * 60_000L,
                    suspendScope = SuspendMode.CUSTOM,
                    reason = "Extend"
                )
            )
        )
        val extended = GroupSyncEngine.applyPulledPolicy(upgraded.updatedPolicy, respCustomLong, clock)
        val ks3 = extended.updatedPolicy.killSwitch!!
        assertEquals(120 * 60_000L, ks3.durationMs)
        assertEquals(SuspendMode.ALL, ks3.suspendScope)
    }
}
