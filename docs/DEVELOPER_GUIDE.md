# NetLock Developer Guide (App Development Documentation)

Technical reference for building, testing, debugging, and extending **NetLock** (`com.netlock.app`) and its companion **Tailscale Sync Server**.

---

## 1. Tech Stack & Project Layout

### Toolchain & Dependencies ([gradle/libs.versions.toml](file:///C:/Users/magot/AndroidProjects/netlock/gradle/libs.versions.toml), [app/build.gradle.kts](file:///C:/Users/magot/AndroidProjects/netlock/app/build.gradle.kts))
- **Android SDK**: `compileSdk = 35`, `targetSdk = 35`, `minSdk = 29` (Android 10 / One UI 2+)
- **JVM / Kotlin / AGP / Gradle**: Java 17, Kotlin `2.0.21`, Android Gradle Plugin `8.7.3`, Gradle `8.9`
- **UI**: Jetpack Compose (BOM `2024.11.00`), Material 3, `material-icons-extended`
- **Background & Serialization**: `androidx.work:work-runtime-ktx` (`2.10.0`), `kotlinx-serialization-json` (`1.7.3`), `kotlinx-coroutines-android` (`1.9.0`)
- **Testing**: JUnit `4.13.2` (JVM unit tests) + Python 3 `unittest` (sync server)
- **Sync Server**: Pure Python 3 standard library (`http.server.ThreadingHTTPServer`), zero third-party pip dependencies

### Directory Structure
```text
netlock/
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── res/
│   │   ├── values/{strings.xml, themes.xml}
│   │   └── xml/{device_admin_receiver.xml, network_security_config.xml}
│   └── java/com/netlock/app/
│       ├── NetLockApp.kt                   # Application entrypoint, notification channel, WorkManager enqueue
│       ├── MainActivity.kt                 # Single-activity Compose Scaffold + 4-tab navigation
│       ├── model/
│       │   ├── PolicyModels.kt             # NetLockPolicy, schedules, hardening, DNS, pending actions, scopes
│       │   └── SyncModels.kt               # SyncPushPayload, SyncedPolicyBundle, HealthResponse
│       ├── domain/                         # Pure Kotlin (zero android.* imports, 100% JVM-testable)
│       │   ├── PolicyEvaluator.kt          # Maturation, monotonic timers, schedules, nextTransitionEpochMs
│       │   ├── DelayClassifier.kt          # Tightening vs loosening classifier + mutation builders
│       │   └── SyncMergeEngine.kt          # Anti-bypass remote merge + push payload builder
│       ├── data/
│       │   └── PolicyRepository.kt         # Direct-Boot Device Protected Storage JSON persistence
│       ├── dpc/
│       │   ├── NetLockDeviceAdminReceiver.kt
│       │   ├── DpcController.kt            # DevicePolicyManager wrapper (VPN, DNS, restrictions, suspend)
│       │   └── ProtectedPackages.kt        # System/dialer/launcher/IME allowlist excluded from suspension
│       ├── vpn/
│       │   └── BlackholeVpnService.kt      # Dual-stack IPv4/IPv6 TUN sinkhole + foreground service
│       ├── scheduler/
│       │   ├── PolicyEnforcer.kt           # Single-lock reconcile() orchestrator + AlarmManager scheduling
│       │   ├── ReconcileReceiver.kt        # BOOT_COMPLETED, LOCKED_BOOT_COMPLETED, TIME_SET, alarms
│       │   └── WatchdogWorker.kt           # 15-minute WorkManager safety reconciliation
│       ├── sync/
│       │   ├── TailscaleSyncClient.kt      # HttpURLConnection REST client (/health, /v1/sync)
│       │   ├── SyncManager.kt              # Single-lock sync coordinator + identity initialization
│       │   └── SyncWorker.kt               # 15-minute connected-network WorkManager sync
│       └── ui/
│           ├── theme/Theme.kt              # Light/dark + Android 12+ dynamic Material 3 theme
│           ├── NetLockViewModel.kt         # 1s ticker StateFlow, app list loader, mutation & sync dispatch
│           └── screens/{ControlScreen,SchedulesScreen,PendingScreen,SettingsScreen}.kt
├── app/src/test/java/com/netlock/app/domain/
│   ├── PolicyEvaluatorTest.kt
│   ├── DelayClassifierTest.kt
│   └── SyncMergeEngineTest.kt
└── sync-server/
    ├── netlock_sync_server.py
    └── test_sync_server.py
```

