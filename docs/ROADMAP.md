# NetLock Feature Roadmap

**Current Finalized Version:** `v2.2.0` *(Closed 2026-12-31 — Android `versionCode = 3` + Go Server `v2.2.0`)*

All updates can be installed in place (`./dev.sh deploy-phone`) signed with `netlock-release.jks` without removing Device Owner or accounts.

---

## Shipped & Closed (`v1.1` – `v2.2.0`)

### 1. Triggers & Schedules
- **Immediate (Quick Lock / Focus / Blackout / Freeze)** — Fixed countdown (`15m`–`8h` or custom up to `30d` / `43,200m`), extend-only, no early unlock. Defaults `allowEssentialApps = true` (one-way tighten `true → false`) with opt-in `suspendNonEssential` (one-way `false → true`).
- **Recurring Schedules** — Weekly days + time window (same-day, overnight, or `24h` always-on) with per-schedule `allowEssentialApps`, `suspendNonEssential`, and finite `1..90d` expiry (default `30d`, auto-disable + 1-click reactivate).

### 2. Block Actions (Native Device Owner Enforcement)
- **Internet Blackhole (`BlackholeVpnService` + `setAlwaysOnVpnPackage`)** — Total blackout or essential-apps-only (`allowedPackages`), RFC 2544/3849 TUN addresses, seamless handover, and API 33+ opt-in `allowLan` route exclusions.
- **App Suspension (`setPackagesSuspended`)** — Device-owned `SuspendMode` (`CUSTOM`, `NON_ESSENTIAL`, `ALL`) plus server-side additive lock-time `suspendedPackages` and `restrictedPackages`.
- **Private DNS Control (`setGlobalPrivateDnsModeSpecifiedHost`)** — `Default` / `Off` / `Custom` DoT hostname enforcement.

