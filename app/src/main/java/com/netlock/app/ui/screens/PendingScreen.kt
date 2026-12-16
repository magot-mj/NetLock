package com.netlock.app.ui.screens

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import com.netlock.app.model.MIN_SELECTABLE_DELAY_MINUTES
import com.netlock.app.model.PolicyScope
import com.netlock.app.ui.NetLockUiState
import com.netlock.app.ui.NetLockViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PendingScreen(
    uiState: NetLockUiState,
    onChangeDelay: (Int) -> Unit,
    onChangeDelayScope: (PolicyScope) -> Unit,
    onCancelPending: (String) -> Unit,
    onConfirmReleaseDeviceOwner: () -> Unit,
    onCancelMaturedRelease: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentDelay = uiState.policy.delayMinutes
    var selectedDelay by remember(currentDelay) { mutableIntStateOf(currentDelay) }
    var customDelayText by remember { mutableStateOf("") }

    val targetDelay = customDelayText.toIntOrNull() ?: selectedDelay
    val isIncreasing = targetDelay > currentDelay || currentDelay == 0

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
                Text(
                    text = "Loosening Delay Policy",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Current Delay: ${DelayClassifier.formatMinutes(currentDelay)}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Tightening rules (adding schedules, locking DNS, increasing delay) applies immediately. Loosening rules waits out this delay.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = uiState.policy.delayScope == PolicyScope.LOCAL,
                        onClick = { onChangeDelayScope(PolicyScope.LOCAL) },
                        label = { Text("This Device") }
                    )
                    FilterChip(
                        selected = uiState.policy.delayScope == PolicyScope.ALL_DEVICES,
                        onClick = { onChangeDelayScope(PolicyScope.ALL_DEVICES) },
                        label = { Text("All Devices") }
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
                        customDelayText = input.filter { it.isDigit() }.take(5)
                    },
                    label = { Text("Custom delay in minutes (min ${MIN_SELECTABLE_DELAY_MINUTES}m)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = { onChangeDelay(targetDelay) },
                    enabled = targetDelay >= MIN_SELECTABLE_DELAY_MINUTES && targetDelay != currentDelay,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (isIncreasing) {
                            "Apply Delay (${DelayClassifier.formatMinutes(targetDelay)}) Immediately"
                        } else {
                            "Queue Delay Reduction (${DelayClassifier.formatMinutes(targetDelay)})"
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
                            text = "Device Owner Release Unlocked",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Text(
                        text = "Your delay has matured. Confirming will clear all restrictions, remove Always-On VPN, unsuspend apps, and relinquish Device Owner so NetLock can be uninstalled.",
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
                            Text("Confirm Release")
                        }
                    }
                }
            }
        }

        // Pending Changes Queue
        Text(
            text = "Queued Loosening Requests (${uiState.pendingWithRemaining.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        if (uiState.pendingWithRemaining.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        Icons.Rounded.HourglassTop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "No pending loosening requests.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            uiState.pendingWithRemaining.forEach { item ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val scopePrefix = if (item.change.scope == PolicyScope.ALL_DEVICES) "[All Devices] " else ""
                            Text(
                                text = "$scopePrefix${item.change.summary}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Applies in ${NetLockViewModel.formatCountdown(item.remainingMs)}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        OutlinedButton(onClick = { onCancelPending(item.change.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Cancel")
                        }
                    }
                }
            }
        }
    }
}
