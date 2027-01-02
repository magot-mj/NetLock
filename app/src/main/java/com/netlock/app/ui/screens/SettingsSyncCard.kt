package com.netlock.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.model.GroupSnapshot
import com.netlock.app.model.SyncConfig
import com.netlock.app.ui.components.MinimalCard

@Composable
internal fun SettingsSyncCard(
    savedSync: SyncConfig,
    groupSnapshot: GroupSnapshot?,
    onUpdateSyncConfig: (Boolean, String, String) -> Unit,
    onTestSyncConnection: (String) -> Unit,
    onSyncNow: () -> Unit
) {
    var syncEnabled by remember(savedSync.enabled) { mutableStateOf(savedSync.enabled) }
    var syncUrl by remember(savedSync.serverUrl) { mutableStateOf(savedSync.serverUrl) }
    var syncDeviceName by remember(savedSync.deviceName) { mutableStateOf(savedSync.deviceName) }
    var editingSync by remember(savedSync.enabled, savedSync.serverUrl) {
        mutableStateOf(!(savedSync.enabled && savedSync.serverUrl.isNotBlank()))
    }

    val isSyncPaused = savedSync.lastSyncStatus.startsWith("Paused", ignoreCase = true)
    val syncLeftStatus = when {
        groupSnapshot != null -> "${groupSnapshot.groupName} · ${groupSnapshot.groupRevision}"
        !savedSync.enabled -> "Disabled"
        savedSync.lastSyncStatus.startsWith("Error", ignoreCase = true) -> savedSync.lastSyncStatus
        else -> ""
    }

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
}
