#!/usr/bin/env bash
# Udělá všechno: nahraje změny na GitHub, spustí sestavení a zkoušky, počká a zveřejní vydání.
#   ./vse.sh            vydá verzi, která je v projektu
#   ./vse.sh --znovu    znovu sestaví a přepíše vydání stejné verze
set -euo pipefail
cd "$(dirname "$0")"
REPO="krovak1/casovaosa-android"
VER=$(grep -m1 versionName app/build.gradle.kts | sed -E 's/.*"(.+)".*/\1/')
TAG="v$VER"
die() { echo; echo "✘ $*"; exit 1; }

command -v gh >/dev/null || die "Chybí GitHub CLI. Fedora: sudo dnf install gh, Ubuntu: sudo apt install gh, Windows: winget install GitHub.cli"
gh auth status >/dev/null 2>&1 || gh auth login -w -p https
[ -d .git/rebase-merge ] || [ -d .git/rebase-apply ] && die "Zůstal tu rozdělaný rebase. Spusťte: git rebase --skip, pak git pull origin main a znovu ./vse.sh"
if gh release view "$TAG" -R "$REPO" >/dev/null 2>&1 && [ "${1:-}" != "--znovu" ]; then
  die "Vydání $TAG už existuje. Zvyšte verzi v projektu, nebo spusťte: ./vse.sh --znovu"
fi

echo "== 1/3 Podpisový klíč"
K="$HOME/casova-osa-klic"
# klíč ze společného balíku leží vedle projektu, nikdy v něm
[ -s ../klic/casova-osa-podpis.jks ] && [ -s ../klic/heslo.txt ] && K="$(cd ../klic && pwd)"
if [ ! -s "$K/casova-osa-podpis.jks" ] || [ ! -s "$K/heslo.txt" ]; then
  Z=$(find "$HOME" -name 'casova-osa-android-podpisovy-klic*.zip' 2>/dev/null | head -1 || true)
  [ -n "$Z" ] || die "Nenašel jsem casova-osa-android-podpisovy-klic.zip. Stáhněte ho kamkoli do domovské složky a spusťte skript znovu."
  mkdir -p "$K"; unzip -qo "$Z" -d "$K"; chmod 700 "$K"
fi
[ -s "$K/casova-osa-podpis.jks" ] && [ -s "$K/heslo.txt" ] || die "V zipu chybí klíč nebo heslo."
base64 "$K/casova-osa-podpis.jks" | tr -d '\r\n' | gh secret set KEYSTORE_BASE64 -R "$REPO"
tr -d '\r\n' < "$K/heslo.txt" | gh secret set KEYSTORE_PASSWORD -R "$REPO"
gh secret set KEY_ALIAS -b casovaosa -R "$REPO"

echo "== 2/3 Nahrávám změny"
bash "./nahraj na git.sh"

echo "== 3/3 Vydání $TAG"
last() { gh run list -R "$REPO" --workflow release.yml --event workflow_dispatch -L 1 --json databaseId --jq '.[0].databaseId // 0'; }
OLD=$(last)
gh workflow run release.yml -R "$REPO" --ref main
ID=$OLD
for _ in $(seq 30); do sleep 3; ID=$(last); [ "$ID" != "$OLD" ] && break; done
[ "$ID" != "$OLD" ] || die "GitHub běh nespustil: https://github.com/$REPO/actions"
echo "Sestavuje se a zkouší, trvá to 5 až 10 minut. Průběh: https://github.com/$REPO/actions/runs/$ID"
hlidej() { gh run watch "$ID" -R "$REPO" --exit-status --interval 15 >/dev/null; }
if ! hlidej; then
  echo "Něco selhalo, neúspěšnou část zkusím ještě jednou…"
  gh run rerun "$ID" -R "$REPO" --failed && sleep 20 && hlidej || die "Sestavení nebo zkouška selhaly i napodruhé: https://github.com/$REPO/actions/runs/$ID"
fi
gh release view "$TAG" -R "$REPO" >/dev/null 2>&1 || die "Běh prošel, ale vydání nevzniklo: https://github.com/$REPO/actions/runs/$ID"
echo; echo "✔ Hotovo, $TAG je venku: https://github.com/$REPO/releases/tag/$TAG"
gh release view "$TAG" -R "$REPO" --json assets --jq '.assets[].name' | sed 's/^/   /'
if command -v xdg-open >/dev/null; then xdg-open "https://github.com/$REPO/releases/tag/$TAG" >/dev/null 2>&1 || true; fi
