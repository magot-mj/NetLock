# NetLock User Guide (App Usage Documentation)

NetLock is an Android **Device Owner (DPC)** internet lock and productivity control app designed for **Samsung One UI** (Android 10 / One UI 2 and newer). It enforces self-imposed internet blackouts and distracting-app suspensions with an Andoff/Pluckeye-style loosening delay and optional Tailscale cross-device sync.

---

## 1. Core Principles

### Tightening vs. Loosening Rule
NetLock enforces one simple rule across every setting:
- **Tightening is immediate**: Engaging or extending the Kill Switch, creating a new blackout schedule, adding apps or hours to an existing schedule, increasing your delay, enabling a Device Owner restriction, locking Private DNS, or promoting a setting to **All Devices** applies right away.
- **Loosening waits for your Delay**: Shortening, disabling, or deleting an active schedule, lowering your delay, disabling a Device Owner restriction, loosening Private DNS, switching a synced setting back to **This Device**, or releasing Device Owner privilege is placed in the **Pending** queue and only takes effect after `delayMinutes` elapses.
- **Instant Cancellation**: Any queued loosening request in **Pending** can be cancelled immediately (cancelling a loosening request is tightening).

### What Can Be Scoped (`This Device` vs. `All Devices`)
When Tailscale Sync is enabled, each item below can independently be kept on one phone or shared across all of your phones:

| Feature | Syncable (`This Device` / `All Devices`) | Notes |
|---|---|---|
| **Whole-Internet Kill Switch** | No — **Always Local** | Never syncs between phones; always stays strictly on the device where you triggered it. |
| **Blackout Schedules** | Yes (per schedule) | Choose `This Device` or `All Devices` on each individual schedule. |
| **Loosening Delay Policy** | Yes (`delayScope`) | Keep different delays per phone or share one delay policy. |
| **Device Owner Hardening** | Yes (`hardeningScope`) | Sync restriction switches across devices, or tailor them per phone. |
| **Private DNS Policy** | Yes (`privateDnsScope`) | Sync baseline DoT hostname/mode across devices or keep per phone. |
| **Device Owner Release** | No — **Always Local** | Uninstalling/releasing Device Owner always applies only to that phone. |

---

## 2. First-Time Setup on Samsung One UI

NetLock uses Android **Device Owner** privileges so it can lock Always-On VPN, control Private DNS, suspend distracting apps cleanly at the OS level, and block uninstallation.

### Step 1: Prepare Your Phone
1. Enable **Developer options** (`Settings → About phone → Software information →` tap **Build number** 7 times).
2. Open **Settings → Developer options** and enable **USB debugging**.
3. Temporarily remove **all** signed-in accounts on the phone (`Settings → Accounts and backup → Manage accounts` — including Google, Samsung, Microsoft/OneDrive, etc.). You can sign right back in once Device Owner is set.
4. Remove any secondary Android users or work profiles (Samsung **Secure Folder** and **Dual Messenger** create secondary users).
5. Connect your phone via USB and verify **both** checks return clean results from your PC:
   ```powershell
   adb shell pm list users
   adb shell dumpsys account | Select-String "Accounts:"
   ```
   - `pm list users` must show **only** `UserInfo{0:...}`.
   - `dumpsys account` must show `Accounts: 0`.

### Step 2: Install and Provision Device Owner
From the NetLock project folder (or wherever the signed `app-release.apk` is saved):
```powershell
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver
```
Expected output: `Success: Device owner set to package ComponentInfo{com.netlock.app/com.netlock.app.dpc.NetLockDeviceAdminReceiver}`.

> **Always use `app-release.apk` on real phones.** Debug builds (`app-debug.apk`) set `android:testOnly="true"` (which allows instant bypass via `adb shell dpm remove-active-admin`), shorten debug defaults, and use a different keystore that cannot upgrade cleanly over a release build.

*(To install on a second phone such as a Galaxy S23, repeat Steps 1–2 on that phone.)*

### Step 3: Post-Provisioning Samsung One UI Checklist
1. Sign back into your Google, Samsung, Microsoft, and other accounts.
2. Open **NetLock → Settings → Samsung One UI Reliability** and tap the action buttons to grant:
   - **Unrestricted Battery Usage**
   - **Exact Schedule Alarms**
   - **VPN Status Notification**
3. Open **Samsung Settings → Device care → Battery → Background usage limits → Never auto sleeping apps** and add **NetLock** so One UI never delays scheduled transitions.

