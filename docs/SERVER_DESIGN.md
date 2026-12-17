# NetLock Server Design (`netlock-server`)

**Date:** 2026-12-17  
**Status:** Design Finalized (pre-implementation)  
**Language & Stack:** Go (standard library only — zero third-party dependencies)  
**Binary:** Single compiled binary `netlock` (`netlock serve` + `netlock ctl`)  
**Code Location:** `netlock/server/` (replaces `sync-server/` once verified)  
**Runtime Data Dir:** `~/.local/share/netlock` (`0700`)

> **Future Kotlin + Ktor Migration Note:** All JSON field names (`camelCase`) and `PendingChangeAction` `"type"` discriminator tags are kept 1:1 with Kotlin `kotlinx.serialization` ([PolicyModels.kt](../app/src/main/java/com/netlock/app/model/PolicyModels.kt)) so a future Ktor `:server` sharing a `:shared` Kotlin module can load `~/.local/share/netlock/state.json` and serve `/v2/*` as a drop-in replacement without Android client changes.

---

## 1. System Role & Core Invariants

1. **Server-Authoritative Group Master (Single Authority per Scope):**
   - The server is the sole authority for **Group policies** (`groups[groupId]`) and **device-to-group assignments** (`devices[deviceId].groupId`).
   - Android devices are **read-only subscribers** for their assigned group policy and remain autonomous owners of their own **`LOCAL` (`This Device`)** rules and **Kill Switches** (Kill Switches never sync).
   - On-device policy evaluation computes:
     `effectivePolicy = stricter(groupPolicy, localPolicy)`
     A device can always add stricter local rules, but can never weaken or overwrite its group policy.
2. **Double-Layer Anti-Bypass:**
   - **Layer 1 (Server):** Group tightenings apply immediately and bump `revision`. Group loosenings enter that group's **strict serial FIFO pending queue** and enforce **Active-Schedule Lock-In** (`max(normalDelayEnd, currentActiveWindowEnd)`).
   - **Layer 2 (Device):** Even if server state were wiped, rolled back, or manually edited on disk, Android devices still pass pulled group changes through their local `DelayClassifier` and monotonic `BOOT_COUNT`-anchored delay timers before loosening locally.

---

## 2. Repository & Package Layout (`netlock/server/`)

```text
netlock/server/
├── go.mod                      # Zero third-party dependencies (stdlib only)
├── cmd/netlock/
│   └── main.go                 # Dispatcher: `netlock serve` | `netlock ctl ...` | `netlock version`
└── internal/
    ├── model/                  # Pure structs + JSON tags matching Kotlin PolicyModels
    │   ├── state.go            # ServerState (schemaVersion: 2), Group, DeviceRecord, AuditEvent
    │   ├── policy.go           # GroupPolicy, BlackoutSchedule, HardeningConfig, PrivateDnsConfig, PendingChange
    │   └── wire.go             # HTTP DTOs (v2 device, v2 admin, v1 legacy bridge)
    ├── policy/                 # Pure domain logic (ZERO I/O; injected clock for deterministic tests)
    │   ├── evaluator.go        # Timezone-aware schedule windows, active-window end, FIFO queue maturation
    │   ├── classifier.go       # Tightening vs loosening (10,080-min weekly superset, hardening, DNS, LAN, group move)
    │   └── policy_test.go
    ├── store/                  # Storage HAL interface + Atomic JSON implementation
    │   ├── store.go            # Store interface (Load, Save, AppendAudit) — seam for future SQLite swap
    │   ├── json_store.go       # sync.RWMutex + fsync + os.Rename atomic state.json + O_APPEND audit.jsonl + v1 migration
    │   └── store_test.go
    ├── auth/                   # Network & token boundary enforcement
    │   ├── auth.go             # Tailnet IP check (100.64.0.0/10, fd7a:115c:a1e0::/48), loopback check, subtle.ConstantTimeCompare
    │   └── auth_test.go
    ├── api/                    # stdlib net/http router & handlers (Go 1.22+ method/path patterns)
    │   ├── server.go           # Dual-listener HTTP server, graceful SIGINT/SIGTERM shutdown, 1-min maturation tick
    │   ├── device_handlers.go  # GET /v2/device/policy, POST /v2/device/heartbeat
    │   ├── admin_handlers.go   # /v2/admin/* endpoints for CLI & future dashboard
    │   ├── legacy_v1.go        # Transitional GET/POST /v1/sync read-only bridge -> groups["default"]
    │   └── api_test.go
    ├── cli/                    # `netlock ctl` HTTP client (localhost or Tailscale + Admin Bearer token)
    │   └── cli.go
    └── web/                    # (Future phase) `//go:embed static/*` dashboard served on /admin -> /v2/admin/*
