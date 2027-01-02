# NetLock User Guide (App Usage Documentation)

NetLock (`v2.2.0`, `versionCode = 3`) is an Android **Device Owner (DPC)** internet lock and productivity control app designed for **Samsung One UI** (Android 14+ / `minSdk = 34`). It enforces self-imposed internet blackouts and distracting-app suspensions with strict anti-bypass delays and pull-only group sync from your Fedora **Go `v2.2.0` server** over Tailscale.

---

## 1. Core Principles

### Tightening vs. Loosening Rule
- **Tightening is immediate**: Engaging or extending the Kill Switch, disabling essential apps or enabling `Suspend others` during an active Kill Switch, creating/enabling a schedule, expanding hours/apps/expiry, increasing your delay, enabling a Device Owner restriction, locking Private DNS, or blocking LAN applies right away (and automatically cancels matching pending loosenings).
- **Loosening waits for your Delay**: Shortening, disabling, or deleting schedules, lowering your delay, disabling a Device Owner restriction, loosening Private DNS, enabling LAN, adding essential apps, or releasing Device Owner queues behind your `effectiveDelayMinutes = max(local, group)`.
- **Strict Serial FIFO Queue**: Only item `#1` (`ACTIVE`) counts down. Items `#2+` stay `QUEUED (paused)` until the item ahead completes or is cancelled—you cannot loosen multiple settings in parallel.
- **Active-Schedule Lock-In**: Disabling, deleting, or loosening a currently active bounded schedule waits until `max(normalDelayEnd, currentActiveWindowEnd)` even if your delay is `0m`. Continuous 24/7 schedules (`start == end` on all 7 days) remain editable under normal delay.
- **Instant Cancellation**: Any queued loosening request in **Pending** can be cancelled immediately.

### Safety Caps & Expiry
- **Kill Switch max:** 30 days (`43,200 min`) total remaining duration.
- **Delay max:** 24 hours (`1,440 min`).
- **Schedule expiry:** `1..90` days (default `30` days). Expired schedules auto-disable and show a one-click **Reactivate** button (re-enables for another 30 days).
- **Device Owner release window:** once matured, the **Release Ready** banner stays valid for **15 minutes** (and clears automatically if a Kill Switch or schedule becomes active).

### Group Policy vs. Local Policy (`effective(group, local)`)
When connected to your Go `v2.2.0` server, your device is assigned to an isolated group (default: `default`) and pulls its group policy **read-only**. Your phone combines the group snapshot with your local rules:

| Setting | Synced from Group | Effective Rule on Phone |
|---|---|---|
| **Kill Switch** | Local + optional group `remoteKillSwitch` | Merged monotonically onto phones (stricter expiry and flags win). |
| **Delay** | Yes (`delayMinutes`) | `max(local, group)` |
| **Schedules** | Yes (read-only cards) | Union — local schedules use device timezone; group schedules use `group.timezone`. |
| **Hardening** | Yes | Bitwise OR per flag (either side enabling locks it on). |
| **Private DNS** | Yes | Higher strictness (`OFF < SYSTEM_DEFAULT < LOCKED_HOST`). |
| **Allow LAN** | Yes (strictest-wins) | `local && group` when synced (`local` when unsynced). Forced off and disabled on phone if the group disallows LAN. |
| **Essential Apps** | Device-local (`local.allowedPackages`) | Server `restrictedPackages` subtracts from local Essential apps during `Internet` locks (`allowEssentialApps` is internet-only; `NON_ESSENTIAL` suspension always exempts local Essential apps). |
| **Suspend** | Device owns mode (`CUSTOM`/`NON_ESSENTIAL`/`ALL`) | Group schedules with `Suspend` honor each device's local mode; group `suspendedPackages` adds extra apps only during active `Suspend`/`Focus` windows. |
| **Device Owner Release** | No — **Always Local** | Always applies only to that phone. |

---

## 2. First-Time Setup on Samsung One UI

NetLock uses Android **Device Owner** privileges so it can lock Always-On VPN, control Private DNS, suspend distracting apps cleanly at the OS level, and block uninstallation.

### Step 1: Prepare Your Phone
1. Enable **Developer options** (`Settings → About phone → Software information →` tap **Build number** 7 times).
2. Open **Settings → Developer options** and enable **USB debugging**.
3. Temporarily remove **all** signed-in accounts on the phone (`Settings → Accounts and backup → Manage accounts` — including Google, Samsung, Microsoft/OneDrive, etc.). You can sign right back in once Device Owner is set.
4. Remove any secondary Android users or work profiles (Samsung **Secure Folder** and **Dual Messenger** create secondary users).
5. Connect your phone via USB and verify **both** checks return clean results from your PC:
   ```sh
   adb shell pm list users
   adb shell dumpsys account | grep "Accounts:"
   ```
   - `pm list users` must show **only** `UserInfo{0:...}`.
   - `dumpsys account` must show `Accounts: 0`.

