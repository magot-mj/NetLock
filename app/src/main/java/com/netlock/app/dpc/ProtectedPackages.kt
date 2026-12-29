package com.netlock.app.dpc

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.view.inputmethod.InputMethodManager
import com.netlock.app.model.InstalledApp

object ProtectedPackages {

    private val staticProtected = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency",
        "com.android.dialer",
        "com.android.providers.telephony",
        "com.android.providers.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.incallui",
        "com.samsung.android.dialer",
        "com.samsung.android.messaging",
        "com.sec.android.app.launcher",
        "com.samsung.android.honeyboard",
        "com.google.android.inputmethod.latin",
        "com.google.android.dialer",
        "com.google.android.apps.messaging",
        "com.google.android.gms",
        "com.android.vending",
        "com.tailscale.ipn"
    )

    fun getProtectedSet(context: Context): Set<String> {
        val protected = staticProtected.toMutableSet()
        protected += context.packageName

        val pm = context.packageManager

        // Current default launcher
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            resolveDefaultPackage(pm, homeIntent)?.let { protected += it }
        }

        // Current dialer
        runCatching {
            val dialIntent = Intent(Intent.ACTION_DIAL)
            resolveDefaultPackage(pm, dialIntent)?.let { protected += it }
        }

        // Current default SMS app
        runCatching {
            Telephony.Sms.getDefaultSmsPackage(context)?.let { protected += it }
        }

        // Enabled input methods (keyboards)
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.forEach { info ->
                protected += info.packageName
            }
        }

        return protected
    }

    fun filterSuspendable(context: Context, packages: Set<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val protected = getProtectedSet(context)
        return packages.filterTo(mutableSetOf()) { it.isNotBlank() && it !in protected }
    }

    fun getNonEssentialSuspendablePackages(
        context: Context,
        exemptPackages: Set<String>
    ): Set<String> {
        val pm = context.packageManager
        val protected = getProtectedSet(context)
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        return installed.asSequence()
            .filter { info ->
                info.packageName !in protected &&
                    info.packageName !in exemptPackages &&
                    (pm.getLaunchIntentForPackage(info.packageName) != null ||
                        (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
            }
            .map { it.packageName }
            .toSet()
    }

    fun getInstalledAppInfos(context: Context): List<InstalledApp> {
        val pm = context.packageManager
        val protected = getProtectedSet(context)
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        return installed.asSequence()
            .filter { info ->
                info.packageName !in protected &&
                    (pm.getLaunchIntentForPackage(info.packageName) != null ||
                        (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
            }
            .distinctBy { it.packageName }
            .map { info ->
                val label = runCatching { pm.getApplicationLabel(info)?.toString()?.trim() }
                    .getOrNull()
                    .orEmpty()
                    .ifBlank { info.packageName }
                InstalledApp(packageName = info.packageName, label = label)
            }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
            .toList()
    }

    private fun resolveDefaultPackage(pm: PackageManager, intent: Intent): String? {
        val resolveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        return resolveInfo?.activityInfo?.packageName
    }
}
