package com.netlock.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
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
import java.time.ZoneId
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No schedules",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { Spacer(Modifier.height(4.dp)) }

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
                item { Spacer(Modifier.height(80.dp)) }
            }
        }

        FloatingActionButton(
            onClick = {
                editingSchedule = Schedule(
                    id = UUID.randomUUID().toString(),
                    name = "Bedtime Lock",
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
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Rounded.Add, contentDescription = "Add schedule")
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
            installedApps = uiState.installedApps,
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
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = schedule.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "[Group: $groupName]",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                if (isActiveNow) {
                    Text(
                        text = "ACTIVE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (isExpired) {
                    Text(
                        text = "EXPIRED",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.outline
                    )
                } else if (!schedule.enabled) {
                    Text(
                        text = "OFF",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
            Text(
                text = formatWindow(schedule.startMin, schedule.endMin),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = formatScheduleSummary(schedule, nowMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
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
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = schedule.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (isActiveNow) {
                            Text(
                                text = "ACTIVE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else if (isExpired) {
                            Text(
                                text = "EXPIRED",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                    Text(
                        text = formatWindow(schedule.startMin, schedule.endMin),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                }
                Switch(
                    checked = schedule.enabled,
                    onCheckedChange = onToggle
                )
            }

            Text(
                text = formatScheduleSummary(schedule, nowMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                if (isExpired) {
                    TextButton(onClick = { onToggle(true) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reactivate")
                    }
                }
                TextButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Edit")
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Delete")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleEditorDialog(
    initial: Schedule,
    original: Schedule?,
    policy: NetLockPolicy,
    nowMs: Long,
    installedApps: List<InstalledAppItem>,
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
    var blockAllInternet by remember { mutableStateOf(initial.blockAllInternet) }
    var allowEssentialApps by remember { mutableStateOf(initial.allowEssentialApps) }
    var suspendNonEssential by remember { mutableStateOf(initial.suspendNonEssential) }
    var blockedPackages by remember { mutableStateOf(initial.blockedPackages) }
    var expiryDays by remember { mutableIntStateOf(initialExpiryDays) }
    var customExpiryText by remember { mutableStateOf("") }
    var expiryTouched by remember { mutableStateOf(original == null) }
    var showAppPicker by remember { mutableStateOf(false) }

    val selectedExpiryDays = customExpiryText.toIntOrNull() ?: expiryDays
    val expiryValid = selectedExpiryDays in 1..MAX_SCHEDULE_EXPIRY_DAYS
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
        blockedPackages = blockedPackages,
        expiresAtMs = draftExpiresAtMs
    )

    val effectiveDelay = policy.effectiveDelayMinutes()
    val clock = remember(nowMs) {
        ClockSnapshot(nowMs, 0L, 0, ZoneId.systemDefault())
    }
    val isLoosening = original != null && !DelayClassifier.isScheduleStrictSuperset(original, draft)
    val lockedIn = original != null &&
        PolicyEvaluator.hasActiveLockIn(policy, PendingAction.LoosenSchedule(draft), clock)
    val willQueue = isLoosening && (effectiveDelay > 0 || lockedIn)

    val isValid = draft.name.isNotBlank() &&
        draft.daysOfWeek.isNotEmpty() &&
        (draft.blockAllInternet || draft.suspendNonEssential || draft.blockedPackages.isNotEmpty()) &&
        (!expiryTouched || expiryValid)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (original == null) "New Schedule" else "Edit Schedule") },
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
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Days", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DAY_LABELS.forEach { (isoDay, shortLabel) ->
                        val selected = isoDay in days
                        FilterChip(
                            selected = selected,
                            onClick = {
                                days = if (selected) days - isoDay else days + isoDay
                            },
                            label = { Text(shortLabel) }
                        )
                    }
                }

                TimeStepperRow(
                    label = "Start Time",
                    minuteOfDay = startMin,
                    onChange = { startMin = it }
                )

                TimeStepperRow(
                    label = "End Time" + if (startMin > endMin) " (next day)" else if (startMin == endMin) " (24h)" else "",
                    minuteOfDay = endMin,
                    onChange = { endMin = it }
                )

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Block internet", fontWeight = FontWeight.SemiBold)
                    Switch(
                        checked = blockAllInternet,
                        onCheckedChange = { blockAllInternet = it }
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = allowEssentialApps,
                        onClick = { allowEssentialApps = !allowEssentialApps },
                        enabled = blockAllInternet || suspendNonEssential,
                        label = { Text("Allow essential") }
                    )
                    FilterChip(
                        selected = suspendNonEssential,
                        onClick = { suspendNonEssential = !suspendNonEssential },
                        label = { Text("Suspend others") }
                    )
                }

                OutlinedButton(
                    onClick = { showAppPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Suspended apps (${blockedPackages.size})")
                }

                HorizontalDivider()

                Text("Expires in (days)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(7, 30, 60, 90).forEach { d ->
                        FilterChip(
                            selected = customExpiryText.isBlank() && selectedExpiryDays == d,
                            onClick = {
                                expiryDays = d
                                customExpiryText = ""
                                expiryTouched = true
                            },
                            label = { Text("${d}d") }
                        )
                    }
                }
                OutlinedTextField(
                    value = customExpiryText,
                    onValueChange = { input ->
                        customExpiryText = input.filter { it.isDigit() }.take(2)
                        expiryTouched = true
                    },
                    label = { Text("Custom days (1–$MAX_SCHEDULE_EXPIRY_DAYS)") },
                    singleLine = true,
                    isError = customExpiryText.isNotBlank() && !expiryValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                if (willQueue) {
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                if (lockedIn) {
                                    "Queued (active lock-in)"
                                } else {
                                    "Queued (${DelayClassifier.formatMinutes(effectiveDelay)} delay)"
                                }
                            )
                        }
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(draft) },
                enabled = isValid
            ) {
                Text(if (willQueue) "Queue" else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )

    if (showAppPicker) {
        AppPickerDialog(
            apps = installedApps,
            selected = blockedPackages,
            onDismiss = { showAppPicker = false },
            onConfirm = {
                blockedPackages = it
                showAppPicker = false
            }
        )
    }
}

private fun formatScheduleSummary(schedule: Schedule, nowMs: Long): String {
    val daysSummary = if (schedule.daysOfWeek.size == 7) {
        "Every day"
    } else {
        schedule.daysOfWeek.sorted().mapNotNull { DAY_SHORT_NAMES[it] }.joinToString(", ")
    }
    val parts = buildList {
        if (schedule.blockAllInternet) add("Internet")
        if ((schedule.blockAllInternet || schedule.suspendNonEssential) && !schedule.allowEssentialApps) {
            add("No essential")
        }
        if (schedule.suspendNonEssential) add("Suspend others")
        if (schedule.blockedPackages.isNotEmpty()) add("${schedule.blockedPackages.size} apps")
    }.joinToString(" + ")

    val expirySuffix = when {
        schedule.expiresAtMs <= 0L -> ""
        schedule.expiresAtMs <= nowMs -> " • Expired"
        else -> {
            val daysLeft = ((schedule.expiresAtMs - nowMs) + DAY_MS - 1) / DAY_MS
            " • Exp ${daysLeft}d"
        }
    }
    return "$daysSummary • $parts$expirySuffix"
}

@Composable
private fun TimeStepperRow(
    label: String,
    minuteOfDay: Int,
    onChange: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(formatMinute(minuteOfDay), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(-60 to "-1h", -15 to "-15m", 15 to "+15m", 60 to "+1h").forEach { (delta, text) ->
                OutlinedButton(
                    onClick = { onChange(Math.floorMod(minuteOfDay + delta, 1440)) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
fun AppPickerDialog(
    apps: List<InstalledAppItem>,
    selected: Set<String>,
    title: String = "Select Apps to Suspend",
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
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    placeholder = { Text("Search apps...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        val checked = app.packageName in working
                        val iconBitmap = remember(app.packageName) {
                            runCatching {
                                context.packageManager.getApplicationIcon(app.packageName)
                                    .toBitmap(width = 72, height = 72)
                                    .asImageBitmap()
                            }.getOrNull()
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    working = if (checked) working - app.packageName else working + app.packageName
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { isChecked ->
                                    working = if (isChecked) working + app.packageName else working - app.packageName
                                }
                            )
                            if (iconBitmap != null) {
                                Image(
                                    bitmap = iconBitmap,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .padding(end = 4.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(working) }) {
                Text("Done (${working.size})")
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
    return when {
        start == end -> "24 hours"
        start < end -> "${formatMinute(start)} – ${formatMinute(end)}"
        else -> "${formatMinute(start)} – ${formatMinute(end)} (+1d)"
    }
}