```

---

## 3. Storage Layer & Disk Layout (`~/.local/share/netlock`)

All runtime state lives outside the Git repo under `~/.local/share/netlock` (`chmod 0700`); all files inside are written with `0600` permissions.

### Files
1. **`config.json`** (`0600`):
   - `adminToken`: randomly generated via `crypto/rand` on first run if absent.
   - `defaultGroup`: `"default"`.
   - `defaultTimezone`: Fedora local IANA timezone (e.g. `"America/Vancouver"`).
2. **`state.json`** (`0600`, `schemaVersion: 2`):
   - Guarded in memory by `sync.RWMutex`.
   - Persisted atomically via write to `state.json.tmp` → `fsync()` → `os.Rename()` → `state.json`.
   - Top-level structure:
     - `schemaVersion`: `2`
     - `revision`: global monotonic `int64`
     - `groups`: `map[groupId]Group`
       - `id`, `name`, `timezone` (IANA), `revision`
       - `policy`:
         - `delayMinutes` (int)
         - `schedules`: `map[scheduleId]BlackoutSchedule` (includes `v1.1` `allowEssentialApps: bool`)
         - `hardening`: `HardeningConfig` (`lockVpn` defaults to `false`)
         - `privateDns`: `PrivateDnsConfig`
         - `allowedInternetPackages`: `[]string`
         - `allowLocalNetwork`: `bool` (LAN opt-in, defaults to `false`)
       - `pendingQueue`: ordered `[]PendingChange` (FIFO)
     - `devices`: `map[deviceId]DeviceRecord`
       - `deviceId` (immutable Android UUID), `deviceName`, `groupId`, `appVersion`, `lastSeenEpochMs`, `lastPulledRevision`
3. **`audit.jsonl`** (`0600`, `O_APPEND`):
   - Append-only JSON Lines log, one record per state mutation or queue event:
     `{"ts": ..., "actor": "cli@localhost", "group": "phones", "action": "...", "outcome": "applied|queued|cancelled", "detail": "..."}`

### Storage HAL Interface
`internal/store/store.go` defines a minimal `Store` interface (`Load`, `Save`, `AppendAudit`) so business logic never touches files directly and tests can run against in-memory or temp-dir stores (leaving a clean seam if SQLite is ever needed later).

### Cutover Migration (`~/netlock-sync/data` → `~/.local/share/netlock`)
- During deployment cutover, existing `~/netlock-sync/data/sync_state.json` is copied into `~/.local/share/netlock/` (leaving `~/netlock-sync/data/` untouched as a backup until verified).
- On first startup when `state.json` does not exist yet, `JSONStore` automatically imports `sync_state.json` into `groups["default"]` (preserving `allowedInternetPackages`, `schedules`, `hardening`, and `knownDevices`).

---

## 4. Groups & Device Assignment Semantics

- **Built-in `default` group:**
  - Always exists, serves as the landing group for unregistered devices and legacy `/v1/sync` clients, and cannot be deleted.
  - Fresh-install baseline (when no legacy `sync_state.json` exists):
    - `delayMinutes`: `60`
    - `timezone`: server local IANA timezone (`America/Vancouver`)
    - `schedules`: `{}`
    - `hardening`: `lockVpn: false`, `lockPrivateDns: true`, `lockDateTime: true`, `blockSafeBoot: true`, `blockAddUser: true`, `blockDebugging: false`, `blockFactoryReset: false`
    - `privateDns`: `{ "mode": "SYSTEM_DEFAULT", "hostname": "" }`
    - `allowedInternetPackages`: `[]`
    - `allowLocalNetwork`: `false`
- **Strictly isolated groups:** Groups do **not** inherit from `default` or each other. Once a device is assigned to `phones`, it receives only `phones`'s policy.
- **Cloning on creation:** `netlock ctl group create <id> --clone-from <sourceGroup>` copies an existing group's policy baseline (e.g. `default`'s essential internet apps) so new groups don't start empty by accident.
- **Auto-registration:** When a new `deviceId` calls `/v2/device/policy` or `/v2/device/heartbeat`, it is automatically registered and assigned to `"default"`.
- **Device keying:** Devices are keyed by immutable `deviceId`; `netlock ctl device assign` accepts either `deviceId` or a unique `deviceName` (e.g. `s23`, `s9`).
- **Group deletion guard:** `default` cannot be deleted. A custom group with assigned devices (or active pending device moves referencing it) cannot be deleted until all devices are reassigned elsewhere.

---

## 5. Server-Side Anti-Bypass Policy Engine (`internal/policy`)

All policy classification and evaluation functions are pure (zero I/O) with an explicit `now` timestamp.

### Tightening vs. Loosening Rules
- **Immediate (tightening):**
  - Increase `delayMinutes`
  - Add, enable, or expand a schedule (10,080-minute weekly coverage superset), tighten `allowEssentialApps` (`true -> false`), add `blockedPackages`, or enable `blockAllInternet`
  - Enable any `HardeningConfig` flag
  - Tighten `PrivateDnsConfig` (`SYSTEM_DEFAULT -> LOCKED_HOST/OFF`, or changing locked hostname if already `OFF`? *Note: changing `LOCKED_HOST` hostname to a different host is treated as loosening/policy change and delay-gated; `SYSTEM_DEFAULT -> LOCKED_HOST` and `LOCKED_HOST -> OFF` are tightening*)
  - Remove packages from `allowedInternetPackages`
  - Disable `allowLocalNetwork` (`true -> false`)
  - Create a group, or assign a device to a group whose policy is equal or stricter across every dimension
- **Delay-Gated (loosening → queued):**
  - Decrease `delayMinutes`
  - Disable, delete, or narrow a schedule, set `allowEssentialApps` (`false -> true`), remove `blockedPackages`, or disable `blockAllInternet`
  - Disable any `HardeningConfig` flag
  - Loosen `PrivateDnsConfig` (`OFF -> LOCKED_HOST/SYSTEM_DEFAULT`, `LOCKED_HOST -> SYSTEM_DEFAULT`, or changing `LOCKED_HOST` hostname)
  - Add packages to `allowedInternetPackages`
  - Enable `allowLocalNetwork` (`false -> true`)
  - Move a device to a group where **any** policy dimension is looser than its current group (queued in the **old group's** FIFO pending queue as `loosen_device_group`)

### Strict Serial FIFO Pending Queue
- Only `pendingQueue[0]` actively counts down (`startedAtEpochMs` and `effectiveAtEpochMs` populated; status `ACTIVE`).
- Items at index `1+` stay paused (`startedAtEpochMs = null`, `effectiveAtEpochMs = null`; status `QUEUED`) and cannot be reordered.
- **Maturation:** Runs on every read/write and via a 1-minute server background ticker. When `now >= pendingQueue[0].effectiveAtEpochMs`, item `0` applies, `group.revision` bumps, an `applied` event is written to `audit.jsonl`, item `0` is popped, and the new `pendingQueue[0]` (if any) starts its countdown fresh from `now` using the then-current `delayMinutes` + Active-Schedule Lock-In.
- **Deduplication (`dedupKey`):**
  - Keys: `delay`, `hardening`, `private_dns`, `allowed_internet_apps`, `allow_local_network`, `schedule:<scheduleId>`, `device_group:<deviceId>`.
  - Queueing another loosening with an existing `dedupKey` updates that entry's payload in place without resetting/shortening an active countdown or jumping ahead in the FIFO queue.
  - Applying an immediate tightening automatically cancels any obsolete pending item sharing the same `dedupKey` (if that was index `0`, index `1` starts its full countdown from `now`).
- **Cancellation:** Any pending item can be cancelled immediately (`outcome: "cancelled"` in `audit.jsonl`). Cancelling index `0` immediately starts index `1`'s full countdown from `now`.

### Active-Schedule Lock-In
- When a schedule-loosening action (`disable_schedule`, `delete_schedule`, `loosen_schedule`) or a loosening `loosen_device_group` reaches index `0`, the engine checks whether the target schedule (or any schedule in the old group for a group move) is currently active in `group.timezone`:
  - If active and **not** a continuous 24/7 schedule (`startMinuteOfDay == endMinuteOfDay` on all 7 days):
    `effectiveAtEpochMs = max(now + delayMinutes, currentActiveWindowEndEpochMs)`
  - Continuous 24/7 schedules fall back to normal `delayMinutes` so they remain editable.

### Kotlin-Compatible `PendingChangeAction` `"type"` Tags
- `decrease_delay`
- `delete_schedule`
- `disable_schedule`
- `loosen_schedule`
- `loosen_hardening`
- `loosen_private_dns`
- `loosen_allowed_internet_apps`
- `loosen_allow_local_network`
- `loosen_device_group`

---

## 6. Network Listeners, Auth & API Endpoints

### Dual-Listener Binding
`netlock serve` binds two HTTP sockets in the same Go process (LAN interfaces are never bound):
1. **`127.0.0.1:8765`** — Loopback listener for local SSH `netlock ctl` usage (trusted; no Bearer token required).
2. **`100.106.217.111:8765`** (or configured `--tailscale-ip`) — Tailscale listener for Android devices, remote laptop `netlock ctl`, and future Tailscale web dashboard.

### Authorization Matrix
- Any request whose peer IP is neither loopback nor Tailnet (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`) → `403 Forbidden`.
- **Device & Health routes (`/health`, `/v2/device/*`, legacy `/v1/sync`):** Permitted for Tailnet & loopback peers. Strictly scoped to the requesting `deviceId`'s assigned group; cannot enumerate other groups or mutate server policy.
- **Admin routes (`/v2/admin/*`):**
  - On `127.0.0.1` listener: allowed without token (Fedora local / SSH user).
  - On Tailscale IP listener: requires `Authorization: Bearer <adminToken>` checked via `subtle.ConstantTimeCompare` (prevents phones on the tailnet from calling admin APIs).

