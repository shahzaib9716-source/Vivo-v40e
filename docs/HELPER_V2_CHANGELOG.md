# Sentra Helper v2 — autonomous enforcement upgrade

Branch: `pinardin-grade` · Module: `helper-sentra/` · versionCode 2 / versionName 2.0.

v1 (commit `644472e`) worked but only at tier 1, only on a 15-minute timer, and it had four
latent defects. v2 closes all of them and adds the defence tricks copied from Pinardin's own
child app.

---

## 1. Three tiers instead of one

| Tier | How it is granted | What works |
|---|---|---|
| **1 · device-owner** | `adb shell dpm set-device-owner com.sentra.helper/.DeviceOwnerReceiver` | everything below **+** uninstall-block (child *and* helper) + device-admin re-activation attempts |
| **2 · WRITE_SECURE_SETTINGS** | `adb shell pm grant com.sentra.helper android.permission.WRITE_SECURE_SETTINGS` | silent Settings.Secure writes (a11y ledger, master switch, notification-listener re-grant), full detection, logs |
| **3 · notify-only** | nothing (stock phone, no ADB) | optimal observation: ContentObserver + dynamic broadcasts, notification with one-tap deep link, 10-line log, live OEM-screen buttons |

Selection happens **at runtime** in `Enforcer.hasWriteSecureSettings()` +
`TierPolicy.pick()`, so revoking the grant demotes the helper on the very next pass — no
crash, no stale assumption. The current tier is a coloured banner in `MainActivity`, with a
one-copy button that puts the exact grant command on the clipboard.

Why tier 2 exists: `WRITE_SECURE_SETTINGS` is a *normal* permission, so one line in an adb shell
(all a phone + `adb devices` away) gives the same silent repair for the pieces that matter,
without the "no Google accounts on the device" device-owner ceremony.

---

## 2. Detection: 700 ms instead of 15 minutes

There is no public `ACCESSIBILITY_STATE_CHANGED` broadcast (verified against the SDK) — so v2
uses the two mechanisms that do exist and that Pinardin itself leans on:

1. **`ContentObserver`** (inside the foreground `WatcherService`) on
   `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`, `accessibility_enabled` and
   `enabled_notification_listeners` — fires the instant OriginOS rewrites any of them.
2. **`AccessibilityManager.addAccessibilityStateChangeListener`** — the in-process equivalent of
   the "accessibility state" broadcast.
3. **Dynamic receivers** with Pinardin's exact `KidService` filter: `SCREEN_ON`, `SCREEN_OFF`,
   `USER_PRESENT`, plus `PACKAGE_REMOVED/ADDED/CHANGED/RESTARTED` with `package` scheme (masked
   to the child + helper packages).
4. **Manifest `UnlockReceiver`** on `USER_PRESENT`/`SCREEN_ON` → schedules an **expedited**
   JobScheduler job (`ExpeditedCheckJob`, API 31+) *and* runs a synchronous pass inside
   `goAsync()` — two independent paths so a deferred periodic job can never snooze us twice.

All triggers funnel into one place, `Remediation.run(context, source)`, and the source string
(`observer:enabled_accessibility_services`, `unlock:PRESENT+expedited`, `job:41`, `workmanager`,
`boot:BOOT_COMPLETED`, `manual`) becomes the third column of the log. A 1.5 s debounce collapses
the callback burst a single settings write produces.

---

## 3. Surviving our own force-stop

Vivo's cleaner stops the *helper* too, which quietly clears this package's JobScheduler state.
Three independent schedulers now:

