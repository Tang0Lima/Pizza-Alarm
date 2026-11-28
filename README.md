# Pizza-Alarm

Android-App (Flutter + nativer Kotlin-Dienst): Blitzer-, Tempo- und Stauwarner fürs Autofahren in Deutschland und Österreich.

## Funktionen
- **Fahrmodus** im Hintergrund mit verschiebbarem **Overlay** (Tempo, erlaubte Geschwindigkeit, Warnung mit Entfernung)
  - Overlay antippen = App öffnen, lange drücken = Messstelle melden, ziehen = verschieben
- **Warnung per Ton**: 8 synthetische Warntöne, Lautstärke, Ausgabe über Bluetooth/Auto oder Handy-Lautsprecher, optional Sprachansage und Vibration
  - Vorwarnung nach Zeit (z. B. 25 s) oder Strecke, 1–3 Warnungen pro Blitzer, eskalierend beim Näherkommen, optional Wiederholung
  - nur in Fahrtrichtung (Blickwinkel + Messrichtung aus OSM), optional nur wenn zu schnell
- **Länderschalter**: Blitzerwarnung je Land an/aus (Standard: in Deutschland aus, § 23 Abs. 1c StVO; in Österreich an)
- **Tempo**: aktuelle Geschwindigkeit (GPS) und erlaubte Geschwindigkeit (OpenStreetMap `maxspeed`), Warnung bei Überschreitung
- **Stau/Sperrungen**: Autobahn GmbH (DE-Autobahnen, kostenlos), optional TomTom-Schlüssel für alle Straßen und Österreich
- **Route A → B** mit Zwischenzielen: Blitzer, Messstellen, Meldungen und Autobahn-Staus entlang der Strecke mit km-Angabe
- **Karte** mit allen Ebenen; lange drücken = eigene Messstelle eintragen
- **Autostart per Bluetooth** (z. B. Tesla), optional automatisches Beenden beim Trennen

## Datenquellen
| Daten | Quelle | Aktualisierung |
|---|---|---|
| Feste Blitzer, Rotlicht, Abschnittskontrollen | OpenStreetMap (Overpass), ODbL | GitHub Action alle 14 Tage → `data/cameras_<Land>.json`, App lädt automatisch alle 14 Tage |
| Tempolimits, Straßennamen | OpenStreetMap (Overpass), live während der Fahrt | laufend |
| Bekannte/angekündigte Messstellen | Polizei-Pressemeldungen (presseportal.de), ausgewertet von `tools/build_hotspots.py` | GitHub Action alle 3 Tage → `data/hotspots.json` |
| Gefahrenstellen | Unfallatlas (© Statistische Ämter des Bundes und der Länder, dl-de/by-2-0) | GitHub Action monatlich → `data/gefahrenstellen.json` |
| Stau Autobahn | verkehr.autobahn.de | alle 3 min |
| Routing / Suche | OSRM Demo-Server / Photon (komoot) | – |

Erstaufbau der Hotspots: Actions → „Hotspot-Daten“ → Run workflow mit `backfill = 30`.

## Rechtliches
In Deutschland ist die Nutzung von Blitzerwarnern während der Fahrt verboten (§ 23 Abs. 1c StVO, 75 € + 1 Punkt, auch über das Handy von Mitfahrern). Die App sagt Blitzer deshalb standardmäßig nur in Ländern an, in denen das erlaubt ist. Alle Angaben ohne Gewähr.

## Build
Signatur: Passwort des Keystores liegt im Actions-Secret `KEYSTORE_PASSWORD`.

GitHub Actions baut bei jedem Push auf `main` eine signierte APK und veröffentlicht sie als Release (`v1.0.<Lauf>`). Updates per Obtainium.
