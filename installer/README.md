# Sentra Setup (installer)

A minimal, standalone Android app whose single job is to download the Sentra
child APK (`com.haven.familysafety`), verify its SHA-256 (hex) **before**
installing it, sideload it through a `PackageInstaller` session, then open the
freshly installed child app and hand over the pairing parameters.

No Expo / React Native involved: plain Kotlin + classic Views, `minSdk 26`,
`targetSdk 37`, namespace `com.haven.installer`.

The architecture (hash-verified download → PackageInstaller session →
`STATUS_PENDING_USER_ACTION` prompt → install-status broadcast → pairing
handoff with a 2h TTL) mirrors `~/pinardin_installer_code/ANALYSIS.md`.

## Layout

```
installer/
├── settings.gradle            standalone Gradle project (no Expo autolinking)
├── build.gradle               AGP 9.2.1 + Kotlin 2.2.21 (applied false)
├── gradle.properties          android.builtInKotlin=false, android.newDsl=false
├── gradlew, gradle/wrapper/   Gradle 9.4.1 wrapper (copied from android/)
└── app/
    ├── build.gradle           com.haven.installer, minSdk 26, debug.keystore signing
    ├── debug.keystore         same debug keystore the Sentra app signs with
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/haven/installer/
            ├── InstallContract.kt       intent extras shared by components
            ├── DownloadUtil.kt          HTTPS stream → filesDir/apk/child.apk + SHA-256
            ├── ApkInstaller.kt          PackageInstaller session commit
            ├── ApkInstallReceiver.kt    install status → prompt / success / failure
            ├── PairingHandoff.kt        haven-setup pairing params, 2h TTL
            ├── PairingDeepLinkActivity.kt  haven-setup://open?code=..&session=..
            └── MainInstallerActivity.kt Welcome / Download / Installing / Done
```

## Runtime contract (intent extras)

| Extra | Type | Meaning |
| --- | --- | --- |
| `com.haven.installer.extra.APK_URL` | String | HTTPS URL of the child APK |
| `com.haven.installer.extra.APK_SHA256` | String | expected SHA-256, exactly 64 hex chars |
| `com.haven.installer.extra.CHILD_PACKAGE` | String | child app id (default `com.haven.familysafety`) |

Pairing handoff extras appended to the child launch intent: `code`
(4–8 digits) and `session` (`[A-Za-z0-9_-]{1,64}`), stored for **2 hours**
(7,200,000 ms) and cleared after the child app has been opened.

## Build

Requires JDK 17+ (use `JAVA_HOME=$HOME/.hermes/tools/jdk-21.0.5+11` in this
environment) and an Android SDK with `platforms;android-37` +
`build-tools;37.0.0` (`$ANDROID_HOME`).

```bash
cd installer
./gradlew assembleDebug --console=plain     # debug APK
./gradlew assembleRelease --console=plain   # release APK (signed with debug.keystore)
```

Outputs (both signed with the shared `app/debug.keystore`,
SHA-256 digest reported at build time):

```
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk
```

From the repo root the GitHub Actions job in
`.github/workflows/build-apk.yml` produces the same artifacts and uploads the
release APK as the **`haven-installer-apk`** artifact.

## Test

```bash
BT="$ANDROID_HOME/build-tools/37.0.0"
$BT/aapt2 dump badging app/build/outputs/apk/release/app-release.apk | grep -E 'package:|application:|launchable'

# install on a device / emulator (uninstall first to avoid signature drift)
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 1. configure the installer and start the flow via intent extras
CHILD_APK=/path/to/Haven-Child.apk
HASH=$(sha256sum "$CHILD_APK" | cut -d' ' -f1)
URL=$(python3 -m http.server 8000 &)   # serve the APK locally; adb reverse apk
# For a quick UI test, start the activity with extras directly:
adb shell am start -n com.haven.installer/.MainInstallerActivity \
  --es com.haven.installer.extra.APK_URL "http://127.0.0.1:8000/child.apk" \
  --es com.haven.installer.extra.APK_SHA256 "$HASH"

# 2. deliberately wrong hash -> download must fail and nothing is installed
adb shell am start -n com.haven.installer/.MainInstallerActivity \
  --es com.haven.installer.extra.APK_URL "http://127.0.0.1:8000/child.apk" \
  --es com.haven.installer.extra.APK_SHA256 "$(printf '0%.0s' {1..64})"

# 3. pairing deep link (2h TTL, appended to the child launch intent)
adb shell am start -a android.intent.action.VIEW \
  -d "haven-setup://open?code=1234&session=session-token_abc"

# 4. after a successful install, "Open Sentra" must launch the child app
adb shell cmd package resolve-activity --brief com.haven.familysafety
```

Observable states in the UI: **Welcome** ("Install Sentra") → **Download**
(transfer progress) → **Installing** (system confirmation prompt appears,
`STATUS_PENDING_USER_ACTION`) → **Done** ("Open Sentra"). Failures (HTTP error,
hash mismatch, no space, aborted install) land back in an error state with a
Retry button.

## Security notes

* The SHA-256 from the intent extra is format-validated *before* the download,
  streamed-hashed *during* it, and re-verified from disk immediately *before*
  the PackageInstaller session is committed. A mismatch deletes the file and
  nothing is installed.
* The status `PendingIntent` is `FLAG_MUTABLE` **on purpose** — the system
  fills in `PackageInstaller.EXTRA_STATUS` / `Intent.EXTRA_INTENT` at send
  time (an immutable PendingIntent silently drops those extras) — and it is
  built from an explicit, package-scoped intent so nothing else can invoke it.
* `ApkInstallReceiver` is not exported; pairing params are validated, expire
  after 2 hours, and are cleared after handoff.
* Release builds ship signed with the repo's shared `debug.keystore`, exactly
  like the Sentra app's CI builds. This APK is a sideload bootstrap, not a Play
  Store deliverable.