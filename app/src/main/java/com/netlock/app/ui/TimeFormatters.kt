package com.netlock.app.ui

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

fun formatCountdown(remainingMs: Long): String {
    val totalSeconds = (remainingMs / 1_000L).coerceAtLeast(0L)
    val days = totalSeconds / 86_400L
    val rem = totalSeconds % 86_400L
    val hours = rem / 3600L
    val minutes = (rem % 3600L) / 60L
    val seconds = rem % 60L
    return if (days > 0L) {
        "%dd %02d:%02d:%02d".format(days, hours, minutes, seconds)
    } else {
        "%02d:%02d:%02d".format(hours, minutes, seconds)
    }
}

fun formatEffectiveTime(effectiveAtMs: Long, zoneId: ZoneId, nowEpochMs: Long): String {
    val effZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(effectiveAtMs), zoneId)
    val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowEpochMs), zoneId)
    return if (effZdt.toLocalDate() == nowZdt.toLocalDate()) {
        "%02d:%02d".format(effZdt.hour, effZdt.minute)
    } else {
        val day = effZdt.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US)
        "$day %02d:%02d".format(effZdt.hour, effZdt.minute)
    }
}

internal fun formatMinute(minuteOfDay: Int): String {
    val safe = Math.floorMod(minuteOfDay, 1440)
    return "%02d:%02d".format(safe / 60, safe % 60)
}
