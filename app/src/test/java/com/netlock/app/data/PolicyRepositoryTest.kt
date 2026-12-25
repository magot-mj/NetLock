package com.netlock.app.data

import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.KillSwitchState
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PolicyRepositoryTest {

    private fun newTempDir(): File {
        return Files.createTempDirectory("netlock-repo-test").toFile()
    }

    private fun sampleKillSwitch(startMs: Long = 1_700_000_000_000L): KillSwitchState {
        return KillSwitchState(
            startedAtEpochMs = startMs,
            endsAtEpochMs = startMs + 3_600_000L,
            durationMs = 3_600_000L,
            startedAtElapsedMs = 50_000L,
            bootCount = 3,
            reason = "Focus",
            allowEssentialApps = true
        )
    }

    @Test
    fun `save and reload round-trips policy cleanly and creates backup on subsequent save`() {
        val dir = newTempDir()
        try {
            val repo = PolicyRepository(dir)
            val p1 = NetLockPolicy(
                delayMinutes = 90,
                allowedPackages = setOf("com.maps")
            )
            repo.save(p1)

            val primary = File(dir, "netlock_policy.json")
            val backup = File(dir, "netlock_policy.json.bak")
            assertTrue(primary.exists())
            assertFalse(backup.exists())
            assertEquals(p1, PolicyRepository(dir).getCurrent())

            val p2 = p1.copy(delayMinutes = 120)
            repo.save(p2)
            assertTrue(backup.exists())
            assertEquals(p2, PolicyRepository(dir).getCurrent())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupt primary policy file recovers from backup instead of wiping to defaults`() {
        val dir = newTempDir()
        try {
            val repo = PolicyRepository(dir)
            val ks = sampleKillSwitch()
            val p1 = NetLockPolicy(delayMinutes = 90, killSwitch = ks)
            val p2 = NetLockPolicy(delayMinutes = 120, killSwitch = ks)
            repo.save(p1)
            repo.save(p2)

            File(dir, "netlock_policy.json").writeText("{corrupt-json", Charsets.UTF_8)

            val recovered = PolicyRepository(dir).getCurrent()
            assertEquals(p1, recovered)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `blank or truncated primary policy file recovers from backup`() {
        val dir = newTempDir()
        try {
            val repo = PolicyRepository(dir)
            val p1 = NetLockPolicy(delayMinutes = 90, killSwitch = sampleKillSwitch())
            val p2 = p1.copy(delayMinutes = 120)
            repo.save(p1)
            repo.save(p2)

            File(dir, "netlock_policy.json").writeText("", Charsets.UTF_8)

            val recovered = PolicyRepository(dir).getCurrent()
            assertEquals(p1, recovered)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing or corrupt primary with no backup falls back safely to default policy`() {
        val dir = newTempDir()
        try {
            File(dir, "netlock_policy.json").writeText("{broken", Charsets.UTF_8)
            assertEquals(NetLockPolicy(), PolicyRepository(dir).getCurrent())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `update skips disk write when unchanged and persists when changed`() {
        val dir = newTempDir()
        try {
            val repo = PolicyRepository(dir)
            val p1 = NetLockPolicy(delayMinutes = 90)
            repo.save(p1)

            val backup = File(dir, "netlock_policy.json.bak")
            val unchanged = repo.update { it }
            assertEquals(p1, unchanged)
            assertFalse(backup.exists())

            val changed = repo.update { it.copy(delayMinutes = 180) }
            assertEquals(180, changed.delayMinutes)
            assertTrue(backup.exists())
            assertEquals(180, PolicyRepository(dir).getCurrent().delayMinutes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `migrateLegacyJson rewrites pre-v1_1 keys and PendingAction types cleanly`() {
        val dir = newTempDir()
        try {
            val legacyJson = """
                {
                  "delayMinutes": 45,
                  "schedules": [
                    {
                      "id": "bed",
                      "name": "Bedtime",
                      "enabled": true,
                      "daysOfWeek": [1, 2, 3],
                      "startMinuteOfDay": 1350,
                      "endMinuteOfDay": 390,
                      "blockAllInternet": true,
                      "updatedAtEpochMs": 123456
                    }
                  ],
                  "privateDns": { "mode": "LOCKED_HOST", "hostname": "dns.quad9.net" },
                  "allowedInternetPackages": ["com.maps"],
                  "pendingChanges": [
                    {
                      "id": "p1",
                      "summary": "Unlock DNS",
                      "createdAtEpochMs": 1000,
                      "effectiveAtEpochMs": 2000,
                      "durationMs": 1000,
                      "createdAtElapsedMs": 100,
                      "bootCount": 1,
                      "action": {
                        "type": "loosen_private_dns",
                        "updatedPrivateDns": { "mode": "SYSTEM_DEFAULT", "hostname": "" }
                      }
                    }
                  ]
                }
            """.trimIndent()

            File(dir, "netlock_policy.json").writeText(legacyJson, Charsets.UTF_8)
            val loaded = PolicyRepository(dir).getCurrent()

            assertEquals(45, loaded.delayMinutes)
            assertEquals(1, loaded.schedules.size)
            assertEquals(1350, loaded.schedules[0].startMin)
            assertEquals(390, loaded.schedules[0].endMin)
            assertEquals(123456L, loaded.schedules[0].updatedAtMs)
            assertEquals(DnsConfig(DnsMode.LOCKED_HOST, "dns.quad9.net"), loaded.dns)
            assertEquals(setOf("com.maps"), loaded.allowedPackages)
            assertEquals(1, loaded.pendingChanges.size)
            assertTrue(loaded.pendingChanges[0].action is PendingAction.LoosenDns)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `removed v1_0 loosen_policy_scope pending item is dropped while retaining all other data`() {
        val dir = newTempDir()
        try {
            val legacyJson = """
                {
                  "delayMinutes": 45,
                  "allowedPackages": ["com.maps"],
                  "pendingChanges": [
                    {
                      "id": "p-scope",
                      "summary": "Change scope",
                      "createdAtEpochMs": 1000,
                      "effectiveAtEpochMs": 2000,
                      "durationMs": 1000,
                      "createdAtElapsedMs": 100,
                      "bootCount": 1,
                      "action": {
                        "type": "loosen_policy_scope",
                        "setting": "DELAY",
                        "newScope": "LOCAL"
                      }
                    },
                    {
                      "id": "p-lan",
                      "summary": "LAN → On",
                      "createdAtEpochMs": 1000,
                      "effectiveAtEpochMs": 2000,
                      "durationMs": 1000,
                      "createdAtElapsedMs": 100,
                      "bootCount": 1,
                      "action": {
                        "type": "loosen_lan",
                        "allowLan": true
                      }
                    }
                  ]
                }
            """.trimIndent()

            File(dir, "netlock_policy.json").writeText(legacyJson, Charsets.UTF_8)
            val loaded = PolicyRepository(dir).getCurrent()

            assertEquals(45, loaded.delayMinutes)
            assertEquals(setOf("com.maps"), loaded.allowedPackages)
            assertEquals(1, loaded.pendingChanges.size)
            assertEquals("p-lan", loaded.pendingChanges[0].id)
            assertTrue(loaded.pendingChanges[0].action is PendingAction.LoosenLan)
        } finally {
            dir.deleteRecursively()
        }
    }
}
