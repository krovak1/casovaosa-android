#!/usr/bin/env bash
# Sestaví APK jen z balíčků Ubuntu/Debianu, bez Android SDK a Gradle (aplikace nemá žádné knihovny).
#   sudo apt install aapt apksigner zipalign dalvik-exchange libandroid-23-java openjdk-17-jdk-headless
#   KEYSTORE_FILE=klic.jks KEYSTORE_PASSWORD=… KEY_ALIAS=… scripts/apk-bez-sdk.sh
set -e
cd "$(dirname "$0")/.."
G=app/build.gradle.kts
VER=$(grep -m1 versionName $G | sed -E 's/.*"(.+)".*/\1/'); CODE=$(grep -m1 versionCode $G | tr -dc 0-9)
MIN=$(grep -m1 minSdk $G | tr -dc 0-9); TGT=$(grep -m1 targetSdk $G | tr -dc 0-9); PKG=cz.marek.casovaosa
B=$(mktemp -d); trap 'rm -rf "$B"' EXIT
JAR=/usr/lib/android-sdk/platforms/android-23/android.jar
mkdir -p "$B"/{gen,cls,stub,dex} dist
# foregroundServiceType (API 29) staré API nezná: přeloží se jako jiný číselný atribut a v hotovém manifestu se vymění jeho číslo
sed -e "s/<manifest /<manifest package=\"$PKG\" /" -e 's/android:foregroundServiceType="location"/android:searchKeyphraseId="8"/' app/src/main/AndroidManifest.xml > "$B/AndroidManifest.xml"
aapt package -f -m -J "$B/gen" -M "$B/AndroidManifest.xml" -S app/src/main/res -A app/src/main/assets -I $JAR -F "$B/a.apk" \
  --min-sdk-version "$MIN" --target-sdk-version "$TGT" --version-code "$CODE" --version-name "$VER"
(cd "$B" && mkdir m && unzip -q a.apk AndroidManifest.xml -d m && python3 - <<'PY'
b = open("m/AndroidManifest.xml", "rb").read()
old, new = (0x0101045E).to_bytes(4, "little"), (0x01010599).to_bytes(4, "little")
at = b.index(b"\x80\x01\x08\x00")            # tabulka čísel atributů
n = int.from_bytes(b[at + 4:at + 8], "little")
ids = b[at + 8:at + n]
assert sum(ids[i:i + 4] == old for i in range(0, len(ids), 4)) == 1, [hex(int.from_bytes(ids[i:i + 4], "little")) for i in range(0, len(ids), 4)]
i = next(i for i in range(0, len(ids), 4) if ids[i:i + 4] == old)
open("m/AndroidManifest.xml", "wb").write(b[:at + 8 + i] + new + b[at + 12 + i:])
PY
aapt remove a.apk AndroidManifest.xml && cd m && aapt add ../a.apk AndroidManifest.xml >/dev/null)
# třída novější než API 23, potřebná jen při překladu
javac --release 8 -nowarn -d "$B/stub" test/stub/android/webkit/*.java 2>/dev/null
mkdir -p "$B/src"; cp app/src/main/java/cz/marek/casovaosa/*.java "$B/src/"
sed -i -E 's#@Override (public boolean (onRenderProcessGone|shouldOverrideUrlLoading))#\1#' "$B/src/MainActivity.java"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$JAR:$B/stub" -d "$B/cls" $(find "$B/gen" -name '*.java') "$B"/src/*.java
dalvik-exchange --dex --min-sdk-version="$MIN" --output="$B/dex/classes.dex" "$B/cls"
(cd "$B/dex" && aapt add "$B/a.apk" classes.dex >/dev/null)
# aapt nechává v hlavičkách výplň, se kterou zipalign z Ubuntu občas zarovná špatně; přebalit bez ní
python3 - "$B/a.apk" "$B/c.apk" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as a, zipfile.ZipFile(sys.argv[2], "w") as c:
    for i in a.infolist():
        n = zipfile.ZipInfo(i.filename, (1980, 1, 1, 0, 0, 0))
        n.compress_type = i.compress_type
        c.writestr(n, a.read(i))
PY
zipalign -f 4 "$B/c.apk" "$B/b.apk"
zipalign -c 4 "$B/b.apk"
(umask 077; printf "%s\n" "$KEYSTORE_PASSWORD" > "$B/pw")
OUT="dist/CasovaOsa-$VER.apk"
apksigner sign --ks "$KEYSTORE_FILE" --ks-pass "file:$B/pw" --ks-key-alias "$KEY_ALIAS" --min-sdk-version "$MIN" --out "$OUT" "$B/b.apk"
rm -f "$OUT.idsig"
echo "✓ $OUT"
