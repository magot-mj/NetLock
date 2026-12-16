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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.netlock.app.BuildConfig
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.HardeningConfig
import com.netlock.app.model.PolicyScope
import com.netlock.app.model.PrivateDnsConfig
import com.netlock.app.model.PrivateDnsMode
import com.netlock.app.model.ScopedSetting
import com.netlock.app.ui.NetLockUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    uiState: NetLockUiState,
    onUpdateHardening: (HardeningConfig) -> Unit,
    onUpdatePrivateDns: (PrivateDnsConfig) -> Unit,
    onUpdateAllowedInternetApps: (Set<String>) -> Unit,
    onChangeSettingScope: (ScopedSetting, PolicyScope) -> Unit,
    onUpdateSyncConfig: (Boolean, String, String, String) -> Unit,
    onTestSyncConnection: (String, String) -> Unit,
    onSyncNow: () -> Unit,
    onRequestReleaseDeviceOwner: () -> Unit,
    onRefreshStatus: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val hardening = uiState.policy.hardening
    val savedDns = uiState.policy.privateDns
    val savedSync = uiState.policy.syncConfig

    var dnsMode by remember(savedDns) { mutableStateOf(savedDns.mode) }
    var dnsHost by remember(savedDns) { mutableStateOf(savedDns.hostname) }
    var syncEnabled by remember(savedSync.enabled) { mutableStateOf(savedSync.enabled) }
    var syncUrl by remember(savedSync.serverUrl) { mutableStateOf(savedSync.serverUrl) }
    var syncToken by remember(savedSync.authToken) { mutableStateOf(savedSync.authToken) }
    var syncDeviceName by remember(savedSync.deviceName) {
        mutableStateOf(savedSync.deviceName.ifBlank { Build.MODEL.orEmpty() })
    }
    var editingSync by remember(savedSync.enabled, savedSync.serverUrl) {
        mutableStateOf(!(savedSync.enabled && savedSync.serverUrl.isNotBlank()))
    }
    var showToken by remember { mutableStateOf(false) }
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
        // Tailscale Sync Card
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
                                onUpdateSyncConfig(false, syncUrl, syncToken, syncDeviceName)
                            }
                        }
                    )
                }

                Text(
                    text = "${savedSync.lastSyncStatus} • ${savedSync.deviceName.ifBlank { Build.MODEL.orEmpty() }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                if (!editingSync && savedSync.enabled && savedSync.serverUrl.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onSyncNow,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Sync Now")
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
                        label = { Text("Server URL (e.g. http://100.106.217.111:8765)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = syncToken,
                        onValueChange = { syncToken = it },
                        label = { Text("Bearer Token") },
                        singleLine = true,
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(
                                    imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showToken) "Hide token" else "Show token"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = syncDeviceName,
                        onValueChange = { syncDeviceName = it },
                        label = { Text("Device Name (e.g. Galaxy S23)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                onUpdateSyncConfig(syncEnabled, syncUrl, syncToken, syncDeviceName)
                                if (syncEnabled && syncUrl.isNotBlank()) editingSync = false
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                        OutlinedButton(
                            onClick = { onTestSyncConnection(syncUrl, syncToken) },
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

        // Essential Internet Apps Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Essential Internet Apps",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${uiState.policy.allowedInternetPackages.size} app(s) allowed during internet blackouts. Removing applies immediately; adding waits for delay.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ScopeSelectorRow(
                    currentScope = uiState.policy.allowedInternetAppsScope,
                    onSelectScope = { onChangeSettingScope(ScopedSetting.ALLOWED_INTERNET_APPS, it) }
                )
                OutlinedButton(
                    onClick = { showEssentialAppsPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Select Essential Apps (${uiState.policy.allowedInternetPackages.size})")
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
                        text = "Device Owner Anti-Bypass Hardening",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "Enabling a restriction applies immediately. Disabling a restriction waits for your delay (${DelayClassifier.formatMinutes(uiState.policy.delayMinutes)}).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ScopeSelectorRow(
                    currentScope = uiState.policy.hardeningScope,
                    onSelectScope = { onChangeSettingScope(ScopedSetting.HARDENING, it) }
                )

                HardeningToggle(
                    title = "Lock VPN Settings",
                    subtitle = "DISALLOW_CONFIG_VPN — always locked during blackouts; keep off if using Tailscale between blackouts",
                    checked = hardening.lockVpn,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockVpn = it)) }
                )
                HardeningToggle(
                    title = "Lock Private DNS Settings",
                    subtitle = "DISALLOW_CONFIG_PRIVATE_DNS",
                    checked = hardening.lockPrivateDns,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockPrivateDns = it)) }
                )
                HardeningToggle(
                    title = "Lock Date & Time",
                    subtitle = "Forces network auto-time (DISALLOW_CONFIG_DATE_TIME)",
                    checked = hardening.lockDateTime,
                    onCheckedChange = { onUpdateHardening(hardening.copy(lockDateTime = it)) }
                )
                HardeningToggle(
                    title = "Block Safe Mode Boot",
                    subtitle = "DISALLOW_SAFE_BOOT",
                    checked = hardening.blockSafeBoot,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockSafeBoot = it)) }
                )
                HardeningToggle(
                    title = "Block Adding Users / Profiles",
                    subtitle = "Prevents Secure Folder / Guest bypass (DISALLOW_ADD_USER)",
                    checked = hardening.blockAddUser,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockAddUser = it)) }
                )

                HorizontalDivider()

                HardeningToggle(
                    title = "Block USB Debugging (Opt-in)",
                    subtitle = "DISALLOW_DEBUGGING_FEATURES — keep off while testing via ADB",
                    checked = hardening.blockDebugging,
                    onCheckedChange = { onUpdateHardening(hardening.copy(blockDebugging = it)) }
                )
                HardeningToggle(
                    title = "Block Settings Factory Reset (Opt-in)",
                    subtitle = "DISALLOW_FACTORY_RESET",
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
                        text = "Private DNS (When Internet Allowed)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "During an active Kill Switch or Blackout, Private DNS is automatically forced Off. Outside blackouts, choose your baseline DNS policy:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ScopeSelectorRow(
                    currentScope = uiState.policy.privateDnsScope,
                    onSelectScope = { onChangeSettingScope(ScopedSetting.PRIVATE_DNS, it) }
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = dnsMode == PrivateDnsMode.SYSTEM_DEFAULT,
                        onClick = { dnsMode = PrivateDnsMode.SYSTEM_DEFAULT },
                        label = { Text("System Default") }
                    )
                    FilterChip(
                        selected = dnsMode == PrivateDnsMode.OFF,
                        onClick = { dnsMode = PrivateDnsMode.OFF },
                        label = { Text("Off") }
                    )
                    FilterChip(
                        selected = dnsMode == PrivateDnsMode.LOCKED_HOST,
                        onClick = { dnsMode = PrivateDnsMode.LOCKED_HOST },
                        label = { Text("Locked Hostname") }
                    )
                }

                if (dnsMode == PrivateDnsMode.LOCKED_HOST) {
                    OutlinedTextField(
                        value = dnsHost,
                        onValueChange = { dnsHost = it },
                        label = { Text("DNS-over-TLS hostname (e.g. family.cloudflare-dns.com)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Button(
                    onClick = {
                        onUpdatePrivateDns(PrivateDnsConfig(mode = dnsMode, hostname = dnsHost))
                    },
                    enabled = dnsMode != savedDns.mode ||
                        (dnsMode == PrivateDnsMode.LOCKED_HOST && dnsHost.trim() != savedDns.hostname),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Private DNS Policy")
                }
            }
        }

        // Samsung One UI Health & Battery Card (collapsed when all ready)
        val allOneUiReady = uiState.diagnostics.isIgnoringBatteryOptimizations &&
            uiState.diagnostics.canScheduleExactAlarms &&
            uiState.diagnostics.hasNotificationPermission

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Samsung One UI Reliability",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                if (allOneUiReady) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "One UI checks ready (Battery, Exact Alarms, Notifications)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                } else {
                    if (!uiState.diagnostics.isIgnoringBatteryOptimizations) {
                        DiagnosticActionRow(
                            icon = Icons.Rounded.BatteryChargingFull,
                            title = "Unrestricted Battery Usage",
                            status = "Restricted",
                            ok = false,
                            buttonLabel = "Configure",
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
                            title = "Exact Schedule Alarms",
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
                            title = "VPN Status Notification",
                            status = "Needed",
                            ok = false,
                            buttonLabel = "Grant",
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        )
                    }

                    Text(
                        text = "Tip: Also add NetLock to Settings → Device Care → Battery → Background usage limits → Never auto sleeping apps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Danger Zone: Release Device Owner
        if (uiState.diagnostics.isDeviceOwner) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Danger Zone",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        text = "To uninstall NetLock, you must first release Device Owner privilege. This requires waiting out your current delay (${DelayClassifier.formatMinutes(uiState.policy.delayMinutes)}) and cannot be started while a Kill Switch or Blackout is active.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    OutlinedButton(
                        onClick = { showReleaseDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Request Device Owner Release")
                    }
                }
            }
        }
        Text(
            text = "NetLock v${BuildConfig.VERSION_NAME} • ${if (BuildConfig.DEBUG) "DEBUG (testOnly)" else "RELEASE"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showEssentialAppsPicker) {
        AppPickerDialog(
            apps = uiState.installedApps,
            selected = uiState.policy.allowedInternetPackages,
            title = "Essential Internet Apps",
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
            title = { Text("Request Device Owner Release?") },
            text = {
                Text(
                    if (uiState.policy.delayMinutes > 0) {
                        "This will queue a Device Owner release request in the Pending tab for ${DelayClassifier.formatMinutes(uiState.policy.delayMinutes)}. Once the timer finishes, you can tap Confirm Release."
                    } else {
                        "Delay is currently 0m. This will unlock the Confirm Release button in the Pending tab immediately."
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
                    Text("Request Release")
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

@Composable
private fun HardeningToggle(
    title: String,
    subtitle: String,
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
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScopeSelectorRow(
    currentScope: PolicyScope,
    onSelectScope: (PolicyScope) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = currentScope == PolicyScope.LOCAL,
            onClick = { onSelectScope(PolicyScope.LOCAL) },
            label = { Text("This Device") }
        )
        FilterChip(
            selected = currentScope == PolicyScope.ALL_DEVICES,
            onClick = { onSelectScope(PolicyScope.ALL_DEVICES) },
            label = { Text("All Devices") }
        )
    }
}
