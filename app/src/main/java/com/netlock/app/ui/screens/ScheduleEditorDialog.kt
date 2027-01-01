package com.netlock.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.domain.PolicyEvaluator
import com.netlock.app.model.ClockSnapshot
import com.netlock.app.model.DAY_MS
import com.netlock.app.model.DEFAULT_SCHEDULE_EXPIRY_DAYS
import com.netlock.app.model.MAX_SCHEDULE_EXPIRY_DAYS
import com.netlock.app.model.NetLockPolicy
import com.netlock.app.model.PendingAction
import com.netlock.app.model.Schedule
import com.netlock.app.ui.components.LockMode
import com.netlock.app.ui.components.LockModeSelector
import com.netlock.app.ui.components.PresetRowWithCustom
import com.netlock.app.ui.components.lockModeFrom
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

internal val DAY_LABELS = listOf(
    1 to "M",
    2 to "T",
    3 to "W",
    4 to "T",
    5 to "F",
    6 to "S",
    7 to "S"
)

private enum class TimeEditTarget { NONE, START, END }

@Composable
internal fun ScheduleEditorDialog(
    initial: Schedule,
    original: Schedule?,
    policy: NetLockPolicy,
    nowMs: Long,
    onDismiss: () -> Unit,
    onSave: (Schedule) -> Unit
) {
    val initialExpiryDays = remember(initial.id, original?.expiresAtMs) {
        if (original != null && original.expiresAtMs > nowMs) {
            (((original.expiresAtMs - nowMs) + DAY_MS - 1) / DAY_MS).toInt()
                .coerceIn(1, MAX_SCHEDULE_EXPIRY_DAYS)
        } else {
            DEFAULT_SCHEDULE_EXPIRY_DAYS
        }
    }

    var name by remember { mutableStateOf(initial.name) }
    var days by remember { mutableStateOf(initial.daysOfWeek) }
    var startMin by remember { mutableIntStateOf(initial.startMin) }
    var endMin by remember { mutableIntStateOf(initial.endMin) }
    var activeTimeTarget by remember { mutableStateOf(TimeEditTarget.NONE) }
    var selectedMode by remember {
        mutableStateOf(lockModeFrom(initial.blockAllInternet, initial.suspendNonEssential))
    }
    var allowEssentialApps by remember { mutableStateOf(initial.allowEssentialApps) }
    var expiryDays by remember { mutableIntStateOf(initialExpiryDays) }
    var customExpiryText by remember { mutableStateOf("") }
    var expiryTouched by remember { mutableStateOf(original == null) }

    val blockAllInternet = selectedMode != LockMode.FREEZE
    val suspendNonEssential = selectedMode != LockMode.LOCK

    val customExpiryParsed = customExpiryText.toIntOrNull()
    val customExpiryValid = customExpiryText.isBlank() ||
        (customExpiryParsed != null && customExpiryParsed in 1..MAX_SCHEDULE_EXPIRY_DAYS)
    val selectedExpiryDays = customExpiryParsed ?: expiryDays
    val draftExpiresAtMs = if (expiryTouched || original == null) {
        nowMs + selectedExpiryDays.toLong() * DAY_MS
    } else {
        original.expiresAtMs
    }

    val draft = initial.copy(
        name = name.trim(),
        daysOfWeek = days,
        startMin = startMin,
        endMin = endMin,
        blockAllInternet = blockAllInternet,
        allowEssentialApps = if (blockAllInternet) allowEssentialApps else true,
        suspendNonEssential = suspendNonEssential,
        expiresAtMs = draftExpiresAtMs
    )

    val effectiveDelay = policy.effectiveDelayMinutes()
    val clock = remember(nowMs) {
        ClockSnapshot(nowMs, 0L, 0, ZoneId.systemDefault())
    }
    val isLoosening = original != null && !DelayClassifier.isScheduleStrictSuperset(original, draft)
    val lockInEndMs = if (original != null) {
        PolicyEvaluator.activeLockInEndMs(policy, PendingAction.LoosenSchedule(draft), clock)
    } else {
        0L
    }
    val lockedIn = lockInEndMs > nowMs
    val willQueue = isLoosening && (effectiveDelay > 0 || lockedIn)

    val confirmLabel = when {
        !willQueue -> "Save"
        lockedIn && lockInEndMs > nowMs + effectiveDelay.toLong() * 60_000L -> {
            val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(lockInEndMs), clock.zoneId)
            "At %02d:%02d".format(zdt.hour, zdt.minute)
        }
        else -> "Queue · ${DelayClassifier.formatMinutes(effectiveDelay)}"
    }

    val isValid = draft.name.isNotBlank() &&
        draft.daysOfWeek.isNotEmpty() &&
        (draft.blockAllInternet || draft.suspendNonEssential || draft.blockedPackages.isNotEmpty()) &&
        (!expiryTouched || customExpiryValid && selectedExpiryDays in 1..MAX_SCHEDULE_EXPIRY_DAYS)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                // Guaranteed single-row circular day toggles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DAY_LABELS.forEach { (isoDay, shortLabel) ->
                        val selected = isoDay in days
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                    else Color.Transparent
                                )
                                .then(
                                    if (!selected) {
                                        Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable {
                                    days = if (selected) days - isoDay else days + isoDay
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = shortLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }

                // Compact tappable time pills (stepper reveals only when tapped)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TimePill(
                        text = formatMinute(startMin),
                        selected = activeTimeTarget == TimeEditTarget.START,
                        onClick = {
                            activeTimeTarget = if (activeTimeTarget == TimeEditTarget.START) {
                                TimeEditTarget.NONE
                            } else {
                                TimeEditTarget.START
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Text("–", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TimePill(
                        text = formatMinute(endMin),
                        selected = activeTimeTarget == TimeEditTarget.END,
                        onClick = {
                            activeTimeTarget = if (activeTimeTarget == TimeEditTarget.END) {
                                TimeEditTarget.NONE
                            } else {
                                TimeEditTarget.END
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (activeTimeTarget != TimeEditTarget.NONE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(-60 to "-1h", -15 to "-15m", 15 to "+15m", 60 to "+1h").forEach { (delta, label) ->
                            OutlinedButton(
                                onClick = {
                                    if (activeTimeTarget == TimeEditTarget.START) {
                                        startMin = Math.floorMod(startMin + delta, 1440)
                                    } else {
                                        endMin = Math.floorMod(endMin + delta, 1440)
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(32.dp)
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                LockModeSelector(
                    selectedMode = selectedMode,
                    allowEssentialApps = allowEssentialApps,
                    onSelectMode = { selectedMode = it },
                    onToggleEssential = { allowEssentialApps = !allowEssentialApps }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Text(
                    text = "Expires",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                PresetRowWithCustom(
                    presets = listOf(7, 30, 60, 90),
                    selectedPreset = selectedExpiryDays,
                    customText = customExpiryText,
                    onSelectPreset = {
                        expiryDays = it
                        customExpiryText = ""
                        expiryTouched = true
                    },
                    onCustomChange = {
                        customExpiryText = it
                        expiryTouched = true
                    },
                    placeholder = "days",
                    unitSuffix = "d",
                    maxDigits = 2,
                    formatPreset = { "${it}d" },
                    customValid = customExpiryValid
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(draft) },
                enabled = isValid,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun TimePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

internal fun formatMinute(minuteOfDay: Int): String {
    val safe = Math.floorMod(minuteOfDay, 1440)
    return "%02d:%02d".format(safe / 60, safe % 60)
}