### HTTP Endpoints

| Surface | Method & Path | Purpose |
| --- | --- | --- |
| **Health** | `GET /health` | Server time (`serverTimeEpochMs`), global `revision`, ok status |
| **Device** | `GET /v2/device/policy?deviceId=...&deviceName=...&appVersion=...` | Auto-register if new (`default`), mature FIFO queue, update heartbeat, return assigned group policy snapshot + revision |
| **Device** | `POST /v2/device/heartbeat` | Record `lastSeenEpochMs`, `lastPulledRevision`, `appVersion` |
| **Legacy** | `GET /v1/sync`, `POST /v1/sync` | Transitional bridge for `v1.0.0` phones: returns `groups["default"]` as `SyncedPolicyBundle` and records device check-in; **ignores incoming phone policy writes** |
| **Admin** | `GET /v2/admin/status` | Full overview (groups, devices, pending queues, server time/revision) |
| **Admin** | `GET /v2/admin/groups`, `POST /v2/admin/groups` | List groups; create group (optional `cloneFrom`) |
| **Admin** | `GET /v2/admin/groups/{id}`, `DELETE /v2/admin/groups/{id}` | Inspect group; delete custom empty group |
| **Admin** | `PUT/DELETE /v2/admin/groups/{id}/schedules/{sid}` | Add/edit/enable/disable/delete schedule (classified tighten vs loosen) |
| **Admin** | `PUT /v2/admin/groups/{id}/delay` | Set group `delayMinutes` |
| **Admin** | `PUT /v2/admin/groups/{id}/hardening` | Update group `HardeningConfig` |
| **Admin** | `PUT /v2/admin/groups/{id}/dns` | Update group `PrivateDnsConfig` |
| **Admin** | `PUT /v2/admin/groups/{id}/apps` | Replace/add/remove `allowedInternetPackages` |
| **Admin** | `PUT /v2/admin/groups/{id}/lan` | Set group `allowLocalNetwork` |
| **Admin** | `GET /v2/admin/groups/{id}/pending`, `DELETE /v2/admin/groups/{id}/pending/{pid}` | Inspect or cancel a FIFO pending item |
| **Admin** | `GET /v2/admin/devices`, `PUT /v2/admin/devices/{dev}/group` | List devices; assign/move device group (anti-bypass checked) |
| **Admin** | `GET /v2/admin/audit` | Tail recent `audit.jsonl` entries (filterable by `group` / `limit`) |

