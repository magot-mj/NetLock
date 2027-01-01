# NetLock — Android Device Owner Productivity & Internet Lock (Andoff Replacement)

NetLock is a from-scratch Kotlin + Jetpack Compose Android app (`v2.2.0`, `versionCode = 3`) built for **Device Owner (Android Enterprise DPC)** enforcement on **Samsung One UI** (Android 14+ / `minSdk = 34`), paired with a zero-dependency **Go `v2.2.0` Server-Authoritative Group Master** over Tailscale (standalone web dashboard + embedded Hub `esmodule` + tighten-only Hub Class A facade).

## Documentation

- **[App Usage Documentation (User Guide)](docs/USER_GUIDE.md)** — Samsung One UI ADB provisioning, screen-by-screen walkthrough, Web Dashboard & CLI controls (including Remote Kill Switch & Frozen Apps), Fedora Go server `systemd` setup, safe Device Owner release, and troubleshooting.
- **[App Development Documentation (Developer Guide)](docs/DEVELOPER_GUIDE.md)** — Architecture, data flow, Device Protected Storage `.bak` recovery, `spec/` schema generator & shared conformance suite, `./dev.sh` workflow, DPC & Blackhole VPN internals, and `/v2/device/*` sync protocol.
- **[Go Server Architecture (v2 Design)](docs/SERVER_DESIGN.md)** — Server-Authoritative Group Master (`netlock/server/`), isolated device groups, FIFO anti-bypass queue, Remote Kill Switch & Frozen Apps, Hub Class A facade, Web Dashboard, dual-listener auth, and CLI spec.
- **[Feature Roadmap](docs/ROADMAP.md)** — Completed `v2.2.0` features and planned future triggers/block actions.

## Security & Anti-Bypass Model

NetLock follows the Andoff / Pluckeye golden rule:
- **Tightening is immediate** — starting or extending the Kill Switch, disabling essential apps on an active Kill Switch, adding blackout schedules, adding blocked apps, increasing the delay, enabling Device Owner restrictions, or blocking LAN takes effect immediately (and supersedes matching pending loosenings).
- **Loosening waits for your Delay** — shortening, disabling, or deleting schedules, lowering the delay, disabling Device Owner restrictions, unlocking Private DNS, enabling LAN, adding essential apps, or releasing Device Owner must wait out `effectiveDelayMinutes = max(local, group)`.
- **Strict Serial FIFO Pending Queue** — only `#1` (`ACTIVE`) counts down; items `#2+` stay `QUEUED (paused)` until the item ahead completes or is cancelled, blocking bulk parallel loosening.
- **Active-Schedule Lock-In** — disabling, deleting, or loosening an active bounded schedule waits until `max(normalDelayEnd, currentActiveWindowEnd)` even when `delayMinutes == 0` (continuous 24/7 schedules remain editable).
- **Safety Caps & Expiry** — Kill Switch max **30 days (`43,200 min`)**, delay max **24 hours (`1,440 min`)**, and finite schedule expiry in **`1..90` days (default `30` days)** with one-click reactivation.
- **One-Tap Whole-Internet Kill Switch & Freeze (Local + Remote Group)** — engages an **Always-On Blackhole VPN** (`BlackholeVpnService`) that sinks all IPv4 (`0.0.0.0/0`) and IPv6 (`::/0`) traffic on RFC 2544/3849 TUN addresses, forces Private DNS Off when no essential apps bypass, defaults `Allow essential` **on** (one-way tighten `true → false`), and offers opt-in `Suspend` (**Focus** mode) or `Internet` off + `Suspend` on (**Freeze** mode — keeps normal internet and Tailscale live sync active while suspending apps). In `v2.2.0`, admins can also engage/extend a **group-scoped Remote Kill Switch** (`Lock`, `Focus`, `Blackout`, or `Freeze`) from the Web Dashboard, CLI (`netlock ctl lock`), or Hub automations — merged monotonically onto devices on sync.
- **Lock-Time Group App Overrides (`restrictedPackages` & `suspendedPackages`)** — Each device owns its own `Essential` and `Suspend` mode/list (`CUSTOM`, `NON_ESSENTIAL`, `ALL`). The server layers additive lock-time overrides on top: `restrictedPackages` subtracts from `local.allowedPackages` during `Internet` locks, and `suspendedPackages` adds extra apps to suspend only while a `Suspend`/`Focus` window is active (additions apply immediately; removals queue behind `effectiveDelayMinutes`). Enriched with friendly app labels and autocomplete from the `installedApps` catalog reported on Android heartbeats.
- **Opt-In LAN Bypass (API 33+)** — `allowLan` (default `false`) excludes RFC 1918, link-local, multicast, broadcast, and ULA subnets via `excludeRoute()` so local tools keep working during internet locks.
- **Monotonic Tamper-Resistant Timers** — remaining time uses `max(wallRemaining, monotonicElapsedRemaining)` anchored by `BOOT_COUNT` and clamped to `0..durationMs` so neither clock jumps nor cold-boot RTC resets cheat or inflate timers.

## Server-Authoritative Group Sync (`v2.2.0`, Synchronized Go + Android)

The Go server ([server/](server/)) is the sole authority for **group policies** and **device-to-group assignments**. Phones are read-only subscribers for their assigned group over `/v2/device/*` and remain autonomous owners of their own **local rules** and **local Kill Switches**.

