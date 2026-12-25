# NetLock — Android Device Owner Productivity & Internet Lock (Andoff Replacement)

NetLock is a from-scratch Kotlin + Jetpack Compose Android app built specifically for **Device Owner (Android Enterprise DPC)** enforcement on **Samsung One UI** (Android 10+ / One UI 2+), with optional **Tailscale cross-device sync** and per-item **This Device / All Devices** scoping.

## Documentation

- **[App Usage Documentation (User Guide)](docs/USER_GUIDE.md)** — Samsung One UI ADB provisioning, screen-by-screen walkthrough, Local vs. All-Devices scoping, Fedora/Windows Tailscale sync setup, safe Device Owner release, and troubleshooting.
- **[App Development Documentation (Developer Guide)](docs/DEVELOPER_GUIDE.md)** — Architecture, data flow, Device Protected Storage schema, monotonic timer & superset classifier internals, Android 29–35 DPC constraints, Blackhole VPN internals, sync wire protocol, build/test commands, and extension guide.
- **[Go Server Architecture (v2 Design)](docs/SERVER_DESIGN.md)** — Server-Authoritative Group Master (`netlock/server/`), isolated device groups, FIFO anti-bypass queue, dual-listener auth, and CLI spec.
- **[Feature Roadmap](docs/ROADMAP.md)** — Planned `v1.1+` triggers, block actions, device groups, and usability improvements.

## Security & Anti-Bypass Model

NetLock follows the Andoff / Pluckeye golden rule:
- **Tightening is immediate** — starting or extending the Kill Switch, adding blackout schedules, adding blocked apps, increasing the delay, enabling Device Owner restrictions, or switching an item to **All Devices** take effect immediately.
- **Loosening waits for your Delay** — shortening or deleting active schedules, lowering the delay, disabling Device Owner restrictions, unlocking Private DNS, switching a synced item back to **This Device**, or releasing Device Owner privilege must wait out `delayMinutes`. Pending changes can be cancelled immediately at any time.
- **One-Tap Whole-Internet Kill Switch** — engages an **Always-On Lockdown Blackhole VPN** (`BlackholeVpnService`) that sinks all IPv4 (`0.0.0.0/0`) and IPv6 (`::/0`) traffic, forces Private DNS Off, and locks VPN/DNS settings with **no early unlock**. **Kill Switches are strictly local and never sync between devices.**
- **Monotonic Tamper-Resistant Timers** — remaining time for both the Kill Switch and Pending Changes uses `max(wallRemaining, monotonicElapsedRemaining)` anchored by `BOOT_COUNT`, preventing system clock manipulation from bypassing timers.

## Local vs. All-Devices Scoping & Tailscale Sync

Every **Blackout Schedule**, **Loosening Delay Policy**, **Device Owner Hardening**, and **Private DNS Policy** can be independently set to:
- **This Device (`LOCAL`)** — stays strictly on that phone.
- **All Devices (`ALL_DEVICES`)** — syncs with your other phones via your PC Tailscale Sync Server.

Anti-bypass sync rule: when another phone (or the sync server) pushes a **tightening** change, it applies immediately; when it pushes a **loosening** change, each phone starts its own local `delayMinutes` countdown before loosening locally.

### Running the Tailscale Sync Server on Your PC

The current `v1.0.0` sync server is a zero-dependency Python 3 script at [sync-server/netlock_sync_server.py](sync-server/netlock_sync_server.py) (with the zero-dependency Go `v2.1.0` replacement implemented in [server/](server/) and documented in [docs/SERVER_DESIGN.md](docs/SERVER_DESIGN.md)):

```bash
python3 sync-server/netlock_sync_server.py
```

On first run it automatically detects your Tailscale IPv4 address (e.g. `100.88.65.106`), creates a persistent Bearer token in `sync-server/data/sync_config.json`, and prints the URL and token.

If Windows Firewall prompts or blocks port `8765` from your phones, allow inbound TCP `8765` on the Tailscale / Private profile:

```powershell
New-NetFirewallRule -DisplayName "NetLock Tailscale Sync" -Direction Inbound -Protocol TCP -LocalPort 8765 -Action Allow
```

Then on each phone, open **NetLock → Settings → Tailscale Sync**:
1. Enable **Tailscale Sync**, enter `http://<your-pc-tailscale-ip>:8765`, paste the Bearer token, and set a Device Name (e.g. `Galaxy S23`).
2. Tap **Save** then **Test** / **Sync Now**.
3. **Important Tailscale Tip**: In **Settings → Device Owner Anti-Bypass Hardening**, leave **Lock VPN Settings** turned **off** if you want Tailscale to run between blackouts. NetLock automatically locks VPN settings anyway whenever a Kill Switch or whole-internet Blackout Schedule becomes active.

## Building the APK

This project targets **Java 17**, **compileSdk 35**, **minSdk 29 (Android 10)**.

For real phones, build and install the signed **release** APK (`testOnly="false"`, production `60m` / `15m` delays):

```sh
./gradlew assembleRelease testDebugUnitTest
```

The release APK is written to:
`app/build/outputs/apk/release/app-release.apk`

> **Do not use `app-debug.apk` on real phones.** Debug builds set `android:testOnly="true"` (allowing instant Device Owner bypass via `adb shell dpm remove-active-admin`), shorten debug defaults to `1m`, and use a different signing keystore that cannot upgrade in place over a release install.

## Samsung One UI Device Owner Provisioning Guide (ADB)

Android only allows provisioning a Device Owner when no accounts or secondary users are present on the device.

1. On your Samsung phone, enable **Developer options** and **USB debugging**.
2. Temporarily remove **all** accounts (Google, Samsung, Microsoft/OneDrive, etc.) from **Settings → Accounts and backup → Manage accounts** (you can sign right back in after Step 6).
3. Ensure no secondary Android users or work profiles exist (Dual Messenger / Secure Folder often create user `95` or `150`). Verify:
   ```powershell
   adb shell pm list users
   adb shell dumpsys account | Select-String "Accounts:"
   ```
   Only User `0` and `Accounts: 0` should appear.
4. Install NetLock:
   ```powershell
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
5. Provision NetLock as Device Owner:
   ```powershell
   adb shell dpm set-device-owner com.netlock.app/.dpc.NetLockDeviceAdminReceiver
   ```
6. Sign back into your Samsung, Google, and other accounts.

## Samsung One UI Reliability Checklist

1. Open **NetLock → Settings → Samsung One UI Reliability** and tap **Configure** on **Unrestricted Battery Usage**, **Exact Schedule Alarms**, and **VPN Status Notification**.
2. Open **Samsung Settings → Device care → Battery → Background usage limits → Never auto sleeping apps** and add **NetLock**.
3. Keep **Block USB Debugging** off until you have verified your schedules and Kill Switch behavior.

## Releasing Device Owner (Uninstalling NetLock)

1. Ensure no Kill Switch or Blackout Schedule is currently active.
2. Go to **Settings → Danger Zone → Request Device Owner Release**.
3. Wait for the delay timer in the **Pending** tab to reach `00:00:00`.
4. Tap **Confirm Release** — NetLock cleanly unsuspends any suspended apps, clears Always-On VPN, clears all managed `UserManager` restrictions, lifts the uninstall block, and calls `clearDeviceOwnerApp`.
5. Uninstall NetLock normally.
