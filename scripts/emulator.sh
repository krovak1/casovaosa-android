#!/usr/bin/env bash
# Zkouška v emulátoru: spustí aplikaci, projde ukázku a záložky a otevře přihlášení. Nic nesmí spadnout.
set -e
P=cz.marek.casovaosa
dump() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1 || true; adb shell cat /sdcard/u.xml 2>/dev/null; }
has() { for i in $(seq 15); do dump | grep -q "$1" && { echo "✔ vidím: $1"; return 0; }; sleep 2; done; echo "✘ nevidím: $1"; dump | grep -oE 'text="[^"]+"' | head -40; shot; adb logcat -d | grep -E "chromium|AndroidRuntime|$P" | grep -vE "AndroidRuntime: (>>>|Using|Leaving|Calling|Shutting)|nativeloader" | tail -30; exit 1; }
tap() {
  has "text=\"$1\""
  H=$(adb shell wm size | grep -oE '[0-9]+$' | tail -1)
  for i in 1 2 3 4; do
    set -- "$1" $(dump | tr '>' '\n' | grep "text=\"$1\"" | head -1 | grep -oE 'bounds="[^"]+"' | grep -oE '[0-9]+')
    # tlačítko pod okrajem má nulovou výšku nebo leží za hranou displeje
    if [ $(($5 - $3)) -gt 12 ] && [ "$5" -lt $((H * 97 / 100)) ]; then adb shell input tap $((($2 + $4) / 2)) $((($3 + $5) / 2)); sleep 2; return 0; fi
    adb shell input swipe 160 $((H * 7 / 10)) 160 $((H * 4 / 10)) 400; sleep 2
  done
  echo "✘ nejde klepnout: $1 ($*)"; shot; exit 1
}
shot() { adb exec-out screencap -p > shot.png; if command -v convert >/dev/null; then echo "SNIMEK $(convert shot.png -resize 480x800 -quality 60 jpg:- | base64 -w0)"; fi; }
adb install -r debug.apk
adb logcat -c
adb shell am start -W -n $P/.MainActivity
has "Zatím tu nic není"
# starší WebView nedává nástroji uiautomator obsah stránky po změně, tam stačí, že se aplikace spustí a nespadne
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -lt 33 ]; then
  shot; adb logcat -d > log.txt
  if grep -A25 "FATAL EXCEPTION" log.txt || grep "chromium.*Uncaught" log.txt; then exit 1; fi
  adb shell pidof $P; exit 0
fi
for i in 1 2 3; do
  tap "Vyzkoušet na ukázce"; sleep 4
  dump | grep -q "Vyzkoušet na ukázce" || break
  echo "ukázka se nespustila, pokus $i"; dump | grep -oE 'text="[^"]+"' | tail -4; adb logcat -d | grep -E "chromium|System.err|cz.marek" | tail -8
done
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
