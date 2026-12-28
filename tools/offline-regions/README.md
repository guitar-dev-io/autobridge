# Offline regions

`build.py` turns an OpenStreetMap extract into the files AutoBridge downloads under
**Map and navigation › Offline maps**: road tiles for Valhalla and, separately, a drawn map. The
output is a folder of static files. Any host that serves files works; with `Range` support a
stopped download continues instead of starting over.

## Build

```bash
python3 -m venv venv && venv/bin/pip install -r requirements.txt
curl -LO https://download.geofabrik.de/asia/thailand-latest.osm.pbf
venv/bin/python build.py thailand-latest.osm.pbf --country TH --name en=Thailand --name th=ประเทศไทย --out public
```

That builds the roads of the whole country (`th`) and of every province (`th-10`, `th-50`, …).
`--only th,th-10` limits it to some of them. Leave room: more than 5 GB of temporary files for Thailand's roads.

For the drawn map as well, add [Planetiler](https://github.com/onthegomap/planetiler) (Java 25 or later),
[go-pmtiles](https://github.com/protomaps/go-pmtiles) and the `Noto Sans Regular` folder of
[openmaptiles/fonts](https://github.com/openmaptiles/fonts/releases):

```bash
venv/bin/python build.py … --maps planetiler.jar --pmtiles ./pmtiles --fonts fonts
```

Planetiler downloads the world's coastlines once (about 1 GB) into `work/data`.

## Publish

The app's own files are in the GitHub release `offline-maps`, a fixed tag marked as a pre-release so
the app's update check never takes it for a version. To renew them:

```bash
gh release upload offline-maps public/*.zip
gh release upload offline-maps public/catalog.json --clobber
```

On any other host, upload the zips first and `catalog.json` last, then enter its address in the app
under **Region server**; leaving that empty goes back to the release. To try it on your own network: `python3 -m http.server 8080 -d public` and
`http://<computer-ip>:8080/catalog.json` (Python's server has no `Range`, so pausing starts over).

File names carry the date of the extract, so an update never replaces a file somebody is
downloading. Old zips can go once nobody is likely to be in the middle of one.

## Why it works this way

- **One graph, cut into pieces.** Valhalla numbers roads while it builds, so tiles from two builds
  do not fit together. The country is built once and each province gets the tiles that touch it.
  Neighbours share the tiles on their border, byte for byte, and a route crosses from one to the
  next. The app never mixes builds, which is why it updates all installed regions together.
- **Countries do not join up** when they are built from separate extracts. For routes across a
  border, build from an extract that holds both.
- **`graph.txt`** lists every tile of the whole build. It lets the app tell a province that is
  missing on the way from sea.
- **`pyvalhalla` is pinned.** The tiles are read by the Valhalla inside
  `io.github.rallista:valhalla-mobile`; raise both together.
- **Admins are built** because they carry the side of the road that is driven on.

## `catalog.json`

```json
{"format": 1, "attribution": "…", "regions": [{
  "id": "th-10", "names": {"en": "Bangkok", "th": "กรุงเทพมหานคร"}, "group": "Thailand",
  "bbox": [100.28, 13.44, 100.99, 14.0],
  "packages": {
    "routing": {"url": "th-10-routing-th-20261226.zip", "bytes": 1, "unpacked_bytes": 1, "sha256": "…", "version": "th-20261226"},
    "map": {"url": "…", "bytes": 1, "unpacked_bytes": 1, "sha256": "…", "version": "th-20261226"}
  }}]}
```

The data is © OpenStreetMap contributors under the ODbL, and the drawn map uses the OpenMapTiles
schema. The `attribution` line is shown in the app; keep it.
