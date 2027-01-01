package com.netlock.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.netlock.app.BuildConfig
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening
import com.netlock.app.model.SuspendMode
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.components.AppPickerDialog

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
    val hardening = uiState.policy.hardening
    val groupSnapshot = uiState.policy.groupSnapshot
    val groupName = groupSnapshot?.groupName.orEmpty()
    val groupHardening = groupSnapshot?.policy?.hardening
    val groupAllowLan = groupSnapshot?.policy?.allowLan == true
    val groupRestrictedPkgs = groupSnapshot?.policy?.restrictedPackages ?: emptySet()
    val groupBlockedPkgs = remember(groupSnapshot) {
        val fromSchedules = groupSnapshot?.policy?.schedules?.values?.flatMap { it.blockedPackages }?.toSet() ?: emptySet()
        val fromGroup = groupSnapshot?.policy?.suspendedPackages ?: emptySet()
        fromSchedules + fromGroup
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
        SettingsSyncCard(
            savedSync = savedSync,
            syncEnabled = syncEnabled,
            syncUrl = syncUrl,
            syncDeviceName = syncDeviceName,
            editingSync = editingSync,
            syncLeftStatus = syncLeftStatus,
            isSyncPaused = isSyncPaused,
            onSyncEnabledChange = {
                syncEnabled = it
                if (!it && savedSync.enabled) {
                    onUpdateSyncConfig(false, syncUrl, syncDeviceName)
                }
            },
            onSyncUrlChange = { syncUrl = it },
            onSyncDeviceNameChange = { syncDeviceName = it },
            onEditingSyncChange = { editingSync = it },
            onSave = {
                onUpdateSyncConfig(syncEnabled, syncUrl, syncDeviceName)
                if (syncEnabled && syncUrl.isNotBlank()) editingSync = false
            },
            onTestSyncConnection = onTestSyncConnection,
            onSyncNow = onSyncNow
        )

        SettingsAppsCard(
            essentialCount = uiState.policy.allowedPackages.size,
            restrictedCount = groupRestrictedPkgs.size,
            suspendMode = uiState.policy.suspendMode,
            localSuspendedCount = uiState.policy.suspendedPackages.size,
            groupSuspendedCount = groupBlockedPkgs.size,
            onEditEssential = { showEssentialDialog = true },
            onEditSuspend = { showSuspendDialog = true }
        )

        SettingsLocksSection(
            uiState = uiState,
            hardening = hardening,
            groupName = groupName,
            groupSynced = groupSnapshot != null,
            groupHardening = groupHardening,
            groupAllowLan = groupAllowLan,
            savedDns = savedDns,
            effectiveDns = effectiveDns,
            dnsCustomExpanded = dnsCustomExpanded,
            dnsHost = dnsHost,
            onDnsCustomExpandedChange = { dnsCustomExpanded = it },
            onDnsHostChange = { dnsHost = it },
            onUpdateHardening = onUpdateHardening,
            onUpdateAllowLan = onUpdateAllowLan,
            onUpdatePrivateDns = onUpdatePrivateDns,
            onRequestNotificationPermission = { notificationLauncher.launch(it) },
            onShowReleaseDialog = { showReleaseDialog = true }
        )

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
        val restrictedCount = groupRestrictedPkgs.size
        val buildEssentialTitle: (Int) -> String = { count ->
            buildString {
                append("Essential · $count")
                if (restrictedCount > 0) {
                    append(" · $restrictedCount restricted")
                }
            }
        }
        AppPickerDialog(
            apps = uiState.installedApps,
            selected = uiState.policy.allowedPackages,
            title = buildEssentialTitle(uiState.policy.allowedPackages.size),
            titleBuilder = buildEssentialTitle,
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
