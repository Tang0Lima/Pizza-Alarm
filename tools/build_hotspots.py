#!/usr/bin/env python3
"""
Baut die Hotspot-Daten für Pizza-Alarm (läuft als GitHub Action).

1. Pressemeldungen der Polizei (presseportal.de): Meldungen über durchgeführte
   oder angekündigte Geschwindigkeitskontrollen werden ausgewertet. Aus Ort und
   Straße wird eine ungefähre Position bestimmt (Nominatim + Overpass).
   Gespeichert werden nur Fakten (Straße, Ort, Datum, Tempolimit, Link).
   -> data/hotspots.json

2. Unfallatlas (Statistische Ämter, dl-de/by-2-0): Unfälle mit Pkw-Beteiligung
   der letzten 3 Jahre werden in ein Raster (~130 m) einsortiert; Zellen mit
   vielen Unfällen werden zu "Gefahrenstellen".
   -> data/gefahrenstellen.json

Nur Python-Standardbibliothek.
"""
import argparse
import csv
import datetime as dt
import gzip
import html
import io
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request
import zipfile

UA = "Pizza-Alarm-Datenbau/1.0 (github.com/Tang0Lima/Pizza-Alarm)"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA = os.path.join(ROOT, "data")
HOT = os.path.join(DATA, "hotspots.json")
SEEN = os.path.join(DATA, "presse_seen.json")
GEO = os.path.join(DATA, "geocache.json")
DANGER = os.path.join(DATA, "gefahrenstellen.json")
PP = "https://www.presseportal.de"


def log(*a):
    print(*a, flush=True)


