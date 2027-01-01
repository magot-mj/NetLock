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

### 3. Scoped Sync Device Groups & Server-Authoritative Master *(implemented in `v2.2.0`; see [SERVER_DESIGN.md](SERVER_DESIGN.md))*
- **Synchronized Versioning (`v2.2.0`, `versionCode = 3`)**: Go server and Android client share `v2.2.0`, `Id` casing, and `spec/schema.json` codegen.
- **Server-Authoritative Group Master (Go, Zero-Dependency)**: Single Go binary (`netlock/server/`, `netlock serve` + `netlock ctl`) storing state in `~/.local/share/netlock` (`state.json` + `audit.jsonl`). Phones pull their assigned group read-only via `/v2/device/*` and compute `effective(group, local)`.
- **Group-Scoped Remote Kill Switch & Frozen Apps (`v2.2.0`)**: `GroupPolicy.remoteKillSwitch` (`Lock` / `Focus` / `no-essential`, merged monotonically on phones) and `GroupPolicy.suspendedPackages` (immediate OS freeze, delay-gated unfreeze) exposed across server API, CLI (`netlock ctl lock` / `suspended`), Web Dashboard (with live countdown & `<datalist>` autocomplete from `Device.installedApps`), and Hub Class A facade (`/hub/*`).
- **Hub Integration (`v2.2.0`)**: Native `esmodule` dashboard mount (`mount`/`unmount`), fluid adaptive layout, `X-NetLock-Actor` `hub:` prefix preservation, and tighten-only `/hub/{manifest,state,command}` actions (`lock`, `focus`, `suspend`, `restrict`) at `all.*` and `<groupId>.*`.
- **Isolated Group Namespaces + `default` (`groups[groupId]`)**: Built-in non-deletable `default` group for new/unassigned devices; `"all"` reserved for Hub broadcast scope; custom groups strictly isolated with `--clone-from <group>` creation and delete guards.
- **Single-Delay Group Authority + Local Monotonic Layer**: Server enforces FIFO pending queue + Active-Schedule Lock-In in `group.timezone`; phones trust matured server snapshots directly on pull (1× delay, tracking `(groupId, groupRevision)`) while keeping local monotonic `BOOT_COUNT` timers for local rules, Kill Switches, and Device Owner release.
- **Dual-Listener Auth & Clean `/v2/*` API**: `127.0.0.1:8765` (trusted SSH CLI / Hub proxy) and Tailscale IP (`100.106.217.111:8765`, Admin Bearer token / `trustedAdminNodes` via Tailscale `whois` for remote admin; optional `--tailscale-device-only` listener restriction).
- **Shared Schema Codegen & Conformance Suite**: `spec/schema.json` + zero-dep `server/cmd/schemagen` generate 1:1 Go/Kotlin types, and `spec/conformance/*.json` runs against both Go and Android test suites via `./dev.sh test`.

### 4. Usability & Defaults Polish *(implemented in v1.1.0–v2.2.0)*
- **Default `Lock VPN settings` (`lockVpn`) to Off**: Done — Tailscale runs freely between blackouts while NetLock still forces VPN lock during active blackouts.
- **Per-Schedule Essential Apps Toggle**: Done — `Schedule.allowEssentialApps` (default `true`; stricter overlapping rules win).
- **Allow Local Network (LAN) During Internet Locks (Opt-In)**: Done — API 33+ `excludeRoute()` + non-lockdown Always-On VPN (`lockdownEnabled = !allowLan`, empty DPM allowlist).
- **Strict Serial Pending Queue (FIFO)**: Done — only index `0` (`ACTIVE`) counts down; indexes `1+` stay `QUEUED (paused)` with `dedupKey` in-place updates and auto-cancel on tightening.
- **Active-Schedule Lock-In (Wait Until Window Ends)**: Done — enforced even at `delayMinutes == 0`; continuous 24/7 schedules remain editable.
- **Hard Safety Caps**: Done — Kill Switch max **30 days (`43,200 min`)**, `delayMinutes` max **24 hours (`1,440 min`)**.
- **Default Schedule Expiry**: Done — finite `1..90` days (default `30` days), auto-disables on expiry, one-click **Reactivate** refreshes `+30d`.
- **Kill Switch Essential Apps Default**: Done — defaults `allowEssentialApps = true` with one-way tightening (`true → false`).
- **Suspend Non-Essential Apps Toggle**: Done — opt-in `suspendNonEssential` (`default false`) exposed as compact inline chips (`Allow essential` / `Suspend others`) with no collapsed menus.
- **Legacy Cleanup (`v2.2.0`)**: Removed `v1` JSON key migration, removed legacy pending-action scrubber, and removed legacy `group.<gid>.*` Hub command alias.

### 5. Shipped Post-v2.2.0 Updates
- **Near-Instant Server Sync (Hybrid Screen-On SSE + 15m Screen-Off Fallback)** *(implemented)*:
  - Go server exposes `GET /v2/device/events?deviceId=...` (stdlib `http.Flusher` SSE over Tailscale/loopback, ~60s `: keepalive` comment, clean shutdown wake channel) pushing `event: sync` (`{"groupId":"...","revision":...}`) whenever a device's `(groupId, group.revision)` changes (including newly queued pending changes via `enqueueOrUpdate`).
  - Android opens the SSE stream inside `LiveSyncService` (`specialUse` foreground service, silent `IMPORTANCE_MIN` channel) with an immediate catch-up `syncNow()` on `ACTION_SCREEN_ON`, pauses immediately during active whole-internet locks, closes SSE after a `25s` grace period on `ACTION_SCREEN_OFF`, and falls back to the 15-minute `WorkManager` `SyncWorker` while screen-off.
- **Time-Bound `suspendScope` on Remote Quick Locks & Group Schedules (`CUSTOM < NON_ESSENTIAL < ALL`)** *(implemented)*:
  - Added `SuspendMode` enum and `suspendScope` to `Schedule` and `RemoteKillSwitch` in `spec/schema.json` (plus `KillSwitchState` on Android) so it rides directly on the Quick Lock timer or schedule window and auto-reverts to the device's untouched local `SuspendMode` / `CUSTOM` list on expiry.
  - Strictly monotonic stricter-wins (`effectiveSuspendMode = max(local.suspendMode, activeLock.suspendScope, activeSchedules.suspendScope)`): looser incoming lock scopes are ignored; mid-lock upgrades are one-way (`CUSTOM → NON_ESSENTIAL → ALL`). On schedules, `IsScheduleSuperset` treats `CUSTOM → NON_ESSENTIAL → ALL` as tightening and downgrades as delay-gated loosening with Active-Schedule Lock-In.
  - Exposed on Hub Class A facade via dotted drill-down (`<scope>.lock` → minutes; `<scope>.{focus,blackout,freeze}.{custom,non_essential,all}` → minutes; 2-segment `focus|blackout|freeze` accepted as `CUSTOM` fallback for saved automations), CLI (`--scope`), and Web Dashboard Quick Lock + Schedule Editor (hidden for `Lock`); **no Android UI picker** (read-only group schedule summary labels only).