---

## 2. Architecture & Data Flow

```mermaid
flowchart TD
    UI["Compose UI / NetLockViewModel"] --> DC["DelayClassifier"]
    Sync["SyncWorker / SyncManager"] --> SME["SyncMergeEngine"]
    DC --> Repo["PolicyRepository (Device Protected JSON)"]
    SME --> Repo
    Rec["ReconcileReceiver / WatchdogWorker"] --> PE["PolicyEnforcer.reconcile()"]
    Repo --> PE
    PE --> Eval["PolicyEvaluator.evaluate(policy, ClockSnapshot)"]
    Eval --> Repo
    Eval --> DPC["DpcController (DevicePolicyManager)"]
    Eval --> VPN["BlackholeVpnService (TUN Sinkhole)"]
    Eval --> Alarm["AlarmManager (nextTransitionEpochMs)"]
```

All state changes converge on `PolicyEnforcer.reconcile(context)`, which holds an in-process `reconcileLock` so UI actions, exact alarms, boot broadcasts, WorkManager watchdogs, and sync merges never race when updating `DevicePolicyManager` or `BlackholeVpnService`.

---

## 3. Core Subsystems

### A. Persistence & Schema Compatibility (`PolicyRepository`, `PolicyModels`)
- `PolicyRepository` uses `context.createDeviceProtectedStorageContext()` and writes `netlock_policy.json` atomically via `.tmp` write + `renameTo()` (with `copyTo()` fallback). Using Device Protected Storage ensures `ReconcileReceiver` (`LOCKED_BOOT_COMPLETED`) and `BlackholeVpnService` (`directBootAware="true"`) can enforce an active Kill Switch or morning blackout immediately after reboot before the user unlocks the lock screen.
- `Json` is configured with `ignoreUnknownKeys = true` and `encodeDefaults = true`. All newly added fields in `NetLockPolicy`, `BlackoutSchedule`, and `PendingChange` have explicit default values so existing serialized files upgrade cleanly.
- `PendingChangeAction` is a `@Serializable sealed interface` with explicit `@SerialName` tags (`decrease_delay`, `delete_schedule`, `disable_schedule`, `loosen_schedule`, `loosen_hardening`, `loosen_private_dns`, `loosen_policy_scope`, `release_device_owner`). Keep these names stable to preserve backward compatibility across APK upgrades and sync payloads.

### B. Pure Domain Engine (`PolicyEvaluator`, `DelayClassifier`)
All time-dependent and policy-classification logic lives in `domain/` with zero Android imports (`ClockSnapshot` supplies `epochMs`, `elapsedMs`, `bootCount`, and `zoneId`):
- **Monotonic Tamper-Resistant Remaining Time**:
  - Within the same boot (`clock.bootCount == createdBootCount`), `PolicyEvaluator.remainingMs()` returns `max(targetEpochMs - clock.epochMs, durationMs - (clock.elapsedMs - createdAtElapsedMs)).coerceAtLeast(0L)`. Moving the system clock forward cannot expire a timer early.
  - Across reboots (`clock.bootCount != createdBootCount`), `PolicyEvaluator.evaluate()` re-anchors `startedAtElapsedMs` / `createdAtElapsedMs = clock.elapsedMs`, `durationMs = remainingWallMs`, and `bootCount = clock.bootCount` so monotonic protection resumes after reboot.
- **Schedule Windows**:
  - `start == end`: 24-hour blackout on `daysOfWeek`.
  - `start < end`: same-day `[start, end)` on `daysOfWeek`.
  - `start > end`: overnight window from `today >= start` or `yesterday < end`.