### Upgrading NetLock Later
When updating to a newer APK built with the same release signing keystore:
```powershell
adb install -r app/build/outputs/apk/release/app-release.apk
```
Upgrades preserve your Device Owner status, local schedules, active timers, and sync config without needing to re-provision.

---

## 3. Screen-by-Screen Guide

### Control Tab
- **Setup Card** (shown only before Device Owner is active): Displays the ADB provisioning command with a copy button and **Re-check Device Owner Status**.
- **Live Protection Banner**: Shows whether internet is currently allowed, locked by the Blackhole VPN, or whether specific apps are suspended, along with active schedule names and your current loosening delay.
- **Whole-Internet Kill Switch**:
  - Choose a preset duration (`15m`, `30m`, `1h`, `2h`, `4h`, `8h`) or enter custom minutes, then tap **Engage Kill Switch**.
  - Confirm the warning dialog: **there is no early unlock**. All IPv4 and IPv6 traffic is routed into a local blackhole TUN interface, Always-On VPN lockdown is enabled, and Private DNS is turned off until the countdown reaches `00:00:00`.
  - While active, a live `HH:MM:SS` countdown and progress bar appear, along with **Extend Lockout** buttons (`+15m`, `+30m`, `+1h`, `+2h`). Shortening is blocked.
  - Timers are protected against both reboots and manual clock tampering.

### Schedules Tab
- Tap **+** to create a recurring **Blackout Schedule**:
  - **Days**: Select any combination of `M T W T F S S`.
  - **Start / End Time**:
    - `Start < End` (e.g., `09:00 – 17:00`): Active on the selected days between those times.
    - `Start > End` (e.g., `22:30 – 07:00 (+1d)`): Overnight window starting on each selected day and ending the next morning.
    - `Start == End`: Full 24-hour blackout on the selected days.
  - **Block all internet**: Engages the Always-On Blackhole VPN + Private DNS lock during the window.
  - **Suspended Apps**: Opens a searchable list of installed user/launchable apps to suspend (`setPackagesSuspended`) during the window. Core system apps (Settings, System UI, Dialer, SMS, Launcher, Keyboards, Play Services, NetLock itself) are automatically protected and cannot be suspended.
  - **Sync Scope**: Choose **This Device** or **All Devices**.
  - A live chip at the bottom of the editor tells you before saving whether the edit is tightening (saves immediately) or loosening (queues behind your delay).

### Pending Tab
- **Loosening Delay Policy**:
  - Pick a preset (`0m`, `15m`, `1h`, `6h`, `12h`, `24h`) or enter custom minutes.
  - Increasing the delay applies immediately; decreasing it queues behind your current delay.
  - Use the **This Device / All Devices** chips to choose whether the delay setting syncs.
- **Device Owner Release Unlock Banner** (appears once a release request matures): Lets you tap **Confirm Release** or **Cancel**.
- **Queued Loosening Requests**: Lists every waiting change (tagged `[All Devices]` when synced) with a live `HH:MM:SS` countdown and an instant **Cancel** button.

### Settings Tab
- **Tailscale Sync**:
  - Toggle sync on/off, enter your sync server URL (e.g., `http://100.106.217.111:8765`), and give the device a friendly name (e.g., `Galaxy S23`). No token is needed when connecting over your Tailnet.
  - Once configured, the form collapses into a compact summary with **Sync** and **Edit** buttons.
- **Essential Internet Apps**:
  - Exclude specific apps (e.g., Maps, Transit, Banking) from whole-internet blackouts. Removing an app applies immediately; adding an app waits for your delay.
  - Scope selector (`This Device` / `All Devices`).
  - On the **Control** tab, a Kill Switch stays strictly total-blackout by default unless you enable the **Allow essential app(s)** toggle before engaging.
- **Device Owner Anti-Bypass Hardening**:
  - Scope selector (`This Device` / `All Devices`).
  - **Lock VPN Settings**: Keep **off** if you use Tailscale between blackouts (NetLock automatically locks VPN settings during Kill Switch and whole-internet blackouts anyway).
  - **Lock Private DNS Settings**, **Lock Date & Time** (forces automatic network time), **Block Safe Mode Boot**, **Block Adding Users / Profiles** (prevents Guest/Secure Folder bypass).
  - **Opt-in Locks** (off by default): **Block USB Debugging** (keep off while testing via ADB) and **Block Settings Factory Reset**.
