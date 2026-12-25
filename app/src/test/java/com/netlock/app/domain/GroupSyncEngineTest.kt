package com.netlock.app.domain

import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.GroupPolicy
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.HealthResponse
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.SyncConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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

        val res = GroupSyncEngine.applyPulledPolicy(local, resp, 1_700_000_005_000L)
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
                "allowedPackages": ["com.google.android.apps.maps"],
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
}