On every evaluation, the phone computes `effective(group, local)`:
- `delayMinutes`: `max(local, group)`
- `schedules`: union (local evaluated in device TZ, group in `group.timezone`)
- `remoteKillSwitch`: merged monotonically with local Kill Switch (stricter expiry/flags win)
- `suspendedPackages`: lock-time extra apps added to active `Suspend`/`Focus` windows (group schedules with `Suspend` honor each device's local `SuspendMode`)
- `hardening`: bitwise OR per flag
- `dns`: stricter mode (`OFF < SYSTEM_DEFAULT < LOCKED_HOST`)
- `allowLan`: strictest-wins (`local && group` when synced; `local` when unsynced; forced off and disabled on phone when group disallows LAN)
- `allowedPackages`: device-local `Essential` list minus server `restrictedPackages` during `Internet` locks (`allowEssentialApps` is internet-only; `NON_ESSENTIAL` suspension always exempts local `Essential` apps)

Group changes use a **single 1× delay** on the Fedora server (phones track `(groupId, groupRevision)` and apply matured snapshots directly on pull without creating duplicate local pending items).

### Running the Go Server on Your Fedora Host

Manage the zero-dependency Go `v2.2.0` server ([server/](server/)) with `./dev.sh`:

```sh
./dev.sh build          # Checks schema gen, builds ~/.local/bin/netlock + app-release.apk
./dev.sh deploy-server  # Rebuilds binary, restarts netlock-sync.service, curls /health
./dev.sh status         # Shows systemd state + netlock ctl status
```

Configure `~/.config/systemd/user/netlock-sync.service` to run:

```ini
ExecStart=%h/.local/bin/netlock serve --data-dir %h/.local/share/netlock --listen-local 127.0.0.1:8765 --listen-tailscale 100.106.217.111:8765
```

Then on each phone, open **NetLock → Settings → Tailscale Sync**, enter `http://100.106.217.111:8765`, set a Device Name, tap **Save**, then **Test** / **Sync**. Leave **Lock VPN settings** **off** (now the default) so Tailscale stays connected between blackouts.

## Unified Dev Script (`./dev.sh`)

```sh
./dev.sh gen                    # Regenerate Go/Kotlin types from spec/schema.json
./dev.sh test                   # schemagen --check + Go vet/race tests + JS module check + Android unit tests
./dev.sh build                  # Build ~/.local/bin/netlock + signed app-release.apk
./dev.sh deploy-server          # Build server, restart systemd unit, curl /health
./dev.sh deploy-phone [serial]  # adb [-s serial] install -r app-release.apk
./dev.sh backup                 # Snapshot ~/.local/share/netlock to /mnt/data/backup/netlock/ (archive older to /mnt/data/archive/)
./dev.sh install-hooks          # Symlink scripts/pre-push to .git/hooks/pre-push
./dev.sh status                 # systemctl status + netlock ctl status
```

## Building the APK

This project targets **Java 17**, **compileSdk 35**, **minSdk 34 (Android 14)**.

For real phones, build and install the signed **release** APK (`testOnly="false"`, production `60m` / `15m` delays):

```sh
./dev.sh build
# or Android only:
sh ./gradlew assembleRelease testDebugUnitTest --no-daemon --offline
```

The release APK is written to:
`app/build/outputs/apk/release/app-release.apk`

> **Do not use `app-debug.apk` on real phones.** Debug builds set `android:testOnly="true"` (allowing instant Device Owner bypass via `adb shell dpm remove-active-admin`), shorten debug defaults to `1m`, and use a different signing keystore that cannot upgrade in place over a release install.

## Samsung One UI Device Owner Provisioning Guide (ADB)

Android only allows provisioning a Device Owner when no accounts or secondary users are present on the device.

1. On your Samsung phone, enable **Developer options** and **USB debugging**.
2. Temporarily remove **all** accounts (Google, Samsung, Microsoft/OneDrive, etc.) from **Settings → Accounts and backup → Manage accounts** (you can sign right back in after Step 6).
3. Ensure no secondary Android users or work profiles exist (Dual Messenger / Secure Folder often create user `95` or `150`). Verify:
   ```sh
   adb shell pm list users
   adb shell dumpsys account | grep "Accounts:"
   ```
   Only User `0` and `Accounts: 0` should appear.
4. Install NetLock:
   ```sh
   ./dev.sh deploy-phone
   # or: adb install -r app/build/outputs/apk/release/app-release.apk
   ```
5. Provision NetLock as Device Owner:
   ```sh
   adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver
   ```
6. Sign back into your Samsung, Google, and other accounts.

## Samsung One UI Reliability Checklist

1. Open **NetLock → Settings → Permissions Needed** and grant **Unrestricted Battery**, **Exact Alarms**, and **Notifications**.
2. Open **Samsung Settings → Device care → Battery → Background usage limits → Never auto sleeping apps** and add **NetLock**.
3. Keep **Block USB Debugging** off until you have verified your schedules and Kill Switch behavior.

## Releasing Device Owner (Uninstalling NetLock)

1. Ensure no Kill Switch or schedule (local or group) is currently active.
2. Go to **Settings → Release Device Owner**.
3. Wait for the delay timer in the **Pending** tab to mature (you have a **15-minute** confirmation window once unlocked).
4. Tap **Release** — NetLock cleanly unsuspends any suspended apps, clears Always-On VPN, restores opportunistic Private DNS, clears all managed `UserManager` restrictions, lifts the uninstall block, and calls `clearDeviceOwnerApp`.
5. Uninstall NetLock normally.