- **Private DNS (When Internet Allowed)**:
  - Scope selector (`This Device` / `All Devices`).
  - Choose `System Default`, `Off`, or `Locked Hostname` (e.g., `family.cloudflare-dns.com`) for times when internet is allowed. During blackouts, Private DNS is automatically forced Off.
- **Samsung One UI Reliability**: Quick status checks and buttons for Unrestricted Battery, Exact Alarms, and Notifications.
- **Danger Zone**: **Request Device Owner Release** (disabled while Kill Switch or any Blackout Schedule is active).

---

## 4. Cross-Device Sync Setup (Tailscale + Fedora / Windows)

### Running the Sync Server on Fedora
1. Copy `sync-server/netlock_sync_server.py` to your Fedora host (`~/netlock-sync/`) and create `~/netlock-sync/data`.
2. Create a `systemd` user unit at `~/.config/systemd/user/netlock-sync.service` bound strictly to your Fedora Tailscale IPv4 address (for example `100.106.217.111`):
   ```ini
   [Unit]
   Description=NetLock Tailscale Sync Server
   After=network-online.target

   [Service]
   ExecStart=/usr/bin/python3 %h/netlock-sync/netlock_sync_server.py --host 100.106.217.111 --port 8765 --data-dir %h/netlock-sync/data
   Restart=always
   RestartSec=5

   [Install]
   WantedBy=default.target
   ```
3. Enable and start it (with linger so it runs even when logged out):
   ```bash
   systemctl --user daemon-reload
   systemctl --user enable --now netlock-sync.service
   sudo loginctl enable-linger $USER
   ```
4. Ensure port `8765/tcp` is open in `firewalld` (devices on your Tailnet are trusted automatically without a Bearer token in default `--auth-mode tailnet` mode; pass `--auth-mode token` if you ever want token auth instead):
   ```bash
   sudo firewall-cmd --add-port=8765/tcp --permanent
   sudo firewall-cmd --reload
   ```

### Running the Sync Server on Windows (Alternative)
```powershell
python C:\Users\magot\AndroidProjects\netlock\sync-server\netlock_sync_server.py
```
If Windows Firewall blocks port `8765`, allow inbound TCP `8765`:
```powershell
New-NetFirewallRule -DisplayName "NetLock Tailscale Sync" -Direction Inbound -Protocol TCP -LocalPort 8765 -Action Allow
```

### How Sync Behaves Across Devices
- Sync runs automatically when you save changes, open the app, and every 15 minutes via `SyncWorker`.
- **During a Kill Switch or Whole-Internet Blackout**: Because Blackhole VPN blocks all network traffic (and Android allows only one VPN app at a time), sync pauses cleanly and resumes automatically once the blackout ends.
- **Anti-Bypass Guarantee**: If Phone B queues or pushes a loosening change, Phone A does **not** trust remote timestamps to shorten its delay—Phone A starts its own full `delayMinutes` countdown locally. Cancelling a pending change on one phone cancels it across synced devices on the next sync.

---

## 5. Safe Uninstall (Releasing Device Owner)

Because NetLock locks uninstall while Device Owner is active:
1. Wait until no Kill Switch or Blackout Schedule is active.
2. Open **Settings → Danger Zone → Request Device Owner Release**.
3. Wait for the countdown in **Pending** to finish (instant if delay is `0m`).
4. Tap **Confirm Release** in **Pending**. NetLock unsuspends any apps, removes Always-On VPN, restores opportunistic Private DNS, clears all managed restrictions, lifts the uninstall block, and clears Device Owner.
5. Uninstall NetLock normally from Android Settings.

---

## 6. Troubleshooting

- **`Non test-only owner can't be installed with existing accounts`**: At least one account is still signed in on User `0`. Run `adb shell dumpsys account | Select-String "Accounts:"` to check what remains (e.g., Samsung Account, Google, OneDrive), remove it in Settings, and retry `dpm set-device-owner`.
- **Secondary user error during `set-device-owner`**: Check `adb shell pm list users`. Remove Samsung **Secure Folder** or **Dual Messenger** accounts/users so only User `0` exists.
- **Tailscale disconnects or can't turn on between blackouts**: Check **Settings → Device Owner Anti-Bypass Hardening → Lock VPN Settings** and make sure it is turned **off**.
- **Schedules fire late on Samsung One UI**: Verify **Unrestricted Battery Usage**, **Exact Schedule Alarms**, and **Device Care → Never auto sleeping apps** are all enabled for NetLock.
