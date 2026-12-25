package com.netlock.app.dpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.netlock.app.model.DnsConfig
import com.netlock.app.model.DnsMode
import com.netlock.app.model.Hardening

class DpcController(context: Context) {

    private val appContext: Context = context.applicationContext
    private val dpm: DevicePolicyManager =
        appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val admin: ComponentName = NetLockDeviceAdminReceiver.getComponentName(appContext)

    fun isDeviceOwner(): Boolean {
        return runCatching { dpm.isDeviceOwnerApp(appContext.packageName) }.getOrDefault(false)
    }

    fun applyUninstallBlock(blocked: Boolean) {
        if (!isDeviceOwner()) return
        runCatching {
            dpm.setUninstallBlocked(admin, appContext.packageName, blocked)
        }.onFailure {
            Log.w(TAG, "setUninstallBlocked($blocked) failed", it)
        }
    }

    fun applyHardening(config: Hardening, forceVpnAndDnsLock: Boolean) {
        if (!isDeviceOwner()) return

        setUserRestriction(UserManager.DISALLOW_CONFIG_VPN, config.lockVpn || forceVpnAndDnsLock)
        setUserRestriction(
            UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
            config.lockPrivateDns || forceVpnAndDnsLock
        )
        setUserRestriction(UserManager.DISALLOW_CONFIG_DATE_TIME, config.lockDateTime)
        setUserRestriction(UserManager.DISALLOW_SAFE_BOOT, config.blockSafeBoot)
        setUserRestriction(UserManager.DISALLOW_ADD_USER, config.blockAddUser)
        setUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, config.blockDebugging)
        setUserRestriction(UserManager.DISALLOW_FACTORY_RESET, config.blockFactoryReset)

