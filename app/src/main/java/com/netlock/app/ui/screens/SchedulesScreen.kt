package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.model.DAY_MS
import com.netlock.app.model.Schedule
import com.netlock.app.model.SuspendMode
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.formatMinute
import java.util.UUID

private val DAY_SHORT_NAMES = mapOf(
    1 to "Mon",
    2 to "Tue",
    3 to "Wed",
    4 to "Thu",
    5 to "Fri",
    6 to "Sat",
    7 to "Sun"
)

@Composable
fun SchedulesScreen(
    uiState: NetLockUiState,
    onSaveSchedule: (Schedule, isNew: Boolean) -> Unit,
    onToggleSchedule: (String, Boolean) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var editingSchedule by remember { mutableStateOf<Schedule?>(null) }
    var editingIsNew by remember { mutableStateOf(false) }

    val activeIds = uiState.evaluation?.activeScheduleIds ?: emptySet()
    val activeGroupIds = uiState.evaluation?.activeGroupScheduleIds ?: emptySet()
    val groupSnapshot = uiState.policy.groupSnapshot
    val groupSchedules = remember(groupSnapshot) {
        groupSnapshot?.policy?.schedules?.values?.sortedBy { it.name.lowercase() }.orEmpty()
    }
    val nowMs = uiState.nowEpochMs

    Box(modifier = modifier.fillMaxSize()) {
        if (uiState.policy.schedules.isEmpty() && groupSchedules.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No schedules",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item { Spacer(Modifier.height(6.dp)) }

                if (groupSchedules.isNotEmpty() && groupSnapshot != null) {
                    items(groupSchedules, key = { "group:${it.id}" }) { schedule ->
                        GroupScheduleCard(
                            schedule = schedule,
                            groupName = groupSnapshot.groupName,
                            isActiveNow = schedule.id in activeGroupIds,
                            nowMs = nowMs
                        )
                    }
                }

                items(uiState.policy.schedules, key = { it.id }) { schedule ->
                    val isActiveNow = schedule.id in activeIds
                    val isExpired = !schedule.enabled && schedule.expiresAtMs in 1..nowMs
                    ScheduleCard(
                        schedule = schedule,
                        isActiveNow = isActiveNow,
                        isExpired = isExpired,
                        nowMs = nowMs,
                        onToggle = { enabled -> onToggleSchedule(schedule.id, enabled) },
                        onEdit = {
                            editingSchedule = schedule
                            editingIsNew = false
                        },
                        onDelete = { onDeleteSchedule(schedule.id) }
                    )
                }
                item { Spacer(Modifier.height(76.dp)) }
            }
        }

        FloatingActionButton(
            onClick = {
                editingSchedule = Schedule(
                    id = UUID.randomUUID().toString(),
                    name = "",
                    enabled = true,
                    daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
                    startMin = 22 * 60 + 30,
                    endMin = 7 * 60,
                    blockAllInternet = true,
                    allowEssentialApps = true,
                    suspendNonEssential = false,
                    blockedPackages = emptySet()
                )
                editingIsNew = true
            },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .size(48.dp)
        ) {
            Icon(Icons.Rounded.Add, contentDescription = "Add")
        }
    }

    val currentEdit = editingSchedule
    if (currentEdit != null) {
        val original = if (editingIsNew) null else uiState.policy.schedules.find { it.id == currentEdit.id }
        ScheduleEditorDialog(
            initial = currentEdit,
            original = original,
            policy = uiState.policy,
            nowMs = nowMs,
            onDismiss = { editingSchedule = null },
            onSave = { saved ->
                editingSchedule = null
                onSaveSchedule(saved, editingIsNew)
            }
        )
    }
}

@Composable
private fun GroupScheduleCard(
    schedule: Schedule,
    groupName: String,
    isActiveNow: Boolean,
    nowMs: Long
) {
    val isExpired = !schedule.enabled && schedule.expiresAtMs in 1..nowMs
    MinimalCard(verticalSpacing = 4.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = schedule.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                text = groupName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
            )
            if (isActiveNow) {
                Text(
                    text = "ACTIVE",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error
                )
            } else if (isExpired) {
                Text(
                    text = "EXPIRED",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
        Text(
            text = formatWindow(schedule.startMin, schedule.endMin),
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = formatScheduleSummary(schedule, nowMs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ScheduleCard(
    schedule: Schedule,
    isActiveNow: Boolean,
    isExpired: Boolean,
    nowMs: Long,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    MinimalCard(verticalSpacing = 4.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = schedule.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (isActiveNow) {
                        Text(
                            text = "ACTIVE",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (isExpired) {
                        Text(
                            text = "EXPIRED",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
                Text(
                    text = formatWindow(schedule.startMin, schedule.endMin),
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium
                )
            }
            Switch(
                checked = schedule.enabled,
                onCheckedChange = onToggle
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = formatScheduleSummary(schedule, nowMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (isExpired) {
                IconButton(onClick = { onToggle(true) }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = "Reactivate",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Rounded.Edit,
                    contentDescription = "Edit",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = "Delete",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatScheduleSummary(schedule: Schedule, nowMs: Long): String {
    val sortedDays = schedule.daysOfWeek.sorted()
    val daysSummary = when (sortedDays) {
        listOf(1, 2, 3, 4, 5, 6, 7) -> "Daily"
        listOf(1, 2, 3, 4, 5) -> "Weekdays"
        listOf(6, 7) -> "Weekends"
        else -> sortedDays.mapNotNull { DAY_SHORT_NAMES[it] }.joinToString(" ")
    }

    val parts = buildList {
        add(daysSummary)
        when {
            schedule.blockAllInternet && schedule.suspendNonEssential && !schedule.allowEssentialApps -> add("Blackout")
            schedule.blockAllInternet && schedule.suspendNonEssential -> {
                add("Focus")
                add("Essential")
            }
            schedule.blockAllInternet && schedule.allowEssentialApps -> {
                add("Lock")
                add("Essential")
            }
            schedule.blockAllInternet -> add("Lock")
            schedule.suspendNonEssential -> add("Freeze")
        }
        if (schedule.suspendNonEssential) {
            when (schedule.suspendScope) {
                SuspendMode.ALL -> add("All")
                SuspendMode.NON_ESSENTIAL -> add("Non-essential")
                SuspendMode.CUSTOM -> Unit
            }
        }
        if (schedule.blockedPackages.isNotEmpty()) {
            val n = schedule.blockedPackages.size
            add(if (n == 1) "1 app" else "$n apps")
        }
        if (schedule.expiresAtMs > nowMs) {
            val daysLeft = ((schedule.expiresAtMs - nowMs) + DAY_MS - 1) / DAY_MS
            add("${daysLeft}d")
        }
    }
    return parts.joinToString(" · ")
}

private fun formatWindow(start: Int, end: Int): String {
    return if (start == end) "24h" else "${formatMinute(start)} – ${formatMinute(end)}"
}
