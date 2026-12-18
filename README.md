# permission-tracker

Permission Tester is a Kotlin and Jetpack Compose Material 3 diagnostic for Android 6.0 (API 23) or newer. It checks the permissions of this installation. A different app, installer or user profile may get different results.

## Review on this phone (Android app 1.5)

Use **Open Messages** or **Open call history** before starting a session. These buttons launch external apps, without reading records or returning their contents. If the dialer does not handle call history directly, choose Recents in Phone. A compatible messaging or dialer app is required. These shortcuts work independently of the permission tests. Switching apps ends active sharing.

## Live dashboard (compatible with dashboard v1.4)

[Read the Next.js deployment and pairing guide](dashboard/README.md). Viewers need a Vercel deployment, allowlisted Firebase Auth accounts and Pusher Channels credentials. The Android invitation check displays the recipient UID. No private item is included in a permission snapshot. Local testing still works without a network. Sharing requires explicit approval on the phone and stops sending while the app is paused. Snapshots include the device description, time and permission states only.

For optional private sharing, the owner opens a separate browser session with the paired viewer. A visible WebRTC call and manually approved single entries use the browser. No automatic message, call log, notification content or location collection is implemented. End the call in the browser. Each session expires after 15 minutes. An approved single entry expires after at most one minute. The separate diagnostic report can still be saved locally.

## Install

**For reduced-permission testing use Permission-Tester-Basic-1.5.apk.** This variant excludes SMS and call history from the manifest, request buttons and grant count. It tests contacts, approximate location, camera, microphone, notification access, one document and one media item. The report identifies the two omitted checks. Synthetic examples remain visible. Build with `./gradlew assembleBasic testBasicUnitTest lintBasic`. The output is `app/build/outputs/apk/basic/app-basic.apk`.

