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
set -x
adb root; sleep 3; adb wait-for-device          # podvrhnout polohu smí jen systém
adb shell appops set android android:mock_location allow || true
adb shell cmd appops get android | head -5 || true
adb shell su 1000 id || adb shell 'su system id' || true
adb shell cmd location set-location-enabled true || true
adb shell cmd location help | head -40 || true
for s in network gps; do adb shell su 1000 cmd location providers add-test-provider $s || true; adb shell su 1000 cmd location providers set-test-provider-enabled $s true || true; done
adb shell dumpsys location | grep -iE 'provider|mock' | head -20 || true
set +x
jsem() { for s in network gps; do adb shell su 1000 cmd location providers set-test-provider-location $s --location "$1,$2" --accuracy 10 || true; done; }
adb shell am start -W -n $P/.MainActivity
tap "Nastavení"
tap "Zapnuto"
tap "Pokračovat"
has "Běží na pozadí"
shot
jsem 49.2000 16.6000
adb shell input keyevent KEYCODE_HOME          # dál jen na pozadí
for i in $(seq 0 40); do jsem 49.$((2000 + i * 9)) 16.6000; sleep 8; done
adb shell dumpsys activity services $P | tee sluzba.txt | grep -E "isForeground|types=" || true
grep -q "isForeground=true" sluzba.txt || { echo "✘ služba neběží v popředí"; exit 1; }
adb shell dumpsys jobscheduler | grep -c "$P/.Watch"
adb shell am start -W -n $P/.MainActivity
sleep 4
tap "Zpět"
tap "Den"
has "Autem\|Na kole\|Pěšky"
shot
adb logcat -d > log.txt
if spadla; then exit 1; fi
if grep "chromium.*Uncaught" log.txt; then exit 1; fi
adb shell pidof $P
