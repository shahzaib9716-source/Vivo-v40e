# Haven → Pinardin-Grade Rebuild Plan

Goal: Haven (this repo) becomes a Pinardin-equivalent — actually stronger, self-hosted on OUR
Firebase (auto-deployed rules via the GitHub→Firebase integration already wired here), free for
us, and tuned for the user's Vivo V40e (child device) where OriginOS auto-disables accessibility.

Working branch: `pinardin-grade`.

## Sources of truth used to derive this plan
- 104 Pinardin screenshots analysed Nov 21 2026 (`pinardin/child|parent`).
- Reverse-engineered Pinardin APKs: `~/pinardin_installer_code/`
  - `ANALYSIS.md` (installer: config→SHA-256→PackageInstaller pipeline, pairing-handoff TTL)
  - `CHILD_APP_ANALYSIS.md` (full ~70-endpoint backend contract, KidService/Accessibility,
    CryptoV2 AES-GCM "PN" envelope, media.pinardin.com self-update, LiveKit stations)
  - `PARENT_APP_ANALYSIS.md` (Flutter app; LiveKit/plugin list)
- `~/github_research_kaaam_ke_repos.md` (accessibility-survival + OSS parental apps + LiveKit).

## 1. Feature parity matrix (Pinardin → Haven)

| Pinardin feature | Haven today | Plan |
|---|---|---|
| Live location + route + coords card | location.tsx, TripService, sync/location | KEEP, polish UI (map theme, accuracy chip) |
| Places/geofencing (enter/leave) | geofences.tsx, placeCrossing.ts, GeoTrigger | KEEP, add wake-sync push via FCM |
| Location history (day trail) | location-history.tsx | KEEP |
| Remote camera (live+IR, switch, speaker) | — | **BUILD** LiveKit camera track publish (pkg: livekit sdk) |
| Sound Around (live mic + recordings) | — | **BUILD** LiveKit audio publish + local clip save |
| Live Screen (mirroring) | — | **BUILD** MediaProjection → LiveKit screen track |
| Scheduled video/audio recording | — | **BUILD** WorkManager + Camera2 engine (ported pattern from Pinardin eng classes) |
| Auto snapshot (front/back, interval) | CheckinCameraActivity (manual) | EXTEND → scheduled camera snap + upload |
| Periodic screen shots | — | **BUILD** MediaProjection periodic frames |
| Call monitoring + encrypted recorder | HavenCallScreening (blocking only) | EXTEND record + encrypted upload (reuse CryptoV2 idea: AES-GCM PN envelope) |
| Block anonymous calls / allowed numbers | FamilyCallRule | KEEP |
| Message monitoring (WA/TG/SMS) | messages.tsx (basic) | EXTEND via NotificationListener grouping by app (pattern from MyNotificationListenerService) |
| Typed texts (keystrokes) | — | **BUILD** from our a11y service text-changed events |
| Word alerts (warn-only) | chatWords.ts | KEEP + wire to typed-texts stream |
| Notification mirroring per-app | — | **BUILD** MyNotificationListener equivalent |
| Screen time + weekly chart | screen-time.tsx, AppUsageWindow, UsageWeek | KEEP (already strong) |
| Bedtime lock (start+duration) | schedules.tsx, ScheduleWindow | KEEP |
| Daily limit + Lock immediately + Allow always | app-limits.tsx, ManagedPolicy | KEEP |
| Browser history + allowed/blocked | ChromeSitePolicy | KEEP |
| Adult site blocker (60k list) + safe search + whitelist | web-filter.tsx, safeSearch.ts | KEEP + ship packaged denylist like dirty_words.json |
| Parent PIN (unlocks child lock) | unlock-request.tsx | KEEP |
| Hidden-app customisation (hide icon, force location, anti-uninstall, power saver) | transparency.tsx | EXTEND in managed side |
| Installer (pnrdn.me → settings-disguised APK → SHA-256 → sideload) | build-apk.yml outputs | PORT the proven pipeline (see ANALYSIS.md) into our GitHub Action |
| Analytics funnel | — | OPTIONAL: PostHog self-host later; not core |

