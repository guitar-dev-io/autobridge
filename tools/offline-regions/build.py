#!/usr/bin/env python3
"""Turns an OpenStreetMap extract into the region files AutoBridge downloads.

    python3 -m venv venv && venv/bin/pip install -r requirements.txt
    venv/bin/python build.py thailand-latest.osm.pbf --country TH --out public --maps planetiler.jar

The result is a folder of plain files (`catalog.json` and one .zip per package) for any static
host. See README.md.
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, zipfile
from pathlib import Path

import osmium
from shapely import wkb
from shapely.geometry import box, mapping, shape
from shapely.ops import unary_union

FORMAT = 1
ATTRIBUTION = "© OpenStreetMap contributors (ODbL) · © OpenMapTiles"
LEVEL_SIZE = {0: 4.0, 1: 1.0, 2: 0.25}
# A road that leaves a province for a moment, and the city on its border, still belong to it.
MARGIN_DEG = 0.05


def run(*command, **more):
    print("+", " ".join(map(str, command)), flush=True)
    subprocess.run(list(map(str, command)), check=True, **more)


def valhalla(program, *args):
    # Not `python -m valhalla`: that only finds its programs when the venv is on the PATH.
    from valhalla._scripts import PYVALHALLA_BIN_DIR
    run(PYVALHALLA_BIN_DIR / program, *args)


def provinces(pbf, country, cache):
    """The country's first-level areas and the country itself, as shapes with their names."""
    if cache.exists():
        return [(p, shape(p.pop("shape"))) for p in json.loads(cache.read_text())]
    found, factory = [], osmium.geom.WKBFactory()
    areas = osmium.FileProcessor(str(pbf)).with_areas(
        osmium.filter.TagFilter(("boundary", "administrative"))).with_filter(osmium.filter.KeyFilter("ISO3166-2"))
    for item in areas:
        if not item.is_area() or not item.tags.get("ISO3166-2", "").startswith(country + "-"):
            continue
        name = item.tags.get("name:en") or item.tags["name"]
        names = {"en": re.sub(r" (Province|Special Administrative Area)$", "", name)}
        for language in ("th",):
            if local := item.tags.get("name:" + language) or item.tags.get("name"):
                names[language] = local.removeprefix("จังหวัด")
        found.append((
            {"id": item.tags["ISO3166-2"].lower(), "names": names},
            wkb.loads(factory.create_multipolygon(item), hex=True).simplify(0.002),
        ))
    found.sort(key=lambda each: each[0]["names"]["en"])
    cache.write_text(json.dumps([{**p, "shape": mapping(s)} for p, s in found], ensure_ascii=False))
    return found


def build_graph(pbf, work):
    """Valhalla's own three steps. Admins decide which side of the road is driven on."""
    config, tiles = work / "valhalla.json", work / "tiles"
    if (work / "done").exists():
        return tiles
    shutil.rmtree(tiles, ignore_errors=True)
    tiles.mkdir(parents=True)
    from valhalla.config import get_config
    settings = get_config(tile_extract="", tile_dir=str(tiles), verbose=False)
    settings["mjolnir"].update(admin=str(work / "admins.sqlite"), timezone="", concurrency=os.cpu_count())
    config.write_text(json.dumps(settings))
    valhalla("valhalla_build_admins", "-c", config, pbf)
    valhalla("valhalla_build_tiles", "-c", config, pbf)
    (work / "done").touch()
    return tiles


def tile_box(path):
    """The square of a tile, from its path: 2/000/762/485.gph is number 762485 of level 2."""
    level, *digits = path.with_suffix("").parts
    size = LEVEL_SIZE[int(level)]
    row, column = divmod(int("".join(digits)), int(360 / size))
    west, south = column * size - 180, row * size - 90
    return box(west, south, west + size, south + size)


def sha256(path):
    with open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def package(out, name, version, files, compress):
    """One .zip, byte for byte the same for the same input. [files] is (name inside, path or contents)."""
    target = out / f"{name}-{version}.zip"
    unpacked = 0
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED if compress else zipfile.ZIP_STORED, compresslevel=6) as archive:
        for inside, source in files:
            data = source.read_bytes() if isinstance(source, Path) else source
            unpacked += len(data)
            archive.writestr(zipfile.ZipInfo(inside), data, archive.compression, 6 if compress else None)
    return {"url": target.name, "bytes": target.stat().st_size, "unpacked_bytes": unpacked,
            "sha256": sha256(target), "version": version}


# Latin, Greek, Cyrillic; Thai to Myanmar; Khmer; more Latin and punctuation.
LETTERS = (range(0, 1536), range(3584, 4352), range(5888, 6144), range(7680, 8704))