### Step 2: Install and Provision Device Owner
From the NetLock project folder (or wherever the signed `app-release.apk` is saved):
```sh
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver
```
Expected output: `Success: Device owner set to package ComponentInfo{com.netlock.app/com.netlock.app.dpc.NetLockDeviceAdminReceiver}`.

> **Always use `app-release.apk` on real phones.** Debug builds (`app-debug.apk`) set `android:testOnly="true"` (which allows instant bypass via `adb shell dpm remove-active-admin`), shorten debug defaults, and use a different keystore that cannot upgrade cleanly over a release build.

*(To install on a second device such as a Galaxy Tab S9, repeat Steps 1–2 on that device.)*

### Step 3: Post-Provisioning Samsung One UI Checklist
1. Sign back into your Google, Samsung, Microsoft, and other accounts.
2. Open **NetLock → Settings → Permissions Needed** and grant:
   - **Unrestricted Battery**
   - **Exact Alarms**
   - **Notifications**
3. Open **Samsung Settings → Device care → Battery → Background usage limits → Never auto sleeping apps** and add **NetLock** so One UI never delays scheduled transitions.

### Upgrading & Rolling Back NetLock Later
When updating to a newer APK built with the same release signing keystore:
```sh
./dev.sh archive-release              # snapshot current verified APK + server binary before changing versions
./dev.sh deploy-phone                 # single connected device
./dev.sh deploy-phone <serial>        # when multiple devices are connected (see `adb devices`)
```
To roll back without git revert or recompiling (keep `versionCode` unchanged during testing so Android accepts same-`versionCode` replacement):
```sh
./dev.sh deploy-phone --apk /mnt/data/archive/netlock/releases/netlock-v2.2.0-vc3-daa1851.apk
./dev.sh deploy-server --bin /mnt/data/archive/netlock/releases/netlock-server-v2.2.0-daa1851
```
Upgrades preserve your Device Owner status, local schedules, active timers, group snapshot, and sync config without needing to re-provision.

---

## 3. Screen-by-Screen Guide

### Control Tab
- **Setup Card** (shown only before Device Owner is active): displays the ADB provisioning command with a copy button and **Recheck**.
- **Live Protection Banner**: shows exact effective mode (`Setup`, `Unlocked`, `Freeze`, `Lock`, `Focus`, or `Blackout`), optional read-only `Suspend · Non-essential` / `Suspend · All` when the group overrides your local suspend mode, group name, and active local/group schedule names.
- **Quick Lock**:
  - Choose a preset (`15m`, `30m`, `1h`, `2h`, `4h`) or custom minutes (`min` → `m`, up to `43,200` = 30 days).
  - Mode pills: **Lock** (internet only), **Focus** (internet + suspend), or **Freeze** (suspend only; internet stays on).
  - **Essential** toggle (shown for **Lock** and **Focus**, hidden in **Freeze**): sliding switch on/off controlling whether essential apps keep internet during the lock.
  - While active: displays a monotonic `HH:MM:SS` countdown (`Xd HH:MM:SS` for ≥24h), progress bar, read-only `Non-essential` / `All` scope label when overridden by a group lock, extend buttons (`+15m`, `+30m`, `+1h`, `+2h`), and one-way tighten controls (turning **Essential** off disables/dims the toggle; switching to **Focus** cannot be loosened back to **Lock**).

### Schedules Tab
- **Read-only Group Schedules**: shown at the top with a `[Group: <name>]` badge and `ACTIVE` / `EXPIRED` / `OFF` status. Edit group schedules from your Fedora PC with `netlock ctl schedule ...` or the Web Dashboard.
- **Local Schedules**: tap **+** to create a recurring schedule:
  - **Days**: any combination of `M T W T F S S`.
  - **Start / End Time**: `Start < End` (same-day), `Start > End` (overnight `+1d`), or `Start == End` (`24h` blackout).
  - Mode pills (**Lock**, **Focus**, **Freeze**) + **Essential** sliding toggle (hidden when **Freeze** is selected).
  - **Expires in (days)**: `7d`, `30d`, `60d`, `90d` chips or custom `1..90` (`days` → `d`, defaults to `30d`). Expired schedules show an `EXPIRED` badge and a one-click **Reactivate** button.
  - A live chip at the bottom tells you before saving whether the edit will **Queue** behind your delay or active lock-in.

