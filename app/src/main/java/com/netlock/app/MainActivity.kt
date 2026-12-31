package com.netlock.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.netlock.app.ui.NetLockViewModel
import com.netlock.app.ui.screens.ControlScreen
import com.netlock.app.ui.screens.PendingScreen
import com.netlock.app.ui.screens.SchedulesScreen
import com.netlock.app.ui.screens.SettingsScreen
import com.netlock.app.ui.theme.NetLockTheme
import kotlinx.coroutines.launch

private enum class NetLockTab(val label: String, val icon: ImageVector) {
    LOCK("Lock", Icons.Rounded.Lock),
    SCHEDULES("Schedules", Icons.Rounded.Schedule),
    QUEUE("Queue", Icons.Rounded.HourglassTop),
    SETTINGS("Settings", Icons.Rounded.Settings)
}

class MainActivity : ComponentActivity() {

    private val viewModel: NetLockViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NetLockTheme {
                NetLockRoot(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStatus()
    }
}

@Composable
private fun NetLockRoot(viewModel: NetLockViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var activeTab by rememberSaveable { mutableStateOf(NetLockTab.LOCK) }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val pendingBadgeCount = uiState.pendingWithRemaining.size +
        uiState.serverPending.size +
        if (uiState.policy.releaseDeviceOwnerMaturedAtEpochMs != null) 1 else 0

    Scaffold(
        topBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(42.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "NetLock",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 0.dp
            ) {
                NetLockTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        label = {
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        icon = {
                            if (tab == NetLockTab.QUEUE && pendingBadgeCount > 0) {
                                BadgedBox(badge = { Badge { Text(pendingBadgeCount.toString()) } }) {
                                    Icon(tab.icon, contentDescription = tab.label)
                                }
                            } else {
                                Icon(tab.icon, contentDescription = tab.label)
                            }
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        when (activeTab) {
            NetLockTab.LOCK -> ControlScreen(
                uiState = uiState,
                onEngageKillSwitch = viewModel::engageKillSwitch,
                onExtendKillSwitch = viewModel::extendKillSwitch,
                onTightenBlockInternet = viewModel::tightenKillSwitchBlockInternet,
                onTightenDisableEssential = viewModel::tightenKillSwitchDisableEssentialApps,
                onTightenSuspendNonEssential = viewModel::tightenKillSwitchSuspendNonEssential,
                onRefreshStatus = viewModel::refreshStatus,
                onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                modifier = Modifier.padding(innerPadding)
            )

            NetLockTab.SCHEDULES -> SchedulesScreen(
                uiState = uiState,
                onSaveSchedule = viewModel::saveSchedule,
                onToggleSchedule = viewModel::toggleSchedule,
                onDeleteSchedule = viewModel::deleteSchedule,
                modifier = Modifier.padding(innerPadding)
            )

            NetLockTab.QUEUE -> PendingScreen(
                uiState = uiState,
                onChangeDelay = viewModel::changeDelay,
                onCancelPending = viewModel::cancelPendingChange,
                onConfirmReleaseDeviceOwner = viewModel::confirmReleaseDeviceOwner,
                onCancelMaturedRelease = viewModel::cancelMaturedDeviceOwnerRelease,
                modifier = Modifier.padding(innerPadding)
            )

            NetLockTab.SETTINGS -> SettingsScreen(
                uiState = uiState,
                onUpdateHardening = viewModel::updateHardening,
                onUpdateAllowLan = viewModel::updateAllowLan,
                onUpdatePrivateDns = viewModel::updatePrivateDns,
                onUpdateAllowedInternetApps = viewModel::updateAllowedInternetApps,
                onUpdateSuspendPolicy = viewModel::updateSuspendPolicy,
                onUpdateSyncConfig = viewModel::updateSyncConfig,
                onTestSyncConnection = viewModel::testSyncConnection,
                onSyncNow = viewModel::syncNow,
                onRequestReleaseDeviceOwner = viewModel::requestReleaseDeviceOwner,
                onRefreshStatus = viewModel::refreshStatus,
                modifier = Modifier.padding(innerPadding)
            )
        }
    }
}
