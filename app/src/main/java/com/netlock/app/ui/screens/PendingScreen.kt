package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.BuildConfig
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.model.MAX_DELAY_MINUTES
import com.netlock.app.model.MIN_SELECTABLE_DELAY_MINUTES
import com.netlock.app.model.PendingStatus
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.PresetRowWithCustom
import java.time.ZoneId

@Composable
fun PendingScreen(
    uiState: NetLockUiState,
    onChangeDelay: (Int) -> Unit,
    onCancelPending: (String) -> Unit,
    onConfirmReleaseDeviceOwner: () -> Unit,
    onCancelMaturedRelease: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentDelay = uiState.policy.delayMinutes
    val effectiveDelay = uiState.evaluation?.effectiveDelayMinutes ?: uiState.policy.effectiveDelayMinutes()
    val groupSnapshot = uiState.policy.groupSnapshot
    val groupDelay = groupSnapshot?.policy?.delayMinutes ?: 0

    var selectedDelay by remember(currentDelay) { mutableIntStateOf(currentDelay) }
    var customDelayText by remember { mutableStateOf("") }

    val customParsed = customDelayText.toIntOrNull()
    val customValid = customDelayText.isBlank() ||
        (customParsed != null && customParsed in MIN_SELECTABLE_DELAY_MINUTES..MAX_DELAY_MINUTES)
    val targetDelay = customParsed ?: selectedDelay
    val targetValid = customValid && targetDelay in MIN_SELECTABLE_DELAY_MINUTES..MAX_DELAY_MINUTES
    val isIncreasing = targetDelay > currentDelay || effectiveDelay == 0

    val presets = if (BuildConfig.DEBUG) {
        listOf(1, 5, 15, 60, 1440)
    } else {
        listOf(15, 60, 180, 360, 1440)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Delay Configuration Card
        MinimalCard(verticalSpacing = 12.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Delay",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = DelayClassifier.formatMinutes(effectiveDelay),
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (groupSnapshot != null && groupDelay > currentDelay) {
                Text(
                    text = "Local ${DelayClassifier.formatMinutes(currentDelay)} · ${groupSnapshot.groupName} ${DelayClassifier.formatMinutes(groupDelay)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            PresetRowWithCustom(
                presets = presets,
                selectedPreset = selectedDelay,
                customText = customDelayText,
                onSelectPreset = {
                    selectedDelay = it
                    customDelayText = ""
                },
                onCustomChange = { customDelayText = it },
                unitSuffix = "m",
                maxDigits = 4,
                formatPreset = DelayClassifier::formatMinutes,
                customValid = customValid
            )

            Button(
                onClick = { onChangeDelay(targetDelay) },
                enabled = targetValid && targetDelay != currentDelay,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            ) {
                Text(
                    text = if (isIncreasing) {
                        "Set ${DelayClassifier.formatMinutes(targetDelay)}"
                    } else {
                        "Queue ${DelayClassifier.formatMinutes(targetDelay)}"
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        // Matured Device Owner Release Banner (no explanation prose)
        if (uiState.policy.releaseDeviceOwnerMaturedAtEpochMs != null) {
            MinimalCard(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                verticalSpacing = 10.dp
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Rounded.LockOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Release Ready",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onCancelMaturedRelease,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Cancel", style = MaterialTheme.typography.labelMedium)
                    }
                    Button(
                        onClick = onConfirmReleaseDeviceOwner,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                    ) {
                        Text("Release", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // Local FIFO Queue
        Text(
            text = "Queue",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 2.dp)
        )

        if (uiState.pendingWithRemaining.isEmpty()) {
            Text(
                text = "None",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(horizontal = 2.dp)
            )
        } else {
            uiState.pendingWithRemaining.forEach { item ->
                MinimalCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.change.summary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            val isLockedIn = item.change.status == PendingStatus.LOCKED_IN && item.change.effectiveAtMs != null
                            Text(
                                text = when {
                                    isLockedIn -> NetLockViewModel.formatEffectiveTime(
                                        item.change.effectiveAtMs!!,
                                        ZoneId.systemDefault(),
                                        uiState.nowEpochMs
                                    )
                                    item.isActive && item.remainingMs != null ->
                                        NetLockViewModel.formatCountdown(item.remainingMs)
                                    else -> "Queued"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                color = if (item.isActive || isLockedIn) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        IconButton(
                            onClick = { onCancelPending(item.change.id) },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Cancel",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        // Read-only Group Queue
        if (uiState.serverPending.isNotEmpty() && groupSnapshot != null) {
            Text(
                text = groupSnapshot.groupName,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp, top = 4.dp)
            )
            uiState.serverPending.forEach { entry ->
                MinimalCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    val isActive = entry.item.status == PendingStatus.ACTIVE && entry.remainingMs != null
                    val isLockedIn = entry.item.status == PendingStatus.LOCKED_IN && entry.item.effectiveAtMs != null
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = formatTerseServerSummary(entry.item.summary),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = when {
                                isLockedIn -> NetLockViewModel.formatEffectiveTime(
                                    entry.item.effectiveAtMs!!,
                                    PolicyEvaluator.resolveZoneId(groupSnapshot.timezone, ZoneId.systemDefault()),
                                    uiState.nowEpochMs
                                )
                                isActive -> NetLockViewModel.formatCountdown(entry.remainingMs!!)
                                else -> "Queued"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            color = if (isActive || isLockedIn) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun formatTerseServerSummary(raw: String): String {
    return raw
        .replace("Reduce delay ", "Delay ")
        .replace("->", "→")
        .replace("Allow local network (LAN) during internet locks", "LAN → On")
        .replace("Loosen hardening settings", "Locks")
        .replace("Allow new essential internet app(s)", "Essential")
        .replace("Disable schedule ", "Disable ")
        .replace("Delete schedule ", "Delete ")
        .replace("Loosen schedule ", "Edit ")
        .replace("'", "")
        .trim()
}
