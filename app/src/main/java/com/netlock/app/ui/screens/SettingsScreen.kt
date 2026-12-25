package com.netlock.app.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import com.netlock.app.model.SuspendMode
import com.netlock.app.ui.InstalledAppItem
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.TogglePill

@Composable
fun SettingsScreen(
    uiState: NetLockUiState,
    onUpdateHardening: (Hardening) -> Unit,
    onUpdateAllowLan: (Boolean) -> Unit,
    onUpdatePrivateDns: (DnsConfig) -> Unit,
    onUpdateAllowedInternetApps: (Set<String>) -> Unit,
    onUpdateSuspendPolicy: (SuspendMode, Set<String>) -> Unit,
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
    val groupName = groupSnapshot?.groupName.orEmpty()
    val groupHardening = groupSnapshot?.policy?.hardening
    val groupAllowLan = groupSnapshot?.policy?.allowLan == true
    val groupEssentialPkgs = groupSnapshot?.policy?.allowedPackages ?: emptySet()
    val groupBlockedPkgs = remember(groupSnapshot) {
        groupSnapshot?.policy?.schedules?.values?.flatMap { it.blockedPackages }?.toSet() ?: emptySet()
    }
    val savedDns = uiState.policy.dns
    val effectiveDns = uiState.evaluation?.effectiveDns ?: savedDns
    val savedSync = uiState.policy.syncConfig
    val effectiveDelay = uiState.evaluation?.effectiveDelayMinutes ?: uiState.policy.effectiveDelayMinutes()

    var dnsCustomExpanded by remember(savedDns.mode) { mutableStateOf(savedDns.mode == DnsMode.LOCKED_HOST) }
    var dnsHost by remember(savedDns) { mutableStateOf(savedDns.hostname) }
    var syncEnabled by remember(savedSync.enabled) { mutableStateOf(savedSync.enabled) }
    var syncUrl by remember(savedSync.serverUrl) { mutableStateOf(savedSync.serverUrl) }
    var syncDeviceName by remember(savedSync.deviceName) { mutableStateOf(savedSync.deviceName) }
    var editingSync by remember(savedSync.enabled, savedSync.serverUrl) {
        mutableStateOf(!(savedSync.enabled && savedSync.serverUrl.isNotBlank()))
    }
    var showEssentialDialog by remember { mutableStateOf(false) }
    var showSuspendDialog by remember { mutableStateOf(false) }
    var showReleaseDialog by remember { mutableStateOf(false) }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        onRefreshStatus()
    }

    val isSyncPaused = savedSync.lastSyncStatus.startsWith("Paused", ignoreCase = true)
    val syncLeftStatus = when {
        groupSnapshot != null -> "${groupSnapshot.groupName} · ${groupSnapshot.groupRevision}"
        !savedSync.enabled -> "Disabled"
        savedSync.lastSyncStatus.startsWith("Error", ignoreCase = true) -> savedSync.lastSyncStatus
        else -> ""
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Tailscale Sync Card
        MinimalCard(verticalSpacing = 10.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Rounded.Sync,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Tailscale Sync",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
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

            if (syncLeftStatus.isNotBlank() || isSyncPaused) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = syncLeftStatus,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isSyncPaused) {
                        Text(
                            text = "Paused",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            if (!editingSync && savedSync.enabled && savedSync.serverUrl.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSyncNow,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Sync", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { editingSync = true },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Edit", style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else {
                OutlinedTextField(
                    value = syncUrl,
                    onValueChange = { syncUrl = it },
                    label = { Text("Server") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = syncDeviceName,
                    onValueChange = { syncDeviceName = it },
                    label = { Text("Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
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
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Save", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { onTestSyncConnection(syncUrl) },
                        enabled = syncUrl.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Test", style = MaterialTheme.typography.labelMedium)
                    }
                    if (savedSync.enabled && savedSync.serverUrl.isNotBlank()) {
                        OutlinedButton(
                            onClick = onSyncNow,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                        ) {
                            Text("Sync", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // Unified Essential & Suspend Apps Card
        MinimalCard(verticalSpacing = 8.dp) {
            AppSummaryRow(
                title = "Essential",
                onEdit = { showEssentialDialog = true }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            AppSummaryRow(
                title = "Suspend",
                onEdit = { showSuspendDialog = true }
            )
        }

        // Locks Card (Hardening + Allow LAN)
        MinimalCard(verticalSpacing = 6.dp) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(bottom = 2.dp)
            ) {
                Icon(
                    Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Locks",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            LockToggleRow(
                title = "Allow LAN",
                checked = if (groupAllowLan) true else uiState.policy.allowLan,
                enabled = !groupAllowLan,
                groupLabel = if (groupAllowLan) groupName else null,
                onCheckedChange = onUpdateAllowLan
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            LockToggleRow(
                title = "Lock VPN",
                checked = if (groupHardening?.lockVpn == true) true else hardening.lockVpn,
                enabled = groupHardening?.lockVpn != true,
                groupLabel = if (groupHardening?.lockVpn == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(lockVpn = it)) }
            )
            LockToggleRow(
                title = "Private DNS",
                checked = if (groupHardening?.lockPrivateDns == true) true else hardening.lockPrivateDns,
                enabled = groupHardening?.lockPrivateDns != true,
                groupLabel = if (groupHardening?.lockPrivateDns == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(lockPrivateDns = it)) }
            )
            LockToggleRow(
                title = "Date & Time",
                checked = if (groupHardening?.lockDateTime == true) true else hardening.lockDateTime,
                enabled = groupHardening?.lockDateTime != true,
                groupLabel = if (groupHardening?.lockDateTime == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(lockDateTime = it)) }
            )
            LockToggleRow(
                title = "Safe Mode",
                checked = if (groupHardening?.blockSafeBoot == true) true else hardening.blockSafeBoot,
                enabled = groupHardening?.blockSafeBoot != true,
                groupLabel = if (groupHardening?.blockSafeBoot == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(blockSafeBoot = it)) }
            )
            LockToggleRow(
                title = "New Users",
                checked = if (groupHardening?.blockAddUser == true) true else hardening.blockAddUser,
                enabled = groupHardening?.blockAddUser != true,
                groupLabel = if (groupHardening?.blockAddUser == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(blockAddUser = it)) }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            LockToggleRow(
                title = "USB Debugging",
                checked = if (groupHardening?.blockDebugging == true) true else hardening.blockDebugging,
                enabled = groupHardening?.blockDebugging != true,
                groupLabel = if (groupHardening?.blockDebugging == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(blockDebugging = it)) }
            )
            LockToggleRow(
                title = "Factory Reset",
                checked = if (groupHardening?.blockFactoryReset == true) true else hardening.blockFactoryReset,
                enabled = groupHardening?.blockFactoryReset != true,
                groupLabel = if (groupHardening?.blockFactoryReset == true) groupName else null,
                onCheckedChange = { onUpdateHardening(hardening.copy(blockFactoryReset = it)) }
            )
        }

        // Private DNS Card (instant apply for Default/Off; Custom reveals host + Save)
        MinimalCard(verticalSpacing = 10.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Private DNS",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (effectiveDns != savedDns && groupName.isNotBlank()) {
                    Text(
                        text = "$groupName: ${describeDnsLabel(effectiveDns)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TogglePill(
                    label = "Default",
                    selected = !dnsCustomExpanded && savedDns.mode == DnsMode.SYSTEM_DEFAULT,
                    onClick = {
                        dnsCustomExpanded = false
                        onUpdatePrivateDns(DnsConfig(DnsMode.SYSTEM_DEFAULT, ""))
                    },
                    modifier = Modifier.weight(1f)
                )
                TogglePill(
                    label = "Off",
                    selected = !dnsCustomExpanded && savedDns.mode == DnsMode.OFF,
                    onClick = {
                        dnsCustomExpanded = false
                        onUpdatePrivateDns(DnsConfig(DnsMode.OFF, ""))
                    },
                    modifier = Modifier.weight(1f)
                )
                TogglePill(
                    label = "Custom",
                    selected = dnsCustomExpanded,
                    onClick = { dnsCustomExpanded = true },
                    modifier = Modifier.weight(1f)
                )
            }

            if (dnsCustomExpanded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = dnsHost,
                        onValueChange = { dnsHost = it },
                        label = { Text("Hostname") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            onUpdatePrivateDns(DnsConfig(DnsMode.LOCKED_HOST, dnsHost))
                        },
                        enabled = dnsHost.trim().isNotBlank() &&
                            (savedDns.mode != DnsMode.LOCKED_HOST || dnsHost.trim() != savedDns.hostname),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.height(40.dp)
                    ) {
                        Text("Save", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Permissions Needed (hidden once all granted)
        val allOneUiReady = uiState.diagnostics.isIgnoringBatteryOptimizations &&
            uiState.diagnostics.canScheduleExactAlarms &&
            uiState.diagnostics.hasNotificationPermission

        if (!allOneUiReady) {
            MinimalCard(verticalSpacing = 8.dp) {
                Text(
                    text = "Permissions Needed",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                if (!uiState.diagnostics.isIgnoringBatteryOptimizations) {
                    DiagnosticActionRow(
                        icon = Icons.Rounded.BatteryChargingFull,
                        title = "Unrestricted Battery",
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

        // Release Device Owner (stands out cleanly at bottom)
        if (uiState.diagnostics.isDeviceOwner) {
            OutlinedButton(
                onClick = { showReleaseDialog = true },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            ) {
                Text(
                    text = "Release Device Owner",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Text(
            text = if (BuildConfig.DEBUG) "v${BuildConfig.VERSION_NAME} · debug" else "v${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp)
        )
    }

    if (showEssentialDialog) {
        val localCount = uiState.policy.allowedPackages.size
        val groupCount = groupEssentialPkgs.size
        val dialogTitle = buildString {
            append("Essential · $localCount local")
            if (groupCount > 0 && groupName.isNotBlank()) {
                append(" · $groupCount $groupName")
            }
        }
        AppPickerDialog(
            apps = uiState.installedApps,
            selected = uiState.policy.allowedPackages,
            lockedPackages = groupEssentialPkgs,
            title = dialogTitle,
            onDismiss = { showEssentialDialog = false },
            onConfirm = {
                showEssentialDialog = false
                onUpdateAllowedInternetApps(it)
            }
        )
    }

    if (showSuspendDialog) {
        SuspendPolicyDialog(
            apps = uiState.installedApps,
            initialMode = uiState.policy.suspendMode,
            initialPackages = uiState.policy.suspendedPackages,
            groupBlockedPackages = groupBlockedPkgs,
            groupName = groupName,
            onDismiss = { showSuspendDialog = false },
            onConfirm = { mode, pkgs ->
                showSuspendDialog = false
                onUpdateSuspendPolicy(mode, pkgs)
            }
        )
    }

    if (showReleaseDialog) {
        AlertDialog(
            onDismissRequest = { showReleaseDialog = false },
            shape = RoundedCornerShape(20.dp),
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Release Device Owner?") },
            text = {
                Text(
                    if (effectiveDelay > 0) {
                        "Queue · ${DelayClassifier.formatMinutes(effectiveDelay)}"
                    } else {
                        "Immediate"
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showReleaseDialog = false
                        onRequestReleaseDeviceOwner()
                    },
                    shape = RoundedCornerShape(10.dp),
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

@Composable
private fun SuspendPolicyDialog(
    apps: List<InstalledAppItem>,
    initialMode: SuspendMode,
    initialPackages: Set<String>,
    groupBlockedPackages: Set<String>,
    groupName: String,
    onDismiss: () -> Unit,
    onConfirm: (SuspendMode, Set<String>) -> Unit
) {
    var mode by remember { mutableStateOf(initialMode) }

    val titleText = when (mode) {
        SuspendMode.ALL -> "Suspend · All"
        SuspendMode.NON_ESSENTIAL -> "Suspend · Non-essential"
        SuspendMode.CUSTOM -> buildString {
            append("Suspend · ${initialPackages.size} local")
            if (groupBlockedPackages.isNotEmpty() && groupName.isNotBlank()) {
                append(" · ${groupBlockedPackages.size} $groupName")
            }
        }
    }

    AppPickerDialog(
        apps = apps,
        selected = initialPackages,
        lockedPackages = groupBlockedPackages,
        title = titleText,
        showAppList = mode == SuspendMode.CUSTOM,
        headerContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TogglePill(
                    label = "All",
                    selected = mode == SuspendMode.ALL,
                    onClick = { mode = SuspendMode.ALL },
                    modifier = Modifier.weight(1f)
                )
                TogglePill(
                    label = "Non-essential",
                    selected = mode == SuspendMode.NON_ESSENTIAL,
                    onClick = { mode = SuspendMode.NON_ESSENTIAL },
                    modifier = Modifier.weight(1.35f)
                )
                TogglePill(
                    label = "Custom",
                    selected = mode == SuspendMode.CUSTOM,
                    onClick = { mode = SuspendMode.CUSTOM },
                    modifier = Modifier.weight(1f)
                )
            }
        },
        onDismiss = onDismiss,
        onConfirm = { picked -> onConfirm(mode, picked) }
    )
}

@Composable
private fun AppSummaryRow(
    title: String,
    onEdit: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        TextButton(
            onClick = onEdit,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text("Edit", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun LockToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    groupLabel: String?,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (!groupLabel.isNullOrBlank()) {
                Text(
                    text = groupLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun DiagnosticActionRow(
    icon: ImageVector,
    title: String,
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
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium
            )
        }
        OutlinedButton(
            onClick = onClick,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text(buttonLabel, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun describeDnsLabel(config: DnsConfig): String = when (config.mode) {
    DnsMode.SYSTEM_DEFAULT -> "Default"
    DnsMode.OFF -> "Off"
    DnsMode.LOCKED_HOST -> config.hostname
}
