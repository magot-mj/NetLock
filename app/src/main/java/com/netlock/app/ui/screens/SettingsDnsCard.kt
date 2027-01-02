package com.netlock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.netlock.app.domain.DelayClassifier
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.ui.components.MinimalCard
import com.netlock.app.ui.components.TogglePill

@Composable
internal fun SettingsDnsCard(
    savedDns: DnsConfig,
    effectiveDns: DnsConfig,
    groupName: String,
    onUpdatePrivateDns: (DnsConfig) -> Unit
) {
    var dnsCustomExpanded by remember(savedDns.mode) { mutableStateOf(savedDns.mode == DnsMode.LOCKED_HOST) }
    var dnsHost by remember(savedDns) { mutableStateOf(savedDns.hostname) }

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
                    Icons.Rounded.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Private DNS",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            if (effectiveDns != savedDns && groupName.isNotBlank()) {
                Text(
                    text = "$groupName: ${DelayClassifier.describeDns(effectiveDns)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TogglePill(
                label = "Default",
                selected = !dnsCustomExpanded && savedDns.mode == DnsMode.SYSTEM_DEFAULT,
                onClick = {
                    dnsCustomExpanded = false
                    onUpdatePrivateDns(DnsConfig(DnsMode.SYSTEM_DEFAULT, ""))
                },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Off",
                selected = !dnsCustomExpanded && savedDns.mode == DnsMode.OFF,
                onClick = {
                    dnsCustomExpanded = false
                    onUpdatePrivateDns(DnsConfig(DnsMode.OFF, ""))
                },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Custom",
                selected = dnsCustomExpanded,
                onClick = { dnsCustomExpanded = true },
                modifier = Modifier.weight(1f)
            )
        }

        if (dnsCustomExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = dnsHost,
                    onValueChange = { dnsHost = it },
                    label = { Text("Hostname") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        onUpdatePrivateDns(DnsConfig(DnsMode.LOCKED_HOST, dnsHost))
                    },
                    enabled = dnsHost.trim().isNotBlank() &&
                        (savedDns.mode != DnsMode.LOCKED_HOST || dnsHost.trim() != savedDns.hostname),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.height(40.dp)
                ) {
                    Text("Save", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