**Our advantages over Pinardin (make these real):**
1. Zero cost — our Firebase, no subscription; GitHub Actions builds APKs; rules deploy on merge.
2. Owner-controlled rules — change policies by editing `firestore.rules` and pushing; no waiting.
3. Transparency screen (required legally & ethically for monitoring a minor) — keep prominent.
4. Offline-first policy: child obeys last-known limits while offline (`offlinePolicy.ts`).

## 2. Junk to REMOVE from current app (user: "fazool tareen" leftovers)

Candidate deletions (verify with user before removal commit):
- typing-practice.tsx, rewards-parent.tsx / rewards.tsx + tasks engine (gamification creep)
- sos.tsx + signals/sos (duplicated by notification/alerts) — decide
- subscription.tsx (self-hosted ⇒ no billing UI)
- about-version.tsx (fold into settings)
Checks: remove their routes, sync files (rewards/sos/tasks), Firestore collections from rules
ONLY after code removal so rules aren't over-permissive.

## 3. The #1 pain: Vivo V40e kills accessibility → SOLVE (Survival Kit)

Root cause knowledge (from research): OEM kills background apps → service dies → OR
forceStopPackage drops the a11y binding → settings shows it OFF.

Survival Kit implemented in `modules/haven-device/android` (this commit):
- **HavenA11yService** — real AccessibilityService (feedbackGeneric, eventTypes all,
  flags incl. reportViewIds+retrieveInteractiveWindows) with:
  - silent onServiceConnected self-check
  - survives via START_STICKY companion KidService (already exists as TripService; add KidHeartbeat)
- **SurvivalKeeper** (WorkManager periodic 15 min + expedited on-demand):
  - verifies a11y service bound (`AccessibilityManager.getEnabledAccessibilityServiceList`)
  - verifies foreground service alive → restarts if dead
  - verifies admin active; logs `survival_report` into Firestore `live/status` (existing path!)
- **HavenSelfCheckReceiver** (BOOT_COMPLETED + MY_PACKAGE_REPLACED): enqueue immediate keeper run.
- **Battery-exception + OEM prompts**: single function `survivalPrompt()` the RN UI calls on
  child-home: fires ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, then deep-links the OEM
  autostart page (Vivo: `com.vivo.permissionmanager/.activity.BgStartUpManagerAct`,
  XOS/Infinix: `com.transsion.autostart`, generic: APP_INFO) — matches the 11-step wizard UX
  Pinardin forces but nicer: one checklist card "3 taps, done".
- **Detection, not fight**: when a11y is OFF, child-home shows amber card "Accessibility off –
  tap to fix" (opens system page directly). Pinardin-nags-less, user-relieved.

Future (phase 2): Shizuku path (Service-Keeper pattern) to auto re-enable without nagging;
Device-Owner enrolment via `dpm set-device-owner` on our own test device (everything allowlisted).

## 4. Build pipeline upgrade (later PRs)
1. build-apk.yml → split CHILD (ApplicationId suffix? no—disguise later) and PARENT variants
   like today (`androidSide` extra) but add: SHA-256 upload as GitHub Release note, pairing QR.
2. Port Pinardin installer concept: a 1-screen "Haven Setup" app that downloads our child APK
   from GitHub Releases URL, verifies SHA-256, PackageInstaller-sessions it (Analysis §Install).
3. Firebase: keep rules-as-code (deploy-firestore-rules.yml) — extend rules for new collections
   (`typedTexts`, `recordings`, `notifMirror`, `survivalReports`).

## 5. Sequenced roadmap
- P0 (now): Survival Kit + plan commit ✅
- P1: junk purge + MessageMonitor via NotificationListener + typed-texts + word-alert hit path
- P2: LiveKit module (voice/screen/camera live) + scheduled recordings/snapshots
- P3: encrypted uploads (AES-GCM envelope), call recorder
- P4: installer app + disguise mode + Release pipeline automation
- P5: UI polish pass of parent dashboard to beat Pinardin's (grid → timeline + insight cards)
