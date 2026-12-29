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
}
