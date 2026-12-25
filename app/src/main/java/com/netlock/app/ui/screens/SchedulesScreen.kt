package com.netlock.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DAY_MS
import com.netlock.app.model.DEFAULT_SCHEDULE_EXPIRY_DAYS
import com.netlock.app.model.MAX_SCHEDULE_EXPIRY_DAYS
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.Schedule
import com.netlock.app.ui.InstalledAppItem
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.PresetRowWithCustom
import com.netlock.app.ui.components.TogglePill
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

private val DAY_LABELS = listOf(
    1 to "M",
    2 to "T",
    3 to "W",
    4 to "T",
    5 to "F",
    6 to "S",
    7 to "S"
)

private val DAY_SHORT_NAMES = mapOf(
    1 to "Mon",
    2 to "Tue",
    3 to "Wed",
    4 to "Thu",
    5 to "Fri",
    6 to "Sat",
    7 to "Sun"
)

private enum class TimeEditTarget { NONE, START, END }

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

@Composable
private fun ScheduleEditorDialog(
    initial: Schedule,
    original: Schedule?,
    policy: NetLockPolicy,
    nowMs: Long,
    onDismiss: () -> Unit,
    onSave: (Schedule) -> Unit
) {
    val initialExpiryDays = remember(initial.id, original?.expiresAtMs) {
        if (original != null && original.expiresAtMs > nowMs) {
            (((original.expiresAtMs - nowMs) + DAY_MS - 1) / DAY_MS).toInt()
                .coerceIn(1, MAX_SCHEDULE_EXPIRY_DAYS)
        } else {
            DEFAULT_SCHEDULE_EXPIRY_DAYS
        }
    }

    var name by remember { mutableStateOf(initial.name) }
    var days by remember { mutableStateOf(initial.daysOfWeek) }
    var startMin by remember { mutableIntStateOf(initial.startMin) }
    var endMin by remember { mutableIntStateOf(initial.endMin) }
    var activeTimeTarget by remember { mutableStateOf(TimeEditTarget.NONE) }
    var blockAllInternet by remember { mutableStateOf(initial.blockAllInternet) }
    var allowEssentialApps by remember { mutableStateOf(initial.allowEssentialApps) }
    var suspendNonEssential by remember { mutableStateOf(initial.suspendNonEssential) }
    var expiryDays by remember { mutableIntStateOf(initialExpiryDays) }
    var customExpiryText by remember { mutableStateOf("") }
    var expiryTouched by remember { mutableStateOf(original == null) }

    val customExpiryParsed = customExpiryText.toIntOrNull()
    val customExpiryValid = customExpiryText.isBlank() ||
        (customExpiryParsed != null && customExpiryParsed in 1..MAX_SCHEDULE_EXPIRY_DAYS)
    val selectedExpiryDays = customExpiryParsed ?: expiryDays
    val draftExpiresAtMs = if (expiryTouched || original == null) {
        nowMs + selectedExpiryDays.toLong() * DAY_MS
    } else {
        original.expiresAtMs
    }

    val draft = initial.copy(
        name = name.trim(),
        daysOfWeek = days,
        startMin = startMin,
        endMin = endMin,
        blockAllInternet = blockAllInternet,
        allowEssentialApps = allowEssentialApps,
        suspendNonEssential = suspendNonEssential,
        expiresAtMs = draftExpiresAtMs
    )

    val effectiveDelay = policy.effectiveDelayMinutes()
    val clock = remember(nowMs) {
        ClockSnapshot(nowMs, 0L, 0, ZoneId.systemDefault())
    }
    val isLoosening = original != null && !DelayClassifier.isScheduleStrictSuperset(original, draft)
    val lockInEndMs = if (original != null) {
        PolicyEvaluator.activeLockInEndMs(policy, PendingAction.LoosenSchedule(draft), clock)
    } else {
        0L
    }
    val lockedIn = lockInEndMs > nowMs
    val willQueue = isLoosening && (effectiveDelay > 0 || lockedIn)

    val confirmLabel = when {
        !willQueue -> "Save"
        lockedIn && lockInEndMs > nowMs + effectiveDelay.toLong() * 60_000L -> {
            val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(lockInEndMs), clock.zoneId)
            "At %02d:%02d".format(zdt.hour, zdt.minute)
        }
        else -> "Queue · ${DelayClassifier.formatMinutes(effectiveDelay)}"
    }

    val isValid = draft.name.isNotBlank() &&
        draft.daysOfWeek.isNotEmpty() &&
        (draft.blockAllInternet || draft.suspendNonEssential || draft.blockedPackages.isNotEmpty()) &&
        (!expiryTouched || customExpiryValid && selectedExpiryDays in 1..MAX_SCHEDULE_EXPIRY_DAYS)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                // Guaranteed single-row circular day toggles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DAY_LABELS.forEach { (isoDay, shortLabel) ->
                        val selected = isoDay in days
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                    else Color.Transparent
                                )
                                .then(
                                    if (!selected) {
                                        Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable {
                                    days = if (selected) days - isoDay else days + isoDay
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = shortLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }

                // Compact tappable time pills (stepper reveals only when tapped)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TimePill(
                        text = formatMinute(startMin),
                        selected = activeTimeTarget == TimeEditTarget.START,
                        onClick = {
                            activeTimeTarget = if (activeTimeTarget == TimeEditTarget.START) {
                                TimeEditTarget.NONE
                            } else {
                                TimeEditTarget.START
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Text("–", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TimePill(
                        text = formatMinute(endMin),
                        selected = activeTimeTarget == TimeEditTarget.END,
                        onClick = {
                            activeTimeTarget = if (activeTimeTarget == TimeEditTarget.END) {
                                TimeEditTarget.NONE
                            } else {
                                TimeEditTarget.END
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (activeTimeTarget != TimeEditTarget.NONE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(-60 to "-1h", -15 to "-15m", 15 to "+15m", 60 to "+1h").forEach { (delta, label) ->
                            OutlinedButton(
                                onClick = {
                                    if (activeTimeTarget == TimeEditTarget.START) {
                                        startMin = Math.floorMod(startMin + delta, 1440)
                                    } else {
                                        endMin = Math.floorMod(endMin + delta, 1440)
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(32.dp)
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Internet",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Switch(
                        checked = blockAllInternet,
                        onCheckedChange = { blockAllInternet = it }
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TogglePill(
                        label = "Essential",
                        selected = allowEssentialApps,
                        enabled = blockAllInternet || suspendNonEssential,
                        onClick = { allowEssentialApps = !allowEssentialApps }
                    )
                    TogglePill(
                        label = "Suspend",
                        selected = suspendNonEssential,
                        onClick = { suspendNonEssential = !suspendNonEssential }
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Text(
                    text = "Expires",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                PresetRowWithCustom(
                    presets = listOf(7, 30, 60, 90),
                    selectedPreset = selectedExpiryDays,
                    customText = customExpiryText,
                    onSelectPreset = {
                        expiryDays = it
                        customExpiryText = ""
                        expiryTouched = true
                    },
                    onCustomChange = {
                        customExpiryText = it
                        expiryTouched = true
                    },
                    unitSuffix = "d",
                    maxDigits = 2,
                    formatPreset = { "${it}d" },
                    customValid = customExpiryValid
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(draft) },
                enabled = isValid,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun TimePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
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
        if (schedule.blockAllInternet) add("Internet")
        if ((schedule.blockAllInternet || schedule.suspendNonEssential) && schedule.allowEssentialApps) {
            add("Essential")
        }
        if (schedule.suspendNonEssential) add("Suspend")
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

@Composable
fun AppPickerDialog(
    apps: List<InstalledAppItem>,
    selected: Set<String>,
    title: String,
    lockedPackages: Set<String> = emptySet(),
    headerContent: (@Composable () -> Unit)? = null,
    showAppList: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(selected) }

    val filtered = remember(apps, query) {
        if (query.isBlank()) apps
        else {
            val q = query.trim().lowercase()
            apps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                headerContent?.invoke()

                if (showAppList) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        leadingIcon = {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        placeholder = { Text("Search") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                    ) {
                        items(filtered, key = { it.packageName }) { app ->
                            val isLocked = app.packageName in lockedPackages
                            val checked = isLocked || app.packageName in working
                            val iconBitmap = remember(app.packageName) {
                                runCatching {
                                    context.packageManager.getApplicationIcon(app.packageName)
                                        .toBitmap(width = 64, height = 64)
                                        .asImageBitmap()
                                }.getOrNull()
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !isLocked) {
                                        working = if (app.packageName in working) {
                                            working - app.packageName
                                        } else {
                                            working + app.packageName
                                        }
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    enabled = !isLocked,
                                    onCheckedChange = { isChecked ->
                                        if (!isLocked) {
                                            working = if (isChecked) {
                                                working + app.packageName
                                            } else {
                                                working - app.packageName
                                            }
                                        }
                                    }
                                )
                                if (iconBitmap != null) {
                                    Image(
                                        bitmap = iconBitmap,
                                        contentDescription = null,
                                        modifier = Modifier.size(28.dp),
                                        alpha = if (isLocked) 0.5f else 1f
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isLocked) {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(working) },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (showAppList) "Done (${working.size})" else "Done")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun formatMinute(minuteOfDay: Int): String {
    val safe = Math.floorMod(minuteOfDay, 1440)
    return "%02d:%02d".format(safe / 60, safe % 60)
}

private fun formatWindow(start: Int, end: Int): String {
    return if (start == end) "24h" else "${formatMinute(start)} – ${formatMinute(end)}"
}
