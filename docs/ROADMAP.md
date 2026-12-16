# NetLock Feature Roadmap (Post-Release Updates)

All items below can be added as clean in-place updates (`adb install -r app-release.apk`) signed with `netlock-release.jks` without removing Device Owner or accounts.

---

## Generalized Architecture: Triggers × Block Actions

### 1. Triggers (When a Rule Applies)
1. **Immediate (Kill Switch / Focus Lock)** *(implemented for internet)* — Fixed countdown (`15m`–`8h` or custom), extend-only, no early unlock. Extend to optionally trigger any combination of block actions below.
2. **One-Time Schedule** *(planned)* — Specific start and end date/time (e.g., exam or travel block), auto-clears once completed.
3. **Recurring Schedule** *(implemented)* — Weekly days + time window (same-day, overnight, or 24-hour always-on).

### 2. Block Actions (Native Device Owner Enforcement)
1. **Internet Blackhole (`BlackholeVpnService` + `setAlwaysOnVpnPackage`)** *(implemented)* — Strict total blackout or essential-apps-only (`allowedInternetPackages`).
2. **Blocklist App Suspension (`setPackagesSuspended`)** *(implemented in Schedules)* — Grays out chosen apps and blocks launching everywhere.
3. **Allowlist Mode / "Focus Only"** *(planned)* — Pick only the 2–5 apps you want allowed; NetLock automatically suspends every other non-protected user app (`setPackagesSuspended` inverted).
4. **Hide Apps (`setApplicationHidden`)** *(planned)* — Stronger than suspend: removes selected apps from launcher, drawer, search, and notifications without wiping app data.
5. **Block New App Installs (`DISALLOW_INSTALL_APPS` + `DISALLOW_INSTALL_UNKNOWN_SOURCES`)** *(planned)* — Prevents bypassing app blocks by installing another browser or app from Play Store / APK sideloading during an active lock.
6. **Scheduled Private DNS Profile (`setGlobalPrivateDnsModeSpecifiedHost`)** *(baseline implemented)* — Switch to a strict filtering DNS (e.g., NextDNS / ControlD / Cloudflare Family) for specific focus/bedtime windows.
7. **Named App Groups / Presets** *(planned)* — Reusable bundles (e.g. `Socials`, `Browsers`, `Deep Work`) selectable from both Control (immediate) and Schedules.
8. **Optional Extras** *(planned, opt-in)* — Hotspot/Tethering lock (`DISALLOW_CONFIG_TETHERING`) and Do Not Disturb / Status Bar hide (`setStatusBarDisabled`).

### 3. Scoped Sync Device Groups *(planned)*
- **Isolated Group Namespaces (`groups[groupId]` in `sync_state.json`)**: Devices join a named group (e.g. `phones`, `tablets`, `study-devices`). Each group maintains its own schedules, delay, hardening, Private DNS, essential apps, and `knownDevices`—strictly isolated so devices outside a group cannot see or pull that group's state or membership.
- **Anti-Bypass Membership Rules**: Joining a group or adding a device to a group applies immediately (tightening), while leaving a group or switching to a looser group is delay-gated (`delayMinutes`).
- **Backwards-Compatible Scope**: Existing `This Device` (`LOCAL`) and `All Devices` (`default` / global group) continue working seamlessly alongside per-group sync.

### 4. Usability & Defaults Polish *(planned)*
- **Default `Lock VPN settings` (`lockVpn`) to Off**: Change `HardeningConfig.lockVpn` default from `true` to `false` on fresh installs so Tailscale can connect/toggle freely between blackouts without waiting out the release delay (NetLock still enforces always-on VPN lockdown automatically during active blackouts).
- **Per-Schedule Essential Apps Toggle**: Let each internet-blocking schedule choose whether to allow `Essential Internet Apps` or enforce a strict total blackout, with stricter overlapping rules taking precedence (tightening immediate, loosening delay-gated).
- **Allow Local Network (LAN) During Internet Locks (Opt-In)**: Exclude private LAN/discovery subnets (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `224.0.0.0/4`, `fc00::/7`, `fe80::/10`, `ff00::/8`) via `VpnService.Builder.excludeRoute()` and switch to `setAlwaysOnVpnPackage(..., lockdownEnabled = false)` (keeping Always-On VPN + `DISALLOW_CONFIG_VPN` enforced) so local apps (LocalSend, KDE Connect, SMB, Samsung Flow Wi-Fi, LAN SSH) keep working during blackouts. Enabling is delay-gated; disabling is immediate.
- **Strict Serial Pending Queue (FIFO)**: Only the first pending change actively counts down; every subsequent pending change stays paused (`Queued`) and only starts its full delay countdown after the change ahead of it completes or is cancelled (no reordering), preventing bulk parallel loosening.
- **Active-Schedule Lock-In (Wait Until Window Ends)**: Disabling, deleting, or loosening a currently active schedule cannot take effect mid-window—its pending change waits until `max(normalDelayEnd, currentActiveWindowEnd)` (e.g., toggling off a `22:00`–`06:00` bedtime schedule at `00:00` queues until `06:00`; toggling at `05:30` with a `1h` delay waits until `06:30`). Continuous 24/7 schedules (`start == end` on all 7 days) fall back to normal `delayMinutes` so they remain editable.
