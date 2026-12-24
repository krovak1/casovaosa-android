#!/usr/bin/env bash
# Zkouška v emulátoru: spustí aplikaci, projde ukázku a záložky a otevře přihlášení. Nic nesmí spadnout.
set -e
P=cz.marek.casovaosa
dump() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1 || true; adb shell cat /sdcard/u.xml 2>/dev/null; }
has() { for i in $(seq 15); do dump | grep -q "$1" && { echo "✔ vidím: $1"; return 0; }; sleep 2; done; echo "✘ nevidím: $1"; dump | grep -oE 'text="[^"]+"' | head -40; shot; adb logcat -d | grep -E "chromium|AndroidRuntime|$P" | tail -30; exit 1; }
tap() { has "text=\"$1\""; b=$(dump | tr '>' '\n' | grep "text=\"$1\"" | head -1 | grep -oE 'bounds="[^"]+"' | grep -oE '[0-9]+' | xargs); set -- $b; adb shell input tap $((($1 + $3) / 2)) $((($2 + $4) / 2)); sleep 2; }
shot() { adb exec-out screencap -p > shot.png; if command -v convert >/dev/null; then echo "SNIMEK $(convert shot.png -resize 25% -quality 55 jpg:- | base64 -w0)"; fi; }
adb install -r debug.apk
adb logcat -c
adb shell am start -W -n $P/.MainActivity
has "Zatím tu nic není"
tap "Vyzkoušet na ukázce"
has "Domov"
shot
for t in Místa Fotky Statistiky Cloud; do tap "$t"; done
has "Přihlásit v aplikaci"
shot
tap "Přihlásit v aplikaci"
has "login.microsoftonline.com"
sleep 6
shot
adb shell input keyevent KEYCODE_BACK
sleep 2
has "Přihlášení bylo zrušeno"
adb logcat -d > log.txt
if grep -A25 "FATAL EXCEPTION" log.txt; then exit 1; fi
if grep "chromium.*Uncaught" log.txt; then exit 1; fi
adb shell pidof $P
