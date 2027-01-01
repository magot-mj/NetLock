package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.model.SuspendMode
import com.netlock.app.ui.InstalledAppItem
import com.netlock.app.ui.components.AppPickerDialog
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.TogglePill

@Composable
internal fun SettingsAppsCard(
    essentialCount: Int,
    restrictedCount: Int,
    suspendMode: SuspendMode,
    localSuspendedCount: Int,
    groupSuspendedCount: Int,
    onEditEssential: () -> Unit,
    onEditSuspend: () -> Unit
) {
    val essentialSubtitle = buildString {
        append("$essentialCount")
        if (restrictedCount > 0) append(" · $restrictedCount restricted")
    }
    val suspendSubtitle = buildString {
        when (suspendMode) {
            SuspendMode.ALL -> append("All")
            SuspendMode.NON_ESSENTIAL -> append("Non-essential")
            SuspendMode.CUSTOM -> append("Custom · $localSuspendedCount")
        }
        if (groupSuspendedCount > 0) append(" · +$groupSuspendedCount")
    }
    MinimalCard(verticalSpacing = 8.dp) {
        AppSummaryRow(
            title = "Essential",
            subtitle = essentialSubtitle,
            onEdit = onEditEssential
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        AppSummaryRow(
            title = "Suspend",
            subtitle = suspendSubtitle,
            onEdit = onEditSuspend
        )
    }
}

@Composable
internal fun SuspendPolicyDialog(
    apps: List<InstalledAppItem>,
    initialMode: SuspendMode,
    initialPackages: Set<String>,
    groupBlockedPackages: Set<String>,
    groupName: String,
    onDismiss: () -> Unit,
    onConfirm: (SuspendMode, Set<String>) -> Unit
) {
    var mode by remember { mutableStateOf(initialMode) }

    val buildTitle: (Int) -> String = { count ->
        when (mode) {
            SuspendMode.ALL -> "Suspend · All"
            SuspendMode.NON_ESSENTIAL -> "Suspend · Non-essential"
            SuspendMode.CUSTOM -> buildString {
                append("Suspend · $count local")
                if (groupBlockedPackages.isNotEmpty() && groupName.isNotBlank()) {
                    append(" · ${groupBlockedPackages.size} $groupName")
                }
            }
        }
    }

    AppPickerDialog(
        apps = apps,
        selected = initialPackages,
        lockedPackages = groupBlockedPackages,
        title = buildTitle(initialPackages.size),
        titleBuilder = buildTitle,
        showAppList = mode == SuspendMode.CUSTOM,
        headerContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TogglePill(
                    label = "Custom",
                    selected = mode == SuspendMode.CUSTOM,
                    onClick = { mode = SuspendMode.CUSTOM },
                    modifier = Modifier.weight(1f)
                )
                TogglePill(
                    label = "Non-essential",
                    selected = mode == SuspendMode.NON_ESSENTIAL,
                    onClick = { mode = SuspendMode.NON_ESSENTIAL },
                    modifier = Modifier.weight(1.35f)
                )
                TogglePill(
                    label = "All",
                    selected = mode == SuspendMode.ALL,
                    onClick = { mode = SuspendMode.ALL },
                    modifier = Modifier.weight(1f)
                )
            }
        },
        onDismiss = onDismiss,
        onConfirm = { picked -> onConfirm(mode, picked) }
    )
}

@Composable
private fun AppSummaryRow(
    title: String,
    subtitle: String,
    onEdit: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(
            onClick = onEdit,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(32.dp)
        ) {
            Text("Edit", style = MaterialTheme.typography.labelMedium)
        }
    }
}