---

## 7. CLI (`netlock ctl`)

Defaults to `http://127.0.0.1:8765` on Fedora; accepts `--server` (`NETLOCK_SERVER`) and `--token` (`NETLOCK_ADMIN_TOKEN`) for remote laptop use over Tailscale.

- `netlock ctl status`
- `netlock ctl group list | create <id> [--name ...] [--tz ...] [--clone-from <group>] | show <id> | delete <id>`
- `netlock ctl device list | assign <deviceId-or-name> <groupId>`
- `netlock ctl schedule list|add|edit|enable|disable|delete --group <id> ...`
- `netlock ctl delay set <minutes> --group <id>`
- `netlock ctl hardening set --group <id> [--lock-vpn=...] [--lock-dns=...] ...`
- `netlock ctl dns set --group <id> --mode <SYSTEM_DEFAULT|OFF|LOCKED_HOST> [--host ...]`
- `netlock ctl apps list|add|remove --group <id> <pkg...>`
- `netlock ctl lan set <on|off> --group <id>`
- `netlock ctl pending list|cancel <pendingId> --group <id>`
- `netlock ctl audit [--tail 20] [--group <id>]`

---

## 8. Fedora Deployment & Cutover Plan

1. Install Go toolchain on Fedora (`golang`), scaffold and test `netlock/server/` (`go test ./...`).
2. Compile single binary (e.g. `~/.local/bin/netlock` or `netlock/server/bin/netlock`).
3. Copy `~/netlock-sync/data/sync_state.json` → `~/.local/share/netlock/sync_state.json` (`chmod 700` dir, `600` files); keep `~/netlock-sync/data/` intact as backup.
4. Update `~/.config/systemd/user/netlock-sync.service` to invoke `netlock serve --data-dir %h/.local/share/netlock --listen-local 127.0.0.1:8765 --listen-tailscale 100.106.217.111:8765`.
5. Update `.git/hooks/post-merge` to rebuild the Go binary and restart `netlock-sync.service` on merge.
6. Verify `/health`, legacy `/v1/sync` with `s23`/`s9`, and `netlock ctl status`.

