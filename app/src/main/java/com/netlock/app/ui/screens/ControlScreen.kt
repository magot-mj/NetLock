package com.netlock.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.EffectiveMode
import com.netlock.app.model.MAX_KILL_SWITCH_MINUTES
import com.netlock.app.model.SuspendMode
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel
import com.netlock.app.ui.components.LockMode
import com.netlock.app.ui.components.LockModeSelector
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.PresetRowWithCustom
import com.netlock.app.ui.components.lockModeActionLabel
import com.netlock.app.ui.components.lockModeFrom

private const val ADB_COMMAND =
    "adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver"

@Composable
fun ControlScreen(
    uiState: NetLockUiState,
    onEngageKillSwitch: (Int, Boolean, Boolean, Boolean) -> Unit,
    onExtendKillSwitch: (Int) -> Unit,
    onTightenBlockInternet: () -> Unit,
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
    val anySuspended = eval?.suspendNonEssential == true ||
        eval?.suspendAllUserApps == true ||
        !eval?.desiredSuspendedPackages.isNullOrEmpty()

    var selectedMinutes by remember { mutableIntStateOf(60) }
    var customMinutesText by remember { mutableStateOf("") }
    var selectedMode by remember { mutableStateOf(LockMode.LOCK) }
    var allowEssentialApps by remember { mutableStateOf(true) }
    var showConfirmKillSwitch by remember { mutableStateOf(false) }

    val blockAllInternet = selectedMode != LockMode.FREEZE
    val suspendNonEssential = selectedMode != LockMode.LOCK
    val actionLabel = lockModeActionLabel(selectedMode, allowEssentialApps)

    val customParsed = customMinutesText.toIntOrNull()
    val customValid = customMinutesText.isBlank() ||
        (customParsed != null && customParsed in 1..MAX_KILL_SWITCH_MINUTES)
    val effectiveDurationMinutes = customParsed?.takeIf { it > 0 } ?: selectedMinutes
    val durationValid = effectiveDurationMinutes in 1..MAX_KILL_SWITCH_MINUTES && customValid

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!isDeviceOwner) {
            DeviceOwnerSetupCard(
                onCopyCommand = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("NetLock ADB Command", ADB_COMMAND))
                    onShowMessage("Copied")
                },
                onRecheck = onRefreshStatus
            )
        }

        // Compact Status Card (Option A: typographic, no icon, no pending count)
        val isAlert = blockAll || anySuspended
        val statusContainer = if (isAlert) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
        val statusPrimaryColor = if (isAlert) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
        val statusSecondaryColor = if (isAlert) {
            MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        MinimalCard(containerColor = statusContainer, verticalSpacing = 4.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = when {
                        !isDeviceOwner -> "Setup"
                        else -> when (eval?.effectiveMode ?: EffectiveMode.UNLOCKED) {
                            EffectiveMode.UNLOCKED -> "Unlocked"
                            EffectiveMode.FREEZE -> "Freeze"
                            EffectiveMode.LOCK -> "Lock"
                            EffectiveMode.FOCUS -> "Focus"
                            EffectiveMode.BLACKOUT -> "Blackout"
                        }
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = statusPrimaryColor
                )
                if (groupSnapshot != null && groupSnapshot.groupName.isNotBlank()) {
                    Text(
                        text = groupSnapshot.groupName,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusSecondaryColor
                    )
                }
            }

            val secondaryParts = buildList {
                if (eval != null &&
                    (eval.suspendAllUserApps || eval.suspendNonEssential) &&
                    eval.effectiveSuspendMode != uiState.policy.suspendMode
                ) {
                    when (eval.effectiveSuspendMode) {
                        SuspendMode.ALL -> add("Suspend · All")
                        SuspendMode.NON_ESSENTIAL -> add("Suspend · Non-essential")
                        SuspendMode.CUSTOM -> Unit
                    }
                }
                activeLocalSchedules.forEach { add(it.name) }
                activeGroupSchedules.forEach { add(it.name) }
            }
            if (secondaryParts.isNotEmpty()) {
                Text(
                    text = secondaryParts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = statusSecondaryColor
                )
            }
        }

        // Quick Lock Card
        MinimalCard(verticalSpacing = 12.dp) {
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
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = if (ksActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Quick Lock",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                val activeKs = uiState.policy.killSwitch
                if (ksActive && activeKs?.suspendNonEssential == true && activeKs.suspendScope != SuspendMode.CUSTOM) {
                    Text(
                        text = if (activeKs.suspendScope == SuspendMode.ALL) "All" else "Non-essential",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (ksActive) {
                val ks = uiState.policy.killSwitch
                val totalMs = (ks?.durationMs ?: 1L).coerceAtLeast(1L)
                val remainingMs = eval?.killSwitchRemainingMs ?: 0L
                val progress = (1f - (remainingMs.toFloat() / totalMs.toFloat())).coerceIn(0f, 1f)

                Text(
                    text = NetLockViewModel.formatCountdown(remainingMs),
                    style = MaterialTheme.typography.headlineLarge,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error
                )

                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = MaterialTheme.colorScheme.error,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )

                // Unified 2-row mode selector — one-way tighten only while active.
                val ksBlocksNet = ks?.blockAllInternet != false
                val ksSuspend = ks?.suspendNonEssential == true
                val ksAllowEss = ks?.allowEssentialApps == true
                val activeMode = lockModeFrom(ksBlocksNet, ksSuspend)
                LockModeSelector(
                    selectedMode = activeMode,
                    allowEssentialApps = ksBlocksNet && ksAllowEss,
                    lockEnabled = activeMode == LockMode.LOCK,
                    focusEnabled = true,
                    freezeEnabled = activeMode == LockMode.FREEZE,
                    essentialEnabled = ksBlocksNet && ksAllowEss,
                    onSelectMode = { mode ->
                        if (mode == LockMode.FOCUS) {
                            if (!ksBlocksNet) onTightenBlockInternet()
                            else if (!ksSuspend) onTightenSuspendNonEssential()
                        }
                    },
                    onToggleEssential = {
                        if (ksBlocksNet && ksAllowEss) onTightenDisableEssential()
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(15, 30, 60, 120).forEach { addMins ->
                        OutlinedButton(
                            onClick = { onExtendKillSwitch(addMins) },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                        ) {
                            Text(
                                text = "+${DelayClassifier.formatMinutes(addMins)}",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            } else {
                PresetRowWithCustom(
                    presets = listOf(15, 30, 60, 120, 240),
                    selectedPreset = selectedMinutes,
                    customText = customMinutesText,
                    onSelectPreset = {
                        selectedMinutes = it
                        customMinutesText = ""
                    },
                    onCustomChange = { customMinutesText = it },
                    placeholder = "min",
                    unitSuffix = "m",
                    maxDigits = 5,
                    formatPreset = DelayClassifier::formatMinutes,
                    customValid = customValid
                )

                LockModeSelector(
                    selectedMode = selectedMode,
                    allowEssentialApps = allowEssentialApps,
                    onSelectMode = { selectedMode = it },
                    onToggleEssential = { allowEssentialApps = !allowEssentialApps }
                )

                Button(
                    onClick = { showConfirmKillSwitch = true },
                    enabled = durationValid,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (isDeviceOwner && (!uiState.diagnostics.isIgnoringBatteryOptimizations || !uiState.diagnostics.canScheduleExactAlarms)) {
            MinimalCard(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                contentPadding = PaddingValues(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Permissions needed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    if (showConfirmKillSwitch) {
        AlertDialog(
            onDismissRequest = { showConfirmKillSwitch = false },
            shape = RoundedCornerShape(20.dp),
            icon = {
                Icon(
                    Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = {
                Text("$actionLabel for ${DelayClassifier.formatMinutes(effectiveDurationMinutes)}?")
            },
            text = { Text("No early unlock.") },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmKillSwitch = false
                        onEngageKillSwitch(
                            effectiveDurationMinutes,
                            allowEssentialApps,
                            suspendNonEssential,
                            blockAllInternet
                        )
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(actionLabel)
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
    MinimalCard(containerColor = MaterialTheme.colorScheme.primaryContainer, verticalSpacing = 8.dp) {
        Text(
            text = "Device Owner",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimaryContainer
        )
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = ADB_COMMAND,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onCopyCommand, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Rounded.ContentCopy,
                        contentDescription = "Copy",
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
        OutlinedButton(
            onClick = onRecheck,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.height(34.dp)
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Recheck", style = MaterialTheme.typography.labelMedium)
        }
    }
}