def fonts(folder):
    """The letters labels here use. The other ranges are there but empty: a label waits for ever
    for a file that is missing, and all of them together are 34 MB."""
    for file in sorted(folder.glob("Noto Sans Regular/*.pbf")):
        first = int(file.stem.split("-")[0])
        if any(first in part for part in LETTERS):
            yield f"fonts/{file.parent.name}/{file.name}", file
        else:
            name, span = file.parent.name.encode(), file.stem.encode()
            stack = b"\x0a" + bytes([len(name)]) + name + b"\x12" + bytes([len(span)]) + span
            yield f"fonts/{file.parent.name}/{file.name}", b"\x0a" + bytes([len(stack)]) + stack


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("pbf", type=Path)
    parser.add_argument("--country", required=True, help="ISO 3166-1 code, as TH")
    parser.add_argument("--name", action="append", default=[], help="the whole country's name, as en=Thailand (repeatable)")
    parser.add_argument("--out", type=Path, required=True, help="the folder to publish")
    parser.add_argument("--work", type=Path, default=Path("work"))
    parser.add_argument("--only", help="comma separated region ids; `th` is the whole country")
    parser.add_argument("--maps", type=Path, help="planetiler.jar: also builds the drawn map")
    parser.add_argument("--pmtiles", default="pmtiles", help="the go-pmtiles program, to cut the map into regions")
    parser.add_argument("--fonts", type=Path, help="a folder with `Noto Sans Regular/0-255.pbf` and so on")
    args = parser.parse_args()

    country = args.country.upper()
    args.work.mkdir(parents=True, exist_ok=True)
    args.out.mkdir(parents=True, exist_ok=True)
    stamp = osmium.io.Reader(str(args.pbf)).header().get("osmosis_replication_timestamp") or ""
    day = stamp[:10].replace("-", "")
    if not day:
        sys.exit("the extract does not say which day it is from")
    version = f"{country.lower()}-{day}"

    areas = provinces(args.pbf, country, args.work / f"provinces-{version}.json")
    if not areas:
        sys.exit(f"no first-level areas of {country} in this extract")
    names = dict(pair.split("=", 1) for pair in args.name) or {"en": country}
    whole = ({"id": country.lower(), "names": names}, unary_union([s for _, s in areas]))
    wanted = [each for each in [whole, *areas] if not args.only or each[0]["id"] in args.only.split(",")]

    tiles = build_graph(args.pbf, args.work / version)
    every = {path.relative_to(tiles): tile_box(path.relative_to(tiles)) for path in sorted(tiles.rglob("*.gph"))}
    # Lets the app tell "not downloaded" from "nothing there".
    index = "\n".join(str(int("".join(p.with_suffix("").parts[1:]))) for p in every if p.parts[0] == "2")

    country_map = args.work / version / "map.pmtiles"
    if args.maps and not country_map.exists():
        run("java", "-Xmx3g", "-jar", args.maps.resolve(), f"--osm-path={args.pbf.resolve()}", "--download", "--force",
            f"--output={country_map.resolve()}", "--nodemap-type=sparsearray", "--storage=mmap", cwd=args.work)

    regions = []
    for info, area in wanted:
        reach = area.buffer(MARGIN_DEG)
        cut = [p for p, square in every.items() if square.intersects(reach)]
        packages = {"routing": package(args.out, f"{info['id']}-routing", version,
            [("graph.txt", index.encode())] + [(f"tiles/{p.as_posix()}", tiles / p) for p in cut], compress=True)}
        west, south, east, north = (round(v, 4) for v in reach.bounds)
        if args.maps:
            drawn = args.work / f"{info['id']}.pmtiles"
            run(args.pmtiles, "extract", country_map, drawn, f"--bbox={west},{south},{east},{north}")
            letters = fonts(args.fonts) if args.fonts else []
            packages["map"] = package(args.out, f"{info['id']}-map", version, [("map.pmtiles", drawn), *letters], compress=False)
            drawn.unlink()
        regions.append({**info, "group": names.get("en", country), "bbox": [west, south, east, north], "packages": packages})
        print(f"{info['id']}: {len(cut)} road tiles, {packages['routing']['bytes'] / 1e6:.1f} MB", flush=True)

    # Last, and in one step: a client never sees a list naming files that are not there yet.
    listing = args.out / "catalog.json.new"
    listing.write_text(json.dumps({"format": FORMAT, "attribution": ATTRIBUTION, "regions": regions}, ensure_ascii=False, indent=1))
    listing.replace(args.out / "catalog.json")


if __name__ == "__main__":
    main()
