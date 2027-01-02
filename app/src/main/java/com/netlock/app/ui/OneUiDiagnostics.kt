package com.netlock.app.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.netlock.app.dpc.DpcController

data class OneUiDiagnostics(
    val isDeviceOwner: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val hasNotificationPermission: Boolean = true
)

internal fun readOneUiDiagnostics(context: Context, dpc: DpcController): OneUiDiagnostics {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    val ignoringBattery = pm.isIgnoringBatteryOptimizations(context.packageName)
    val exactAlarms = am.canScheduleExactAlarms()
    val notifications = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED

    return OneUiDiagnostics(
        isDeviceOwner = dpc.isDeviceOwner(),
        isIgnoringBatteryOptimizations = ignoringBattery,
        canScheduleExactAlarms = exactAlarms,
        hasNotificationPermission = notifications
    )
}
