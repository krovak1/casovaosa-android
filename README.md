# Časová osa pro Android

Kde jsem byl den po dni, na mapě OpenStreetMap a s vlastními fotkami. Telefon i [program pro počítač](https://github.com/krovak1/casovaosa) sdílejí jednu databázi `casovaosa.db` ve vašem cloudu.

- **Domů, Den, Rok, Místa, Fotky, Statistiky** stejně jako na počítači
- **Databáze** z OneDrivu, pCloudu nebo vlastního serveru (WebDAV), složku si vyberete sami, změny se slučují oběma směry
- **Fotky** z OneDrivu, pCloudu a z telefonu
- **Timeline.json** jde načíst rovnou v telefonu nebo poslat přes Sdílet
- Žádné služby Google, Android 8.0 a novější

## Sestavení
- `scripts/build-apk.sh release` nebo `scripts\build-apk.bat release` (Android SDK si skript stáhne)
- `scripts/apk-bez-sdk.sh` jen z balíčků Ubuntu, bez SDK
- **`./vse.sh`** (Windows `vse.bat`) nahraje změny, nastaví klíč, spustí zkoušky a zveřejní vydání

Aby šly nové verze instalovat přes staré, musí mít stejný podpis. Do Settings › Secrets › Actions vložte `KEYSTORE_BASE64` (`base64 -w0 casova-osa-podpis.jks`), `KEYSTORE_PASSWORD` a `KEY_ALIAS` (`casovaosa`). Klíč ani heslo do repozitáře nepatří.

## Uspořádání
Okno (`assets/web`) je společné s počítačem, převezme ho `scripts/web-z-pocitace.sh`. Jádro v Javě nemá žádné knihovny a s programem pro počítač ho porovnává `test/test_jadro.py`.

Licence GPL-3.0-or-later. Mapa používá Leaflet (BSD-2-Clause), data © přispěvatelé OpenStreetMap.
