package com.netlock.app.domain

import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.HealthResponse
import com.netlock.app.model.PendingStatus
import com.netlock.app.model.Schedule
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ConformanceTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun readFixture(name: String): String {
        val candidates = listOf(
            File("../spec/conformance/$name"),
            File("spec/conformance/$name")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Conformance fixture not found: $name (cwd=${File(".").absolutePath})")
        return file.readText(Charsets.UTF_8)
    }

    @Serializable
    private data class DnsOrderCase(
        val name: String,
        val old: DnsConfig,
        val updated: DnsConfig,
        val expectedTighteningOrEqual: Boolean
    )

    @Serializable
    private data class ActiveWindowCase(
        val name: String,
        val schedule: Schedule,
        val nowIso: String,
        val timezone: String,
        val expectedActive: Boolean,
        val expectedBounded: Boolean,
        val expectedEndIso: String = ""
    )

    @Serializable
    private data class ScheduleSupersetCase(
        val name: String,
        val old: Schedule,
        val updated: Schedule,
        val expectedSuperset: Boolean
    )

    @Serializable
    private data class WireFixture(
        val devicePolicy: DevicePolicyResponse,
        val heartbeat: DeviceHeartbeatResponse,
        val health: HealthResponse
    )

    @Test
    fun `conformance dns_order matches Go server`() {
        val cases = json.decodeFromString(ListSerializer(DnsOrderCase.serializer()), readFixture("dns_order.json"))
        for (tc in cases) {
            val got = DelayClassifier.isDnsTighteningOrEqual(tc.old, tc.updated)
            assertEquals("case=${tc.name}", tc.expectedTighteningOrEqual, got)
        }
    }

    @Test
    fun `conformance active_window matches Go server`() {
        val cases = json.decodeFromString(ListSerializer(ActiveWindowCase.serializer()), readFixture("active_window.json"))
        for (tc in cases) {
            val instant = Instant.parse(tc.nowIso)
            val zone = PolicyEvaluator.resolveZoneId(tc.timezone, ZoneId.of("UTC"))
            val zdt = ZonedDateTime.ofInstant(instant, zone)
            val win = PolicyEvaluator.activeWindowEnd(tc.schedule, zdt, instant.toEpochMilli())

            assertEquals("active case=${tc.name}", tc.expectedActive, win.active)
            if (!win.active) continue

            if (tc.expectedBounded) {
                assertNotNull("bounded end expected case=${tc.name}", win.endEpochMs)
                val wantEndMs = Instant.parse(tc.expectedEndIso).toEpochMilli()
                assertEquals("endMs case=${tc.name}", wantEndMs, win.endEpochMs)
            } else {
                assertNull("unbounded end expected case=${tc.name}", win.endEpochMs)
            }
        }
    }

    @Test
    fun `conformance schedule_superset matches Go server`() {
        val cases = json.decodeFromString(ListSerializer(ScheduleSupersetCase.serializer()), readFixture("schedule_superset.json"))
        for (tc in cases) {
            val got = DelayClassifier.isScheduleStrictSuperset(tc.old, tc.updated)
            assertEquals("case=${tc.name}", tc.expectedSuperset, got)
        }
    }

    @Test
    fun `conformance wire_roundtrip matches Go server`() {
        val fixture = json.decodeFromString(WireFixture.serializer(), readFixture("wire_roundtrip.json"))
        val dp = fixture.devicePolicy

        assertEquals("phones", dp.groupId)
        assertEquals("America/Vancouver", dp.timezone)
        assertEquals(7L, dp.groupRevision)
        assertEquals(90, dp.policy.delayMinutes)
        assertTrue(dp.policy.allowLan)

        val bed = dp.policy.schedules["bed"]
        assertNotNull(bed)
        assertFalse(bed!!.allowEssentialApps)
        assertTrue(bed.suspendNonEssential)
        assertEquals(1800254120919L, bed.expiresAtMs)

        assertEquals(1, dp.pendingQueue.size)
        assertEquals(PendingStatus.ACTIVE, dp.pendingQueue[0].status)
        assertEquals("phones", fixture.heartbeat.groupId)
        assertEquals(7L, fixture.heartbeat.groupRevision)
        assertTrue(fixture.health.ok)
        assertEquals(12L, fixture.health.revision)
    }
}
