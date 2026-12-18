#!/usr/bin/env bash
# Install the exact tested APK and preserve the package manager's diagnostic.
set -euo pipefail
cd "$(dirname "$0")"
adb=.tools/sdk/platform-tools/adb
if [[ ! -x "$adb" ]]; then
    adb=$(command -v adb) || { echo "Android SDK Platform Tools (adb) required."; exit 1; }
fi
apk=Permission-Tester-1.5.apk
sha256sum -c "$apk.sha256"
"$adb" devices -l
if ! "$adb" get-state >/dev/null; then
    echo "Connect one authorized phone, then try again."
    exit 1
fi
printf 'Device: '
"$adb" shell getprop ro.product.model
printf 'Android: '
"$adb" shell getprop ro.build.version.release
"$adb" install -r "$apk"
