package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.netlock.app.BuildConfig
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.MAX_DELAY_MINUTES
import com.netlock.app.model.MIN_SELECTABLE_DELAY_MINUTES
import com.netlock.app.model.PendingStatus
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel

@OptIn(ExperimentalLayoutApi::class)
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

    val targetDelay = customDelayText.toIntOrNull() ?: selectedDelay
    val targetValid = targetDelay in MIN_SELECTABLE_DELAY_MINUTES..MAX_DELAY_MINUTES
    val isIncreasing = targetDelay > currentDelay || effectiveDelay == 0

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Delay Configuration Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Delay",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = DelayClassifier.formatMinutes(effectiveDelay),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (groupSnapshot != null && groupDelay > currentDelay) {
                    Text(
                        text = "Local ${DelayClassifier.formatMinutes(currentDelay)} • [Group: ${groupSnapshot.groupName}] ${DelayClassifier.formatMinutes(groupDelay)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                val presets = if (BuildConfig.DEBUG) {
                    listOf(1, 5, 15, 60, 360, 1440)
                } else {
                    listOf(15, 60, 180, 360, 720, 1440)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { mins ->
                        FilterChip(
                            selected = customDelayText.isBlank() && selectedDelay == mins,
                            onClick = {
                                selectedDelay = mins
                                customDelayText = ""
                            },
                            label = { Text(DelayClassifier.formatMinutes(mins)) }
                        )
                    }
                }

                OutlinedTextField(
                    value = customDelayText,
                    onValueChange = { input ->
                        customDelayText = input.filter { it.isDigit() }.take(4)
                    },
                    label = { Text("Custom (min, max $MAX_DELAY_MINUTES)") },
                    singleLine = true,
                    isError = customDelayText.isNotBlank() && !targetValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = { onChangeDelay(targetDelay) },
                    enabled = targetValid && targetDelay != currentDelay,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (isIncreasing) {
                            "Set ${DelayClassifier.formatMinutes(targetDelay)}"
                        } else {
                            "Queue ${DelayClassifier.formatMinutes(targetDelay)}"
                        }
                    )
                }
            }
        }

        // Matured Device Owner Release Banner
        if (uiState.policy.releaseDeviceOwnerMaturedAtEpochMs != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.LockOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Text(
                            text = "Release Ready",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Text(
                        text = "Clears all locks so NetLock can be uninstalled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onCancelMaturedRelease,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cancel")
                        }
                        Button(
                            onClick = onConfirmReleaseDeviceOwner,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Release")
                        }
                    }
                }
            }
        }

        // Local FIFO Pending Queue
        Text(
            text = "Pending (${uiState.pendingWithRemaining.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        if (uiState.pendingWithRemaining.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Nothing pending",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            uiState.pendingWithRemaining.forEachIndexed { idx, item ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "#${idx + 1} ${item.change.summary}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (item.isActive && item.remainingMs != null) {
                                    "ACTIVE • ${NetLockViewModel.formatCountdown(item.remainingMs)}"
                                } else {
                                    "QUEUED (paused)"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = if (item.isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        IconButton(onClick = { onCancelPending(item.change.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Cancel")
                        }
                    }
                }
            }
        }

        // Read-only Server Group Pending Queue
        if (uiState.serverPending.isNotEmpty() && groupSnapshot != null) {
            Text(
                text = "Group Pending (${uiState.serverPending.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            uiState.serverPending.forEachIndexed { idx, entry ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "[Group: ${groupSnapshot.groupName}] #${idx + 1} ${entry.item.summary}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        val isActive = entry.item.status == PendingStatus.ACTIVE && entry.remainingMs != null
                        Text(
                            text = if (isActive) {
                                "ACTIVE • ${NetLockViewModel.formatCountdown(entry.remainingMs!!)}"
                            } else {
                                "QUEUED (paused)"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            color = if (isActive) {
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
