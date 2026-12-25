#!/usr/bin/env bash
set -u
adb root; adb wait-for-device; adb shell getprop ro.build.version.release
apk=$(ls app/ide-android/build/outputs/apk/profile/*.apk | head -1)
mkdir -p /tmp/r8 && cd /tmp/r8 && unzip -o -q "$OLDPWD/$apk" assets/r8.dex.zip assets/android.jar && cd "$OLDPWD"
ls -l /tmp/r8/assets; unzip -l /tmp/r8/assets/r8.dex.zip | grep dex
mkdir -p /tmp/in/a && printf 'package a; public class M { public static void main(String[] x){ System.out.println("hi"); } }' > /tmp/in/a/M.java
(cd /tmp/in && javac --release 11 a/M.java && jar cf in.jar a/M.class); printf -- '-keep class a.M { *; }\n' > /tmp/in/p.pro
adb push /tmp/r8/assets/r8.dex.zip /tmp/r8/assets/android.jar /tmp/in/in.jar /tmp/in/p.pro /data/local/tmp/ >/dev/null
for heap in 768 1536; do
  echo "=== R8 in its own VM, ${heap} MB"
  adb shell "cd /data/local/tmp && dalvikvm64 -Xmx${heap}m -cp r8.dex.zip com.android.tools.r8.R8 --release --min-api 26 --lib android.jar --pg-conf p.pro --output out.zip in.jar; echo exit \$?; ls -l out.zip" 2>&1 | head -40
done
bash .github/scripts/emulator-tests.sh ReleaseBuildForkedTest | head -12 | cut -c1-600
f=$(adb shell ls /sdcard/Android/media/dev.ide.android.e2e/e2e | tr -d '\r' | grep "Forked.*logcat")
adb shell cat "/sdcard/Android/media/dev.ide.android.e2e/e2e/$f" | grep -iE "r8|fork|dalvikvm|readString|AndroidRuntime|avc" | grep -vE "BuildId|FrameTracker" | cut -c1-320 | tail -70
