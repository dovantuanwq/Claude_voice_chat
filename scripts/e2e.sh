#!/bin/bash
# Runs inside the CI emulator: install apps, grant permissions, enable the accessibility service, run tests.
set -x
APP=com.claudevoice.app
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install -r fakeclaude/build/outputs/apk/debug/fakeclaude-debug.apk
adb shell pm grant $APP android.permission.RECORD_AUDIO
adb shell pm grant $APP android.permission.POST_NOTIFICATIONS
adb shell appops set $APP SYSTEM_ALERT_WINDOW allow
adb shell settings put secure enabled_accessibility_services $APP/$APP.ClaudeBridgeService
adb shell settings put secure accessibility_enabled 1
sleep 5
adb logcat -c
adb shell am instrument -w -r $APP.test/androidx.test.runner.AndroidJUnitRunner | tee test-output.txt
adb logcat -d > logcat.txt
grep -E "ClaudeVoiceBench" logcat.txt
grep -E " ClaudeVoice:" logcat.txt | grep -v ClaudeVoiceTest | tail -150
grep -q "^OK (" test-output.txt || grep -q "OK ([0-9]* test" test-output.txt
