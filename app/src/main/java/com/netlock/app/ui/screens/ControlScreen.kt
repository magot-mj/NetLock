package com.netlock.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.MAX_KILL_SWITCH_MINUTES
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel

private const val ADB_COMMAND =
    "adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ControlScreen(
    uiState: NetLockUiState,
    onEngageKillSwitch: (Int, Boolean, Boolean) -> Unit,
    onExtendKillSwitch: (Int) -> Unit,
    onTightenDisableEssential: () -> Unit,
    onTightenSuspendNonEssential: () -> Unit,
    onRefreshStatus: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val eval = uiState.evaluation
    val isDeviceOwner = uiState.diagnostics.isDeviceOwner
    val ksActive = eval?.killSwitchActive == true
    val blockAll = eval?.blockAllInternet == true
    val groupSnapshot = uiState.policy.groupSnapshot
    val activeLocalSchedules = uiState.policy.schedules.filter { it.id in (eval?.activeScheduleIds ?: emptySet()) }
    val activeGroupSchedules = groupSnapshot?.policy?.schedules?.values
        ?.filter { it.id in (eval?.activeGroupScheduleIds ?: emptySet()) }
        .orEmpty()

    val essentialPoolCount = (uiState.policy.allowedPackages +
        (groupSnapshot?.policy?.allowedPackages ?: emptySet())).size
    val effectiveDelay = eval?.effectiveDelayMinutes ?: uiState.policy.effectiveDelayMinutes()
    val pendingTotal = uiState.pendingWithRemaining.size + uiState.serverPending.size

    var selectedMinutes by remember { mutableIntStateOf(60) }
    var customMinutesText by remember { mutableStateOf("") }
    var allowEssentialApps by remember { mutableStateOf(true) }
    var suspendNonEssential by remember { mutableStateOf(false) }
    var showConfirmKillSwitch by remember { mutableStateOf(false) }

    val effectiveDurationMinutes = customMinutesText.toIntOrNull()?.takeIf { it > 0 } ?: selectedMinutes
    val durationValid = effectiveDurationMinutes in 1..MAX_KILL_SWITCH_MINUTES

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (!isDeviceOwner) {
            DeviceOwnerSetupCard(
                onCopyCommand = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("NetLock ADB Command", ADB_COMMAND))
                    onShowMessage("ADB command copied to clipboard.")
                },
                onRecheck = onRefreshStatus
            )
        }

        // Live Protection Status Card
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = if (blockAll || eval?.suspendNonEssential == true || !eval?.desiredSuspendedPackages.isNullOrEmpty()) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (blockAll) Icons.Rounded.Block else if (isDeviceOwner) Icons.Rounded.Shield else Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = if (blockAll) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                !isDeviceOwner -> "Setup Required"
                                blockAll -> "Internet Locked"
                                eval?.suspendNonEssential == true -> "Others Suspended"
                                !eval?.desiredSuspendedPackages.isNullOrEmpty() ->
                                    "Apps Suspended (${eval?.desiredSuspendedPackages?.size ?: 0})"
                                else -> "Unlocked"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        val groupLabel = if (groupSnapshot != null) " • [Group: ${groupSnapshot.groupName}]" else ""
                        val pendingLabel = if (pendingTotal > 0) " • $pendingTotal pending" else ""
                        Text(
                            text = "Delay: ${DelayClassifier.formatMinutes(effectiveDelay)}$pendingLabel$groupLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                val activeNames = buildList {
                    activeLocalSchedules.forEach { add(it.name) }
                    activeGroupSchedules.forEach { add("${it.name} (Group)") }
                }
                if (activeNames.isNotEmpty()) {
                    Text(
                        text = "Active: " + activeNames.joinToString(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // One-Tap Whole-Internet Kill Switch Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = if (ksActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Kill Switch",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (ksActive) {
                    val ks = uiState.policy.killSwitch
                    val totalMs = (ks?.durationMs ?: 1L).coerceAtLeast(1L)
                    val remainingMs = eval?.killSwitchRemainingMs ?: 0L
                    val progress = (1f - (remainingMs.toFloat() / totalMs.toFloat()))
                        .coerceIn(0f, 1f)

                    Text(
                        text = NetLockViewModel.formatCountdown(remainingMs),
                        style = MaterialTheme.typography.displayMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )

                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp),
                        color = MaterialTheme.colorScheme.error
                    )

                    val modeSummary = buildString {
                        if (ks?.allowEssentialApps == true && essentialPoolCount > 0) {
                            append("Essential allowed")
                        } else {
                            append("All blocked")
                        }
                        if (ks?.suspendNonEssential == true) append(" • Others suspended")
                        if (eval?.effectiveAllowLan == true) append(" • LAN on")
                    }
                    Text(
                        text = modeSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(15, 30, 60, 120).forEach { addMins ->
                            OutlinedButton(onClick = { onExtendKillSwitch(addMins) }) {
                                Text("+${DelayClassifier.formatMinutes(addMins)}")
                            }
                        }
                    }

                    // One-way tighten controls while Kill Switch is active
                    if ((ks?.allowEssentialApps == true && essentialPoolCount > 0) || ks?.suspendNonEssential != true) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (ks?.allowEssentialApps == true && essentialPoolCount > 0) {
                                OutlinedButton(onClick = onTightenDisableEssential) {
                                    Text("Block essential")
                                }
                            }
                            if (ks?.suspendNonEssential != true) {
                                OutlinedButton(onClick = onTightenSuspendNonEssential) {
                                    Text("Suspend others")
                                }
                            }
                        }
                    }
                } else {
                    val presets = listOf(15, 30, 60, 120, 240, 480)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presets.forEach { mins ->
                            FilterChip(
                                selected = customMinutesText.isBlank() && selectedMinutes == mins,
                                onClick = {
                                    selectedMinutes = mins
                                    customMinutesText = ""
                                },
                                label = { Text(DelayClassifier.formatMinutes(mins)) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = customMinutesText,
                        onValueChange = { input ->
                            customMinutesText = input.filter { it.isDigit() }.take(5)
                        },
                        label = { Text("Custom (min, max $MAX_KILL_SWITCH_MINUTES)") },
                        singleLine = true,
                        isError = customMinutesText.isNotBlank() && !durationValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (essentialPoolCount > 0) {
                            FilterChip(
                                selected = allowEssentialApps,
                                onClick = { allowEssentialApps = !allowEssentialApps },
                                label = { Text("Allow essential ($essentialPoolCount)") }
                            )
                        }
                        FilterChip(
                            selected = suspendNonEssential,
                            onClick = { suspendNonEssential = !suspendNonEssential },
                            label = { Text("Suspend others") }
                        )
                    }

                    Button(
                        onClick = { showConfirmKillSwitch = true },
                        enabled = durationValid,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Icon(Icons.Rounded.Lock, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Lock for ${DelayClassifier.formatMinutes(effectiveDurationMinutes)}",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        if (isDeviceOwner && (!uiState.diagnostics.isIgnoringBatteryOptimizations || !uiState.diagnostics.canScheduleExactAlarms)) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Text(
                        text = "Complete battery & alarm setup in Settings",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }

    if (showConfirmKillSwitch) {
        AlertDialog(
            onDismissRequest = { showConfirmKillSwitch = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Lock for ${DelayClassifier.formatMinutes(effectiveDurationMinutes)}?") },
            text = { Text("No early unlock.") },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmKillSwitch = false
                        onEngageKillSwitch(
                            effectiveDurationMinutes,
                            allowEssentialApps,
                            suspendNonEssential
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Lock")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmKillSwitch = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun DeviceOwnerSetupCard(
    onCopyCommand: () -> Unit,
    onRecheck: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Device Owner Required",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = "Remove accounts, then run via ADB:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = ADB_COMMAND,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onCopyCommand) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy ADB command")
                    }
                }
            }
            OutlinedButton(onClick = onRecheck) {
                Icon(Icons.Rounded.Refresh, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Recheck")
            }
        }
    }
}
