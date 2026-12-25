#!/usr/bin/env bash
# Install the profile APK and its test APK on the attached device and run the named test classes one by one, so one
# failure does not hide the next. Prints a "TEST <class> <result>" line each and, for a failure, what was on screen.
set -u
adb install -r app/ide-android/build/outputs/apk/profile/*.apk >/dev/null || exit 1
adb install -r app/ide-android-e2e/build/outputs/apk/profile/*.apk >/dev/null || exit 1
out=/sdcard/Android/media/dev.ide.android.e2e/e2e
failed=0
for class in "$@"; do
  start=$SECONDS
  log=$(adb shell am instrument -w -e class "dev.ide.android.e2e.$class" \
    dev.ide.android.e2e/androidx.test.runner.AndroidJUnitRunner 2>&1)
  if grep -q '^OK (' <<<"$log"; then
    echo "TEST $class ok $((SECONDS - start)) s"
  else
    failed=1
    echo "TEST $class FAILED $((SECONDS - start)) s"
    head -60 <<<"$log" | cut -c1-600
    for f in $(adb shell ls "$out" 2>/dev/null | tr -d '\r' | grep "^$class.*logcat"); do
      echo "--- $f"
      adb shell cat "$out/$f" | grep -E ' [EF] |ClassNotFound|NoSuchMethod|NoClassDef|FATAL' | tail -60 | cut -c1-300
    done
  fi
done
exit $failed