- **Weekly Superset Check**: `DelayClassifier.isScheduleStrictSuperset(old, updated)` checks all `10,080` minutes (`7 * 1440`) of the week, plus `blockAllInternet`, `blockedPackages` superset, and `ALL_DEVICES -> LOCAL` scope downgrades. Any reduction in coverage is classified as loosening.
- **Next Transition Calculation**: `PolicyEvaluator.computeNextTransitionEpochMs()` computes the minimum upcoming timestamp across the active Kill Switch, all pending changes, and all enabled schedule boundaries in `[-1..+8]` days so `AlarmManager` wakes up precisely when protection starts or ends.

### C. Device Owner DPC (`DpcController`, `ProtectedPackages`)
Key Android 10–15 (`minSdk 29`, `compileSdk 35`) API constraints implemented in `DpcController`:
- **Private DNS**: `DevicePolicyManager.setGlobalPrivateDnsModeOff` is **not** in the public Android 35 SDK (`android.jar`). `DpcController` uses:
  - `dpm.setGlobalPrivateDnsModeOpportunistic(admin)` for `SYSTEM_DEFAULT` and release cleanup,
  - `dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host)` for `LOCKED_HOST`,
  - `@Suppress("DEPRECATION") dpm.setGlobalSetting(admin, "private_dns_mode", "off")` for `OFF` / blackout mode, backed by `UserManager.DISALLOW_CONFIG_PRIVATE_DNS` + Always-On Lockdown VPN.
- **Always-On Blackhole VPN**: When `eval.blockAllInternet == true`, `DpcController` calls `dpm.setAlwaysOnVpnPackage(admin, packageName, true, emptySet())` (API 29+ 4-arg lockdown overload), which grants VPN consent silently and enforces lockdown without a system consent prompt. When `false`, it calls `dpm.setAlwaysOnVpnPackage(admin, null, false)`.
- **App Suspension**: Uses the 3-argument DPC API `dpm.setPackagesSuspended(admin, packages, suspended)` (returning the array of packages that failed to suspend). `ProtectedPackages` excludes NetLock itself, `com.android.settings`, `com.android.systemui`, telephony/emergency packages, Play Services/Play Store, and dynamically resolved default launcher, dialer, SMS app, and enabled IMEs (via `PackageManager.resolveActivity` with API 33 `ResolveInfoFlags`, `Telephony.Sms.getDefaultSmsPackage`, and `InputMethodManager.enabledInputMethodList`—avoiding `RoleManager.getRoleHolders` which requires `MANAGE_ROLE_HOLDERS`).
- **Auto Time**: Uses `setAutoTimeEnabled` / `setAutoTimeZoneEnabled` on API 30+ and `@Suppress("DEPRECATION") setAutoTimeRequired` on API 29.
- **Clean Release**: `releaseDeviceOwnerCleanly()` unsuspends tracked packages, clears Always-On VPN, resets Private DNS to opportunistic, clears every managed `UserManager` restriction, calls `setUninstallBlocked(admin, pkg, false)`, and calls `clearDeviceOwnerApp(pkg)`.

### D. Blackhole VPN (`BlackholeVpnService`)
- `BlackholeVpnService` calls `enterForeground()` immediately at the top of `onStartCommand()` (before checking `eval.blockAllInternet`) so `ContextCompat.startForegroundService()` never triggers `ForegroundServiceDidNotStartInTimeException` on Android 12+ if a timer expired right before startup.
- Uses `ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` on API 34+.
- Establishes a blocking TUN interface (`10.255.255.1/32`, `fd00:dead:beef::1/128`, routes `0.0.0.0/0` & `::/0`, sinkhole DNS `10.255.255.2` & `fd00:dead:beef::2`) and drains packets on a daemon `Thread` (`32 KB` buffer).

