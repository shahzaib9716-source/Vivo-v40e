# OVERNIGHT REBUILD TRACKER
Directive: total UI rebuild. Haven name/logo banned. Child = hidden link bridge.
Model: copy Pinardin screens 1:1 (reference: pinardin/ 104 shots + docs/UI_OVERHAUL_SPEC.md).

## Phases
- [x] A: Forensic re-read of pinardin child+parent sheets (done previously; sheets regenerated)
- [x] B1: Nuke Claude-era parent screens; scaffold new IA (tabs like Pinardin)
- [x] B2: Parent screens rebuilt 1:1 (Home/Controls/Location/Activity/Family + deep screens)
- [x] B3: Child app stripped to hidden bridge + 11-step perm wizard clone
- [x] C: Rebrand: new name NovaGuard, logo, splash, strings
- [x] D: APK builds (parent/child/installer), release upload, gates (tsc/eslint/export)

## Helper v2 — autonomous improvement cycle (helper-sentra/, commit 'feat(helper-v2): …')
Owner interaction: none. All work from recovered source + local gates.

- [x] STUDY: Pinardin's own defence extracted from `~/pinardin_installer_code/child_side/` —
  `service/KidService.java` dynamic receivers (SCREEN_ON/OFF, USER_PRESENT-style screen filter,
  `PACKAGE_ADDED/REMOVED` + `package` scheme, `ACTION_SHUTDOWN`), its always-on
  `startForeground(1, …)`, `BootCompletedReceiver` action list (BOOT_COMPLETED,
  QUICKBOOT_POWERON, LOCKED_BOOT_COMPLETED, DATE_CHANGED, REBOOT — priority 999),
  `ChildLiveWorkManager` (WorkManager heartbeat that survives the app's own force-stop),
  `ConfigWork` enum (= the full userland checklist: VIVO_AUTO_START, VIVO_BACKGROUND_ACTIVITY,
  IGNORE_BATTERY_OPTIMIZATION, NO_RESTRICTION, DEVICE_ADMIN, NOTIFICATION_ACCESS, …), and
  `accessibility/Accessibility.java` — the child's own trick of *driving the OEM security-centre
  UI with its own a11y service* (it walks the MIUI_NO_RESTRICTIONS row, ticks it, logs
  "PINA_RETURN … → foreground"), a candidate for our own future auto-tap tier.
- [x] STUDY: `chickendrop89/hyperos-accessibility-fix` root cause (documented in
  `~/github_research_kaaam_ke_repos.md`): `AM.forceStopPackage` ⇒ system drops the service
  binding from `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` ⇒ settings shows OFF.
- [x] TIER 2 implemented: runtime `WRITE_SECURE_SETTINGS` detection ⇒ silent repair **without**
  device-owner; tier banner + one-copy adb grant in `MainActivity`.
- [x] TIER 3: notify-only still detects (observers), logs and deep-links — never fakes a fix.
- [x] INSTANT DETECTION: `WatcherService` foreground watchdog = ContentObserver on
  `ENABLED_ACCESSIBILITY_SERVICES` / `accessibility_enabled` /
  `enabled_notification_listeners` + `AccessibilityStateChangeListener` + dynamic
  SCREEN_ON/OFF/USER_PRESENT/PACKAGE_* receivers. (No public ACCESSIBILITY_STATE_CHANGED
  broadcast exists — verified against android-37.2 — hence observers.)
- [x] SNOOZE-RESISTANT RE-CHECK: `UnlockReceiver` (USER_PRESENT) ⇒ expedited
  `ExpeditedCheckJob` (API 31+) **and** a synchronous `goAsync()` pass.
- [x] WORKMANAGER BACKUP: `EnforcementWorker` unique periodic (port of Pinardin's
  ChildLiveWorkManager) + one-time kick; JobScheduler 15-min job kept as the first tier.
- [x] BUG FIXED: the JobScheduler services were **never declared in the manifest**
  (no `BIND_JOB_SERVICE`) ⇒ `schedule()` could never actually work in v1.
- [x] VIVO MAP: `VivoKnowledge.kt` constant table (autostart/background/float-window
  components, provenance in-file) + `OemLauncher` resolve→launch→remember per
  `Build.MANUFACTURER|Build.MODEL` + AOSP generic fallbacks.
- [x] OTHER PINARDIN PIECES: a11y master switch, notification-listener re-grant,
  device-admin detection (public API has no third-party re-activate path — documented, not
  faked), service-component enabled-state detection, DO `setUninstallBlocked` hardening.
- [x] NOTIFICATION on remediation + last-10 enforcement log with trigger source in-app
  (`EventLog`/`RingLog`, written with `commit()` so a force-stop cannot drop the entry).
- [x] ROBUSTNESS: every pref read/write wrapped (`SafeStore`), every remediation pass wrapped,
  ledger writes are merges only.
- [x] GATES: `assembleDebug` PASS, `assembleRelease` PASS (incl. lintVital),
  `lint` PASS (0 errors, 15 warnings), `testDebugUnitTest` PASS — **31 tests, 0 failures**.
- [x] Artifact: `~/Sentra-Helper-v2.apk` (debug-signed, 4.1 MB,
  sha256 `ed3b7b0998bb4dac69f105b8e90ee659e0f711cea9d39a8545b134a3988cc392`).
- Docs: `docs/HELPER_V2_CHANGELOG.md` (tiers, tricks, provenance, gate commands).
