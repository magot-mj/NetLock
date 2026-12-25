package com.netlock.app.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.netlock.app.BuildConfig
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening
import com.netlock.app.ui.NetLockUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: NetLockUiState,
    onUpdateHardening: (Hardening) -> Unit,
    onUpdateAllowLan: (Boolean) -> Unit,
    onUpdatePrivateDns: (DnsConfig) -> Unit,
    onUpdateAllowedInternetApps: (Set<String>) -> Unit,
    onUpdateSyncConfig: (Boolean, String, String) -> Unit,
    onTestSyncConnection: (String) -> Unit,
    onSyncNow: () -> Unit,
    onRequestReleaseDeviceOwner: () -> Unit,
    onRefreshStatus: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val hardening = uiState.policy.hardening
    val groupSnapshot = uiState.policy.groupSnapshot
    val groupHardening = groupSnapshot?.policy?.hardening
    val groupAppsCount = groupSnapshot?.policy?.allowedPackages?.size ?: 0
    val combinedAppsCount = (uiState.policy.allowedPackages +
        (groupSnapshot?.policy?.allowedPackages ?: emptySet())).size
    val savedDns = uiState.policy.dns
    val effectiveDns = uiState.evaluation?.effectiveDns ?: savedDns
    val savedSync = uiState.policy.syncConfig
    val effectiveDelay = uiState.evaluation?.effectiveDelayMinutes ?: uiState.policy.effectiveDelayMinutes()

    var dnsMode by remember(savedDns) { mutableStateOf(savedDns.mode) }
    var dnsHost by remember(savedDns) { mutableStateOf(savedDns.hostname) }
    var syncEnabled by remember(savedSync.enabled) { mutableStateOf(savedSync.enabled) }
    var syncUrl by remember(savedSync.serverUrl) { mutableStateOf(savedSync.serverUrl) }
    var syncDeviceName by remember(savedSync.deviceName) {
        mutableStateOf(savedSync.deviceName.ifBlank { Build.MODEL.orEmpty() })
    }
    var editingSync by remember(savedSync.enabled, savedSync.serverUrl) {
        mutableStateOf(!(savedSync.enabled && savedSync.serverUrl.isNotBlank()))
    }
    var showEssentialAppsPicker by remember { mutableStateOf(false) }
    var showReleaseDialog by remember { mutableStateOf(false) }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        onRefreshStatus()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Tailscale Sync Card (pull-only v2 groups)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Sync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "Tailscale Sync",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Switch(
                        checked = syncEnabled,
                        onCheckedChange = {
                            syncEnabled = it
                            if (!it && savedSync.enabled) {
                                onUpdateSyncConfig(false, syncUrl, syncDeviceName)
                            }
                        }
                    )
                }

                Text(
                    text = savedSync.lastSyncStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                if (groupSnapshot != null) {
                    Text(
                        text = "Group: ${groupSnapshot.groupName} • rev ${groupSnapshot.groupRevision}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (!editingSync && savedSync.enabled && savedSync.serverUrl.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onSyncNow,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Sync")
                        }
                        OutlinedButton(
                            onClick = { editingSync = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Edit, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Edit")
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = syncUrl,
                        onValueChange = { syncUrl = it },
                        label = { Text("Server URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = syncDeviceName,
                        onValueChange = { syncDeviceName = it },
                        label = { Text("Device name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                onUpdateSyncConfig(syncEnabled, syncUrl, syncDeviceName)
                                if (syncEnabled && syncUrl.isNotBlank()) editingSync = false
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                        OutlinedButton(
                            onClick = { onTestSyncConnection(syncUrl) },
                            enabled = syncUrl.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test")
                        }
                        if (savedSync.enabled && savedSync.serverUrl.isNotBlank()) {
                            OutlinedButton(
                                onClick = onSyncNow,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Sync")
                            }
                        }
                    }
                }
            }
        }

        // Essential Apps Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Essential Apps",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "$combinedAppsCount allowed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (groupSnapshot != null && groupAppsCount > 0) {
                    Text(
                        text = "[Group: ${groupSnapshot.groupName}] includes $groupAppsCount app(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                OutlinedButton(
                    onClick = { showEssentialAppsPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Choose Local Apps (${uiState.policy.allowedPackages.size})")
                }
            }
        }

        // Device Owner Hardening Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        text = "Hardening",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                HardeningToggle(
                    title = "Allow LAN during lock",
                    subtitle = if (groupSnapshot?.policy?.allowLan == true) {
                        "Allowed by group"
                    } else {
                        "Keep RFC 1918 & local mDNS"
                    },
                    checked = uiState.policy.allowLan,
                    onCheckedChange = onUpdateAllowLan
                )

                HorizontalDivider()

                HardeningToggle(
                    title = "Lock VPN settings",
                    subtitle = if (groupHardening?.lockVpn == true) "Enforced by group" else "Keep off for Tailscale",
                    checked = hardening.lockVpn,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockVpn = it)) }
                )
                HardeningToggle(
                    title = "Lock Private DNS",
                    subtitle = if (groupHardening?.lockPrivateDns == true) "Enforced by group" else null,
                    checked = hardening.lockPrivateDns,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockPrivateDns = it)) }
                )
                HardeningToggle(
                    title = "Lock Date & Time",
                    subtitle = if (groupHardening?.lockDateTime == true) "Enforced by group" else null,
                    checked = hardening.lockDateTime,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockDateTime = it)) }
                )
                HardeningToggle(
                    title = "Block Safe Mode",
                    subtitle = if (groupHardening?.blockSafeBoot == true) "Enforced by group" else null,
                    checked = hardening.blockSafeBoot,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockSafeBoot = it)) }
                )
                HardeningToggle(
                    title = "Block New Users",
                    subtitle = if (groupHardening?.blockAddUser == true) "Enforced by group" else null,
                    checked = hardening.blockAddUser,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockAddUser = it)) }
                )

                HorizontalDivider()

                HardeningToggle(
                    title = "Block USB Debugging",
                    subtitle = if (groupHardening?.blockDebugging == true) "Enforced by group" else null,
                    checked = hardening.blockDebugging,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockDebugging = it)) }
                )
                HardeningToggle(
                    title = "Block Factory Reset",
                    subtitle = if (groupHardening?.blockFactoryReset == true) "Enforced by group" else null,
                    checked = hardening.blockFactoryReset,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockFactoryReset = it)) }
                )
            }
        }

        // Private DNS Policy Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.Dns, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        text = "Private DNS",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (effectiveDns != savedDns) {
                    Text(
                        text = "Effective: ${describeDnsLabel(effectiveDns)} (Group)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = dnsMode == DnsMode.SYSTEM_DEFAULT,
                        onClick = { dnsMode = DnsMode.SYSTEM_DEFAULT },
                        label = { Text("Default") }
                    )
                    FilterChip(
                        selected = dnsMode == DnsMode.OFF,
                        onClick = { dnsMode = DnsMode.OFF },
                        label = { Text("Off") }
                    )
                    FilterChip(
                        selected = dnsMode == DnsMode.LOCKED_HOST,
                        onClick = { dnsMode = DnsMode.LOCKED_HOST },
                        label = { Text("Custom") }
                    )
                }

                if (dnsMode == DnsMode.LOCKED_HOST) {
                    OutlinedTextField(
                        value = dnsHost,
                        onValueChange = { dnsHost = it },
                        label = { Text("Hostname") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Button(
                    onClick = {
                        onUpdatePrivateDns(DnsConfig(mode = dnsMode, hostname = dnsHost))
                    },
                    enabled = dnsMode != savedDns.mode ||
                        (dnsMode == DnsMode.LOCKED_HOST && dnsHost.trim() != savedDns.hostname),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save")
                }
            }
        }

        // Permissions Needed (hidden once all granted)
        val allOneUiReady = uiState.diagnostics.isIgnoringBatteryOptimizations &&
            uiState.diagnostics.canScheduleExactAlarms &&
            uiState.diagnostics.hasNotificationPermission

        if (!allOneUiReady) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Permissions Needed",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    if (!uiState.diagnostics.isIgnoringBatteryOptimizations) {
                        DiagnosticActionRow(
                            icon = Icons.Rounded.BatteryChargingFull,
                            title = "Unrestricted Battery",
                            status = "Restricted",
                            ok = false,
                            buttonLabel = "Fix",
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(intent) }.onFailure {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            }
                        )
                    }

                    if (!uiState.diagnostics.canScheduleExactAlarms) {
                        DiagnosticActionRow(
                            icon = Icons.Rounded.Alarm,
                            title = "Exact Alarms",
                            status = "Needed",
                            ok = false,
                            buttonLabel = "Allow",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    val intent = Intent(
                                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    runCatching { context.startActivity(intent) }
                                }
                            }
                        )
                    }

                    if (!uiState.diagnostics.hasNotificationPermission) {
                        DiagnosticActionRow(
                            icon = Icons.Rounded.Notifications,
                            title = "Notifications",
                            status = "Needed",
                            ok = false,
                            buttonLabel = "Allow",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        )
                    }
                }
            }
        }

        // Release Device Owner
        if (uiState.diagnostics.isDeviceOwner) {
            OutlinedButton(
                onClick = { showReleaseDialog = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Release Device Owner")
            }
        }
        Text(
            text = if (BuildConfig.DEBUG) "v${BuildConfig.VERSION_NAME} • debug" else "v${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showEssentialAppsPicker) {
        AppPickerDialog(
            apps = uiState.installedApps,
            selected = uiState.policy.allowedPackages,
            title = "Essential Apps",
            onDismiss = { showEssentialAppsPicker = false },
            onConfirm = {
                showEssentialAppsPicker = false
                onUpdateAllowedInternetApps(it)
            }
        )
    }

    if (showReleaseDialog) {
        AlertDialog(
            onDismissRequest = { showReleaseDialog = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Release Device Owner?") },
            text = {
                Text(
                    if (effectiveDelay > 0) {
                        "Queues release (${DelayClassifier.formatMinutes(effectiveDelay)})."
                    } else {
                        "Unlocks release immediately."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showReleaseDialog = false
                        onRequestReleaseDeviceOwner()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Request")
                }
            },
            dismissButton = {
                TextButton(onClick = { showReleaseDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

private fun describeDnsLabel(config: DnsConfig): String = when (config.mode) {
    DnsMode.SYSTEM_DEFAULT -> "Default"
    DnsMode.OFF -> "Off"
    DnsMode.LOCKED_HOST -> config.hostname
}

@Composable
private fun HardeningToggle(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun DiagnosticActionRow(
    icon: ImageVector,
    title: String,
    status: String,
    ok: Boolean,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            }
        }
        if (!ok) {
            OutlinedButton(onClick = onClick) {
                Text(buttonLabel)
            }
        }
    }
}
