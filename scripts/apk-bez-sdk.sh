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
sed "s/<manifest /<manifest package=\"$PKG\" /" app/src/main/AndroidManifest.xml > "$B/AndroidManifest.xml"
aapt package -f -m -J "$B/gen" -M "$B/AndroidManifest.xml" -S app/src/main/res -A app/src/main/assets -I $JAR -F "$B/a.apk" \
  --min-sdk-version "$MIN" --target-sdk-version "$TGT" --version-code "$CODE" --version-name "$VER"
# třída novější než API 23, potřebná jen při překladu
javac --release 8 -nowarn -d "$B/stub" test/stub/android/webkit/*.java 2>/dev/null
mkdir -p "$B/src"; cp app/src/main/java/cz/marek/casovaosa/*.java "$B/src/"
sed -i -E 's#@Override (public boolean (onRenderProcessGone|shouldOverrideUrlLoading))#\1#' "$B/src/MainActivity.java"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$JAR:$B/stub" -d "$B/cls" $(find "$B/gen" -name '*.java') "$B"/src/*.java
dalvik-exchange --dex --min-sdk-version="$MIN" --output="$B/dex/classes.dex" "$B/cls"
(cd "$B/dex" && aapt add "$B/a.apk" classes.dex >/dev/null)
zipalign -f 4 "$B/a.apk" "$B/b.apk"
(umask 077; printf "%s\n" "$KEYSTORE_PASSWORD" > "$B/pw")
OUT="dist/CasovaOsa-$VER.apk"
apksigner sign --ks "$KEYSTORE_FILE" --ks-pass "file:$B/pw" --ks-key-alias "$KEY_ALIAS" --min-sdk-version "$MIN" --out "$OUT" "$B/b.apk"
rm -f "$OUT.idsig"
echo "✓ $OUT"