        if (config.lockDateTime) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    dpm.setAutoTimeEnabled(admin, true)
                    dpm.setAutoTimeZoneEnabled(admin, true)
                } else {
                    @Suppress("DEPRECATION")
                    dpm.setAutoTimeRequired(admin, true)
                }
            }.onFailure {
                Log.w(TAG, "Failed to lock auto time", it)
            }
        }
    }

    fun applyInternetBlock(
        blockAllInternet: Boolean,
        lockdownAllowlist: Set<String>,
        privateDnsWhenAllowed: DnsConfig,
        allowLan: Boolean = false
    ) {
        if (!isDeviceOwner()) return

        val desiredLockdown = !allowLan
        val desiredDpmAllowlist = if (desiredLockdown) lockdownAllowlist else emptySet()

        val currentPkg = runCatching { dpm.getAlwaysOnVpnPackage(admin) }.getOrNull()
        val currentLockdown = runCatching { dpm.isAlwaysOnVpnLockdownEnabled(admin) }.getOrDefault(false)
        val currentAllowlist = runCatching { dpm.getAlwaysOnVpnLockdownWhitelist(admin) }.getOrNull()
        val needsVpnUpdate = shouldUpdateAlwaysOnVpn(
            currentPkg = currentPkg,
            currentLockdown = currentLockdown,
            currentAllowlist = currentAllowlist,
            ownPkg = appContext.packageName,
            blockAllInternet = blockAllInternet,
            desiredLockdown = desiredLockdown,
            desiredAllowlist = desiredDpmAllowlist
        )

        if (blockAllInternet) {
            if (lockdownAllowlist.isEmpty()) {
                // Turn Private DNS off during total blackhole so DoT queries do not leak
                applyPrivateDnsPolicy(DnsConfig(DnsMode.OFF, ""))
            } else {
                // Essential apps bypass the blackhole, so honor configured baseline DNS
                applyPrivateDnsPolicy(privateDnsWhenAllowed)
            }
            setUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS, true)
            setUserRestriction(UserManager.DISALLOW_CONFIG_VPN, true)

            if (needsVpnUpdate) {
                runCatching {
                    if (desiredLockdown) {
                        dpm.setAlwaysOnVpnPackage(admin, appContext.packageName, true, desiredDpmAllowlist)
                    } else {
                        // Android rejects non-empty lockdown whitelists when lockdownEnabled = false.
                        dpm.setAlwaysOnVpnPackage(admin, appContext.packageName, false)
                    }
                }.onFailure {
                    Log.w(TAG, "setAlwaysOnVpnPackage(lockdown=$desiredLockdown) failed", it)
                }
            }
        } else {
            if (needsVpnUpdate) {
                runCatching {
                    dpm.setAlwaysOnVpnPackage(admin, null, false)
                }.onFailure {
                    Log.w(TAG, "Clearing Always-On VPN failed", it)
                }
            }

            applyPrivateDnsPolicy(privateDnsWhenAllowed)
        }
    }

    fun applyPrivateDnsPolicy(config: DnsConfig) {
        if (!isDeviceOwner()) return
        val currentMode = runCatching { dpm.getGlobalPrivateDnsMode(admin) }.getOrNull()
        val currentHost = runCatching { dpm.getGlobalPrivateDnsHost(admin) }.getOrNull()
        runCatching {
            when (config.mode) {
                DnsMode.OFF -> {
                    if (currentMode != DevicePolicyManager.PRIVATE_DNS_MODE_OFF) {
                        @Suppress("DEPRECATION")
                        dpm.setGlobalSetting(admin, "private_dns_mode", "off")
                    }
                }

                DnsMode.LOCKED_HOST -> {
                    val host = config.hostname.trim()
                    if (host.isNotBlank() &&
                        (currentMode != DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME || currentHost != host)
                    ) {
                        dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
                    }
                }

                DnsMode.SYSTEM_DEFAULT -> {
                    if (currentMode != DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC) {
                        dpm.setGlobalPrivateDnsModeOpportunistic(admin)
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "applyPrivateDnsPolicy(${config.mode}) failed", it)
        }
    }

    fun syncSuspendedPackages(
        desired: Set<String>,
        previouslySuspended: Set<String>
    ): Set<String> {
        if (!isDeviceOwner()) return emptySet()

        val desiredSafe = ProtectedPackages.filterSuspendable(appContext, desired)
        val toUnsuspend = previouslySuspended - desiredSafe

        if (toUnsuspend.isNotEmpty()) {
            runCatching {
                dpm.setPackagesSuspended(admin, toUnsuspend.toTypedArray(), false)
            }.onFailure {
                Log.w(TAG, "Failed to unsuspend packages: $toUnsuspend", it)
            }
        }

        if (desiredSafe.isEmpty()) {
            return emptySet()
        }

        val failed = runCatching {
            dpm.setPackagesSuspended(admin, desiredSafe.toTypedArray(), true).toSet()
        }.onFailure {
            Log.w(TAG, "Failed to suspend packages: $desiredSafe", it)
        }.getOrDefault(desiredSafe)

        return desiredSafe - failed
    }

    fun releaseDeviceOwnerCleanly(previouslySuspended: Set<String>) {
        if (!isDeviceOwner()) return

        if (previouslySuspended.isNotEmpty()) {
            runCatching {
                dpm.setPackagesSuspended(admin, previouslySuspended.toTypedArray(), false)
            }.onFailure { Log.w(TAG, "Unsuspend during release failed", it) }
        }

        runCatching {
            dpm.setAlwaysOnVpnPackage(admin, null, false)
        }.onFailure { Log.w(TAG, "Clear Always-On VPN during release failed", it) }

        runCatching {
            dpm.setGlobalPrivateDnsModeOpportunistic(admin)
        }.onFailure { Log.w(TAG, "Restore Private DNS during release failed", it) }

        MANAGED_RESTRICTIONS.forEach { restriction ->
            setUserRestriction(restriction, false)
        }

        applyUninstallBlock(false)

        runCatching {
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(appContext.packageName)
        }.onFailure { Log.w(TAG, "clearDeviceOwnerApp failed", it) }
    }

    private fun setUserRestriction(key: String, restricted: Boolean) {
        runCatching {
            if (restricted) {
                dpm.addUserRestriction(admin, key)
            } else {
                dpm.clearUserRestriction(admin, key)
            }
        }.onFailure {
            Log.w(TAG, "UserRestriction $key=$restricted failed", it)
        }
    }

    companion object {
        private const val TAG = "DpcController"

        private val MANAGED_RESTRICTIONS = listOf(
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_FACTORY_RESET
        )

        internal fun shouldUpdateAlwaysOnVpn(
            currentPkg: String?,
            currentLockdown: Boolean,
            currentAllowlist: Set<String>?,
            ownPkg: String,
            blockAllInternet: Boolean,
            desiredLockdown: Boolean,
            desiredAllowlist: Set<String>
        ): Boolean {
            return if (blockAllInternet) {
                if (desiredLockdown) {
                    currentPkg != ownPkg ||
                        !currentLockdown ||
                        (currentAllowlist ?: emptySet()) != desiredAllowlist
                } else {
                    currentPkg != ownPkg || currentLockdown
                }
            } else {
                currentPkg == ownPkg
            }
        }
    }
}
