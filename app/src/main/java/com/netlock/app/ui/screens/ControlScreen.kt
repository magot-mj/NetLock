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
import androidx.compose.material.icons.rounded.CheckCircle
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
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel

private const val ADB_COMMAND =
    "adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ControlScreen(
    uiState: NetLockUiState,
    onEngageKillSwitch: (Int) -> Unit,
    onExtendKillSwitch: (Int) -> Unit,
    onRefreshStatus: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val eval = uiState.evaluation
    val isDeviceOwner = uiState.diagnostics.isDeviceOwner
    val ksActive = eval?.killSwitchActive == true
    val blockAll = eval?.blockAllInternet == true
    val activeSchedules = uiState.policy.schedules.filter { it.id in (eval?.activeScheduleIds ?: emptySet()) }

    var selectedMinutes by remember { mutableIntStateOf(60) }
    var customMinutesText by remember { mutableStateOf("") }
    var showConfirmKillSwitch by remember { mutableStateOf(false) }

    val effectiveDurationMinutes = customMinutesText.toIntOrNull()?.takeIf { it > 0 } ?: selectedMinutes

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
                containerColor = if (blockAll || !eval?.desiredSuspendedPackages.isNullOrEmpty()) {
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
                                !isDeviceOwner -> "Device Owner Not Provisioned"
                                blockAll -> "Internet Locked (Blackhole VPN)"
                                !eval?.desiredSuspendedPackages.isNullOrEmpty() ->
                                    "Focused Apps Suspended (${eval?.desiredSuspendedPackages?.size ?: 0})"
                                else -> "Internet Allowed"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Loosening Delay: ${DelayClassifier.formatMinutes(uiState.policy.delayMinutes)}" +
                                if (uiState.policy.pendingChanges.isNotEmpty()) {
                                    " • ${uiState.policy.pendingChanges.size} pending"
                                } else {
                                    ""
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (activeSchedules.isNotEmpty()) {
                    Text(
                        text = "Active Blackouts: " + activeSchedules.joinToString { it.name },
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
                        text = "Whole-Internet Kill Switch",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (ksActive && eval != null) {
                    val ks = uiState.policy.killSwitch
                    val totalMs = (ks?.durationMs ?: 1L).coerceAtLeast(1L)
                    val progress = (1f - (eval.killSwitchRemainingMs.toFloat() / totalMs.toFloat()))
                        .coerceIn(0f, 1f)

                    Text(
                        text = NetLockViewModel.formatCountdown(eval.killSwitchRemainingMs),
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

                    Text(
                        text = "No early unlock. Blackhole VPN + Private DNS lock remain enforced until 00:00:00 (tamper-resistant monotonic timer).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Text(
                        text = "Extend Lockout:",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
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
                } else {
                    Text(
                        text = "Instantly locks all IPv4/IPv6 internet access via Always-On Blackhole VPN and disables Private DNS for a fixed duration. Cannot be cancelled early.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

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
                            customMinutesText = input.filter { it.isDigit() }.take(4)
                        },
                        label = { Text("Custom minutes (optional)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = { showConfirmKillSwitch = true },
                        enabled = effectiveDurationMinutes >= 1,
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
                            text = "Engage Kill Switch (${DelayClassifier.formatMinutes(effectiveDurationMinutes)})",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Quick One UI Health Summary
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Enforcement Readiness",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                ReadinessRow("Device Owner DPC", uiState.diagnostics.isDeviceOwner)
                ReadinessRow("Unrestricted Battery", uiState.diagnostics.isIgnoringBatteryOptimizations)
                ReadinessRow("Exact Transition Alarms", uiState.diagnostics.canScheduleExactAlarms)
            }
        }
    }

    if (showConfirmKillSwitch) {
        AlertDialog(
            onDismissRequest = { showConfirmKillSwitch = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Engage Kill Switch?") },
            text = {
                Text(
                    "All internet access will be blocked for ${DelayClassifier.formatMinutes(effectiveDurationMinutes)}.\n\n" +
                        "There is NO early unlock, even if you reboot or change the system clock."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmKillSwitch = false
                        onEngageKillSwitch(effectiveDurationMinutes)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Lock Internet")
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
                text = "Samsung One UI Device Owner Setup",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = "NetLock requires Device Owner privilege to enforce Always-On Blackhole VPN, Private DNS locking, app suspension, and uninstall protection.\n\n" +
                    "1. Temporarily remove Google & Samsung accounts (and any Dual Messenger / Secure Folder users).\n" +
                    "2. Run via USB Debugging:",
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
                Text("Re-check Device Owner Status")
            }
        }
    }
}

@Composable
private fun ReadinessRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Text(
                text = if (ok) "Ready" else "Action needed",
                style = MaterialTheme.typography.labelMedium,
                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
    }
}