### 3. Server-Authoritative Group Master & Hub Integration (`v2.2.0`; see [SERVER_DESIGN.md](SERVER_DESIGN.md))
- **Zero-Dependency Go Server (`netlock/server/`)** — Single binary (`netlock serve` + `netlock ctl`) with atomic JSON state (`~/.local/share/netlock/`), dual-listener auth (`127.0.0.1:8765` + Tailscale IP), isolated groups with `default` and `--clone-from`, and single-delay FIFO pending queue + Active-Schedule Lock-In.
- **Remote Kill Switch & Lock-Time App Overrides** — Group-scoped `remoteKillSwitch` (`Lock` / `Focus` / `Blackout` / `Freeze`, additive `extend: true` on Web active card, idempotent max on Hub/CLI), `restrictedPackages`, and `suspendedPackages` with friendly app autocomplete from device heartbeat `installedApps`.
- **Near-Instant SSE Sync** — Hybrid screen-on SSE (`GET /v2/device/events` via quiet `LiveSyncService` with 25s screen-off grace window + URL-change reconnect) falling back to 15-minute `SyncWorker`, plus `GET /v2/admin/events` (Web Dashboard, 60s safety poll) and `GET /hub/events` (Hub state push + manifest close on group create/delete). While a `Freeze` window is active, `LiveSyncService` dynamically switches notification `4042` from `"Live sync"` to `"Freeze"` + active scope + live chronometer countdown (silently on `BlackholeVpnService`'s `IMPORTANCE_LOW` channel so One UI shows the timer) and reverts to `"Live sync"` when Freeze ends.
- **Time-Bound `suspendScope` (`CUSTOM < NON_ESSENTIAL < ALL`)** — Rides on Quick Lock timer or schedule window, strictly monotonic stricter-wins, auto-reverts to untouched local device `SuspendMode` on expiry (read-only indicator on Android; picker on Web/CLI/Hub).
- **Shared Schema Codegen & Conformance Suite** — `spec/schema.json` + zero-dep `server/cmd/schemagen` generate 1:1 Go/Kotlin types, verified against `spec/conformance/*.json` via `./dev.sh test`.
- **Hub Class B & Class A Facade** — Native `esmodule` mount (`mount`/`unmount`), adaptive desktop layout, `X-NetLock-Actor` `hub:` prefix preservation, and tighten-only `/hub/{manifest,state,command,events}` actions (`lock`, `{focus,blackout,freeze}.{custom,non_essential,all}`, `suspend`, `restrict`) at `all.*` and `<groupId>.*`.

### 4. Usability, Defaults & Cross-Surface Harmonization
- **Defaults & Caps** — `lockVpn` defaults off; `delayMinutes` max `24h` (`1,440m`); Kill Switch max `30d` (`43,200m`); default schedule expiry `30d` (`1..90d`); intentional Android UI floor `MIN_SELECTABLE_DELAY_MINUTES = 15m` release / `1m` debug (`0m` allowed on Web/Go).
- **Strictest-Wins `allowLan`** — `local && group` when synced (`local` when unsynced); Android `Allow LAN` switch forced off and disabled when group disallows LAN.
- **Accurate `internetBlockEndsAtEpochMs`** — Max end timestamp across active internet-blocking sources (`null` on `24/7`), never falling back to `nextTransitionEpochMs`.
- **Mode Taxonomy & Terse UI** — Shared 5-state `EffectiveMode` (`Unlocked`, `Freeze`, `Lock`, `Focus`, `Blackout`), read-only `suspendScope` indicator on Android, `"24h"` schedule windows, `Xd HH:MM:SS` countdowns, unified `min`→`m` / `days`→`d` custom inputs, counts on `Essential` / `Suspend` rows with live dialog title updates, mode-aligned CLI flags (`--lock|--focus|--blackout|--freeze`, `--no-essential`, `--scope`), `Custom | Non-essential | All` pill order, and trimmed notifications (`"Live sync"` ↔ `"Freeze"` countdown, `"Internet locked"`) / snackbars (keeping `"Tailscale Sync"`).
- **Legacy Cleanup** — Removed `v1` JSON key migration, legacy pending-action scrubbers, dead `formatTerseServerSummary`, and legacy `group.<gid>.*` Hub alias.

---

## Next Version Plan (`v2.3.0` — Planning)

*Suggestions and ideas discussed after closing `v2.2.0` will be tracked here before implementation.*

- [ ] **5s Remote Quick Lock Merge Floor (`MIN_REMOTE_KILL_SWITCH_MS = 5_000L`)** — Lower `GroupSyncEngine` remote Quick Lock minimum from `60s` to `5s` (and allow sub-60s remote remainders in `DelayClassifier` while preserving the `1m` local UI input minimum) so `1m` remote locks (`~59.8s` after transit) and sub-minute remote tightenings engage reliably.
- [ ] **Web Dashboard Group Selection Persistence** — Persist selected `groupId` in `localStorage` and fall back to the first group with assigned devices when `default` has `0` devices, preventing page reloads from silently targeting an empty `default` group.
- [ ] **One-Time Schedule** — Specific start and end date/time (e.g., exam or travel block), auto-clears once completed.
- [ ] **Hide Apps (`setApplicationHidden`)** — Stronger than suspend: removes selected apps from launcher, drawer, search, and notifications without wiping app data.
- [ ] **Block New App Installs (`DISALLOW_INSTALL_APPS` + `DISALLOW_INSTALL_UNKNOWN_SOURCES`)** — Prevents bypassing app blocks by installing another browser or sideloading APKs during an active lock.
- [ ] **Scheduled Private DNS Profile** — Switch to a strict filtering DNS (e.g., NextDNS / ControlD / Cloudflare Family) for specific focus/bedtime windows.
- [ ] **Named App Groups / Presets** — Reusable bundles (e.g., `Socials`, `Browsers`, `Deep Work`) selectable from both Control (immediate) and Schedules.
- [ ] **Optional Extras (Opt-In)** — Hotspot/Tethering lock (`DISALLOW_CONFIG_TETHERING`) and Blind Focus (`setStatusBarDisabled` + `KEYGUARD_DISABLE_SECURE_NOTIFICATIONS`).
