# NetLock Server Design (`netlock-server`)

**Date:** 2026-12-31  
**Status:** Finalized & Closed (`v2.2.0` — synchronized with Android `v2.2.0` / `versionCode = 3`)  
**Language & Stack:** Go (standard library only — zero third-party dependencies) + embedded vanilla HTML/CSS/ES-module Web Dashboard  
**Binary:** Single compiled binary `netlock` (`netlock serve` + `netlock ctl`)  
**Code Location:** `netlock/server/` (legacy Python `sync-server/` removed)  
**Runtime Data Dir:** `~/.local/share/netlock` (`0700`)

> **Future Kotlin + Ktor Migration Note:** All JSON field names (`camelCase`), `Id` word casing, and `PendingAction` `"type"` discriminator tags share strict 1:1 parity across Go structs, JSON payloads, and Kotlin `kotlinx.serialization` ([PolicyModels.kt](../app/src/main/java/com/netlock/app/model/PolicyModels.kt)) so a future Ktor `:server` sharing a `:shared` Kotlin module can load `~/.local/share/netlock/state.json` and serve `/v2/*` as a drop-in replacement without Android client changes.

---

## 1. System Role & Core Invariants

1. **Server-Authoritative Group Master (Single Authority per Scope):**
   - The server is the sole authority for **Group policies** (`groups[groupId]`) and **device-to-group assignments** (`devices[deviceId].groupId`).
   - Android devices are **read-only subscribers** for their assigned group policy (including group-scoped `remoteKillSwitch` and `suspendedPackages`) and remain autonomous owners of their own **`LOCAL` (`This Device`)** rules and **local Kill Switches**.
   - On-device policy evaluation computes:
     `effectivePolicy = stricter(groupPolicy, localPolicy)`
     A device can always add stricter local rules, but can never weaken or overwrite its group policy.
   - **No per-device server targeting:** To target a single phone with different rules or locks, place it in its own group. Group ID `"all"` is reserved for the Hub facade broadcast scope.
2. **Single-Delay Group Anti-Bypass + Local Monotonic Layer:**
   - **Server (Group Scope):** Group tightenings apply immediately and bump `revision`. Group loosenings enter that group's **strict serial FIFO pending queue** and enforce **Active-Schedule Lock-In** (`max(normalDelayEnd, currentActiveWindowEnd)`), even when `delayMinutes == 0`.
   - **Device (Pull & Local Scope):** Phones trust the Fedora server and apply matured group policy snapshots directly on pull (1× delay, tracking `(groupId, groupRevision)` to avoid group-switch revision rollback), while enforcing local monotonic `BOOT_COUNT`-anchored timers for `LOCAL` rules, Kill Switches, and Device Owner release.

---

## 2. Repository & Package Layout (`netlock/server/`)

