#!/usr/bin/env bash
# Zkouška v emulátoru: nainstaluje se, spustí a nesmí spadnout. Snímek obrazovky je v shot.png.
set -e
P=cz.marek.casovaosa
adb install -r debug.apk
adb logcat -c
adb shell am start -W -n $P/.MainActivity
sleep 20
adb exec-out screencap -p > shot.png
adb shell input keyevent KEYCODE_BACK
sleep 2
adb shell am start -W -n $P/.MainActivity
sleep 3
adb logcat -d > log.txt
if grep -A25 "FATAL EXCEPTION" log.txt; then exit 1; fi
adb shell pidof $P
if grep "chromium.*Uncaught" log.txt; then exit 1; fi