### E. Tailscale Sync Protocol & Security (`SyncMergeEngine`, `TailscaleSyncClient`, `netlock_sync_server.py`)
- **Manifest & Transport**: `AndroidManifest.xml` grants `INTERNET` and `ACCESS_NETWORK_STATE` and points to `res/xml/network_security_config.xml` (`cleartextTrafficPermitted="true"`), allowing direct HTTP over WireGuard-encrypted Tailscale CGNAT IPs (`100.x.y.z`) as well as HTTPS.
- **Server Endpoints** (`sync-server/netlock_sync_server.py`):
  - `GET /health` → `{"ok": true, "serverTimeEpochMs": ..., "revision": ...}`
  - `GET /v1/sync` → returns current `SyncedPolicyBundle`
  - `POST /v1/sync` → accepts `SyncPushPayload`, merges under a `threading.Lock()`, persists atomically to `data/sync_state.json`, returns merged `SyncedPolicyBundle`.
  - Auth: `Authorization: Bearer <token>` verified with `hmac.compare_digest`.
- **Untrusted-Server Anti-Bypass Rule**: `SyncMergeEngine.mergeRemote()` never accepts a remote loosening change or remote `SyncedPendingIntent` immediately (unless local `delayMinutes == 0`), and never uses remote timestamps to fast-forward a pending countdown. Every remote loosening item starts a full local `delayMinutes` timer anchored to the local `ClockSnapshot`.

---

## 4. Build, Test, and Debug Workflow

### Build APK & Run Android JVM Tests
```powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot'
$env:ANDROID_HOME = 'C:\Android'
$env:Path = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot\bin;C:\Gradle\gradle-8.9\bin;' + $env:Path
Set-Location 'C:\Users\magot\AndroidProjects\netlock'
gradle assembleDebug testDebugUnitTest --no-daemon
```
- Output APK: `app/build/outputs/apk/debug/app-debug.apk`
- Test suites:
  - `PolicyEvaluatorTest` (7 tests: same-day/overnight/24h schedules, monotonic tamper resistance, reboot re-anchoring, matured pending changes, `nextTransitionEpochMs`)
  - `DelayClassifierTest` (6 tests: delay direction, kill switch extend-only, schedule add/delete/toggle/edit superset, hardening/DNS, cancellation, release rejection)
  - `SyncMergeEngineTest` (3 tests: payload isolation of Kill Switch & local items, immediate tightening vs local-clock delay-gated loosening + dedup, pending intent sync/cancellation & scope downgrade delay)

### Run Sync Server Tests & Local Server
```powershell
python -m unittest discover -s 'C:\Users\magot\AndroidProjects\netlock\sync-server' -v
python 'C:\Users\magot\AndroidProjects\netlock\sync-server\netlock_sync_server.py'
```

### Useful ADB Diagnostics
```powershell
adb logcat -d -s DevicePolicyManager:* PolicyEnforcer:* DpcController:* BlackholeVpnService:*
adb shell dumpsys device_policy
adb shell pm list users
adb shell dumpsys account | Select-String "Accounts:"
```
> **Signing Note**: Always keep the same debug/release signing keystore when upgrading an already-provisioned Device Owner phone with `adb install -r`; changing the signing certificate will fail signature verification on install.

---

## 5. Extending NetLock Safely

1. **Adding a new `PendingChangeAction`**:
   - Add a `@Serializable @SerialName("...")` subclass in [PolicyModels.kt](file:///C:/Users/magot/AndroidProjects/netlock/app/src/main/java/com/netlock/app/model/PolicyModels.kt).
   - Handle maturation in `PolicyEvaluator.applyMaturedAction()`.
   - Add classification logic in `DelayClassifier`.
   - Add sync handling (or explicit exclusion) in `SyncMergeEngine` (`buildPushPayload`, `intentAppliesLocally`, `dedupKeyForAction`).
2. **Adding a new `UserManager` restriction**:
   - Add the boolean field (with a default!) to `HardeningConfig`.
   - Enforce it in `DpcController.applyHardening()` **and** append the constant to `DpcController.MANAGED_RESTRICTIONS` so `releaseDeviceOwnerCleanly()` always clears it.
   - Update the loosening check in `DelayClassifier.requestHardeningChange()` and tightening merge in `SyncMergeEngine.mergeTightenedHardening()`.
