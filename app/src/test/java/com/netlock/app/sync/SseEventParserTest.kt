package com.netlock.app.sync

import com.netlock.app.model.EffectiveMode
import com.netlock.app.model.EvaluationResult
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.ui.NetLockViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SseEventParserTest {

    @Test
    fun `parses sync events, ignores keepalives and unknown events, and resets between frames`() {
        val parser = SseEventParser()

        assertNull(parser.onLine(": keepalive"))
        assertNull(parser.onLine("event: ping"))
        assertNull(parser.onLine("""data: {"ok":true}"""))
        assertNull(parser.onLine(""))

        assertNull(parser.onLine("event: sync"))
        assertNull(parser.onLine("""data: {"groupId":"default","revision":4}"""))
        val frame1 = parser.onLine("")
        assertEquals(SseFrame(event = "sync", data = """{"groupId":"default","revision":4}"""), frame1)

        // Strip trailing CR from CRLF streams and ignore comments mid-frame.
        assertNull(parser.onLine("event: sync\r"))
        assertNull(parser.onLine(": comment"))
        assertNull(parser.onLine("data: {\"groupId\":\"phones\",\"revision\":9}\r"))
        val frame2 = parser.onLine("\r")
        assertEquals(SseFrame(event = "sync", data = """{"groupId":"phones","revision":9}"""), frame2)

        // Blank line after reset yields null.
        assertNull(parser.onLine(""))
    }

    @Test
    fun `backoffDelayMs ramps exponentially and caps at 30s`() {
        assertEquals(2_000L, SseEventParser.backoffDelayMs(0))
        assertEquals(5_000L, SseEventParser.backoffDelayMs(1))
        assertEquals(15_000L, SseEventParser.backoffDelayMs(2))
        assertEquals(30_000L, SseEventParser.backoffDelayMs(3))
        assertEquals(30_000L, SseEventParser.backoffDelayMs(10))
    }

    @Test
    fun `computeShouldStream keeps streaming during grace period unless blocked or unconfigured`() {
        assertTrue(LiveSyncController.computeShouldStream(screenInteractive = true, inGracePeriod = false, syncConfigured = true, internetBlocked = false))
        assertTrue(LiveSyncController.computeShouldStream(screenInteractive = false, inGracePeriod = true, syncConfigured = true, internetBlocked = false))
        assertFalse(LiveSyncController.computeShouldStream(screenInteractive = false, inGracePeriod = false, syncConfigured = true, internetBlocked = false))
        assertFalse(LiveSyncController.computeShouldStream(screenInteractive = false, inGracePeriod = true, syncConfigured = true, internetBlocked = true))
        assertFalse(LiveSyncController.computeShouldStream(screenInteractive = false, inGracePeriod = true, syncConfigured = false, internetBlocked = false))
    }

    @Test
    fun `formatCountdown displays days when remaining is 24h or more`() {
        assertEquals("00:00:00", NetLockViewModel.formatCountdown(0L))
        assertEquals("23:59:59", NetLockViewModel.formatCountdown(86_399_000L))
        assertEquals("1d 00:00:00", NetLockViewModel.formatCountdown(86_400_000L))
        assertEquals("2d 03:04:05", NetLockViewModel.formatCountdown((2 * 86_400L + 3 * 3600L + 4 * 60L + 5L) * 1_000L))
    }

    @Test
    fun `computeNotificationState formats Freeze scopes and reverts to idle Live sync`() {
        fun baseEval(
            effectiveMode: EffectiveMode,
            suspendAllUserApps: Boolean = false,
            suspendNonEssential: Boolean = false,
            desiredSuspendedPackages: Set<String> = emptySet(),
            freezeEndsAtEpochMs: Long? = null
        ) = EvaluationResult(
            updatedPolicy = NetLockPolicy(),
            policyChanged = false,
            killSwitchActive = effectiveMode != EffectiveMode.UNLOCKED,
            killSwitchRemainingMs = 0L,
            activeScheduleIds = emptySet(),
            blockAllInternet = effectiveMode == EffectiveMode.LOCK ||
                effectiveMode == EffectiveMode.FOCUS ||
                effectiveMode == EffectiveMode.BLACKOUT,
            suspendNonEssential = suspendNonEssential,
            suspendAllUserApps = suspendAllUserApps,
            effectiveMode = effectiveMode,
            desiredSuspendedPackages = desiredSuspendedPackages,
            effectiveAllowedInternetPackages = emptySet(),
            internetBlockEndsAtEpochMs = null,
            freezeEndsAtEpochMs = freezeEndsAtEpochMs,
            nextTransitionEpochMs = null
        )

        val idle = LiveSyncService.NotificationState(isFreeze = false, contentText = null, endsAtEpochMs = null)
        assertEquals(idle, LiveSyncService.computeNotificationState(baseEval(EffectiveMode.UNLOCKED)))
        assertEquals(idle, LiveSyncService.computeNotificationState(baseEval(EffectiveMode.LOCK)))

        assertEquals(
            LiveSyncService.NotificationState(isFreeze = true, contentText = "All", endsAtEpochMs = 123_000L),
            LiveSyncService.computeNotificationState(
                baseEval(EffectiveMode.FREEZE, suspendAllUserApps = true, freezeEndsAtEpochMs = 123_000L)
            )
        )
        assertEquals(
            LiveSyncService.NotificationState(isFreeze = true, contentText = "Non-essential", endsAtEpochMs = 456_000L),
            LiveSyncService.computeNotificationState(
                baseEval(EffectiveMode.FREEZE, suspendNonEssential = true, freezeEndsAtEpochMs = 456_000L)
            )
        )
        assertEquals(
            LiveSyncService.NotificationState(isFreeze = true, contentText = "1 app", endsAtEpochMs = null),
            LiveSyncService.computeNotificationState(
                baseEval(EffectiveMode.FREEZE, desiredSuspendedPackages = setOf("com.a"), freezeEndsAtEpochMs = null)
            )
        )
        assertEquals(
            LiveSyncService.NotificationState(isFreeze = true, contentText = "3 apps", endsAtEpochMs = null),
            LiveSyncService.computeNotificationState(
                baseEval(
                    EffectiveMode.FREEZE,
                    desiredSuspendedPackages = setOf("com.a", "com.b", "com.c"),
                    freezeEndsAtEpochMs = null
                )
            )
        )
    }
}
