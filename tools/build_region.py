#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Збирач офлайн-пакетів регіонів OfflineAutoNav.

Пакет <id>.zip містить:
  region.db      — SQLite: граф доріг (включно з ґрунтовими track/path), камери (радари / CCTV),
                   населені пункти, вулиці, адреси, АЗС (FTS5), вишки (OpenCellID), R-Tree індекси
  tiles.mbtiles  — векторні тайли OpenMapTiles (Planetiler)
  fonts/         — гліфи шрифтів для підписів карти
  meta.json      — опис пакета

Приклади:
  python tools/build_region.py --regions ua-kyiv,ua-kherson,ua-mykolaiv
  python tools/build_region.py --regions custom --pbf https://download.geofabrik.de/europe/poland-latest.osm.pbf \
         --bbox 14.1,49.0,24.2,54.9 --id pl-all --name "Польща"
  python tools/build_region.py --merge-catalog prev/catalog.json --repo OWNER/OfflineAutoNav

Залежності: python -m pip install osmium requests ; osmium-tool ; Java 25 (Planetiler завантажується автоматично).
"""
import argparse
import datetime
import gzip
import hashlib
import io
import json
import math
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import zipfile

import requests

HERE = os.path.dirname(os.path.abspath(__file__))
PLANETILER_URL = "https://github.com/onthegomap/planetiler/releases/latest/download/planetiler.jar"
FONT_STACKS = ["Noto Sans Regular", "Noto Sans Bold"]
FONT_RANGES = ["0-255", "256-511", "1024-1279", "8192-8447", "9472-9727"]
FONT_SOURCES = [
    # fonts.openmaptiles.org віддає порожні заглушки (~2.7 КБ) — не використовувати
    "https://demotiles.maplibre.org/font/{font}/{range}.pbf",
    "https://raw.githubusercontent.com/openmaptiles/fonts/gh-pages/{font}/{range}.pbf",
]

ROAD_CLASSES = {
    "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link",
    "secondary", "secondary_link", "tertiary", "tertiary_link", "unclassified", "residential",
    "living_street", "service", "track", "path", "road",
}
UNPAVED = {"unpaved", "gravel", "dirt", "ground", "sand", "grass", "earth", "mud", "fine_gravel",
           "compacted", "pebblestone", "wood", "dirt/sand"}

# Офіційна транслітерація (постанова КМУ № 55 від 27.01.2010)
TRANSLIT = {
    "а": "a", "б": "b", "в": "v", "г": "h", "ґ": "g", "д": "d", "е": "e", "є": "ie", "ж": "zh", "з": "z",
    "и": "y", "і": "i", "ї": "i", "й": "i", "к": "k", "л": "l", "м": "m", "н": "n", "о": "o", "п": "p",
    "р": "r", "с": "s", "т": "t", "у": "u", "ф": "f", "х": "kh", "ц": "ts", "ч": "ch", "ш": "sh",
    "щ": "shch", "ь": "", "ю": "iu", "я": "ia", "'": "", "’": "", "ʼ": "",
}
TRANSLIT_START = {"є": "ye", "ї": "yi", "й": "y", "ю": "yu", "я": "ya"}


def translit(name):
    if not name:
        return None
    out = []
    word_start = True
    low = name.lower()
    for i, ch in enumerate(low):
        # «зг» передається як «zgh», щоб не плутати з «ж» (zh)
        if ch == "г" and i > 0 and low[i - 1] == "з":
            out.append("gh")
            word_start = False
            continue
        if word_start and ch in TRANSLIT_START:
            out.append(TRANSLIT_START[ch])
        elif ch in TRANSLIT:
            out.append(TRANSLIT[ch])
        else:
            out.append(ch)
        word_start = not ch.isalpha()
    return "".join(out).title()


def log(msg):
    print(f"[{datetime.datetime.now():%H:%M:%S}] {msg}", flush=True)


def download(url, dest, display=None):
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        log(f"кеш: {os.path.basename(dest)}")
        return dest
    log(f"завантаження {display or url}")
    tmp = dest + ".part"
    with requests.get(url, stream=True, timeout=120, headers={"User-Agent": "OfflineAutoNav-region-builder"}) as r:
        r.raise_for_status()
        with open(tmp, "wb") as f:
            for chunk in r.iter_content(1 << 20):
                f.write(chunk)
    os.replace(tmp, dest)
    return dest


def haversine(lat1, lon1, lat2, lon2):
    r = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h)))


def parse_maxspeed(v):
    if not v:
        return None
    v = v.strip()
    named = {"UA:urban": 50, "UA:rural": 90, "UA:motorway": 130, "UA:living_street": 20,
             "RU:urban": 60, "PL:urban": 50, "PL:rural": 90, "MD:urban": 50}
    if v in named:
        return named[v]
    m = re.match(r"(\d+)\s*(mph)?", v)
    if not m:
        return None
    n = int(m.group(1))
    if m.group(2):
        n = int(round(n * 1.609))
    return n if 5 <= n <= 150 else None


def create_schema(db):
    db.executescript("""
    PRAGMA journal_mode=OFF;
    PRAGMA synchronous=OFF;
    CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
    CREATE TABLE graph_nodes(id INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL);
    CREATE TABLE graph_edges(id INTEGER PRIMARY KEY, a INTEGER NOT NULL, b INTEGER NOT NULL, length REAL NOT NULL,
        highway TEXT, oneway INTEGER DEFAULT 0, maxspeed INTEGER, surface TEXT, unpaved INTEGER DEFAULT 0,
        bridge INTEGER DEFAULT 0, tunnel INTEGER DEFAULT 0, name TEXT, geom TEXT NOT NULL);
    CREATE VIRTUAL TABLE edges_rtree USING rtree(id, min_lat, max_lat, min_lon, max_lon);
    CREATE TABLE cameras(id INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL, kind TEXT NOT NULL,
        maxspeed INTEGER, direction REAL, name TEXT);
    CREATE VIRTUAL TABLE cameras_rtree USING rtree(id, min_lat, max_lat, min_lon, max_lon);
    CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT NOT NULL, name_latin TEXT, kind TEXT NOT NULL,
        lat REAL NOT NULL, lon REAL NOT NULL, addr TEXT, settlement TEXT);
    CREATE VIRTUAL TABLE places_fts USING fts5(name, addr, settlement, content='places', content_rowid='id',
        tokenize='unicode61 remove_diacritics 2');
    CREATE TABLE cells(mcc INTEGER, mnc INTEGER, area INTEGER, cid INTEGER, lat REAL, lon REAL, range REAL);
    """)


def build_db(pbf, db_path, region, cells_csv=None):
    import osmium

    if os.path.exists(db_path):
        os.remove(db_path)
    db = sqlite3.connect(db_path)
    create_schema(db)

    # ---- Прохід 1: лічильник використань вузлів доріг (для розбиття на ребра) ----
    class RefCounter(osmium.SimpleHandler):
        def __init__(self):
            super().__init__()
            self.count = {}

        def way(self, w):
            if w.tags.get("highway") not in ROAD_CLASSES:
                return
            refs = [n.ref for n in w.nodes]
            for i, r in enumerate(refs):
                inc = 2 if i == 0 or i == len(refs) - 1 else 1
                self.count[r] = self.count.get(r, 0) + inc

    log("прохід 1: вузли графа")
    rc = RefCounter()
    rc.apply_file(pbf)
    counts = rc.count
    log(f"вузлів доріг: {len(counts)}")

    # ---- Прохід 2: ребра, камери, місця, адреси ----
    class Builder(osmium.SimpleHandler):
        def __init__(self):
            super().__init__()
            self.edge_id = 0
            self.place_id = 0
            self.cam_id = 0
            self.nodes_written = set()
            self.edges = []
            self.places = []
            self.cams = []
            self.streets = {}

        def flush(self, force=False):
            if force or len(self.edges) >= 20000:
                db.executemany("INSERT INTO graph_edges VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", [e[0] for e in self.edges])
                db.executemany("INSERT INTO edges_rtree VALUES(?,?,?,?,?)", [e[1] for e in self.edges])
                self.edges.clear()
            if force or len(self.places) >= 20000:
                db.executemany("INSERT INTO places VALUES(?,?,?,?,?,?,?,?)", self.places)
                self.places.clear()

        def add_place(self, name, kind, lat, lon, addr=None, settlement=None, latin=None):
            self.place_id += 1
            self.places.append((self.place_id, name, latin or translit(name), kind, lat, lon, addr, settlement))

        def node(self, n):
            t = n.tags
            if not n.location.valid():
                return
            lat, lon = n.location.lat, n.location.lon
            hw = t.get("highway")
            kind = None
            if hw == "speed_camera" or t.get("enforcement") == "maxspeed" or t.get("speed_camera"):
                kind = "speed"
            elif t.get("enforcement") == "traffic_signals":
                kind = "redlight"
            elif t.get("enforcement") == "average_speed":
                kind = "average"
            elif t.get("man_made") == "surveillance":
                kind = "cctv"
            if kind:
                self.cam_id += 1
                d = t.get("direction") or t.get("camera:direction")
                try:
                    direction = float(d) if d else None
                except ValueError:
                    direction = None
                self.cams.append((self.cam_id, lat, lon, kind, parse_maxspeed(t.get("maxspeed")), direction, t.get("name")))
            name = t.get("name:uk") or t.get("name")
            place = t.get("place")
            if place in ("city", "town", "village", "hamlet", "suburb") and name:
                self.add_place(name, place, lat, lon, latin=t.get("name:en"))
            elif t.get("amenity") == "fuel":
                brand = t.get("brand") or name or "АЗС"
                self.add_place(brand, "fuel", lat, lon, addr=t.get("addr:street"))
            elif t.get("addr:housenumber") and t.get("addr:street"):
                self.add_place(f"{t.get('addr:street')}, {t.get('addr:housenumber')}", "address", lat, lon,
                               addr=t.get("addr:postcode"), settlement=t.get("addr:city"))
            self.flush()

        def way(self, w):
            t = w.tags
            hw = t.get("highway")
            if hw in ROAD_CLASSES:
                self.road(w, t, hw)
            elif t.get("addr:housenumber") and t.get("addr:street"):
                pts = [(n.lat, n.lon) for n in w.nodes if n.location.valid()]
                if pts:
                    lat = sum(p[0] for p in pts) / len(pts)
                    lon = sum(p[1] for p in pts) / len(pts)
                    self.add_place(f"{t.get('addr:street')}, {t.get('addr:housenumber')}", "address", lat, lon,
                                   addr=t.get("addr:postcode"), settlement=t.get("addr:city"))
            self.flush()

        def road(self, w, t, hw):
            nodes = [(n.ref, n.lat, n.lon) for n in w.nodes if n.location.valid()]
            if len(nodes) < 2:
                return
            ow = t.get("oneway")
            oneway = 1 if ow in ("yes", "1", "true") or t.get("junction") == "roundabout" or hw in ("motorway",) else 0
            if ow == "-1":
                oneway = -1
            if ow == "no":
                oneway = 0
            surface = t.get("surface")
            unpaved = 1 if (surface in UNPAVED or hw in ("track", "path") and surface not in ("asphalt", "concrete", "paved")) else 0
            name = t.get("name:uk") or t.get("name")
            maxspeed = parse_maxspeed(t.get("maxspeed"))
            bridge = 1 if t.get("bridge") not in (None, "no") else 0
            tunnel = 1 if t.get("tunnel") not in (None, "no") else 0
            if name and hw not in ("service", "track", "path"):
                mid = nodes[len(nodes) // 2]
                lst = self.streets.setdefault(name, [])
                if all(haversine(mid[1], mid[2], p[0], p[1]) > 1500 for p in lst):
                    lst.append((mid[1], mid[2]))
            start = 0
            for i in range(1, len(nodes)):
                if i == len(nodes) - 1 or counts.get(nodes[i][0], 0) > 1:
                    seg = nodes[start:i + 1]
                    length = sum(haversine(seg[k - 1][1], seg[k - 1][2], seg[k][1], seg[k][2]) for k in range(1, len(seg)))
                    if length > 0.2:
                        self.edge_id += 1
                        a, b = seg[0], seg[-1]
                        for nd in (a, b):
                            if nd[0] not in self.nodes_written:
                                self.nodes_written.add(nd[0])
                                db.execute("INSERT OR IGNORE INTO graph_nodes VALUES(?,?,?)", nd)
                        geom = ";".join(f"{p[1]:.6f},{p[2]:.6f}" for p in seg)
                        lats = [p[1] for p in seg]
                        lons = [p[2] for p in seg]
                        self.edges.append((
                            (self.edge_id, a[0], b[0], round(length, 2), hw, oneway, maxspeed, surface, unpaved,
                             bridge, tunnel, name, geom),
                            (self.edge_id, min(lats), max(lats), min(lons), max(lons)),
                        ))
                    start = i

    log("прохід 2: дороги, камери, адреси")
    b = Builder()
    b.apply_file(pbf, locations=True, idx="flex_mem")
    for name, pts in b.streets.items():
        for lat, lon in pts:
            b.add_place(name, "street", lat, lon)
    b.flush(force=True)
    db.executemany("INSERT INTO cameras VALUES(?,?,?,?,?,?,?)", b.cams)
    db.executemany("INSERT INTO cameras_rtree VALUES(?,?,?,?,?)", [(c[0], c[1], c[1], c[2], c[2]) for c in b.cams])
    db.execute("INSERT INTO places_fts(places_fts) VALUES('rebuild')")
    db.execute("CREATE INDEX idx_edges_a ON graph_edges(a)")
    db.execute("CREATE INDEX idx_edges_b ON graph_edges(b)")
    db.execute("CREATE INDEX idx_places_kind ON places(kind, lat, lon)")

    n_cells = 0
    if cells_csv and os.path.exists(cells_csv):
        log("імпорт вишок OpenCellID")
        minlon, minlat, maxlon, maxlat = region["bbox"]
        rows = []
        opener = gzip.open if cells_csv.endswith(".gz") else open
        with opener(cells_csv, "rt", encoding="utf-8", errors="ignore") as f:
            for line in f:
                p = line.strip().split(",")
                if len(p) < 9 or not p[1].isdigit():
                    continue
                try:
                    lon, lat = float(p[6]), float(p[7])
                except ValueError:
                    continue
                if minlon <= lon <= maxlon and minlat <= lat <= maxlat:
                    rows.append((int(p[1]), int(p[2]), int(p[3]), int(p[4]), lat, lon, float(p[8] or 1000)))
        db.executemany("INSERT INTO cells VALUES(?,?,?,?,?,?,?)", rows)
        db.execute("CREATE INDEX idx_cells ON cells(mcc, mnc, area, cid)")
        n_cells = len(rows)

    version = datetime.date.today().isoformat()
    meta = {
        "id": region["id"], "name": region["name"], "country": region.get("country", ""), "version": version,
        "bbox": ",".join(str(x) for x in region["bbox"]), "created": datetime.datetime.utcnow().isoformat() + "Z",
        "edges": str(b.edge_id), "cameras": str(len(b.cams)), "places": str(b.place_id), "cells": str(n_cells),
    }
    db.executemany("INSERT INTO meta VALUES(?,?)", list(meta.items()))
    db.commit()
    db.execute("VACUUM")
    db.close()
    log(f"region.db: ребер {b.edge_id}, камер {len(b.cams)} (радарів {sum(1 for c in b.cams if c[3] != 'cctv')}), місць {b.place_id}, вишок {n_cells}")
    return meta


def build_tiles(pbf, out_mbtiles, region, work):
    jar = download(PLANETILER_URL, os.path.join(work, "planetiler.jar"))
    bbox = ",".join(str(x) for x in region["bbox"])
    cmd = [
        "java", "-Xmx8g", "-jar", jar,
        f"--osm-path={pbf}", f"--output={out_mbtiles}", "--download",
        f"--download-dir={os.path.join(work, 'sources')}", f"--bounds={bbox}",
        "--force", "--languages=uk,en", "--maxzoom=14", "--nodemap-type=sparsearray",
    ]
    log("Planetiler: " + " ".join(cmd))
    subprocess.run(cmd, check=True)


def fetch_fonts(dest, work):
    cache = os.path.join(work, "fonts")
    for font in FONT_STACKS:
        for rng in FONT_RANGES:
            target = os.path.join(cache, font, f"{rng}.pbf")
            if not os.path.exists(target):
                os.makedirs(os.path.dirname(target), exist_ok=True)
                for src in FONT_SOURCES:
                    try:
                        r = requests.get(src.format(font=requests.utils.quote(font), range=rng), timeout=60)
                        if r.status_code == 200 and len(r.content) > 4000:  # справжні гліфи, не заглушка
                            with open(target, "wb") as f:
                                f.write(r.content)
                            break
                    except requests.RequestException:
                        pass
    if os.path.exists(cache):
        shutil.copytree(cache, dest, dirs_exist_ok=True)


def fetch_cells(work, country_mcc):
    token = os.environ.get("OPENCELLID_TOKEN")
    if not token:
        return None
    path = os.path.join(work, f"cells_{country_mcc}.csv.gz")
    url = f"https://opencellid.org/ocid/downloads?token={token}&type=mcc&file={country_mcc}.csv.gz"
    try:
        return download(url, path, display=f"OpenCellID MCC {country_mcc}")
    except Exception:  # noqa: BLE001
        log("OpenCellID недоступний")
        return None


MCC = {"UA": 255, "PL": 260, "MD": 259, "RO": 226, "SK": 231, "HU": 216}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def build_region(region, out, work):
    rid = region["id"]
    rdir = os.path.join(work, rid)
    os.makedirs(rdir, exist_ok=True)
    src = download(region["pbf"], os.path.join(work, os.path.basename(region["pbf"])))
    clip = os.path.join(rdir, f"{rid}.osm.pbf")
    bbox = ",".join(str(x) for x in region["bbox"])
    log(f"== {region['name']} ==")
    subprocess.run(["osmium", "extract", "-b", bbox, "--strategy", "smart", "-O", "-o", clip, src], check=True)

    pkg = os.path.join(rdir, "pkg")
    if os.path.exists(pkg):
        shutil.rmtree(pkg)
    os.makedirs(pkg)
    cells = fetch_cells(work, MCC.get(region.get("country", ""), 255))
    meta = build_db(clip, os.path.join(pkg, "region.db"), region, cells)
    build_tiles(clip, os.path.join(pkg, "tiles.mbtiles"), region, work)
    fetch_fonts(os.path.join(pkg, "fonts"), work)
    with open(os.path.join(pkg, "meta.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)

    os.makedirs(out, exist_ok=True)
    zpath = os.path.join(out, f"{rid}.zip")
    log(f"пакування {zpath}")
    with zipfile.ZipFile(zpath, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as z:
        for root, _, files in os.walk(pkg):
            for name in files:
                full = os.path.join(root, name)
                arc = os.path.relpath(full, pkg).replace(os.sep, "/")
                # mbtiles вже стиснуті — без повторного стиснення
                z.write(full, arc, compress_type=zipfile.ZIP_STORED if name.endswith(".mbtiles") else zipfile.ZIP_DEFLATED)
    return {
        "id": rid, "name": region["name"], "country": region.get("country", ""), "version": meta["version"],
        "file": os.path.basename(zpath), "size": os.path.getsize(zpath), "sha256": sha256(zpath), "bbox": region["bbox"],
    }


def merge_catalog(prev_path, out, repo):
    built_path = os.path.join(out, "built.json")
    built = json.load(open(built_path, encoding="utf-8")) if os.path.exists(built_path) else []
    prev = []
    if prev_path and os.path.exists(prev_path):
        prev = json.load(open(prev_path, encoding="utf-8")).get("regions", [])
    by_id = {r["id"]: r for r in prev}
    for b in built:
        b = dict(b)
        b["url"] = f"https://github.com/{repo}/releases/download/regions-latest/{b.pop('file')}"
        by_id[b["id"]] = b
    catalog = {"version": 1, "generated": datetime.datetime.utcnow().isoformat() + "Z",
               "regions": sorted(by_id.values(), key=lambda r: (r.get("country", ""), r["name"]))}
    with open(os.path.join(out, "catalog.json"), "w", encoding="utf-8") as f:
        json.dump(catalog, f, ensure_ascii=False, indent=2)
    log(f"catalog.json: {len(catalog['regions'])} регіонів")


def main():
    ap = argparse.ArgumentParser(description="Збірка офлайн-пакетів регіонів OfflineAutoNav")
    ap.add_argument("--regions", help="ID через кому з regions.json, 'all' або 'custom'")
    ap.add_argument("--config", default=os.path.join(HERE, "regions.json"))
    ap.add_argument("--out", default=os.path.join(HERE, "out"))
    ap.add_argument("--work", default=os.path.join(HERE, "work"))
    ap.add_argument("--pbf", help="(custom) URL .osm.pbf")
    ap.add_argument("--bbox", help="(custom) minLon,minLat,maxLon,maxLat")
    ap.add_argument("--id", help="(custom) id регіону")
    ap.add_argument("--name", help="(custom) назва регіону")
    ap.add_argument("--country", default="", help="(custom) код країни")
    ap.add_argument("--merge-catalog", help="шлях до попереднього catalog.json (режим злиття)")
    ap.add_argument("--repo", help="OWNER/REPO для URL пакетів у каталозі")
    args = ap.parse_args()

    if args.merge_catalog is not None and not args.regions:
        merge_catalog(args.merge_catalog, args.out, args.repo or "OWNER/OfflineAutoNav")
        return

    os.makedirs(args.work, exist_ok=True)
    cfg = json.load(open(args.config, encoding="utf-8"))["regions"]
    if args.regions == "custom":
        if not (args.pbf and args.bbox and args.id):
            sys.exit("custom потребує --pbf, --bbox, --id")
        selected = [{"id": args.id, "name": args.name or args.id, "country": args.country, "pbf": args.pbf,
                     "bbox": [float(x) for x in args.bbox.split(",")]}]
    elif args.regions == "all":
        selected = [r for r in cfg if not r["id"].endswith("-all")]
    else:
        ids = [x.strip() for x in (args.regions or "").split(",") if x.strip()]
        selected = [r for r in cfg if r["id"] in ids]
        missing = set(ids) - {r["id"] for r in selected}
        if missing:
            sys.exit(f"Невідомі регіони: {', '.join(sorted(missing))}")
    built = []
    for region in selected:
        built.append(build_region(region, args.out, args.work))
    with open(os.path.join(args.out, "built.json"), "w", encoding="utf-8") as f:
        json.dump(built, f, ensure_ascii=False, indent=2)
    if args.repo:
        merge_catalog(None, args.out, args.repo)
    log("готово")


if __name__ == "__main__":
    main()
