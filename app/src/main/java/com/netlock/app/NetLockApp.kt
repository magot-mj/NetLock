package com.netlock.app

import android.app.Application
import com.netlock.app.scheduler.PolicyEnforcer
import com.netlock.app.scheduler.WatchdogWorker
import com.netlock.app.sync.LiveSyncController
import com.netlock.app.sync.LiveSyncService
import com.netlock.app.sync.SyncWorker
import com.netlock.app.vpn.BlackholeVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class NetLockApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        BlackholeVpnService.ensureNotificationChannel(this)
        LiveSyncService.ensureNotificationChannel(this)
        runCatching {
            WatchdogWorker.enqueue(this)
            SyncWorker.enqueue(this)
        }
        LiveSyncController.init(this)
        appScope.launch {
            PolicyEnforcer.reconcile(this@NetLockApp)
        }
    }
}
