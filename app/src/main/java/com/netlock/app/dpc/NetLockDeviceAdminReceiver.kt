package com.netlock.app.dpc

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.netlock.app.scheduler.PolicyEnforcer

class NetLockDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        PolicyEnforcer.reconcile(context.applicationContext)
    }

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, NetLockDeviceAdminReceiver::class.java)
        }
    }
}