### Pending Tab
- **Delay**: shows your effective delay (`max(local, group)`), presets up to `24h` (`1440m`), and custom minutes input (`min` → `m`). Android intentionally enforces a `15m` release (`1m` debug) minimum delay; Web/Go permit `0m`.
- **Release Ready Banner** (appears for 15 minutes once a Device Owner release request matures): tap **Release** or **Cancel**.
- **Pending (Local FIFO Queue)**: `#1` shows `ACTIVE • HH:MM:SS`; `#2+` show `QUEUED (paused)`. Tap `X` to cancel any item immediately (cancelling `#1` starts `#2`'s full delay countdown).
- **Group Pending** (read-only, shown when non-empty): mirrors your group's pending queue from the Fedora server.

### Settings Tab
- **Tailscale Sync**: toggle on/off, enter your Fedora server URL (`http://100.106.217.111:8765`), and set a Device Name (e.g., `mgt-s23`). No token is needed over your Tailnet. Shows `Group: <name> • rev <n>` once synced.
- **Essential & Suspend**: `Essential` shows your local count (plus optional `· <n> restricted` from the group). `Suspend` shows `All`, `Non-essential`, or `Custom · <count>` (plus optional `· +<n>` group apps). In the Suspend dialog, mode pills follow **`Custom | Non-essential | All`** and dialog title counts update live as you select apps.
- **Hardening**:
  - **Allow LAN during lock** (opt-in, default off): excludes RFC 1918 / link-local / multicast / ULA routes on Android 13+ so LAN tools work during internet locks.
  - **Lock VPN settings** (default **off** so Tailscale stays connected between blackouts), **Lock Private DNS**, **Lock Date & Time**, **Block Safe Mode**, **Block New Users**, plus opt-in **Block USB Debugging** and **Block Factory Reset**. Flags forced on by your group show `"Enforced by group"`.
- **Private DNS**: `Default`, `Off`, or `Custom` (DoT hostname). Shows `"Effective: ... (Group)"` when your group enforces a stricter setting.
- **Permissions Needed**: hidden automatically once Unrestricted Battery, Exact Alarms, and Notifications are granted.
- **Release Device Owner**: disabled/rejected while a Kill Switch or any schedule (local or group) is active.

---

## 4. Group Sync Setup (Tailscale + Fedora Go `v2.2.0` Server)

### Running the Go Server on Fedora
1. Build `~/.local/bin/netlock` (`v2.2.0`) from the repo:
   ```sh
   cd ~/projects/android-projects/netlock
   ./dev.sh build
   ```
2. Update `~/.config/systemd/user/netlock-sync.service` bound to localhost (trusted SSH CLI) and your Fedora Tailscale IPv4 (`100.106.217.111`):
   ```ini
   [Unit]
   Description=NetLock Go Server (v2.2.0)
   After=network-online.target tailscaled.service

   [Service]
   ExecStart=%h/.local/bin/netlock serve --data-dir %h/.local/share/netlock --listen-local 127.0.0.1:8765 --listen-tailscale 100.106.217.111:8765
   Restart=always
   RestartSec=5

   [Install]
   WantedBy=default.target
   ```
3. Enable/restart and check status:
   ```sh
   systemctl --user daemon-reload
   systemctl --user restart netlock-sync.service
   sudo loginctl enable-linger "$USER"
   ./dev.sh status
   ```
4. Ensure port `8765/tcp` is open in `firewalld`:
   ```sh
   sudo firewall-cmd --add-port=8765/tcp --permanent
   sudo firewall-cmd --reload
   ```
5. *(Optional)* Add `"trustedAdminNodes": ["idea-s3"]` to `~/.local/share/netlock/config.json` and restart `netlock-sync.service` for passwordless remote admin access from your laptop via Tailscale `whois`.

### Managing Groups, Frozen Apps & Remote Locks from Fedora
```sh
netlock ctl status
netlock ctl device list
netlock ctl group create phones --name Phones --clone-from default
netlock ctl device assign mgt-s23 phones
netlock ctl schedule add --group phones --id bed --name Bedtime --days weekdays --start 22:30 --end 06:30 --focus --scope non-essential
netlock ctl suspended add --group phones com.instagram.android
netlock ctl suspended list --group phones
netlock ctl suspended remove --group phones com.instagram.android   # queued behind delay
netlock ctl lock 30 --group phones --freeze --scope non-essential  # remote Freeze + Non-essential scope (internet stays on)
netlock ctl lock 60 --group phones                                 # remote Lock (allow essential)
netlock ctl lock 90 --group phones --blackout --scope all          # extend + Blackout + All apps suspended
netlock ctl lan set on --group phones
netlock ctl delay set 90 --group phones
netlock ctl pending list --group phones
netlock ctl audit --tail 10
```

You can also manage all of the above in NetLock's **Web Dashboard** (`http://127.0.0.1:8765/` or embedded inside **Hub** at `https://hub.mgt.home`):
- **Live updates:** The dashboard subscribes to `GET /v2/admin/events` over SSE for instant sync with a `60s` safety poll fallback.
- **Quick Lock card:** Shows live countdown when active (`Xd HH:MM:SS` for ≥24h), `Lock` / `Focus` / `Freeze` mode pills, a `Custom` / `Non-essential` / `All` suspend-scope row (shown for `Focus` / `Freeze`), and `Essential` toggle. While idle, pick duration presets (`15m`, `30m`, `1h`, `2h`, `4h` or custom `min` → `m` up to `43200m`). While active, clicking any stricter pill/scope/Essential toggle tightens immediately without changing duration (`extend: false`), and `+15m` / `+30m` / `+1h` / `+2h` or custom `Extend` add directly onto the active expiry (`extend: true`). On wide desktop (`≥ 960px`), `Groups` + `Locks` sit in Column 1, `Quick Lock` + combined `Restrict` / `Suspend` + `Private DNS` in Column 2, and the workspace tabs in Column 3.
- **Schedule Editor modal:** Displays `24h` on schedule cards when `start == end`, offers the same `Custom` / `Non-essential` / `All` suspend-scope row for `Focus` / `Freeze` schedules (hidden in `Lock`), uses the shared `days` → `d` expiry input, and automatically reverts to each device's local suspend settings when the window ends.
- **Restrict & Suspend modals:** Display friendly app names with autocomplete pulled from each device's reported installed app catalog, per-app `×` remove, and a `Clear` button. Additions apply immediately; removals queue behind the group delay. Both lists apply only during active lock/schedule windows (`Restrict` during `Internet` locks; `Suspend` during `Suspend`/`Focus`/`Freeze`/`Blackout` windows).
- **Hub Automations:** NetLock exposes tighten-only actions (`lock`, `{focus,blackout,freeze}.{custom,non_essential,all}`, `suspend`, `restrict`) scoped to `all.*` or `<groupId>.*` and read-only `internet_blocked` / `suspend_active` state metrics so Hub scenes, schedules, and event rules can tighten protection without ever loosening rules.

### How Sync Behaves on Phones
- **Screen on (near-instant SSE):** While the screen is on and internet is unlocked, NetLock runs a quiet `LiveSyncService` notification holding `GET /v2/device/events` open over Tailscale so server policy changes, Quick Locks, and group moves apply within seconds. During an active **Freeze** lock or schedule (where internet stays unlocked), the `Live sync` notification switches to **`Freeze`** with the active scope (`All`, `Non-essential`, or `<n> app(s)`) and a live countdown timer (when bounded), then reverts to **`Live sync`** once Freeze ends.
- **Screen off (15m fallback):** After a `25s` screen-off grace period, the phone closes the SSE stream and falls back to the 15-minute `SyncWorker`.
- Sends a lightweight `POST /v2/device/heartbeat` first (including the device's launchable `installedApps` catalog for autocomplete) and only pulls `GET /v2/device/policy` when `(groupId, groupRevision)` changes or the group has pending queue items.
- **Remote Kill Switch & `suspendScope` Merging:** Active group `remoteKillSwitch` timers merge monotonically onto the phone's local Kill Switch using `expiresAtMs - serverTimeMs`, and time-bound `suspendScope` (`CUSTOM < NON_ESSENTIAL < ALL`) upgrades the effective suspend mode only for the lock/schedule duration without touching your local suspend list.
- **During a Kill Switch or Whole-Internet Blackout**: pauses cleanly and resumes automatically once the blackout ends.
- **Single-Delay Trust**: group loosenings wait out their delay once on the Fedora server; matured group snapshots apply directly on pull.

---

## 5. Safe Uninstall (Releasing Device Owner)

1. Wait until no Kill Switch or schedule (local or group) is active.
2. Open **Settings → Release Device Owner**.
3. Wait for `#1` in **Pending** to mature (instant only if `effectiveDelayMinutes == 0`).
4. Within 15 minutes, tap **Release** in the **Release Ready** banner. NetLock unsuspends any apps, clears Always-On VPN, restores opportunistic Private DNS, clears all managed restrictions, lifts the uninstall block, and clears Device Owner.
5. Uninstall NetLock normally from Android Settings.

---

## 6. Troubleshooting

- **`Non test-only owner can't be installed with existing accounts`**: at least one account is signed in on User `0`. Check `adb shell dumpsys account | grep "Accounts:"`, remove remaining accounts, and retry `dpm set-device-owner`.
- **Secondary user error during `set-device-owner`**: check `adb shell pm list users` and remove Samsung **Secure Folder** or **Dual Messenger**.
- **Tailscale disconnects between blackouts**: check **Settings → Hardening → Lock VPN settings** is turned **off**.
- **LAN unreachable during blackout**: verify **Allow LAN during lock** is enabled (local or group) and your device runs Android 13+ (API 33+).
- **Schedules fire late on Samsung One UI**: confirm **Unrestricted Battery**, **Exact Alarms**, and **Device Care → Never auto sleeping apps** are enabled for NetLock.
