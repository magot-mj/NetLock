package com.netlock.app.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.TogglePill

@Composable
internal fun SettingsLocksSection(
    uiState: NetLockUiState,
    hardening: Hardening,
    groupName: String,
    groupSynced: Boolean,
    groupHardening: Hardening?,
    groupAllowLan: Boolean,
    savedDns: DnsConfig,
    effectiveDns: DnsConfig,
    dnsCustomExpanded: Boolean,
    dnsHost: String,
    onDnsCustomExpandedChange: (Boolean) -> Unit,
    onDnsHostChange: (String) -> Unit,
    onUpdateHardening: (Hardening) -> Unit,
    onUpdateAllowLan: (Boolean) -> Unit,
    onUpdatePrivateDns: (DnsConfig) -> Unit,
    onRequestNotificationPermission: (String) -> Unit,
    onShowReleaseDialog: () -> Unit
) {
    val context = LocalContext.current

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

        val lanBlockedByGroup = groupSynced && !groupAllowLan
        LockToggleRow(
            title = "Allow LAN",
            checked = if (lanBlockedByGroup) false else uiState.policy.allowLan,
            enabled = !lanBlockedByGroup,
            groupLabel = if (lanBlockedByGroup) groupName else null,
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
                    onDnsCustomExpandedChange(false)
                    onUpdatePrivateDns(DnsConfig(DnsMode.SYSTEM_DEFAULT, ""))
                },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Off",
                selected = !dnsCustomExpanded && savedDns.mode == DnsMode.OFF,
                onClick = {
                    onDnsCustomExpandedChange(false)
                    onUpdatePrivateDns(DnsConfig(DnsMode.OFF, ""))
                },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Custom",
                selected = dnsCustomExpanded,
                onClick = { onDnsCustomExpandedChange(true) },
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
                    onValueChange = onDnsHostChange,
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
                        val intent = Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${context.packageName}")
                        )
                        runCatching { context.startActivity(intent) }
                    }
                )
            }

            if (!uiState.diagnostics.hasNotificationPermission) {
                DiagnosticActionRow(
                    icon = Icons.Rounded.Notifications,
                    title = "Notifications",
                    buttonLabel = "Allow",
                    onClick = { onRequestNotificationPermission(Manifest.permission.POST_NOTIFICATIONS) }
                )
            }
        }
    }

    // Release Device Owner (stands out cleanly at bottom)
    if (uiState.diagnostics.isDeviceOwner) {
        OutlinedButton(
            onClick = onShowReleaseDialog,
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
