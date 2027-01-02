package com.netlock.app.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.ui.OneUiDiagnostics
import com.netlock.app.ui.components.MinimalCard

@Composable
internal fun SettingsPermissionsCard(
    diagnostics: OneUiDiagnostics,
    onRequestNotificationPermission: (String) -> Unit,
    onShowReleaseDialog: () -> Unit
) {
    val context = LocalContext.current

    val allOneUiReady = diagnostics.isIgnoringBatteryOptimizations &&
        diagnostics.canScheduleExactAlarms &&
        diagnostics.hasNotificationPermission

    if (!allOneUiReady) {
        MinimalCard(verticalSpacing = 8.dp) {
            Text(
                text = "Permissions Needed",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            if (!diagnostics.isIgnoringBatteryOptimizations) {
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

            if (!diagnostics.canScheduleExactAlarms) {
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

            if (!diagnostics.hasNotificationPermission) {
                DiagnosticActionRow(
                    icon = Icons.Rounded.Notifications,
                    title = "Notifications",
                    buttonLabel = "Allow",
                    onClick = { onRequestNotificationPermission(Manifest.permission.POST_NOTIFICATIONS) }
                )
            }
        }
    }

    if (diagnostics.isDeviceOwner) {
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
