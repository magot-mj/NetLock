package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.model.Hardening
import com.netlock.app.ui.components.MinimalCard

@Composable
internal fun SettingsLocksCard(
    allowLan: Boolean,
    hardening: Hardening,
    groupName: String,
    groupSynced: Boolean,
    groupHardening: Hardening?,
    groupAllowLan: Boolean,
    onUpdateHardening: (Hardening) -> Unit,
    onUpdateAllowLan: (Boolean) -> Unit
) {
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
            checked = if (lanBlockedByGroup) false else allowLan,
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