| Scheduler | Cadence | Survives helper force-stop? |
|---|---|---|
| `EnforcementJob` (JobScheduler, `setPersisted`) | 15 min | partially — cleared with the package |
| `EnforcementWorker` (WorkManager `enqueueUniquePeriodicWork`) | 15 min | **yes** — owned by system_server (port of Pinardin's `ChildLiveWorkManager`) |
| `ExpeditedCheckJob` + `WatcherService` | unlock / settings change / screen | re-armed from every receiver |

Plus the regression fixed in v1: the job services were **never declared in the manifest**
(no `BIND_JOB_SERVICE`), so `schedule()` failed on a stock build — now declared, guarded and
logged.

---

## 4. Foreground watchdog after boot (v1 gap)

`WatcherService` is a `specialUse` foreground service started from
`BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `MY_PACKAGE_REPLACED` that lives **2 minutes minimum**
(extended by another 2 min on each `SCREEN_ON`) — precisely the window OriginOS's cleaner works
in, and precisely the window where a foreground service + low-priority notification makes the
helper an unattractive kill target. `stopWithTask="false"` so swiping the task away does not
disarm it.

---

## 5. Everything else Pinardin keeps re-enabled

`Enforcement` now defends, not just the a11y service:

- **accessibility master switch** (`accessibility_enabled`) — Vivo flips this too;
- **notification listener** re-grant (`enabled_notification_listeners`, merged with the owner's
  existing listeners) for `…child.MyNotificationListenerService`;
- **device-admin** `…child.admin.MyAdmin` detection + `setActiveAdmin` re-assert attempt
  (`SecurityException` is recorded, never fatal);
- **service component enabled-state** detection (`getComponentEnabledSetting`) — report-only,
  because `CHANGE_COMPONENT_ENABLED_STATE` is signature-level: we refuse to fake a fix we
  cannot make;
- **battery optimisation** state surfaced + one-tap screen;
- **device-owner hardening**: `setUninstallBlocked` for *both* the child and the helper;
- **every write is a merge** (`A11yLedger`) — v1's biggest latent bug class (replacing the
  ledger and silently switching off the owner's TalkBack/manager services) is now impossible,
  with 10 unit tests sitting on it.

---

## 6. The constant OEM knowledge map

`VivoKnowledge.kt` holds the per-model de-efficiency table (`OemScreen`/`OemTarget`) with
provenance, and `OemLauncher` resolves → launches → *remembers* which component worked on this
exact `Build.MANUFACTURER|Build.MODEL` (`KnowledgeMap.prefKey` → prefs). Unresolvable candidates
are skipped silently (never `startActivity()` on a component that does not exist) and every
screen has an AOSP generic fallback so a button can not dead-end.

Vivo components, in probe order (sourced from `OOONO-dk/android-autostarter`,
`docs/PINARDIN_GRADE_PLAN.md` §3, dontkillmyapp/llcloud):

- `com.iqoo.secure/.ui.phoneoptimize.AddWhiteListActivity`
- `com.vivo.permissionmanager/.activity.BgStartUpManagerActivity`
- `com.iqoo.secure/.ui.phoneoptimize.BgStartUpManager`
- `com.vivo.permissionmanager/.activity.BgStartUpManagerAct`
- background: `com.iqoo.secure/.ui.phoneperm.BgActivityManager`, `…safeguard.PurviewTabActivity`
- float window: `com.vivo.permissionmanager/…FloatWindowSettingsActivity` (+2 alt)
- generic: accessibility settings, notification-access settings, battery-optimisation
  settings, per-app details.

---

## 7. Observability & robustness

- **Notification on remediation**: "Pinadin restored — N repairs · tier · trigger", with a
  different alert (tap → accessibility page) when the OS is refusing or we sit at tier 3.
- **Last-enforcement log** (10 entries, `RingLog`, mono-spaced in the UI) shows
  `time · trigger · FIXED/OK/STILL-BROKEN — detail`; entries are written with `commit()` so a
  force-stop 10 ms later cannot lose them.
- **All prefs are guarded** (`SafeStore`): every read/write is `try/catch`, falling back to
  defaults, so a corrupt `SharedPreferences` from an interrupted write cannot kill the watchdog.
- Every remediation pass is itself wrapped; a failure is *logged as a failure*, never reported
  as a success.

---

## 8. Verification

```
cd helper-sentra
./gradlew assembleDebug    --console=plain   # gate
./gradlew assembleRelease  --console=plain   # gate
./gradlew lint              --console=plain   # gate
./gradlew testDebugUnitTest --console=plain  # 30 pure-JVM behavioural tests
```

What is *not* verified here (no device attached to this VPS): the on-handset behaviour of the
Vivo OEM components and of OriginOS's actual kill broadcast. Hence the design rule above:
everything is resolve-probed, merged not replaced, and idempotent — a wrong guess costs a log
line, not a broken phone.