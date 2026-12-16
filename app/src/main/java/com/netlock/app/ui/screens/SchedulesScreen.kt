package com.netlock.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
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
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.BlackoutSchedule
import com.netlock.app.model.PolicyScope
import com.netlock.app.ui.InstalledAppItem
import com.netlock.app.ui.NetLockUiState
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
    onSaveSchedule: (BlackoutSchedule, isNew: Boolean) -> Unit,
    onToggleSchedule: (String, Boolean) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var editingSchedule by remember { mutableStateOf<BlackoutSchedule?>(null) }
    var editingIsNew by remember { mutableStateOf(false) }

    val activeIds = uiState.evaluation?.activeScheduleIds ?: emptySet()

    Box(modifier = modifier.fillMaxSize()) {
        if (uiState.policy.schedules.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No Blackout Windows Yet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Create recurring bedtime or focus schedules to lock internet access or suspend distracting apps.",
                    style = MaterialTheme.typography.bodyMedium,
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
                items(uiState.policy.schedules, key = { it.id }) { schedule ->
                    val isActiveNow = schedule.id in activeIds
                    ScheduleCard(
                        schedule = schedule,
                        isActiveNow = isActiveNow,
                        delayMinutes = uiState.policy.delayMinutes,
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
                editingSchedule = BlackoutSchedule(
                    id = UUID.randomUUID().toString(),
                    name = "Bedtime Lock",
                    enabled = true,
                    daysOfWeek = setOf(1, 2, 3, 4, 5, 6, 7),
                    startMinuteOfDay = 22 * 60 + 30,
                    endMinuteOfDay = 7 * 60,
                    blockAllInternet = true,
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
            delayMinutes = uiState.policy.delayMinutes,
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
private fun ScheduleCard(
    schedule: BlackoutSchedule,
    isActiveNow: Boolean,
    delayMinutes: Int,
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
                        }
                    }
                    Text(
                        text = formatWindow(schedule.startMinuteOfDay, schedule.endMinuteOfDay),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                }
                Switch(
                    checked = schedule.enabled,
                    onCheckedChange = onToggle
                )
            }

            val daysSummary = if (schedule.daysOfWeek.size == 7) {
                "Every day"
            } else {
                schedule.daysOfWeek.sorted().mapNotNull { DAY_SHORT_NAMES[it] }.joinToString(", ")
            }

            val scopeLabel = if (schedule.scope == PolicyScope.ALL_DEVICES) "All Devices" else "This Device"
            val scopeSummary = buildList {
                if (schedule.blockAllInternet) add("Whole Internet")
                if (schedule.blockedPackages.isNotEmpty()) add("${schedule.blockedPackages.size} suspended apps")
            }.joinToString(" + ")

            Text(
                text = "$daysSummary • $scopeSummary • $scopeLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Edit")
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (schedule.enabled && delayMinutes > 0) "Queue Delete" else "Delete"
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleEditorDialog(
    initial: BlackoutSchedule,
    original: BlackoutSchedule?,
    delayMinutes: Int,
    installedApps: List<InstalledAppItem>,
    onDismiss: () -> Unit,
    onSave: (BlackoutSchedule) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var days by remember { mutableStateOf(initial.daysOfWeek) }
    var startMin by remember { mutableIntStateOf(initial.startMinuteOfDay) }
    var endMin by remember { mutableIntStateOf(initial.endMinuteOfDay) }
    var blockAllInternet by remember { mutableStateOf(initial.blockAllInternet) }
    var blockedPackages by remember { mutableStateOf(initial.blockedPackages) }
    var scope by remember { mutableStateOf(initial.scope) }
    var showAppPicker by remember { mutableStateOf(false) }

    val draft = initial.copy(
        name = name.trim(),
        daysOfWeek = days,
        startMinuteOfDay = startMin,
        endMinuteOfDay = endMin,
        blockAllInternet = blockAllInternet,
        blockedPackages = blockedPackages,
        scope = scope
    )

    val willQueue = original != null &&
        delayMinutes > 0 &&
        !DelayClassifier.isScheduleStrictSuperset(original, draft)

    val isValid = draft.name.isNotBlank() &&
        draft.daysOfWeek.isNotEmpty() &&
        (draft.blockAllInternet || draft.blockedPackages.isNotEmpty())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (original == null) "New Blackout Schedule" else "Edit Blackout Schedule") },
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
                    label = { Text("Schedule name") },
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Block all internet", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Blackhole VPN + Private DNS lock",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = blockAllInternet,
                        onCheckedChange = { blockAllInternet = it }
                    )
                }

                OutlinedButton(
                    onClick = { showAppPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Suspended Apps (${blockedPackages.size} selected)")
                }

                Text("Sync Scope", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = scope == PolicyScope.LOCAL,
                        onClick = { scope = PolicyScope.LOCAL },
                        label = { Text("This Device") }
                    )
                    FilterChip(
                        selected = scope == PolicyScope.ALL_DEVICES,
                        onClick = { scope = PolicyScope.ALL_DEVICES },
                        label = { Text("All Devices") }
                    )
                }

                AssistChip(
                    onClick = {},
                    label = {
                        Text(
                            if (willQueue) {
                                "Loosening detected — will queue behind ${DelayClassifier.formatMinutes(delayMinutes)} delay"
                            } else {
                                "Tightening / new — applies immediately"
                            }
                        )
                    }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(draft) },
                enabled = isValid
            ) {
                Text(if (willQueue) "Queue Change" else "Save")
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
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text, style = MaterialTheme.typography.labelSmall)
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
