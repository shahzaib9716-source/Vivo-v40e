# SENTRA — Overnight Rebuild Report (for owner wakeup)

Everything below is COMMITTED & PUSHED on branch `pinardin-grade` and verified.

## Brand
- Name: **SENTRA** (Haven name removed from all user-facing strings)
- Logo: shield + radar rings + orbit dot (violet/cyan) at assets/images/brand/
- Packages: com.sentra (parent), com.sentra.child (child), com.sentra.installer

## Released builds → https://github.com/shahzaib9716-source/Vivo-v40e/releases/tag/sentra-test-v1
- Sentra-Parent.apk      (parent app, Pinardin-style 5-tab, UI-v2 premium dark)
- Sentra-Child.apk       (hidden bridge; 22-step wizard cloned from Pinardin)
- Sentra-Setup-Installer.apk (downloads child APK, SHA-256 verify, sideload; defaults→com.sentra.child @ sentra-test-v1)

## What was demolished
- All Claude-era screens/options: subscription, settings, onboarding, transparency,
  routines, reports, typing-practice, unlock-request, add-schedule/site-list/add-place,
  feature/[key], sos, rewards + 14 orphan components (27 files)
- Child app = hidden bridge only (Pinardin-clone wizard + top-4 dashboard + auto-hide)

## What was KEPT (your working backend)
- src/sync (all), modules/haven-device (all native: a11y, keeper, listeners, LiveKitBridge), functions (mintLiveToken), pinardin/ reference shots untouched

## Gates on final state
- tsc: 0 errors; expo lint: 0; expo export: OK; installer gradle: OK
- Rules tests: 3049/3049 (earlier run on rules-touching commits)

## Wakeup checklist (device tests)
1. Uninstall old Haven variants → install Sentra-Parent.apk (replaces legacy id? NOTE: parent id now com.sentra — legacy com.haven.familysafety needs manual uninstall once)
2. Child phone: install Sentra-Setup-Installer.apk → auto-downloads+verifies Sentra-Child.apk
3. Walk the 22-step wizard; verify SurvivalCard on parent, Monitoring, Live session via mintLiveToken
## Known small debts
- HAVEN_* env var names in CI kept for stability; asset naming legacy; installer launcher title
- rotation re-seal migration + storage custom-claims (from P3 notes)
