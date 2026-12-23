#!/usr/bin/env bash
# Runs the on-device tests without uninstalling the app afterwards (Gradle's own task does).
# Usage: ./run-device-tests.sh [device-serial] [test-class]
set -e
cd "$(dirname "$0")"
ADB="${ANDROID_HOME:?set ANDROID_HOME}/platform-tools/adb"
SERIAL="${1:+-s $1}"
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest --console=plain -q
$ADB $SERIAL install -r -g app/build/outputs/apk/debug/app-debug.apk | tail -1
$ADB $SERIAL install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk | tail -1
OUT=$($ADB $SERIAL shell am instrument -w ${2:+-e class $2} com.perch.cam.test/androidx.test.runner.AndroidJUnitRunner)
echo "$OUT" | tail -60
echo "$OUT" | grep -q '^OK ('
