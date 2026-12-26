#!/usr/bin/env bash
# Zkouška v emulátoru: spustí aplikaci, projde ukázku a záložky a otevře přihlášení. Nic nesmí spadnout.
set -e
P=cz.marek.casovaosa
dump() { adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1 || true; adb shell cat /sdcard/u.xml 2>/dev/null; }
has() { local i; for i in $(seq 15); do dump | grep -q "$1" && { echo "✔ vidím: $1"; return 0; }; sleep 2; done; echo "✘ nevidím: $1"; dump | grep -oE 'text="[^"]+"' | head -40; shot; adb logcat -d | grep -E "chromium|AndroidRuntime|$P" | grep -vE "AndroidRuntime: (>>>|Using|Leaving|Calling|Shutting)|nativeloader" | tail -30; exit 1; }
tap() {
  local i H
  has "\(text\|content-desc\)=\"$1\""
  H=$(adb shell wm size | grep -oE '[0-9]+$' | tail -1)
  for i in 1 2 3 4; do
    set -- "$1" $(dump | tr '>' '\n' | grep "\(text\|content-desc\)=\"$1\"" | head -1 | grep -oE 'bounds="[^"]+"' | grep -oE '[0-9]+')
    # tlačítko pod okrajem má nulovou výšku nebo leží za hranou displeje
    if [ $(($5 - $3)) -gt 12 ] && [ "$5" -lt $((H * 97 / 100)) ]; then adb shell input tap $((($2 + $4) / 2)) $((($3 + $5) / 2)); sleep 2; return 0; fi
    adb shell input swipe 160 $((H * 7 / 10)) 160 $((H * 4 / 10)) 400; sleep 2
  done
  echo "✘ nejde klepnout: $1 ($*)"; shot; exit 1
}
# počítají se jen pády téhle aplikace, ne nástrojů emulátoru
spadla() { grep -q "Process: $P" log.txt && grep -B2 -A25 "Process: $P" log.txt; }
shot() { adb exec-out screencap -p > shot.png; if command -v convert >/dev/null; then echo "SNIMEK $(convert shot.png -resize 480x800 -quality 60 jpg:- | base64 -w0)"; fi; }
adb install -r "${APK:-debug.apk}"
adb logcat -c
adb shell am start -W -n $P/.MainActivity
has "Zatím tu nic není"
# starší WebView nedává nástroji uiautomator obsah stránky po změně, tam stačí, že se aplikace spustí a nespadne
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -lt 33 ]; then
  shot; adb logcat -d > log.txt
  if spadla || grep "chromium.*Uncaught" log.txt; then exit 1; fi
  adb shell pidof $P; exit 0
fi
# pomalý emulátor může klepnutí spolknout, proto se zkouší znovu, ale jen dokud je tlačítko pořád vidět
for pokus in 1 2 3; do
  tap "Vyzkoušet na ukázce"
  for _ in $(seq 12); do D=$(dump); echo "$D" | grep -q "Zamíchat" && break 2; sleep 2; done
  echo "ukázka se po klepnutí neotevřela, pokus $pokus"
  echo "$D" | grep -q "Vyzkoušet na ukázce" || break
done
has "Tento den v historii\|Tenhle týden v historii"
shot
tap "Rok"
has "Všechny roky"
shot
tap "Den"
has "Domov"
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
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK; sleep 2

# sledování na pozadí se skutečnou službou, poloha je podvržená
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION ACTIVITY_RECOGNITION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p; done
adb shell cmd deviceidle whitelist +$P
adb root; sleep 3; adb wait-for-device
adb shell cmd location set-location-enabled true
sit() { adb shell am startservice -n $P/.Follow --ef la $1 --ef lo $2 >/dev/null; }
adb shell am start -W -n $P/.MainActivity
tap "Nastavení"
tap "Zapnuto"
tap "Pokračovat"
has "Běží na pozadí"
shot
adb emu geo fix 16.6000 49.2000
sit 49.2000 16.6000
adb shell input keyevent KEYCODE_HOME          # dál jen na pozadí
sleep 5
if [ "${APK:-debug.apk}" = debug.apk ]; then
  sit 49.2030 16.6000                          # poloha podle sítě je jinde, má se zapnout GPS
  sleep 3
  adb shell dumpsys location | grep -A12 "gps provider" | grep -q "$P" && echo "✔ GPS se zapnula" || { echo "✘ GPS se nezapnula"; adb shell dumpsys location | head -60; exit 1; }
  for i in $(seq 0 45); do adb emu geo fix 16.6000 49.$((2030 + i * 6)) >/dev/null; sleep 4; done
fi
adb shell dumpsys activity services $P | tee sluzba.txt | grep -E "isForeground|types=" || true
grep -q "isForeground=true" sluzba.txt || { echo "✘ služba neběží v popředí"; exit 1; }
adb shell dumpsys jobscheduler | grep -c "$P/.Watch"
adb shell am start -W -n $P/.MainActivity
sleep 4
[ "${APK:-debug.apk}" = debug.apk ] || { adb logcat -d > log.txt; if spadla; then exit 1; fi; exit 0; }
tap "Zpět"
tap "Den"
has "Autem\|Na kole\|Pěšky"
tap "Domů"
has "Nyní se nacházíte"
shot
adb logcat -d > log.txt
if spadla; then exit 1; fi
if grep "chromium.*Uncaught" log.txt; then exit 1; fi
adb shell pidof $P
