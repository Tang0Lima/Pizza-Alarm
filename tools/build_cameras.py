#!/usr/bin/env python3
"""
Lädt alle Blitzer (OpenStreetMap, ODbL) je Land über Overpass und schreibt
data/cameras_<LAND>.json im Format der App:
  {"generated": ..., "country": "DE", "items": [[id, lat, lon, type, limit, dir, country], ...]}
type: 0 Blitzer, 1 Rotlicht, 2 Abschnittskontrolle; dir: überwachte Fahrtrichtung in Grad, -1 unbekannt.
"""
import datetime as dt
import json
import math
import os
import re
import sys
import time
import urllib.parse
import urllib.request

UA = "Pizza-Alarm-Datenbau/1.0 (github.com/Tang0Lima/Pizza-Alarm)"
DATA = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "data")
SERVERS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
]
COUNTRIES = ["DE", "AT", "CH", "IT", "CZ", "PL", "NL", "BE", "LU", "DK", "FR"]


def log(*a):
    print(*a, flush=True)


def overpass(q):
    for attempt in range(3):
        for s in SERVERS:
            t = time.time()
            try:
                req = urllib.request.Request(s, data=urllib.parse.urlencode({"data": q}).encode(),
                                             headers={"User-Agent": UA})
                with urllib.request.urlopen(req, timeout=900) as r:
                    raw = r.read()
                log("  %s: %.1f MB in %d s" % (s.split("/")[2], len(raw) / 1e6, time.time() - t))
                return json.loads(raw)
            except Exception as e:
                log("  %s: %s nach %d s" % (s.split("/")[2], e, time.time() - t))
        time.sleep(60 * (attempt + 1))
    raise RuntimeError("Overpass nicht erreichbar")


def bearing(a, b):
    p1, p2 = math.radians(a["lat"]), math.radians(b["lat"])
    dl = math.radians(b["lon"] - a["lon"])
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return round((math.degrees(math.atan2(y, x)) + 360) % 360, 1)


def limit(v):
    if not v:
        return 0
    m = re.match(r"\s*(\d{1,3})", v)
    if m:
        n = int(m.group(1))
        return int(n * 1.609) if "mph" in v else n
    v = v.lower()
    if v.endswith(":urban"):
        return 50
    if v.endswith(":rural"):
        return 100
    return 0


def parse(j, cc):
    nodes, rels = {}, []
    for e in j.get("elements", []):
        if e["type"] == "node":
            old = nodes.get(e["id"])
            if old is None or ("tags" not in old and "tags" in e):
                nodes[e["id"]] = e
        elif e["type"] == "relation":
            rels.append(e)
    out, used = [], set()
    for r in rels:
        t = r.get("tags", {})
        typ = {"maxspeed": 0, "traffic_signals": 1, "average_speed": 2}.get(t.get("enforcement"))
        if typ is None:
            continue
        dev = frm = to = None
        for m in r.get("members", []):
            if m["type"] != "node" or m["ref"] not in nodes:
                continue
            n = nodes[m["ref"]]
            if m["role"] == "device" and dev is None:
                dev = n
            elif m["role"] == "from" and frm is None:
                frm = n
            elif m["role"] == "to" and to is None:
                to = n
        pos = (frm or dev) if typ == 2 else (dev or frm)
        if pos is None:
            continue
        d = -1
        b = to or dev
        if frm and b and frm["id"] != b["id"]:
            d = bearing(frm, b)
        elif dev and to and dev["id"] != to["id"]:
            d = bearing(dev, to)
        lim = limit(t.get("maxspeed")) or (limit(dev.get("tags", {}).get("maxspeed")) if dev else 0)
        if dev:
            used.add(dev["id"])
        out.append(["r%d" % r["id"], round(pos["lat"], 6), round(pos["lon"], 6), typ, lim, d, cc])
    for i, n in nodes.items():
        t = n.get("tags", {})
        if t.get("highway") != "speed_camera" or i in used:
            continue
        out.append(["n%d" % i, round(n["lat"], 6), round(n["lon"], 6), 0, limit(t.get("maxspeed")), -1, cc])
    return out


def main():
    os.makedirs(DATA, exist_ok=True)
    only = sys.argv[1:] or COUNTRIES
    failed = 0
    for cc in only:
        log("Land", cc)
        q = """[out:json][timeout:600];
area["ISO3166-1"="%s"][admin_level=2]->.a;
node["highway"="speed_camera"](area.a);
out body;
rel["type"="enforcement"](area.a);
out body;
node(r);
out skel;""" % cc
        try:
            items = parse(overpass(q), cc)
        except Exception as e:
            log("  FEHLER", e)
            failed += 1
            continue
        if len(items) < 10:
            log("  nur", len(items), "Einträge – Datei bleibt unverändert")
            continue
        with open(os.path.join(DATA, "cameras_%s.json" % cc), "w", encoding="utf-8") as f:
            json.dump({"generated": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
                       "country": cc, "source": "© OpenStreetMap-Mitwirkende, ODbL",
                       "items": items}, f, separators=(",", ":"))
        log("  %d Blitzer gespeichert" % len(items))
        time.sleep(20)
    return 1 if failed == len(only) else 0


if __name__ == "__main__":
    sys.exit(main())
