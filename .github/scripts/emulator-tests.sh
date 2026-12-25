#!/usr/bin/env bash
# Install the profile APK and its test APK on the attached device and run the named test classes one by one, so one
# failure does not hide the next. Prints a "TEST <class> <result>" line each and, for a failure, what was on screen.
set -u
app=de.fuchsbau.ide
# The tests read files the app keeps to itself (mode 600). On Android 14 only root gets at those: the plain shell is
# refused, and the detour through the app's documents provider needs a permission the shell has on newer versions only.
adb root >/dev/null; adb wait-for-device
adb install -r app/ide-android/build/outputs/apk/profile/*.apk >/dev/null || exit 1
adb install -r app/ide-android-e2e/build/outputs/apk/profile/*.apk >/dev/null || exit 1
out=/sdcard/Android/media/dev.ide.android.e2e/e2e
failed=0
for class in "$@"; do
  start=$SECONDS
  log=$(timeout 1500 adb shell am instrument -w -e class "dev.ide.android.e2e.$class" \
    dev.ide.android.e2e/androidx.test.runner.AndroidJUnitRunner 2>&1)
  if grep -q '^OK (' <<<"$log"; then
    echo "TEST $class ok $((SECONDS - start)) s"
    continue
  fi
  failed=1
  echo "TEST $class FAILED $((SECONDS - start)) s"
  head -40 <<<"$log" | cut -c1-900
  if ! timeout 20 adb shell true; then
    echo "The emulator itself is gone. Memory of the runner:"
    free -m
    sudo dmesg | grep -iE 'out of memory|killed process|segfault' | tail -5
    break
  fi
  for f in $(adb shell ls "$out" 2>/dev/null | tr -d '\r' | grep "^$class.*logcat"); do
    echo "--- $f: warnings and errors of the app's own processes, and what it said about dependencies and previews"
    pids=$(adb shell cat "$out/$f" | grep -E "Start proc [0-9]+:$app" | sed -E 's/.*Start proc ([0-9]+):.*/\1/' | sort -u | paste -sd'|')
    adb shell cat "$out/$f" | grep -vE 'dalvikvm64|FrameTracker|OpenGLRenderer|BuildId' \
      | grep -E "^\S+ +\S+ +(${pids:-none}) " \
      | grep -E ' [WEF] |[Pp]review|[Rr]esolv|[Mm]aven|HTTP|index' | tail -120 | cut -c1-260
  done
done
exit $failed