def fetch(url, data=None, timeout=60, binary=False):
    req = urllib.request.Request(url, data=data, headers={"User-Agent": UA, "Accept-Encoding": "gzip"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        raw = r.read()
        if r.headers.get("Content-Encoding") == "gzip":
            raw = gzip.decompress(raw)
        if binary:
            return raw
        cs = r.headers.get_content_charset() or "utf-8"
        return raw.decode(cs, errors="replace")


def load(path, default):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def save(path, obj, compact=False):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        if compact:
            json.dump(obj, f, ensure_ascii=False, separators=(",", ":"))
        else:
            json.dump(obj, f, ensure_ascii=False, indent=1)
    os.replace(tmp, path)


# --------------------------------------------------------------------------
# Presseportal
# --------------------------------------------------------------------------

FEEDS = [PP + "/rss/polizei.rss2"]
TOPICS = ["Geschwindigkeitskontrolle", "Geschwindigkeitsmessung", "Geschwindigkeitsüberwachung",
          "Verkehrskontrolle", "Raser"]

KEY = re.compile(
    r"Geschwindigkeits(?:kontroll|mess|überwach|überschreit)|Radar(?:kontroll|mess|wagen|falle)|"
    r"Lasermess|Lasergerät|Tempokontroll|Blitzer|geblitzt|Messstelle|Messgerät|Geschwindigkeitsverstö",
    re.I)
NEG = re.compile(r"Rotlicht.?verstoß|Einbruch|Diebstahl|Brand\b|Betrug", re.I)
ANNOUNCE = re.compile(r"Ankündigung|angekündigt|kündigt .{0,40}an|werden .{0,80}Geschwindigkeitskontrollen durchgeführt|"
                      r"Kontrollörtlichkeiten|Messstellen der Woche|in der kommenden Woche", re.I)
DATE = re.compile(r"\b(\d{1,2})\.(\d{1,2})\.(\d{2,4})\b")
LIMIT = re.compile(r"(?:zulässig\w*|erlaubt\w*|Höchstgeschwindigkeit|Tempo|Begrenzung|Limit)[^.]{0,60}?\b(\d{2,3})\s?km/h", re.I)
REF_WORD = re.compile(r"\b(Bundesautobahn|Autobahn|BAB|Bundesstraße|Landesstraße|Landstraße|Kreisstraße|Staatsstraße)\s+(\d{1,4})\b")
REF = re.compile(r"\b(A|B|L|K|St|S|BAB)\s?(\d{1,4})\b")
STREET = re.compile(
    r"\b((?:[A-ZÄÖÜ][a-zäöüß]+(?:er|sche|scher)\s)?"
    r"(?:[A-ZÄÖÜ][a-zäöüß\-]*(?:straße|str\.|weg|allee|ring|chaussee|damm|ufer|gasse|steig|platz)"
    r"|Straße|Weg|Allee|Ring|Chaussee|Damm|Platz))\b")
STREET_BAD = {"Straße", "Landstraße", "Bundesstraße", "Kreisstraße", "Staatsstraße", "Landesstraße", "Autobahn",
              "Weg", "Ring", "Platz", "Ortsstraße", "Hauptverkehrsstraße", "Durchgangsstraße", "Wohnstraße",
              "Gemeindestraße", "Zufahrtsstraße", "Nebenstraße", "Verbindungsstraße", "Umgehungsstraße"}
TOWN = re.compile(
    r"(?<!Polizei )(?<!Polizeistation )(?<!Polizeiinspektion )(?<!Polizeirevier )(?<!Polizeiposten )"
    r"(?<!Beamten )(?<!Kollegen )"
    r"\b(?:in|bei|nahe|Ortslage|OL|Ortsdurchfahrt|Ortschaft|zwischen|und|Gemeinde|Stadtgebiet|Ortsteil|"
    r"Anschlussstelle|AS|Ausfahrt)\s+"
    r"((?:(?:Bad|Sankt|St\.|Neu|Alt|Groß|Klein|Hohen|Ober|Unter)\s)?"
    r"[A-ZÄÖÜ][a-zäöüß]+(?:[\-][A-ZÄÖÜa-zäöüß]+)*(?:\s(?:am|an der|im|bei|ob der|in der)\s[A-ZÄÖÜ][a-zäöüß\-]+)?)")
TOWN_BAD = {"Höhe", "Fahrtrichtung", "Richtung", "Zeit", "Folge", "Summe", "Bereich", "Montag", "Dienstag", "Mittwoch",
            "Donnerstag", "Freitag", "Samstag", "Sonntag", "Januar", "Februar", "März", "April", "Mai", "Juni", "Juli",
            "August", "September", "Oktober", "November", "Dezember", "Verbindung", "Kontrolle", "Kontrollen",
            "Zusammenarbeit", "Abhängigkeit", "Anwesenheit", "Polizei", "Stadt", "Landkreis", "Kreis", "Ort",
            "Ortslage", "Tempo", "Innerorts", "Außerorts", "Straße", "Fahrzeug", "Fahrzeugen", "Einmündung",
            "Kreuzung", "Kreisverkehr", "Anschlussstelle", "Autobahn", "Raser", "Messung", "Messungen", "Tatort",
            "Gegenrichtung", "Ihrem", "Ihren", "Ihrer", "Rahmen", "Form", "Bad", "Beamte", "Beamten",
            "Polizeibeamte", "Polizeibeamten", "Zeugen", "Verkehrsteilnehmer", "Autofahrer", "Fahrer",
            "Fahrerin", "Pkw", "Lkw", "Motorrad", "Höhe", "Nähe", "Kurve", "Gefahr", "Folgen", "Schule"}


PREFIX = {"Bad", "Sankt", "St.", "Neu", "Alt", "Groß", "Klein", "Hohen", "Ober", "Unter"}


def town_ok(t):
    w = t.split()
    if not w or t in TOWN_BAD or len(t) <= 2:
        return False
    if w[0] in PREFIX and len(w) > 1:
        return w[1] not in TOWN_BAD
    return w[0] not in TOWN_BAD


def norm_ref(kind, num):
    kind = {"Bundesautobahn": "A", "Autobahn": "A", "BAB": "A", "Bundesstraße": "B", "Landesstraße": "L",
            "Landstraße": "L", "Kreisstraße": "K", "Staatsstraße": "St"}.get(kind, kind)
    return "%s %s" % (kind, num)


def dateline(text):
    m = re.search(r"([A-ZÄÖÜ][^()\n]{1,70}?)\s*\(ots\)", text)
    if not m:
        return ""
    d = m.group(1).strip(" -–:")
    d = re.sub(r"^(?:Landkreis|Kreis|LK|Stadt|Polizeidirektion|Polizeipräsidium)\s+", "", d)
    return d.split("/")[0].split(" - ")[0].strip()


def strip_tags(h):
    h = re.sub(r"<(script|style)[^>]*>.*?</\1>", " ", h, flags=re.S | re.I)
    h = re.sub(r"<br\s*/?>", "\n", h, flags=re.I)
    h = re.sub(r"<[^>]+>", " ", h)
    return re.sub(r"[ \t\r\f\v]+", " ", html.unescape(h)).strip()


def parse_article(h):
    title = ""
    m = re.search(r"<h1[^>]*>(.*?)</h1>", h, re.S | re.I)
    if m:
        title = strip_tags(m.group(1))
    paras = re.findall(r"<p[^>]*>(.*?)</p>", h, re.S | re.I)
    body = "\n".join(strip_tags(p) for p in paras)
    pub = ""
    m = re.search(r'"datePublished"\s*:\s*"(\d{4}-\d{2}-\d{2})', h) or \
        re.search(r'article:published_time"\s+content="(\d{4}-\d{2}-\d{2})', h)
    if m:
        pub = m.group(1)
    else:
        m = re.search(r"\b(\d{2})\.(\d{2})\.(\d{4})\s*[–-]\s*\d{2}:\d{2}", h)
        if m:
            pub = "%s-%s-%s" % (m.group(3), m.group(2), m.group(1))
    return title, body, pub


def to_date(d, m, y):
    y = int(y)
    if y < 100:
        y += 2000
    try:
        return dt.date(y, int(m), int(d)).isoformat()
    except ValueError:
        return None


SPEEDCTX = re.compile(r"km/h.{0,200}(?:Höchstgeschwindigkeit|Tempolimit|zu schnell|gemessen)|"
                      r"(?:Höchstgeschwindigkeit|Tempolimit|zu schnell|gemessen).{0,200}km/h", re.I | re.S)
LINETOWN = re.compile(r"(?:^|\n)\s*([A-ZÄÖÜ][a-zäöüß]+(?:[\- ][A-ZÄÖÜ][a-zäöüß]+)?),\s")


def extract(title, body, pub):
    """Liefert eine Liste von Kandidaten {ref|name, towns, limit, type, until}."""
    text = title + "\n" + body
    if not (KEY.search(text) or SPEEDCTX.search(text)):
        return []
    if NEG.search(title) and not KEY.search(title):
        return []
    region = dateline(body) or dateline(text)
    announced = bool(ANNOUNCE.search(text))
    until = ""
    if announced:
        ds = [to_date(*m.groups()) for m in DATE.finditer(text)]
        ds = [d for d in ds if d and (not pub or d >= pub)]
        if ds:
            until = max(ds)
        else:
            base = dt.date.fromisoformat(pub) if pub else dt.date.today()
            until = (base + dt.timedelta(days=7)).isoformat()
    all_towns = [t for t in TOWN.findall(text) if town_ok(t)]
    out = []
    # Satzweise auswerten: Ort + Straße stehen meist im selben Satz
    sentences = re.split(r"(?<=[.!?])\s+(?=[A-ZÄÖÜ0-9])|\n+", text)
    for i, s in enumerate(sentences):
        ctx = s
        relevant = KEY.search(s) or announced or "km/h" in s or SPEEDCTX.search(text)
        if not relevant:
            continue
        refs = [norm_ref(k, n) for k, n in REF_WORD.findall(s)]
        refs += [norm_ref(k, n) for k, n in REF.findall(s)]
        names = [n for n in STREET.findall(s) if n not in STREET_BAD and len(n) > 5]
        if not refs and not names:
            continue
        towns = [t for t in LINETOWN.findall("\n" + ctx) if t not in TOWN_BAD]
        towns += [t for t in TOWN.findall(ctx) if town_ok(t)]
        for t in all_towns:
            if t not in towns:
                towns.append(t)
        if region and region not in towns:
            towns.append(region)
        lim = LIMIT.search(s) or (LIMIT.search(sentences[i + 1]) if i + 1 < len(sentences) else None)
        limit = int(lim.group(1)) if lim and 20 <= int(lim.group(1)) <= 130 else 0
        for r in dict.fromkeys(refs):
            out.append({"ref": r, "name": "", "towns": towns, "limit": limit})
        for n in dict.fromkeys(names):
            out.append({"ref": "", "name": n.replace("str.", "straße"), "towns": towns, "limit": limit})
    for o in out:
        o["type"] = "angekuendigt" if announced else "presse"
        o["until"] = until
    return out[:25]


def article_links(h):
    return list(dict.fromkeys(re.findall(r"/blaulicht/pm/\d+/\d+", h)))


def collect_links(backfill_pages, seen):
    """Sammelt Artikel-Pfade. RSS-Einträge werden vorab am Teaser gefiltert."""
    links = []
    pre = re.compile(KEY.pattern + r"|Verkehrskontrolle|Geschwindigkeit|km/h|Raser", re.I)
    for f in FEEDS:
        try:
            x = fetch(f, timeout=30)
            for item in re.findall(r"<item>(.*?)</item>", x, re.S):
                m = re.search(r"<link>\s*(https?://[^<\s]+)", item)
                if not m:
                    continue
                path = urllib.parse.urlparse(m.group(1)).path
                mp = re.search(r"/blaulicht/pm/\d+/\d+", path)
                if not mp:
                    continue
                path = mp.group(0)
                if path in seen:
                    continue
                if pre.search(html.unescape(item)):
                    links.append(path)
                else:
                    seen.add(path)
        except Exception as e:
            log("Feed", f, "->", e)
        time.sleep(0.5)
    pages = max(1, backfill_pages)
    for t in TOPICS:
        for p in range(pages):
            url = PP + "/blaulicht/st/" + urllib.parse.quote(t) + ("" if p == 0 else "/%d" % (p * 30))
            try:
                found = article_links(fetch(url, timeout=30))
            except Exception as e:
                log("Themenseite", url, "->", e)
                break
            if not found:
                break
            links += found
            time.sleep(1.0)
    return list(dict.fromkeys(l for l in links if l not in seen))


class Geocoder:
    def __init__(self):
        self.cache = load(GEO, {})
        self.last = 0.0

    def _wait(self):
        d = time.time() - self.last
        if d < 1.1:
            time.sleep(1.1 - d)
        self.last = time.time()

    def town(self, name, region=""):
        key = "t:" + name + "|" + region
        if key in self.cache:
            return self.cache[key]
        res = None
        for q in ([name + ", " + region] if region and region != name else []) + [name]:
            self._wait()
            try:
                url = "https://nominatim.openstreetmap.org/search?" + urllib.parse.urlencode(
                    {"q": q, "format": "json", "limit": 1, "countrycodes": "de", "accept-language": "de"})
                j = json.loads(fetch(url, timeout=30))
                if j:
                    res = [float(j[0]["lat"]), float(j[0]["lon"])]
                    break
            except Exception as e:
                log("Nominatim", q, e)
        self.cache[key] = res
        return res

    def road(self, ref, name, town, lat, lon):
        """Straße im Ort suchen (Nominatim). Liefert Position oder None."""
        key = "r:%s|%s|%s" % (ref, name, town)
        if key in self.cache:
            return self.cache[key]
        res = None
        if name:
            params = {"street": name, "city": town, "countrycodes": "de"}
        else:
            params = {"q": "%s, %s" % (ref, town), "countrycodes": "de"}
        params.update({"format": "json", "limit": 5, "accept-language": "de"})
        self._wait()
        try:
            j = json.loads(fetch("https://nominatim.openstreetmap.org/search?" + urllib.parse.urlencode(params), timeout=30))
            best = None
            for e in j:
                if e.get("class") not in ("highway", "place") and ref:
                    continue
                la, lo = float(e["lat"]), float(e["lon"])
                d = (la - lat) ** 2 + ((lo - lon) * 0.65) ** 2
                if d > 0.15 ** 2:
                    continue  # zu weit vom Ort weg
                if best is None or d < best[0]:
                    best = (d, la, lo)
            if best:
                res = [round(best[1], 6), round(best[2], 6)]
        except Exception as e:
            log("Nominatim Straße", params, e)
        self.cache[key] = res
        return res

    def save(self):
        save(GEO, self.cache, compact=True)


def update_presse(backfill_pages, max_articles, budget_min):
    hot = load(HOT, {"items": []})
    items = hot.get("items", [])
    seen = set(load(SEEN, []))
    geo = Geocoder()
    links = collect_links(backfill_pages, seen)
    log(len(links), "neue Meldungen")
    added = 0
    t0 = time.time()
    for n, path in enumerate(links[:max_articles]):
        if time.time() - t0 > budget_min * 60:
            log("Zeitbudget erreicht nach", n, "Meldungen – Rest beim nächsten Lauf")
            break
        try:
            h = fetch(PP + path, timeout=30)
        except Exception as e:
            log("Artikel", path, e)
            continue
        seen.add(path)
        time.sleep(0.5)
        title, body, pub = parse_article(h)
        cands = extract(title, body, pub)
        if not cands:
            continue
        region = dateline(body)
        for c in cands:
            pos = None
            for t in c["towns"][:3]:
                tp = geo.town(t, region if t != region else "")
                if not tp:
                    continue
                c["town"] = t
                pos = geo.road(c["ref"], c["name"], t, tp[0], tp[1])
                c["prec"] = "street" if pos else "town"
                if not pos:
                    pos = tp  # Ortsmitte – App gleicht dann über Straßenname/-nummer ab
                break
            if not pos:
                continue
            merge(items, c, pos, pub, PP + path)
            added += 1
        if n % 25 == 0:
            write_hot(items, seen, geo)
            log(n, "Meldungen ausgewertet,", added, "Treffer")
    # offensichtlich falsche Orte entfernen
    items = [i for i in items if i.get("town", "") not in TOWN_BAD]
    # abgelaufene Ankündigungen entfernen
    today = dt.date.today().isoformat()
    limit_day = (dt.date.today() - dt.timedelta(days=14)).isoformat()
    items = [i for i in items if not (i.get("type") == "angekuendigt" and i.get("until", today) < limit_day)]
    write_hot(items, seen, geo)
    log(added, "Treffer übernommen,", len(items), "Hotspots gesamt")


def write_hot(items, seen, geo):
    items.sort(key=lambda i: (-i.get("count", 1), i.get("town", "")))
    hot = {"generated": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
           "source": "Pressemeldungen der Polizei via presseportal.de (nur Fakten: Ort, Straße, Datum)",
           "items": items}
    save(HOT, hot)
    save(SEEN, sorted(seen)[-40000:], compact=True)
    geo.save()


def merge(items, c, pos, pub, link):
    key_name = (c["ref"] or c["name"]).lower()
    for it in items:
        same_road = (it.get("ref") or it.get("name", "")).lower() == key_name
        if same_road and abs(it["lat"] - pos[0]) < 0.02 and abs(it["lon"] - pos[1]) < 0.03:
            if it.get("type") == "angekuendigt" and c["type"] == "presse":
                it["type"] = "presse"
            if c["type"] == "angekuendigt" and c["until"] > it.get("until", ""):
                it["until"] = c["until"]
            if link not in it.get("links", []):
                it["count"] = it.get("count", 1) + 1
                it["links"] = ([link] + it.get("links", []))[:3]
            if pub and pub > it.get("last", ""):
                it["last"] = pub
            if c.get("prec") == "street" and it.get("prec") == "town":
                it["lat"], it["lon"], it["prec"] = pos[0], pos[1], "street"
            if c["limit"] and not it.get("limit"):
                it["limit"] = c["limit"]
            return
    items.append({
        "lat": pos[0], "lon": pos[1], "ref": c["ref"], "name": c["name"], "town": c.get("town", ""),
        "limit": c["limit"], "count": 1, "first": pub, "last": pub, "type": c["type"],
        "until": c["until"], "links": [link], "prec": c.get("prec", "street"),
    })


# --------------------------------------------------------------------------
# Unfallatlas
# --------------------------------------------------------------------------

def unfall_urls():
    urls = []
    pages = ["https://unfallatlas.statistikportal.de/_opendata%d.html" % y for y in range(2022, dt.date.today().year + 1)]
    pages.append("https://unfallatlas.statistikportal.de/")
    for p in pages:
        try:
            h = fetch(p, timeout=30)
            for m in re.finditer(r'href="([^"]+\.zip)"', h, re.I):
                u = urllib.parse.urljoin(p, m.group(1))
                if "csv" in u.lower():
                    urls.append(u)
        except Exception as e:
            log("Unfallatlas-Seite", p, e)
    base = "https://www.opengeodata.nrw.de/produkte/transport_verkehr/unfallatlas/"
    for y in range(dt.date.today().year - 1, dt.date.today().year - 6, -1):
        urls.append(base + "Unfallorte%d_EPSG25832_CSV.zip" % y)
    # pro Jahr eine URL, neueste zuerst
    by_year = {}
    for u in urls:
        m = re.search(r"(20\d{2})", u.rsplit("/", 1)[-1])
        if m and m.group(1) not in by_year:
            by_year[m.group(1)] = u
    return [by_year[y] for y in sorted(by_year, reverse=True)]


def read_unfall_zip(raw):
    z = zipfile.ZipFile(io.BytesIO(raw))
    for name in z.namelist():
        if not name.lower().endswith((".csv", ".txt")):
            continue
        b = z.read(name)
        for enc in ("utf-8-sig", "latin-1"):
            try:
                txt = b.decode(enc)
                break
            except UnicodeDecodeError:
                continue
        rd = csv.DictReader(io.StringIO(txt), delimiter=";")
        for row in rd:
            yield {k.strip().upper(): (v or "").strip() for k, v in row.items() if k}
        return


def update_unfall(years=3, min_count=6, max_cells=20000):
    cells = {}
    done = 0
    for u in unfall_urls():
        if done >= years:
            break
        try:
            log("Lade", u)
            raw = fetch(u, timeout=300, binary=True)
        except Exception as e:
            log("  ->", e)
            continue
        n = 0
        for r in read_unfall_zip(raw):
            if r.get("ISTPKW", "1") not in ("1", "1.0"):
                continue
            try:
                lon = float(r["XGCSWGS84"].replace(",", "."))
                lat = float(r["YGCSWGS84"].replace(",", "."))
            except (KeyError, ValueError):
                continue
            k = (int(lat / 0.0012), int(lon / 0.0018))
            c = cells.get(k)
            if c is None:
                cells[k] = [lat, lon, 1]
            else:
                c[0] += lat
                c[1] += lon
                c[2] += 1
            n += 1
        log("  ", n, "Unfälle")
        if n:
            done += 1
    if not cells:
        log("Keine Unfalldaten geladen – Datei bleibt unverändert")
        return
    out = [[round(c[0] / c[2], 5), round(c[1] / c[2], 5), c[2]] for c in cells.values() if c[2] >= min_count]
    out.sort(key=lambda x: -x[2])
    out = out[:max_cells]
    save(DANGER, {"generated": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
                  "source": "Unfallatlas – © Statistische Ämter des Bundes und der Länder, dl-de/by-2-0",
                  "years": done, "items": out}, compact=True)
    log(len(out), "Gefahrenstellen")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--backfill", type=int, default=0, help="Seiten je Themenliste (Rückblick)")
    ap.add_argument("--max-articles", type=int, default=400)
    ap.add_argument("--budget", type=int, default=40, help="Minuten für Pressemeldungen")
    ap.add_argument("--unfall", choices=["auto", "yes", "no"], default="auto")
    ap.add_argument("--test", help="Textdatei mit einer Meldung testen")
    a = ap.parse_args()
    if a.test:
        txt = open(a.test, encoding="utf-8").read()
        title, _, body = txt.partition("\n")
        print(json.dumps(extract(title, body, dt.date.today().isoformat()), ensure_ascii=False, indent=1))
        return
    os.makedirs(DATA, exist_ok=True)
    update_presse(a.backfill, a.max_articles, a.budget)
    do_unfall = a.unfall == "yes"
    if a.unfall == "auto":
        old = load(DANGER, {}).get("generated", "")
        do_unfall = not old or old[:10] < (dt.date.today() - dt.timedelta(days=30)).isoformat()
    if do_unfall:
        update_unfall()


if __name__ == "__main__":
    sys.exit(main())