---

## 9. Decision Log (2026-12-17)

| Decision | Choice | Notes |
| --- | --- | --- |
| Authority model | Server-Authoritative Group Master (Option 2) | Phones read-only for group rules; own `LOCAL` + Kill Switch |
| Server language & deps | Go, zero external deps (stdlib only) | Single binary (`serve` + `ctl`); Kotlin+Ktor-compatible JSON preserved |
| Repo location | `netlock/server/` inside monorepo | Replaces `sync-server/` after cutover verification |
| Storage backend | `Store` HAL + Atomic JSON (`state.json`) + `audit.jsonl` | `fsync` + atomic rename; zero deps; clean SQLite seam later |
| Data directory | `~/.local/share/netlock` (`0700` / `0600`) | Separate from Git repo; migrates `sync_state.json` from `~/netlock-sync/data` |
| Network listeners | Dual listener (`127.0.0.1:8765` + `100.106.217.111:8765`) | LAN never bound; non-Tailnet rejected `403` |
| Admin auth boundary | Loopback trusted + Tailscale requires Admin Bearer Token | Constant-time compare; phones on Tailnet remain read-only |
| Anti-bypass enforcement | Dual-layer (Server + Phone) | Server runs FIFO pending queue + Active-Schedule Lock-In (group timezone) |
| Group isolation | `default` + strictly isolated custom groups (`--clone-from` supported) | Unregistered devices auto-land in `default`; non-empty custom groups cannot be deleted |
| Legacy `/v1/sync` | Read-only bridge serving `groups["default"]` | Records heartbeats, ignores incoming phone policy writes |