```text
netlock/server/
├── go.mod                      # Zero third-party dependencies (stdlib only)
├── cmd/netlock/
│   └── main.go                 # Dispatcher: `netlock serve` | `netlock ctl ...` | `netlock version`
└── internal/
    ├── model/                  # Pure structs + 1:1 JSON tags matching Kotlin PolicyModels
    │   ├── policy.go           # GroupPolicy, Schedule, Hardening, DnsMode, DnsConfig, PendingChange, PendingAction
    │   ├── state.go            # ServerState (schemaVersion: 2), Group, Device, ServerConfig, AuditEvent
    │   └── wire.go             # HTTP DTOs (v2 device, v2 admin, health, error)
    ├── policy/                 # Pure domain logic (ZERO I/O; injected clock for deterministic tests)
    │   ├── evaluator.go        # Timezone-aware schedule windows, active-window end, FIFO queue maturation
    │   ├── classifier.go       # Outcome, FIFO queue helpers, settings/app-list/group-move mutations
    │   ├── strictness.go       # Pure strictness/superset predicates (10,080-min weekly proof, DNS, hardening, LAN)
    │   ├── schedules.go        # Schedule validation and Upsert/Disable/Delete mutations
    │   ├── killswitch.go       # RemoteKillSwitch engage/extend and one-way tighten mutations
    │   ├── conformance_test.go # Shared spec/conformance/*.json runner
    │   └── policy_test.go
    ├── store/                  # Storage HAL interface + Atomic JSON implementation
    │   ├── store.go            # Store interface (LoadConfig, LoadState, SaveState, AppendAudit, ReadAuditTail)
    │   ├── json_store.go       # sync.RWMutex + fsync + .bak recovery + 5 MB audit rotation & gzip archive
    │   └── store_test.go
    ├── auth/                   # Network, token & Tailscale identity enforcement
    │   ├── auth.go             # Tailnet/loopback check, subtle.ConstantTimeCompare, trustedAdminNodes via tailscaled Unix socket whois, Option C ActorLabel
    │   └── auth_test.go
    ├── api/                    # stdlib net/http router & handlers (Go 1.22+ method/path patterns)
    │   ├── server.go           # Dual-listener HTTP server, graceful SIGINT/SIGTERM shutdown, 1-min maturation tick
    │   ├── device_handlers.go  # GET /v2/device/policy, POST /v2/device/heartbeat (incl. installedApps catalog)
    │   ├── device_events.go    # SSE hub: GET /v2/device/events, GET /v2/admin/events, GET /hub/events (clean shutdown & manifest close)
    │   ├── admin_handlers.go   # /v2/admin/* endpoints for CLI & web dashboard (incl. activeKillSwitchModes)
    │   ├── hub_handlers.go     # Tighten-only Hub Class A facade (/hub/manifest, /hub/state, /hub/command)
    │   └── api_test.go
    ├── cli/                    # `netlock ctl` HTTP client (localhost or Tailscale + Admin Bearer token)
    │   ├── client.go
    │   ├── cli.go              # Entrypoint & status/device/pending/audit commands (uses policy.KillSwitchMode)
    │   ├── cli_group.go        # group list/create/show/delete
    │   ├── cli_policy.go       # delay/hardening/dns/lan/lock commands
    │   ├── cli_schedule.go     # schedule list/add/edit/enable/disable/delete
    │   ├── cli_apps.go         # restricted/suspended list/add/remove/replace
    │   └── cli_test.go
    └── web/                    # `//go:embed static/*` dashboard (8 flat ES modules: state, dom, api, modals, view-controls, view-workspace, view-groups, app)
