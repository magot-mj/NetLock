# NetLock Feature Roadmap (Post-Release Updates)

All items below can be added as clean in-place updates (`./dev.sh deploy-phone`) signed with `netlock-release.jks` without removing Device Owner or accounts.

---

## Generalized Architecture: Triggers × Block Actions

### 1. Triggers (When a Rule Applies)
1. **Immediate (Kill Switch / Focus Lock)** *(implemented in v1.1)* — Fixed countdown (`15m`–`8h` or custom up to `30d` / `43,200m`), extend-only, no early unlock. Defaults `allowEssentialApps = true` (one-way tighten `true → false`), supports opt-in `suspendNonEssential` (one-way `false → true`).
2. **One-Time Schedule** *(planned)* — Specific start and end date/time (e.g., exam or travel block), auto-clears once completed.
3. **Recurring Schedule** *(implemented in v1.1)* — Weekly days + time window (same-day, overnight, or 24-hour always-on) with per-schedule `allowEssentialApps`, `suspendNonEssential`, and finite `1..90d` expiry (default `30d`, auto-disable + 1-click reactivate).

### 2. Block Actions (Native Device Owner Enforcement)
1. **Internet Blackhole (`BlackholeVpnService` + `setAlwaysOnVpnPackage`)** *(implemented in v1.1)* — Strict total blackout or essential-apps-only (`allowedPackages`), RFC 2544/3849 TUN addresses, seamless handover, plus API 33+ opt-in `allowLan` route exclusions.
2. **Blocklist App Suspension (`setPackagesSuspended`)** *(implemented in Schedules)* — Grays out chosen apps and blocks launching everywhere.
3. **Suspend Non-Essential Apps (`suspendNonEssential`)** *(opt-in implemented in v1.1; custom allowlist-only mode planned)* — Suspends every non-protected, non-essential app during an active Kill Switch or schedule.
4. **Hide Apps (`setApplicationHidden`)** *(planned)* — Stronger than suspend: removes selected apps from launcher, drawer, search, and notifications without wiping app data.
5. **Block New App Installs (`DISALLOW_INSTALL_APPS` + `DISALLOW_INSTALL_UNKNOWN_SOURCES`)** *(planned)* — Prevents bypassing app blocks by installing another browser or app from Play Store / APK sideloading during an active lock.
6. **Scheduled Private DNS Profile (`setGlobalPrivateDnsModeSpecifiedHost`)** *(baseline implemented)* — Switch to a strict filtering DNS (e.g., NextDNS / ControlD / Cloudflare Family) for specific focus/bedtime windows.
7. **Named App Groups / Presets** *(planned)* — Reusable bundles (e.g. `Socials`, `Browsers`, `Deep Work`) selectable from both Control (immediate) and Schedules.
8. **Optional Extras** *(planned, opt-in)* — Hotspot/Tethering lock (`DISALLOW_CONFIG_TETHERING`) and Blind Focus (`setStatusBarDisabled` + `KEYGUARD_DISABLE_SECURE_NOTIFICATIONS`).

### 3. Scoped Sync Device Groups & Server-Authoritative Master *(implemented in Go `v2.1.0` + Android `v1.1.0`; see [SERVER_DESIGN.md](SERVER_DESIGN.md))*
- **Server-Authoritative Group Master (Go, Zero-Dependency)**: Single Go binary (`netlock/server/`, `netlock serve` + `netlock ctl`) storing state in `~/.local/share/netlock` (`state.json` + `audit.jsonl`). Phones pull their assigned group read-only via `/v2/device/*` and compute `effective(group, local)`.
- **Isolated Group Namespaces + `default` (`groups[groupId]`)**: Built-in non-deletable `default` group for new/unassigned devices; custom groups are strictly isolated with `--clone-from <group>` creation and delete guards.
- **Single-Delay Group Authority + Local Monotonic Layer**: Server enforces FIFO pending queue + Active-Schedule Lock-In in `group.timezone`; phones trust matured server snapshots directly on pull (1× delay, tracking `(groupId, groupRevision)`) while keeping local monotonic `BOOT_COUNT` timers for local rules, Kill Switches, and Device Owner release.
- **Dual-Listener Auth & Clean `/v2/*` API**: `127.0.0.1:8765` (trusted SSH CLI) and Tailscale IP (`100.106.217.111:8765`, Admin Bearer token / `trustedAdminNodes` via Tailscale `whois` for remote admin; Tailnet read-only for devices).
- **Shared Schema Codegen & Conformance Suite**: `spec/schema.json` + zero-dep `server/cmd/schemagen` generate 1:1 Go/Kotlin types (`GroupPolicy`, `Schedule`, `Hardening`, etc.), and `spec/conformance/*.json` runs against both Go and Android test suites via `./dev.sh test`.

### 4. Usability & Defaults Polish *(implemented in v1.1.0 + Go v2.1.0)*
- **Default `Lock VPN settings` (`lockVpn`) to Off**: Done — Tailscale runs freely between blackouts while NetLock still forces VPN lock during active blackouts.
- **Per-Schedule Essential Apps Toggle**: Done — `Schedule.allowEssentialApps` (default `true`; stricter overlapping rules win).
- **Allow Local Network (LAN) During Internet Locks (Opt-In)**: Done — API 33+ `excludeRoute()` + non-lockdown Always-On VPN (`lockdownEnabled = !allowLan`, empty DPM allowlist).
- **Strict Serial Pending Queue (FIFO)**: Done — only index `0` (`ACTIVE`) counts down; indexes `1+` stay `QUEUED (paused)` with `dedupKey` in-place updates and auto-cancel on tightening.
- **Active-Schedule Lock-In (Wait Until Window Ends)**: Done — enforced even at `delayMinutes == 0`; continuous 24/7 schedules remain editable.
- **Hard Safety Caps**: Done — Kill Switch max **30 days (`43,200 min`)**, `delayMinutes` max **24 hours (`1,440 min`)**.
- **Default Schedule Expiry**: Done — finite `1..90` days (default `30` days), auto-disables on expiry, one-click **Reactivate** refreshes `+30d`.
- **Kill Switch Essential Apps Default**: Done — defaults `allowEssentialApps = true` with one-way tightening (`true → false`).
- **Suspend Non-Essential Apps Toggle**: Done — opt-in `suspendNonEssential` (`default false`) exposed as compact inline chips (`Allow essential` / `Suspend others`) with no collapsed menus.
