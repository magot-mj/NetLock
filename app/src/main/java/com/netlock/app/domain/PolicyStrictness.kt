package com.netlock.app.domain

import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Schedule
import com.netlock.app.model.SuspendMode

internal object PolicyStrictness {

    private const val MINUTES_PER_DAY = 1440
    private const val MINUTES_PER_WEEK = 7 * MINUTES_PER_DAY

    fun suspendModeRank(mode: SuspendMode): Int = when (mode) {
        SuspendMode.CUSTOM -> 0
        SuspendMode.NON_ESSENTIAL -> 1
        SuspendMode.ALL -> 2
    }

    fun maxSuspendMode(a: SuspendMode, b: SuspendMode): SuspendMode {
        return if (suspendModeRank(b) > suspendModeRank(a)) b else a
    }

    fun isDnsTighteningOrEqual(old: DnsConfig, updated: DnsConfig): Boolean {
        if (old == updated) return true
        return when (old.mode) {
            DnsMode.OFF -> updated.mode == DnsMode.SYSTEM_DEFAULT || updated.mode == DnsMode.LOCKED_HOST
            DnsMode.SYSTEM_DEFAULT -> updated.mode == DnsMode.LOCKED_HOST
            DnsMode.LOCKED_HOST -> false
        }
    }

    /**
     * Returns true iff [updated] enforces at least every restriction that [old] enforces
     * across every minute of the 7-day week (including essential-app, suspend-others, and expiry rules).
     */
    fun isScheduleStrictSuperset(old: Schedule, updated: Schedule): Boolean {
        if (!old.enabled) return true
        if (!updated.enabled) return false
        if (old.blockAllInternet && !updated.blockAllInternet) return false
        if (old.blockAllInternet && !old.allowEssentialApps && updated.allowEssentialApps) return false
        if (old.suspendNonEssential && !updated.suspendNonEssential) return false
        if (old.suspendNonEssential && suspendModeRank(updated.suspendScope) < suspendModeRank(old.suspendScope)) {
            return false
        }
        if (!updated.blockedPackages.containsAll(old.blockedPackages)) return false
        if (old.expiresAtMs == 0L && updated.expiresAtMs > 0L) return false
        if (old.expiresAtMs > 0L && updated.expiresAtMs > 0L && updated.expiresAtMs < old.expiresAtMs) {
            return false
        }

        for (weekMinute in 0 until MINUTES_PER_WEEK) {
            if (isActiveAtWeekMinute(old, weekMinute) && !isActiveAtWeekMinute(updated, weekMinute)) {
                return false
            }
        }
        return true
    }

    private fun isActiveAtWeekMinute(schedule: Schedule, weekMinute: Int): Boolean {
        if (!schedule.enabled || schedule.daysOfWeek.isEmpty()) return false
        val dayIndex = weekMinute / MINUTES_PER_DAY
        val minuteOfDay = weekMinute % MINUTES_PER_DAY
        val today = dayIndex + 1
        val yesterday = ((dayIndex + 6) % 7) + 1
        val start = schedule.startMin.coerceIn(0, MINUTES_PER_DAY - 1)
        val end = schedule.endMin.coerceIn(0, MINUTES_PER_DAY - 1)

        return when {
            start == end -> today in schedule.daysOfWeek
            start < end -> today in schedule.daysOfWeek && minuteOfDay in start until end
            else -> (today in schedule.daysOfWeek && minuteOfDay >= start) ||
                (yesterday in schedule.daysOfWeek && minuteOfDay < end)
        }
    }

    fun describeDns(config: DnsConfig): String = when (config.mode) {
        DnsMode.SYSTEM_DEFAULT -> "Default"
        DnsMode.OFF -> "Off"
        DnsMode.LOCKED_HOST -> config.hostname
    }

    fun formatMinutes(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }
}