Keep Play Protect enabled. If it blocks an installation, stop that attempt. For review of the full app, follow [Google’s developer guidance and appeal process](https://developers.google.com/android/play-protect/warning-dev-guidance). The full-build instructions below assume installation is permitted.


Use Permission-Tester-1.5.apk for direct installation. This personal build targets Android 16 (API 36), has debugging disabled and uses the local debug signing key. It retains support for Android 13, 14 and older devices. Transfer the APK to your phone, open it from Files and follow the Android installer prompts. If you temporarily allow installs from that source, turn the setting off afterwards. Respect any device policy or installer block.

Alternatively, with Android SDK Platform Tools and an authorized USB debugging connection, run from the project root after building

```sh
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Launch **Permission Tester** from the app drawer. Both builds are for personal testing. Updates must use the same signing key. Uninstalling removes the saved report and grants.

## Test on your phone

1. Confirm manufacturer, model, Android version and API level. Save a baseline with **Save local report**. No permission prompt appears at launch.
2. Tap **Request** separately for call history, SMS, contacts, approximate location, camera and microphone. Try denying one request and allowing another. Android may skip the prompt. Check the status after each decision.
3. Open **Settings** from the app, choose Permissions, change a grant and return. The dashboard refreshes on resume. If Android terminates the process after revocation, reopen the app. For a one-time grant, check again after Android expires it.
4. Tap **Choose** under File and cancel. Then select a harmless test document. Repeat for Photo or video with a test image or video. Cancellation keeps the previous selection, if any. Rotate the phone to check that current selections survive recreation.
5. Check that the synthetic call and SMS examples stay identical regardless of grants. Save another report and compare with your baseline. Copy the baseline first if you need both.

6. Notification access is independent of permission to post notifications. Review opens Android special access settings. Only grant it if you understand that Android may expose sensitive notifications to a listener. The probe implements no notification processing and disables all notification categories on supported versions. Revoke special access after testing. Respect restricted settings.
7. Approximate location tests the foreground grant only. No precise or background location is requested. No location provider is queried.

## Interpret the checks

| Status | Meaning |
| --- | --- |
| Granted | Android reports the named runtime permission or a read grant for the selected URI. |
| Denied | Currently ungranted, including never requested, refused, expired or revoked. Android may suppress repeat requests. Review Settings. |
| Restricted | Android explicitly reports revocation by policy through [isPermissionRevokedByPolicy](https://developer.android.com/reference/android/content/pm/PackageManager#isPermissionRevokedByPolicy(java.lang.String,%20java.lang.String)). |
| Unsupported | Location, camera or microphone hardware is absent according to the feature list, or no compatible picker can be resolved for a new selection. |
| No selection | A picker is available and no item is currently tracked. |

The full build counts six runtime checks, two picker grants and notification access. Basic excludes SMS and call history. It is not a pass threshold. Missing hardware takes precedence over the corresponding permission bit.

## Report and privacy

Saving refreshes the checks, shows the snapshot and replaces the app-private file `files/compatibility.txt`. It includes time, device details, states and short explanations. On the personal build, long-press the report text to copy it. Only the debug build supports the following command over an authorized debug connection

```sh
adb exec-out run-as dev.local.permissiontester cat files/compatibility.txt > compatibility.txt
```

Internet permission supports optional live sharing. The native app uses no analytics or Firebase SDK. The web viewer uses Firebase Auth. It does not query messages, calls or contacts, record audio, open the camera, or read selected file contents. Selected URIs are kept in activity state for grant checks only. The report omits URIs, file names, phone numbers and records. Clear app data or uninstall to delete the app's copy.

## Limitations

- [READ_CALL_LOG](https://developer.android.com/reference/android/Manifest.permission#READ_CALL_LOG) and [READ_SMS](https://developer.android.com/reference/android/Manifest.permission#READ_SMS) can require installer allowlisting. A silent denial alone cannot identify the cause. The app does not change default handlers or seek privileged access.
- Permission availability does not establish telephony service, provider contents, actual sensor operation or global camera/microphone privacy settings. Missing SIM or calling features alone do not prove that a log permission is unavailable.
- File access uses OpenDocument. The [Android photo picker](https://developer.android.com/training/data-storage/shared/photopicker) can fall back to the document picker. No broad storage or library access is requested. Grants are not persisted by the app. A fresh task may show No selection. A valid URI grant cannot guarantee a file still exists or is available offline.
- Checks refresh after requests, on resume and when saving. There is no background monitor. Device-specific prompts, restrictions and revocation require testing on the target phone.

## Build and verify

Use JDK 17, Android SDK Platform 36 and Build Tools 35.0.0. Set ANDROID_HOME or configure sdk.dir in local.properties. The first build needs access to the Gradle distribution, Google Maven and Maven Central. The wrapper uses Gradle 8.11.1 with Android Gradle Plugin 8.9.2, Kotlin and Compose compiler 2.1.20, and Compose BOM 2025.05.01.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug testPersonalUnitTest lintPersonal assemblePersonal
```

On Windows use gradlew.bat. The personal APK is at `app/build/outputs/apk/personal/app-personal.apk`. The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. JVM tests cover state classification and report formatting. Review `app/build/reports/tests/testDebugUnitTest/index.html` and `app/build/reports/lint-results-debug.html`. Run the manual steps above for device behavior.

## Android 12+ installation troubleshooting

For the supplied 1.5 build, transfer **Permission-Tester-1.5.apk** directly to Downloads and open it in the phone's Files app. Do not install the source ZIP or a renamed archive. If the installer reports a parsing error, check the downloaded size and SHA-256 against the supplied checksum. A mismatched file needs a fresh transfer.

With an authorized USB debugging connection, these commands check the device API, compare the transferred file and install the original local APK directly from your computer.

```sh
adb shell getprop ro.build.version.sdk
sha256sum -c Permission-Tester-1.5.apk.sha256
adb shell sha256sum /sdcard/Download/Permission-Tester-1.5.apk
adb install -r Permission-Tester-1.5.apk
```

If installation fails, record the full INSTALL_FAILED or INSTALL_PARSE_FAILED message, phone model and Android version. A signing-key conflict requires an update signed by the original key. Uninstalling an existing copy deletes its data. Do not disable device protections to force installation.
