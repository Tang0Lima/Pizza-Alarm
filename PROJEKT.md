# Projektgedächtnis Pizza-Alarm

## Ziel
Blitzer-/Tempo-/Stauwarner (DE/AT) mit Hintergrunddienst, Overlay, Tönen, Routenvorschau, Bluetooth-Autostart (Tesla Model 3).

## Entscheidungen
- Flutter 3.27.4 (CI) für die Oberfläche; **nativer Kotlin-Teil** für Dienst, Overlay, Ton, Bluetooth, Daten (keine Plugins, nur Android-SDK + org.json)
- Kanal `pizza/native` (MethodChannel); Einstellungen als ein JSON in SharedPreferences `pizza/settings`, Standardwerte in `Settings.kt`
- Blitzer: Overpass, `highway=speed_camera` + `type=enforcement` (Richtung from→to/device); Datei `filesDir/cameras.json`
- Tempolimit: Overpass-Ausschnitt 3×3 km in Fahrtrichtung, Map-Matching mit Richtung; DE-Autobahn ohne Limit = frei (-2), 7 = Schritt
- Warnlogik: Blickwinkel ±25° (>400 m), ±40° (<400 m), ±75° (<120 m); Messrichtung ±50°; Stufen 100/50/20 % der Vorwarnstrecke
- Länderschalter: Land per Android-Geocoder alle 2 min; unbekannt = wie DE
- Hotspots: `tools/build_hotspots.py` (GitHub Action alle 3 Tage, Rückblick 5 Seiten je Thema); Treffer in der App nur, wenn aktuelle OSM-Straße (name/ref) übereinstimmt und < 3,5 km
- Repo ist öffentlich. Release-Keystore: keystore/pizza-alarm-release.jks (Alias pizzaalarm), Passwort nur im Actions-Secret KEYSTORE_PASSWORD (alter Keystore war öffentlich → ersetzt, Neuinstallation nötig)
- Android: minSdk 26, targetSdk 35, Edge-to-Edge; Inhalte immer über der Navigationsleiste

## Dateien
- `android/.../DriveService.kt` – Vordergrunddienst, GPS, Warnlogik
- `Sound.kt` (Töne/TTS), `Overlay.kt`, `BtReceiver.kt`, `DataStore.kt`, `RoadInfo.kt`, `Traffic.kt`, `MainActivity.kt` (Kanal)
- `lib/drive_screen.dart`, `map_screen.dart`, `route_screen.dart`, `settings_screen.dart`, `native.dart`, `widgets.dart`
- Blitzer vorab per `tools/build_cameras.py` (Action alle 14 Tage, 1./15.), App lädt `data/cameras_<Land>.json`, Overpass nur als Ausweichweg
