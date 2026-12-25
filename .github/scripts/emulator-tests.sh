#!/usr/bin/env bash
# Install the profile APK and its test APK on the attached device and run the named test classes (or Class#method) one by one, so one
# failure does not hide the next. Prints a "TEST <class> <result>" line each and, for a failure, what was on screen.
set -u
app=de.fuchsbau.ide
out=/sdcard/Android/media/dev.ide.android.e2e/e2e
alive() { timeout 20 adb shell true 2>/dev/null; }

# The tests read files the app keeps to itself (mode 600), through the app's documents provider. On Android 14 the shell
# lacks the permission for that and has to be root; from 15 on it must not be, a root write there takes shared storage down.
as_root() {
  [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 35 ] && return
  timeout 60 adb root; timeout 60 adb wait-for-device
}

# The emulator (not the app) sometimes dies under software rendering. That says nothing about the app, so it is started
# again on the same virtual device and the test repeated.
restart_emulator() {
  echo "The emulator died, not the app. Kernel log and memory:"
  sudo dmesg | grep -iE 'qemu|traps|out of memory|killed process' | tail -5
  free -m | head -2
  nohup "$ANDROID_HOME/emulator/emulator" -avd test -no-window -gpu swangle_indirect -no-snapshot -noaudio \
    -no-boot-anim >/tmp/emulator.log 2>&1 &
  timeout 240 adb wait-for-device
  for _ in $(seq 60); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 4; done
  as_root
}

run_class() {
  timeout 1500 adb shell am instrument -w -e class "dev.ide.android.e2e.$1" \
    dev.ide.android.e2e/androidx.test.runner.AndroidJUnitRunner 2>&1
}

as_root
adb install -r app/ide-android/build/outputs/apk/profile/*.apk >/dev/null || exit 1
adb install -r app/ide-android-e2e/build/outputs/apk/profile/*.apk >/dev/null || exit 1
# The very first start on a device that has just booted can outlast the tests' patience; get it over with.
adb shell monkey -p "$app" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 30; adb shell am force-stop "$app"
failed=0
for class in "$@"; do
  for attempt in 1 2 3; do
    start=$SECONDS
    log=$(run_class "$class")
    alive && break
    restart_emulator
  done
  if grep -q '^OK (' <<<"$log"; then
    echo "TEST $class ok $((SECONDS - start)) s"
    continue
  fi
  failed=1
  echo "TEST $class FAILED $((SECONDS - start)) s (attempt $attempt)"
  head -40 <<<"$log" | cut -c1-900
  for f in $(adb shell ls "$out" 2>/dev/null | tr -d '\r' | grep "^${class%%#*}.*logcat"); do
    echo "--- $f: warnings and errors of the app's own processes, and what it said about dependencies and previews"
    pids=$(adb shell cat "$out/$f" | grep -E "Start proc [0-9]+:$app" | sed -E 's/.*Start proc ([0-9]+):.*/\1/' | sort -u | paste -sd'|')
    adb shell cat "$out/$f" | grep -vE 'dalvikvm64|FrameTracker|OpenGLRenderer|BuildId|GET (jar|pom)|reused (sources|res)|Profile data size' \
      | grep -E "^\S+ +\S+ +(${pids:-none}) " \
      | grep -E ' [WEF] |[Pp]review|[Rr]esolv|[Mm]aven|HTTP|index' | tail -100 | cut -c1-260
  done
done
exit $failed
