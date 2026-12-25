package com.netlock.app.dpc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DpcIdempotencyTest {

    private val ownPkg = "com.netlock.app"

    @Test
    fun `skips always-on VPN update when package, lockdown, and allowlist already match`() {
        val allowlist = setOf("com.maps", "com.transit")
        assertFalse(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = true,
                currentAllowlist = allowlist,
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = true,
                desiredAllowlist = setOf("com.transit", "com.maps")
            )
        )
    }

    @Test
    fun `updates always-on VPN when package, lockdown flag, or allowlist differs`() {
        val allowlist = setOf("com.maps")
        assertTrue(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = "com.tailscale.ipn",
                currentLockdown = false,
                currentAllowlist = emptySet(),
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = true,
                desiredAllowlist = allowlist
            )
        )
        assertTrue(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = false,
                currentAllowlist = allowlist,
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = true,
                desiredAllowlist = allowlist
            )
        )
        assertTrue(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = true,
                currentAllowlist = allowlist,
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = true,
                desiredAllowlist = setOf("com.maps", "com.signal")
            )
        )
    }

    @Test
    fun `clears always-on VPN only when NetLock itself owns it`() {
        assertTrue(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = true,
                currentAllowlist = emptySet(),
                ownPkg = ownPkg,
                blockAllInternet = false,
                desiredLockdown = false,
                desiredAllowlist = emptySet()
            )
        )
        // Must not stomp on Tailscale or issue redundant clears when already null.
        assertFalse(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = "com.tailscale.ipn",
                currentLockdown = false,
                currentAllowlist = emptySet(),
                ownPkg = ownPkg,
                blockAllInternet = false,
                desiredLockdown = false,
                desiredAllowlist = emptySet()
            )
        )
        assertFalse(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = null,
                currentLockdown = false,
                currentAllowlist = null,
                ownPkg = ownPkg,
                blockAllInternet = false,
                desiredLockdown = false,
                desiredAllowlist = emptySet()
            )
        )
    }

    @Test
    fun `handles allowLan non-lockdown always-on VPN idempotency`() {
        assertFalse(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = false,
                currentAllowlist = emptySet(),
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = false,
                desiredAllowlist = emptySet()
            )
        )
        assertTrue(
            DpcController.shouldUpdateAlwaysOnVpn(
                currentPkg = ownPkg,
                currentLockdown = true,
                currentAllowlist = setOf("com.maps"),
                ownPkg = ownPkg,
                blockAllInternet = true,
                desiredLockdown = false,
                desiredAllowlist = emptySet()
            )
        )
    }
}
