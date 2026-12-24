#!/usr/bin/env bash
# Okno aplikace je společné s programem pro počítač. Tohle převezme jeho poslední podobu.
#   scripts/web-z-pocitace.sh [složka programu pro počítač, výchozí ../casovaosa]
set -e
cd "$(dirname "$0")/.."
PC="${1:-../casovaosa}"
[ -f "$PC/casova_osa_app/web/app.js" ] || { echo "Nenašel jsem program pro počítač v $PC"; exit 1; }
rm -rf app/src/main/assets/web && cp -r "$PC/casova_osa_app/web" app/src/main/assets/web
echo "✓ Hotovo"