```

---

## 3. Storage Layer & Disk Layout (`~/.local/share/netlock`)

All runtime state lives outside the Git repo under `~/.local/share/netlock` (`chmod 0700`); all files inside are written with `0600` permissions.

### Files
1. **`config.json`** (`0600`):
   - `adminToken`: randomly generated via `crypto/rand` on first run if absent.
   - `defaultGroup`: `"default"`.
   - `defaultTimezone`: Fedora local IANA timezone (e.g. `"America/Vancouver"`).
   - `trustedAdminNodes`: optional list of Tailscale node names (e.g. `["idea-s3"]`) authorized for passwordless Tailnet admin access via `/run/tailscale/tailscaled.sock` `whois`.
2. **`state.json`** (`0600`, `schemaVersion: 2`):
   - Guarded in memory by `sync.RWMutex`.
   - Persisted atomically via write to `state.json.tmp` → `fsync()` → snapshot previous valid file to `state.json.bak` → `os.Rename()` → `state.json`. `LoadConfig` and `LoadState` automatically recover from `.bak` if the primary file fails to parse (returning the original error if `.bak` is missing or corrupt).
   - Top-level structure:
     - `schemaVersion`: `2`
     - `revision`: global monotonic `int64`
     - `groups`: `map[groupId]*Group`
       - `id`, `name`, `timezone` (IANA), `revision`
       - `policy` (`GroupPolicy`):
         - `delayMinutes` (int, `0..1440`, 24h cap)
         - `schedules`: `map[scheduleId]Schedule` (`startMin`, `endMin`, `updatedAtMs`, `allowEssentialApps: bool`, `suspendNonEssential: bool`, `expiresAtMs: int64` in `1..90` days, default `30` days, etc.)
         - `hardening`: `Hardening` (`lockVpn` defaults to `false`)
         - `dns`: `DnsConfig`
         - `allowedPackages` → replaced by `restrictedPackages`: `[]string` (normalized to `[]`, lock-time subtraction from device-local Essential internet allowlist)
         - `suspendedPackages`: `[]string` (normalized to `[]`, never `null`; lock-time extra apps suspended only during active `Suspend`/`Focus` windows)
         - `remoteKillSwitch`: `RemoteKillSwitch` (`id`, `issuedAtMs`, `expiresAtMs`, `allowEssentialApps`, `suspendNonEssential`, `reason`)
         - `allowLan`: `bool` (LAN opt-in, defaults to `false`)
       - `pendingQueue`: ordered `[]PendingChange` (`createdAtMs`, `startedAtMs`, `effectiveAtMs`, `action: PendingAction`)
     - `devices`: `map[deviceId]*Device`
       - `id` (immutable Android UUID), `name`, `groupId`, `appVersion`, `lastSeenMs`, `lastPulledRevision`, `installedApps` (`[]InstalledApp{packageName, label}`)
3. **`audit.jsonl`** (`0600`, `O_APPEND`):
   - Append-only JSON Lines log, one record per state mutation or queue event:
     `{"timestampMs": ..., "actor": "cli@localhost", "groupId": "phones", "action": "...", "outcome": "applied|queued|cancelled", "detail": "..."}`
   - Rotates automatically at `5 MB` (keeping `.1` and `.2` hot); the oldest `.2` segment is gzipped atomically to `<archiveDir>/audit/netlock-audit-<UTC>.jsonl.gz` (configured via `--archive-dir`, default `/mnt/data/archive/netlock/audit/`, falling back to `<dataDir>/audit-archive/` if `/mnt/data/archive` is unavailable).
   - Scheduled snapshots via `./dev.sh backup` write to `/mnt/data/backup/netlock/` (`0600`), keep the newest `14`, and move older archives to `/mnt/data/archive/netlock/backups/`.

### Storage HAL Interface
`internal/store/store.go` defines a minimal `Store` interface (`LoadConfig`, `LoadState`, `SaveState`, `AppendAudit`, `ReadAuditTail`) so business logic never touches files directly and tests can run against in-memory or temp-dir stores (leaving a clean seam if SQLite is ever needed later).

### Fresh Start Policy (`~/.local/share/netlock`)
- `~/.local/share/netlock/` initializes cleanly with fresh `config.json` and `state.json` on first run; legacy `sync_state.json` migration was intentionally dropped so v2 starts clean (the old `~/netlock-sync/data/` directory remains untouched on disk as a backup).

---

## 4. Groups & Device Assignment Semantics

- **Built-in `default` group:**
  - Always exists, serves as the landing group for unregistered devices, and cannot be deleted.
  - Fresh-install baseline:
    - `delayMinutes`: `15`
    - `timezone`: server local IANA timezone (`America/Vancouver`)
    - `schedules`: `{}`
    - `hardening`: `lockVpn: false`, `lockPrivateDns: true`, `lockDateTime: true`, `blockSafeBoot: true`, `blockAddUser: true`, `blockDebugging: false`, `blockFactoryReset: false`
    - `dns`: `{ "mode": "SYSTEM_DEFAULT", "hostname": "" }`
    - `restrictedPackages`: `[]`
    - `suspendedPackages`: `[]`
    - `allowLan`: `false`
- **Strictly isolated groups:** Groups do **not** inherit from `default` or each other. Once a device is assigned to `phones`, it receives only `phones`'s policy.
- **Cloning on creation:** `netlock ctl group create <id> --clone-from <sourceGroup>` copies an existing group's policy baseline (e.g. `default`'s essential internet apps) so new groups don't start empty by accident.
- **Auto-registration:** When a new `deviceId` calls `/v2/device/policy` or `/v2/device/heartbeat`, it is automatically registered and assigned to `"default"`.
- **Device keying:** Devices are keyed by immutable `id` (`deviceId`); `netlock ctl device assign` accepts either `id` or a unique `name` (e.g. `s23`, `s9`).
- **Group deletion guard:** `default` cannot be deleted. A custom group with assigned devices (or active pending device moves referencing it) cannot be deleted until all devices are reassigned elsewhere.

---

## 5. Server-Side Anti-Bypass Policy Engine (`internal/policy`)

All policy classification and evaluation functions are pure (zero I/O) with an explicit `nowMs` timestamp.

### Tightening vs. Loosening Rules
- **Immediate (tightening):**
  - Increase `delayMinutes`
  - Add, enable, or expand a `Schedule` (10,080-minute weekly coverage superset), tighten `allowEssentialApps` (`true -> false` when `blockAllInternet` is true), enable `suspendNonEssential` (`false -> true`), extend `expiresAtMs`, reactivate an expired schedule (refreshes `expiresAtMs` to `+30d`), add `blockedPackages`, or enable `blockAllInternet`
  - Enable any `Hardening` flag
  - Tighten `DnsConfig` (`OFF -> SYSTEM_DEFAULT/LOCKED_HOST`, `SYSTEM_DEFAULT -> LOCKED_HOST`)
  - Add packages to `restrictedPackages` (immediate lock-time internet block override)
  - Add packages to `suspendedPackages` (immediate addition to lock-time suspend override list)
  - Engage, extend, or tighten `remoteKillSwitch` (longer `expiresAtMs`, `allowEssentialApps: true -> false`, `suspendNonEssential: false -> true`)
  - Disable `allowLan` (`true -> false`)
  - Create a group, or assign a device to a group whose policy is equal or stricter across every dimension
- **Delay-Gated (loosening → queued):**
  - Decrease `delayMinutes`
  - Disable, delete, or narrow a `Schedule`, set `allowEssentialApps` (`false -> true` when `blockAllInternet` is true), disable `suspendNonEssential` (`true -> false`), shorten `expiresAtMs`, remove `blockedPackages`, or disable `blockAllInternet`
  - Disable any `Hardening` flag
  - Loosen `DnsConfig` (`LOCKED_HOST -> SYSTEM_DEFAULT/OFF`, `SYSTEM_DEFAULT -> OFF`, or changing `LOCKED_HOST` hostname)
  - Remove packages from `restrictedPackages` (`loosen_restricted_apps`)
  - Remove packages from `suspendedPackages` (`loosen_suspended_apps`)
  - Enable `allowLan` (`false -> true`)
  - Move a device to a group where **any** policy dimension is looser than its current group (queued in the **old group's** FIFO pending queue as `loosen_device_group`)

### Strict Serial FIFO Pending Queue
- Only `pendingQueue[0]` actively counts down (`startedAtMs` and `effectiveAtMs` populated; status `ACTIVE`).
- Items at index `1+` stay paused (`startedAtMs = null`, `effectiveAtMs = null`; status `QUEUED`) and cannot be reordered.
- **Maturation:** Runs on every read/write and via a 1-minute server background ticker. `MatureGroup` also auto-disables any enabled schedule with `expiresAtMs > 0 && nowMs >= expiresAtMs` (`Actor: "system:expiry"`, `Action: "schedule_expire"`). When `nowMs >= pendingQueue[0].effectiveAtMs`, item `0` applies, `group.revision` bumps, an `applied` event is written to `audit.jsonl`, item `0` is popped, and the new `pendingQueue[0]` (if any) starts its countdown fresh from `nowMs` using the then-current `delayMinutes` + Active-Schedule Lock-In.
- **Deduplication (`dedupKey`):**
  - Keys: `delay`, `hardening`, `dns`, `restricted_apps`, `suspended_apps`, `lan`, `schedule:<scheduleId>`, `device_group:<deviceId>`.
  - Queueing another loosening with an existing `dedupKey` updates that entry's payload in place without resetting/shortening an active countdown or jumping ahead in the FIFO queue.
  - Applying an immediate tightening automatically cancels any obsolete pending item sharing the same `dedupKey` (if that was index `0`, index `1` starts its full countdown from `nowMs`).
- **Cancellation:** Any pending item can be cancelled immediately (`outcome: "cancelled"` in `audit.jsonl`). Cancelling index `0` immediately starts index `1`'s full countdown from `nowMs`.

### Active-Schedule Lock-In
- When a schedule-loosening action (`disable_schedule`, `delete_schedule`, `loosen_schedule`) or a loosening `loosen_device_group` reaches index `0`, the engine checks whether the target schedule (or any schedule in the old group for a group move) is currently active in `group.timezone`:
  - If active and **not** a continuous 24/7 schedule (`startMin == endMin` on all 7 days):
    `effectiveAtMs = max(nowMs + delayMinutes, currentActiveWindowEndMs)`
  - Active non-24/7 windows still lock in schedule loosenings and loosening group moves even when `delayMinutes == 0`.
  - Continuous 24/7 schedules fall back to normal `delayMinutes` so they remain editable.

### Unified `PendingAction` `"type"` Tags (Go & Kotlin)
- `decrease_delay`
- `delete_schedule`
- `disable_schedule`
- `loosen_schedule`
- `loosen_hardening`
- `loosen_dns`
- `loosen_restricted_apps`
- `loosen_suspended_apps`
- `loosen_lan`
- `loosen_device_group`

---

## 6. Network Listeners, Auth & API Endpoints

> **Legacy `/v1/sync` Dropped (Option A, 2026-12-17):** The Go server implements `/health` and `/v2/*` cleanly without a legacy `/v1/sync` bridge. The legacy Python `sync-server/` directory has been removed.

### Dual-Listener Binding
`netlock serve` binds two HTTP sockets in the same Go process (LAN interfaces are never bound):
1. **`127.0.0.1:8765`** — Loopback listener for local SSH `netlock ctl` usage (trusted; no Bearer token required).
2. **`100.106.217.111:8765`** (or configured `--tailscale-ip`) — Tailscale listener for Android devices, remote laptop `netlock ctl`, and future Tailscale web dashboard.

### Authorization Matrix
- Any request whose peer IP is neither loopback nor Tailnet (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`) → `403 Forbidden`.
- **Device & Health routes (`/health`, `/v2/device/*`):** Permitted for Tailnet & loopback peers. Strictly scoped to the requesting `deviceId`'s assigned group; cannot enumerate other groups or mutate server policy.
- **Admin routes (`/v2/admin/*`):**
  - On `127.0.0.1` listener: allowed without token (Fedora local / SSH user).
  - On Tailscale IP listener: allowed if **either** the peer's cryptographically verified Tailscale node name (via `/run/tailscale/tailscaled.sock` `whois`) is in `trustedAdminNodes` **or** a valid `Authorization: Bearer <adminToken>` header is provided (`subtle.ConstantTimeCompare`; untrusted phones on the Tailnet remain read-only and get `401` without a token).
- **Actor labeling (Option C):**
  - Loopback: uses sanitized `X-NetLock-Actor` header. Actors already prefixed with `hub:` (forwarded by Hub) are preserved verbatim to avoid double-prefixing; other actors get `"cli:<actor>"`, falling back to `"cli@localhost"`.
  - Tailnet: uses `"admin@<tailscale-node>"` from `/run/tailscale/tailscaled.sock` `whois`, falling back to `"admin@<ip>"` (ignores `X-NetLock-Actor` on Tailnet to prevent identity spoofing).

### HTTP Endpoints

| Surface | Method & Path | Purpose |
| --- | --- | --- |
| **Health** | `GET /health` | Server time (`serverTimeMs`), global `revision`, ok status |
| **Device** | `GET /v2/device/policy?deviceId=...&deviceName=...&appVersion=...` | Auto-register if new (`default`), mature FIFO queue, update heartbeat, return assigned group policy snapshot + revision |
| **Device** | `POST /v2/device/heartbeat` | Record `lastSeenMs`, optional `lastPulledRevision` (`*int64`), `appVersion`, and optional `installedApps` launchable app catalog |
| **Device** | `GET /v2/device/events?deviceId=...` | Loop-free SSE stream emitting `event: sync` (`{"groupId","revision"}`) on connect and whenever the device's `(groupId, group.revision)` changes, plus `60s` `: keepalive` comments |
| **Admin** | `GET /v2/admin/status` | Full overview (groups, devices incl. `installedApps`, pending queues, `activeKillSwitchModes`, `serverTimeMs`, `revision`) |
| **Admin** | `GET /v2/admin/events` | Admin SSE stream emitting `event: sync` (`{"revision"}`) on connect and revision changes, plus `30s` `: keepalive` comments |
| **Admin** | `GET /v2/admin/groups`, `POST /v2/admin/groups` | List groups; create group (`"all"` reserved; optional `cloneFrom`) |
| **Admin** | `GET /v2/admin/groups/{id}`, `DELETE /v2/admin/groups/{id}` | Inspect group; delete custom empty group |
| **Admin** | `PUT/DELETE /v2/admin/groups/{id}/schedules/{sid}`, `POST .../enable`, `POST .../disable` | Add/edit/enable/disable/delete `Schedule` (classified tighten vs loosen) |
| **Admin** | `PUT /v2/admin/groups/{id}/delay` | Set group `delayMinutes` (`0..1440`; Android enforces intentional `15m` release / `1m` debug UI floor) |
| **Admin** | `PUT /v2/admin/groups/{id}/hardening` | Update group `Hardening` |
| **Admin** | `PUT /v2/admin/groups/{id}/dns` | Update group `DnsConfig` |
| **Admin** | `PUT /v2/admin/groups/{id}/restricted-apps` | Replace/add/remove `restrictedPackages` (add immediate, remove delay-gated) |
| **Admin** | `PUT /v2/admin/groups/{id}/suspended-apps` | Replace/add/remove lock-time `suspendedPackages` (add immediate, remove delay-gated) |
| **Admin** | `POST /v2/admin/groups/{id}/kill-switch` | Engage, extend, or tighten group `remoteKillSwitch` (`1..43200` min; `extend: true` adds onto active expiry capped at `+30d`, default `false` uses idempotent `max(cur, now+dur)`) |
| **Admin** | `PUT /v2/admin/groups/{id}/lan` | Set group `allowLan` (strictest-wins merge on synced devices: `local && group`) |
| **Admin** | `GET /v2/admin/groups/{id}/pending`, `DELETE /v2/admin/groups/{id}/pending/{pid}` | Inspect or cancel a FIFO pending item |
| **Admin** | `GET /v2/admin/devices`, `PUT /v2/admin/devices/{dev}/group` | List devices; assign/move device group (anti-bypass checked) |
| **Admin** | `GET /v2/admin/audit` | Tail recent `audit.jsonl` entries (filterable by `group` / `limit`) |
| **Hub Facade** | `GET /hub/manifest`, `GET /hub/state`, `GET /hub/events`, `POST /hub/command` | Read-only overview (`mode` [`Unlocked | Freeze | Lock | Focus | Blackout`], auto-hiding `Quick Lock` / `Queue`, `Devices`, `Schedules`, `Groups`, plus hidden `internet_blocked` / `suspend_active`; no `header` entity so Hub shows `[Open]`), SSE `event: state` stream (`30s` tick re-check + closes on group create/delete to refresh `/hub/manifest`), + `hidden` tighten-only actions at `all.*` and `<groupId>.*`: `lock`, `{focus,blackout,freeze}.{custom,non_essential,all}`, `suspend`, `restrict` (2-segment `focus|blackout|freeze` accepted as `CUSTOM` fallback for saved automations; no loosening allowed; app options fall back globally for empty groups) |

---

## 7. CLI (`netlock ctl`) & Web Dashboard

Defaults to `http://127.0.0.1:8765` on Fedora; accepts global `--server` (`NETLOCK_SERVER`), `--token` (`NETLOCK_ADMIN_TOKEN`), and `--json` (raw JSON output). `--group` defaults to `"default"` across all group-scoped commands.

- `netlock ctl status` *(includes `restricted=<N>  suspended=<N>` and active `lock=` / `focus=` / `blackout=` / `freeze=` countdown)*
- `netlock ctl group list | create <id> [--name ...] [--tz ...] [--clone-from <group>] | show <id> | delete <id>`
- `netlock ctl device list | assign <deviceId-or-name> <groupId>`
- `netlock ctl schedule list|add|edit|enable|disable|delete [--group default] [--lock|--focus|--blackout|--freeze] [--no-essential] [--scope custom|non-essential|all] [--expires-days <1..90>] ...` (`--expires-days` defaults to `30`; `add` creates/replaces a full schedule, while `edit` performs a partial fetch-and-patch overriding only explicitly passed flags; `list` renders `24h` for `startMin == endMin` and `mode=<lock|focus|blackout|freeze>`)
- `netlock ctl delay set <minutes> [--group default]`
- `netlock ctl hardening set [--group default] [--lock-vpn=...] [--lock-dns=...] ...` (partial update — fetches current group first and only overrides flags explicitly passed)
- `netlock ctl dns set [--group default] --mode <SYSTEM_DEFAULT|OFF|LOCKED_HOST> [--host ...]`
- `netlock ctl restricted list|add|remove|replace [--group default] [pkg...]` *(add immediate; remove queued behind delay)*
- `netlock ctl suspended list|add|remove|replace [--group default] [pkg...]` *(add immediate; remove queued behind delay)*
- `netlock ctl lock <minutes> [--group default] [--lock|--focus|--blackout|--freeze] [--scope custom|non-essential|all] [--no-essential] [--reason "..."]` *(engage, extend, or one-way tighten remote Kill Switch; `--freeze` suspends apps while keeping internet on; `--scope` requires `--focus`, `--blackout`, or `--freeze`)*
- `netlock ctl lan set <on|off> [--group default]`
- `netlock ctl pending list|cancel <pendingId> [--group default]`
- `netlock ctl audit [--tail 20] [--group <id>]`

### Web Dashboard (`server/internal/web/static/`)
- Runs standalone on `127.0.0.1:8765` (or Tailscale with session login) and exports `mount(container, { apiBase, embedded, toast })` / `unmount()` for seamless native embedding inside Hub.
- Structured as 8 flat ES modules directly in `static/` (`state.js`, `dom.js`, `api.js`, `modals.js`, `view-controls.js`, `view-workspace.js`, `view-groups.js`, `app.js`) so `web.go` needs no nested-path routing changes.
- Subscribes to `GET /v2/admin/events` via `EventSource` for near-instant dashboard updates with a `60s` safety poll fallback.
- Fluid responsive layout (mobile 5-tab bar; desktop 2–3 columns with `Groups` + `Locks` in Col 1, `Quick Lock` + combined `Restrict` / `Suspend` + `Private DNS` in Col 2, and `Schedules | Queue | Devices | Audit` in Col 3).
- **Quick Lock card:** Shows live `data-countdown-ms` timer when active (formatted `Xd HH:MM:SS` for ≥24h), reads server-computed `activeKillSwitchModes[groupId]` from `/v2/admin/status` (with local fallback), unified custom numeric box (`min` → `m`), `Lock` / `Focus` / `Freeze` mode pills, `Custom` / `Non-essential` / `All` scope pills, and `Essential` toggle. While active, clicking a stricter mode/scope/Essential triggers an instant one-way tighten (`durationMinutes: 1, extend: false`), while `+15m` / `+30m` / `+1h` / `+2h` and custom `Extend` add onto the active expiry (`extend: true`).
- **Schedules & Delay:** Schedule cards display `24h` when `startMin == endMin`; Delay and Schedule Expiry share the same `buildCustomNumericBox` (`min` → `m`, `days` → `d`).
- **Restrict & Suspend modals:** Enriched with friendly app labels and `<datalist>` autocomplete sourced from `device.installedApps` reported on Android heartbeats, with per-item `×` removal and a `Clear` button (all removals queue behind group delay).

---

## 8. Fedora Deployment & Cutover Plan

1. Install Go toolchain on Fedora (`golang`), scaffold and test `netlock/server/` (`go test -race ./...`).
2. Compile single binary (`~/.local/bin/netlock`).
3. Ensure `~/.local/share/netlock` exists (`chmod 700`); `netlock serve` initializes fresh `config.json` and `state.json` automatically on first run (keeping `~/netlock-sync/data/` intact as legacy backup).
4. Update `~/.config/systemd/user/netlock-sync.service` to invoke `netlock serve --data-dir %h/.local/share/netlock --listen-local 127.0.0.1:8765 --listen-tailscale 100.106.217.111:8765`.
5. Update `.git/hooks/post-merge` to rebuild the Go binary and restart `netlock-sync.service` on merge.
6. Verify `/health`, `netlock ctl status`, and Android `v2.2.0` `/v2/device/*` sync with `s23`/`s9`.

---

## 9. Decision Log (2026-12-17)

| Decision | Choice | Notes |
| --- | --- | --- |
| Authority model | Server-Authoritative Group Master (Option 2) | Phones read-only for group rules; own `LOCAL` + Kill Switch |
| Server language & deps | Go, zero external deps (stdlib only) | Single binary (`serve` + `ctl`); Kotlin+Ktor migration path kept open |
| Repo location | `netlock/server/` inside monorepo | Legacy Python `sync-server/` removed |
| Storage backend | `Store` HAL + Atomic JSON (`state.json`) + `audit.jsonl` | `fsync` + atomic rename; zero deps; clean SQLite seam later |
| Data directory | `~/.local/share/netlock` (`0700` / `0600`) | Separate from Git repo; starts fresh without migrating legacy `sync_state.json` |
| Network listeners | Dual listener (`127.0.0.1:8765` + `100.106.217.111:8765`) | LAN never bound; non-Tailnet rejected `403` |
| Admin auth boundary | Loopback trusted + Tailscale `trustedAdminNodes` (via `whois`) or Bearer token + Option C actor labeling | Constant-time compare; `X-NetLock-Actor` used on loopback only; phones on Tailnet remain read-only |
| Anti-bypass enforcement | Single-delay server queue + local monotonic timers | Trust Fedora server on group pull (track `(groupId, groupRevision)`); server enforces FIFO queue + Active-Schedule Lock-In even when `delayMinutes == 0` |
| Group isolation | `default` + strictly isolated custom groups (`--clone-from` supported) | Unregistered devices auto-land in `default`; non-empty custom groups cannot be deleted |
| Device model & casing | `Device{Id, Name}` + `Id` word casing | Applied across Go & Kotlin |
| Unified Go/JSON/Kotlin schema | 1:1 field & JSON key parity | Generated from `spec/schema.json` into `schema_gen.go` & `GeneratedSchema.kt`; legacy `v1.0.0` migration removed in `v2.2.0` |
| Legacy `/v1/sync` & migration | Dropped | Go server exposes clean `/health` + `/v2/*` and starts fresh without `sync_state.json` import; legacy Python `sync-server/` removed |
| Hard caps & schedule expiry (`v2.1.0`) | `delayMinutes` max `1440` (24h); `expiresAtMs` `1..90` days | Default schedule expiry `30d`; auto-disables on expiry, 1-step reactivate refreshes to `+30d` |
| Opt-in app suspension (`v2.1.0`) | `Schedule.suspendNonEssential` (`default false`) | `false -> true` immediate; `true -> false` delay-gated |
| Remote Kill Switch & Frozen Apps (`v2.2.0`) | Group-scoped `remoteKillSwitch` & `suspendedPackages` | Merged monotonically onto synced devices; no per-device targeting (`"all"` reserved for Hub broadcast); `installedApps` reported on heartbeat for autocomplete |
| Hub Class A facade (`v2.2.0`) | `/hub/{manifest,state,command}` (tighten-only) | Exposes read-only `mode` (`Unlocked | Freeze | Lock | Focus | Blackout`), auto-hiding `Quick Lock` / `Queue`, `Devices`, `Schedules`, `Groups`, hidden `internet_blocked` / `suspend_active` for event rules, plus `all.*` and `<groupId>.*` (`lock`, `focus`, `blackout`, `freeze`, `suspend`, `restrict`) |
| Essential app dependencies & `NotificationListener` | Dropped | Keeping `com.google.android.gms` blackholed eliminates shared-GMS FCM push leaks with zero extra schema/services; Blind Focus deferred to Optional Extras |
