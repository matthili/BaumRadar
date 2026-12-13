# WebGIS Architecture (Tech Demo)

The BaumRadar WebGIS is a **fully self-hostable geographic information system** living in [`webgis/`](../webgis/): PostGIS, GeoServer, an Angular client with **two switchable map engines** (OpenLayers and MapLibre), GraphHopper routing and a Photon geocoder — all as a Docker Compose stack, started with a single script. It consumes **the same signed datasets as the Android app** (GitHub Pages, `docs/data/`) and demonstrates how to build an OGC-conformant GIS with offline routing and offline address search on top of an open-data pipeline.

![WebGIS architecture](architecture/08_webgis_architecture.png)

---

## The layers in classic terms

If the acronyms make you lose the thread: the whole stack is the familiar chain **"browser → web server → server program → database"** — except that the server-program layer consists of three specialists, and each brings its own data store.

![WebGIS layers in the classic model](architecture/10_webgis_layers_en.png)

| Classic | Here | Job in one sentence |
|---|---|---|
| Web page (HTML + JS) | **Angular app** | The user interface; OpenLayers sits *inside* it as the map library — joined at build time, like a DLL inside a program (not "married" by nginx). |
| Web server + reverse proxy | **nginx** | Two hats: serves the finished app **and** forwards `/geoserver`, `/graphhopper`, `/photon` to the services. |
| "the PHP" (server programs) | **GeoServer** · **GraphHopper** · **Photon** | Paints map images + delivers raw data · computes routes · finds addresses — three off-the-shelf specialists instead of one script, all speaking plain HTTP. |
| "the MySQL" (data stores) | **PostGIS** · graph file · search index | Only GeoServer talks to the database (PostgreSQL + geo extension); GraphHopper loads its graph into RAM, Photon reads its index from disk — one store per specialist. |
| Installer | **loader** · **graph-builder** | One-shot jobs: they fill the database resp. the graph file and exit — they never appear on the request path. |

Mnemonic for the MapLibre question: the swap concerns **exactly one box** — the map library inside the Angular app. That is exactly what the dual-renderer demo ships: the panel toggle **"Rendering: Server | Browser (local)"** switches live between OpenLayers (WMS images) and MapLibre (vector tiles from GeoServer's tile cache, generalised by the loader in zoom stages: city points → grid cells with dominant genus → individual trees). Camera, filters and route carry over on switch; an automatic hint suggests the server view when GPU WebGL is missing or measured frame times stay below ~30 fps. Every layer below stays untouched — see the [glossary](glossary_en.md).

---

## Core idea: small, signed per-city artifacts

The central design decision of the whole project carries through to the WebGIS: **data is prepared once, centrally, and published per city** — every instance downloads only what it needs.

| Data | Raw source | Published per city | Zug example | Cologne example |
|---|---|---|---|---|
| Trees + allergy zones | 31 tree cadastres (CSV/GeoJSON/WFS/GML/XLSX) | `<city>.db.gz` + `.sig` | ~2 MB | ~7 MB |
| Geocoder (addresses + POIs) | Photon planet dump (**25.9 GB**) | `geocoder_<city>.jsonl.gz` + `.sig` | 25 MB | 176 MB |
| Routing graph | Geofabrik country PBFs (DE ~4 GB) | *(cut locally: island PBF)* | — | — |

The effect in numbers: someone trying the webapp with just Zug downloads **25 MB for the address search instead of the 11 GB** that the pre-built Photon country indexes (DE+AT+CH) would weigh — with **identical search quality** inside the city area, because it is the same Photon with the same documents, merely spatially trimmed.

All published artifacts are **Ed25519-signed** and carry a **content-based version** (`dataVersion` / `geocoderVersion`) in [`catalog.json`](data_structure_en.md) — consumers detect both tampering and staleness.

---

## Containers at a glance

| Service | Tech | Purpose | Compose profile |
|---|---|---|---|
| `loader` | Java 25, Maven, virtual threads | fetch catalog → verify signatures → import into PostGIS → provision GeoServer | *(base)* |
| `postgis` | PostgreSQL 18 with PostGIS 3.7 | the database (PostgreSQL + geo extension): `trees`, `allergy_zones`, statistics | *(base)* |
| `geoserver` | GeoServer 3.0 | OGC services: WMS 1.3.0, WFS 2.0 (+CQL), OGC API Features **+ vector tiles (MVT)** | *(base)* |
| `web` | nginx + Angular 22, OpenLayers 10 **and** MapLibre GL 6 | map (switchable renderer), filters, routing UI; same-origin proxies | *(base)* |
| `graph-builder` | osmium-tool, jq | cut city bboxes from country PBFs → `island.osm.pbf` | `routing` |
| `graphhopper` | GraphHopper 11 | foot/bike routing, zone avoidance via custom model | `routing` |
| `photon` | Photon 1.3 (OpenSearch) | local address & POI search from the per-city slices | `geocoding` |

Starting is deliberately trivial (**only Docker required** — no Java, no Node on the host):

```powershell
cd webgis
.\start.cmd -Cities zug     # Linux/macOS: ./start.sh --cities zug
```

On first run the script creates the `.env` **with random passwords**, builds the images and starts the stack — **routing and address search run by default** (opt out via `-NoRouting`/`-NoGeocoding`). `CITY_FILTER` applies uniformly to the loader, routing **and** the geocoder.

---

## The loader: verify → import → provision

The loader is the Java counterpart of the `data-processor` — consuming instead of producing, and deliberately a **standalone Maven project** (the app side is bound to Gradle via AGP; there are no Android constraints here, hence Java 25 with virtual threads, records and `java.net.http`).

1. **Catalog + city selection**: `catalog.json` from GitHub Pages, filtered via `CITY_FILTER`.
2. **Idempotency**: the imported `dataVersion` per city is recorded in `import_state` — a repeated `docker compose up` skips unchanged cities in milliseconds.
3. **Signature checking without a crypto dependency**: Ed25519 has been part of the standard JCE since JDK 15 (`KeyFactory.getInstance("Ed25519")`). The app bundles BouncyCastle only so verification also works on older Android *devices* (it supports Android 10+, where the system crypto provider does not yet offer Ed25519) — the loader on a desktop JDK doesn't need it.
4. **Geodetically correct zones**: allergy zones arrive as *center + radius in metres*. Buffering in degrees would be latitude-dependent and wrong; hence:
   ```sql
   ST_Buffer(ST_SetSRID(ST_MakePoint(lon, lat), 4326)::geography, radius_m)::geometry
   ```
   The detour through the `geography` type buffers in real metres on the ellipsoid.
5. **Generalisation for the vector tiles**: after the import, `city_points` (one point per city) and `tree_cells` (grid cells in three zoom bands, each with tree count and dominant genus) are computed — the basis of the browser view, see below.
6. **Statistics as tables, not views**: `genus_stats` (global) and `genus_stats_city` (per city) are refilled with a `GROUP BY` after every import — so the client's WFS requests never aggregate 2.8 M rows on the fly.
7. **GeoServer as code**: workspace, PostGIS datastore, SLD styles and all layers are created idempotently through the **REST API** — no click-configuration, the stack is reproducible.

---

## OGC services

GeoServer publishes the PostGIS tables in a standards-conformant way:

- **WMS 1.3.0** renders trees and zones server-side (SLD styles); the client only requests visible tiles — 2.8 M points stay fast.
- **WFS 2.0 + CQL** serves features as GeoJSON; the client uses it for statistics, the search base and the **corridor zones for routing**.
- **OGC API Features** (stable extension since GeoServer 2.27) is the modern REST/JSON access to the same data.

Filters combine as CQL — genus selection and city scoping apply to WMS **and** WFS alike:

```
genus_de IN ('Birke','Hasel') AND city_id = 'wien'
```

---

## Client: Angular 22 + OpenLayers, no wrapper library

- **Zoneless + signals**: all UI state lives in signals; three `effect()`s translate state changes into imperative map calls. The OpenLayers map itself is created inside `runOutsideAngular` — OL fires high-frequency events (`pointermove`, `postrender`) that must not trigger change detection.
- **Same-origin proxies instead of CORS**: nginx forwards `/geoserver`, `/graphhopper` and `/photon` to the containers. The client only knows relative URLs; in dev mode `proxy.conf.json` plays the same role. No CORS setup, no origin issues.
- **City selection is a real filter**: it doesn't just zoom — it scopes the genus counts (from `genus_stats_city`), the map layers (CQL) and the address search (bbox parameter). "Ahorn" (maple) shows 50,241 trees in Vienna — not the global half million.
- **Search like the app profile**: genus *and* species names, German and botanical ("Acer" finds maple); selection stays genus-wide, matching the genus-clustered zones.

---

## Two renderers, one backbone

The panel toggle **"Rendering: Server | Browser (local)"** switches live between two map engines sitting on the very same data. It is the answer to a frequently asked question — "why not MapLibre?" — as a demonstrable comparison rather than an opinion.

![Class structure of the WebGIS client](architecture/11_webgis_client_classes_en.png)

| | Server rendering (default) | Browser rendering (beta) |
|---|---|---|
| Library | OpenLayers 10 | MapLibre GL 6 |
| What travels the wire | finished **map images** (WMS) | raw **vector tiles** (MVT) |
| Who draws | GeoServer, server-side | the visitor's **GPU** |
| Genus filter | CQL parameter → new images from the server | **style filter, no server round trip** |
| Click popup | the same server query in both views (WFS: first the nearest tree, then the zones at its location) | as on the left — deliberately **not** from the tile, see pitfalls |
| Zooming | stepped, tiles reloaded | continuous, rotation and pitch possible |

**The MapService is the only door**: the Angular component knows neither engine, only the facade. That facade talks to the `MapEngine` interface, lazily loads the inactive engine when needed (its own bundle chunk) and replays camera, filters, visibility, route and markers on every switch. A third engine would only have to fulfil the same methods.

**Vector tiles are only viable because of generalisation.** 2.8 million raw tree points would make an overview tile absurd — one Vienna tile weighs 4.5 MB raw. The loader therefore precomputes aggregates at import time, and the client shows the stage matching the zoom:

| Zoom | What is shown | Table |
|---|---|---|
| < 8 | one symbol per city with its total | `city_points` |
| 8 – 13 | grid cells coloured by **dominant genus** | `tree_cells` (three zoom bands) |
| 14+ | every individual tree | `trees` |

That same Vienna overview tile shrinks to **~1.5 kB** — a factor of 2,900. Tiles are served by GeoServer's `vectortiles` extension through its tile cache; the grid cells are rastered deterministically so that cache stays valid.

**Automatic, not imposed**: without GPU-accelerated WebGL2 (which MapLibre 6 requires) the server rendering simply stays. If the browser view runs measurably sluggish (median frame time above 33 ms), a discreet suggestion to switch appears — the decision is always a click, never automatic.

---

## Routing: island graph + corridor zones

![Route sequence](architecture/09_webgis_route_geocoding.png)

**Island graph:** the `graph-builder` downloads the Geofabrik country PBFs (once, volume-cached), cuts out the city bboxes (+ margin) with **complete ways** (`osmium extract -s complete_ways`) and merges them into **one** `island.osm.pbf` (a few hundred MB instead of ~5 GB). Routing works within each city; between cities there is deliberately no connection. GraphHopper builds its graph from it on first start (cached in a volume) — profiles `foot` and `bike`, **flexible mode** (no contraction-hierarchies preprocessing), so each request can carry a custom model. A **build-plan marker** (`island.marker`: selected cities, bboxes, margin, extract strategy — same idea as Photon's `imported_versions`) makes the graph-builder idempotent: if the plan is unchanged and the island exists, a re-start skips extraction and merge in seconds, and the GraphHopper cache stays valid too. Force a rebuild with fresher OSM data by deleting the `routingdata` volume.

**Zone avoidance (tube approach, two passes):** you cannot feed GraphHopper thousands of circle zones globally. Instead, the client fetches only the relevant zones **per route request**:

1. Compute a **baseline route without avoidance** — it defines the **tube** (segment bboxes ~400 m around the line, as a CQL `OR` chain) in which zones are relevant at all. A single start–destination bbox would cover half the city on diagonal routes: zones 10 km off-route counted and ate up the limit.
2. WFS query of the tube zones **per genus separately** (budget: 800 ÷ number of genera; the polygons travel to GraphHopper as a POST body, nginx limit 16 MB). Important: a shared `IN (…)` limit favours the genus with the "first" table rows at the cap and silently swallows the others — observed live: birch+lime yielded exactly the birch-only route. The hits are bundled into **one MultiPolygon** (one custom-model area, one condition). **Convergence:** if avoidance pushes the route out of the tube seen so far, the zones along the *new* route are fetched, the sets merged and the route recomputed — until nothing new appears (max. 2 extra rounds). Only when optimisation and counting see the **same** zone set are the comparison numbers free of contradictions (before, "the detour" could cross more zones than the direct route). **Zone cache:** per leg (profile + start + end) the client keeps the baseline route and the converged zones, genera individually; factor changes then cost ~1.5 s instead of ~10 s (measured in Vienna), new genera only fetch their own delta. The cache is deliberately just a *seed* — the convergence verification always runs and feeds it back additively.
3. GraphHopper receives `priority: [{ if: "in_avoid", multiply_by: <factor> }]` — edges inside zones are penalised but never forbidden (**soft avoidance**: a route that *starts* inside a zone always works). The strength is chosen in the client under "advanced options": *"rather cross a zone than take an N-fold detour"* with N = 5/10/**20 (default)**/50/100 (≙ `multiply_by` 0.2 … 0.01) — at 100× the avoidance is effectively strict, without the pitfalls of a hard block.
4. **Crossing statistics + direct-route comparison in the client:** GraphHopper does not report which areas a route crosses — so the client samples both lines in ~25 m steps (ray casting against the zone polygons) and shows "crosses N zones (X km in zones)" for the avoidance route (green at 0, per-genus tooltip) next to "M considered" — plus the **direct route** (pass 1 exists anyway) as a dashed comparison line with the same metrics. Vienna measurement (lime, 50×): direct 16.5 km with 6.3 km *inside* zones — avoidance route 26.1 km with 147 m inside zones.

Measured example (Zug, foot): baseline 1,438 m → with 49 maple zones in the tube 1,884 m (+446 m detour around the zones). Genus and factor changes recompute an existing route automatically.

*Deliberately rejected:* globally pre-merging all zones (they are already clustered — another `ST_Union` merely wraps disjoint circles) and marking affected graph edges at import time (more scalable, but requires a custom GraphHopper build; the corridor approach works with stock GraphHopper).

---

## Geocoding: the planet, sliced

Address and POI search ("TU Wien", "Kolinplatz 1") locally, without 11 GB country indexes:

1. **Source** is the official **Photon planet dump** (`.jsonl.zst`, 25.9 GB) — line-wise JSON batches, every place with a `centroid` coordinate.
2. The **GeocoderCutter** in the `data-processor` streams the dump **once** (zstd → Jackson streaming, ~38 min for 367 M places) and distributes each place into the city files whose bbox+15 km margin contains it. Every file keeps the header and CountryInfo lines — it remains a **standalone, Photon-importable dump**.
3. Publication is per city (`geocoder_<city>.jsonl.gz`, signed, chunked above 50 MB); refreshes are triggered per city from the backend runner UI — street names change slowly, quarterly is plenty.
4. The **photon container** obtains the slices for the `CITY_FILTER` cities on first start — if the repository is fully checked out locally, straight from `docs/data/` (read-only mount `/local-data`, **no GitHub download**), otherwise from GitHub Pages —, merges them (skipping the preamble lines of subsequent files — Photon 1.x allows only *one* import per database) and then serves `/api` incl. typo tolerance, POIs and `bbox` scoping.
5. If the local instance is absent (profile not started), the client transparently falls back to **photon.komoot.io** — with a visible note that queries leave the machine.

A place inside the overlap of two city margins (Ruhr area!) deliberately lands in both files — every file is self-contained. **Deduplication happens in the photon entrypoint while merging** (jq splits batch lines carrying several places, awk lets only the first occurrence of each `place_id` through): Photon itself rejects duplicates (`op_type=create` → HTTP 409) and would otherwise abort the whole import.

---

## Loading status: honest, not guessed

The first start downloads and builds for minutes to hours, depending on city selection and bandwidth. The web client makes that visible: a **spinning ring around the logo** while modules are missing; hovering it shows a per-module overlay. The display is fed by **real signals**, not wall-clock guesses:

1. **`stack.json`** — an nginx entrypoint script records at container start what this stack is *supposed* to load (profiles `routing`/`geocoding` + `CITY_FILTER`, passed through by the start script). Deselected modules thus show as "disabled" instead of loading forever.
2. **`/status/<job>.json`** — the entrypoint scripts of graph-builder, graphhopper and photon mirror their progress messages (`{phase, detail, updatedAt}`) into a shared volume that nginx serves read-only. The overlay therefore shows the same phase as `docker logs` — "cutting city extracts 3–4/12", "building search index" — just without a terminal.
3. **Live probes** against GeoServer, WFS data, GraphHopper and Photon are the only source of "ready" — only what actually responds turns green.

Deliberately **no timeout**: a first start may legitimately take hours (large cities, slow line). Instead there is a **staleness warning** — if the `updatedAt` stamp of a running phase does not move for 15 minutes, the overlay reports "possibly stuck (docker logs)". So that long *single steps* (a 5 GB download, an hours-long index build inside one Java call) are not falsely flagged as stuck, they re-stamp via a **heartbeat** every minute — downloads even with progress ("Deutschland von download.geofabrik.de: 3,412 MB geladen"). Only a truly stalled job stands out.

The same ring also spins **during a route computation** (overlay line "berechnet Route …"), and here too "nothing can spin forever" holds: every HTTP request has a hard rxjs timeout, the `finally` always cleans up, a sequence number discards superseded answers, and a 60 s watchdog stops the display as a last resort — an endlessly spinning ring is structurally impossible.

---

## Security (home/school-network friendly)

- **No default passwords**: `start.cmd`/`start.sh` generates random credentials for PostGIS and GeoServer when creating the `.env`. (The PostGIS password is baked in at first volume initialisation — changing it later requires `docker compose down -v`.)
- **Localhost only**: GeoServer admin, PostGIS, GraphHopper and Photon bind to `127.0.0.1` by default. **Only the web client (8082) is visible on the LAN.** Deliberate LAN exposure of the internal services: `BIND_HOST=0.0.0.0`.
- **Allow-list in the proxy**: of GeoServer, nginx forwards only the three addresses the client needs — `/geoserver/baumradar/wms`, `/geoserver/baumradar/wfs` and the vector tiles under `/geoserver/gwc/service/tms/1.0.0/`. Everything else under `/geoserver` ends in a 403: administration (REST, web UI, login, tile-cache REST), preview and info pages, OGC API Features. Those services still exist — directly on the local GeoServer port. The one intended exception: `PUBLIC_OGC_API=true` in `.env` opens OGC API Features read-only; the web container's start script then generates the extra nginx rule and tells the client via `stack.json`, which only then names the service in its header.
- **Read-only WFS**: the loader sets the WFS service level to `BASIC`. Transactions are neither advertised nor accepted, not even with the admin password.
- **Crash brakes**: GraphHopper and Photon stop after three failed starts in a row and report the error in the status overlay instead of re-importing forever under `restart: unless-stopped`.

---

## Pitfalls (lessons learned)

Things only real operation revealed — documented because they teach something:

| Pitfall | Symptom | Cause & fix |
|---|---|---|
| **CQL BBOX axis order** | WFS query returns 0 zones although 918 exist | GeoServer reads `BBOX(geom, …)` as **lat,lon** for EPSG:4326. With an explicit CRS it is lon,lat: `BBOX(geom, minLon, minLat, maxLon, maxLat, 'EPSG:4326')` |
| **GraphHopper 10: mandatory parameter** | container stuck in a restart loop | `import.osm.ignored_highways` is **required** since GH 10 (for foot/bike: `motorway`) |
| **Photon 1.x: import drops data** | after importing several cities only the last one is searchable | every `photon import` **wipes** the existing index → merge all city dumps, import once |
| **Photon 1.x: CLI + bind** | "database not found" despite import; API unreachable from outside | new command syntax (`photon import` / `photon serve`) and default bind `127.0.0.1` → `-listen-ip 0.0.0.0` in the container |
| **Chunks are byte slices** | `gunzip` of a single chunk: "unexpected end of file" | the 50 MB chunks are slices of **one** gz file: concatenate binarily first, then decompress |
| **nginx + optional upstreams** | nginx refuses to start when `graphhopper`/`photon` (profile off) don't exist | `resolver 127.0.0.11` + upstream in a **variable** → DNS resolves per request, nginx always starts |
| **Opendatasoft export limit** | a city yields exactly 9,997/10,000 trees | `/exports/geojson` caps at `offset+limit>10000` → single-shot without paging (hit Dortmund *and* Basel) |
| **`jq`: context in function arguments** | `Cannot index array with string "id"` | in `$ids \| index(.id)`, `.id` is evaluated against `$ids` — **bind the id first**: `.id as $cid` |
| **PowerShell 5.1 reads BOM-less UTF-8 as ANSI** | `start.cmd` fails on a fresh machine with garbled parse errors (`lÃ¤uft`, "missing parenthesis"); later the same umlaut garbage appeared in the *generated* `.env` | `start.cmd` invokes *Windows PowerShell 5.1*, which reads BOM-less UTF-8 files in the ANSI codepage — and that cuts **both ways**: the `.ps1` itself (an em dash `E2 80 94` contains byte `0x94` = the cp1252 **curly quote**, terminating strings early) *and* anything the script reads via `Get-Content` and writes back (`.env.example` → `.env`). Fix: save the `.ps1` **with a UTF-8 BOM**, avoid typographic characters, and process file contents through **explicit .NET APIs** (`[IO.File]::ReadAllText/WriteAllText` with `UTF8Encoding`) instead of `Get-Content`/`Set-Content` defaults. (Sneaky: under pwsh 7 both work even without — you must test the `start.cmd` path.) |
| **Git `autocrlf` breaks container scripts** | `graph-builder` dies instantly: "exit 127" — with no further message | Git for Windows with `core.autocrlf=true` checks out shell scripts with **CRLF**; inside the Linux container the shebang becomes `bash\r` → interpreter "not found" = exit 127. (ZIP downloads are unaffected — only git checkouts!) Double protection: `.gitattributes` with `*.sh text eol=lf` **and** `sed -i 's/\r$//'` in the Dockerfile right after the `COPY`. |
| **Docker Desktop aborts long `compose up` waits** | After minutes: `request returned 500 Internal Server Error … dockerDesktopLinuxEngine` | Docker Desktop (Windows) occasionally throws internal errors while polling status over its pipe — especially during long one-shot jobs (PBF downloads). The **detached containers keep running**; only the CLI wait dies. Remedy: re-run the start script (idempotent) — and make **downloads atomic** (`.part` + `mv`, `curl -C -`) so an abort never leaves a half file that looks complete. |
| **osmium multi-extract gets shot by the OOM killer** | `graph-builder`: `Killed  osmium extract …` → exit **137** (= SIGKILL) — while it worked on the 96 GB dev PC | `osmium extract` keeps **a bitmap over the global node-ID space per extract** — measured 2.4 GB with the `simple` strategy and 4.1 GB with `complete_ways` (osmium 1.18, Germany file), *regardless of city size* (a city's IDs are scattered across the whole ID space by 20 years of OSM history). Many cities in one pass (measured: 4 cities = 15 GB) → dead even on 16 GB VMs. Fix: **one city per osmium run** (`EXTRACT_BATCH=1`, needs a Docker VM with a good 5 GB; raise on big machines). Rules of thumb: exit 137 almost always means "out of memory" — and "works on my machine" often just means "my RAM is bigger". |
| **A single data upstream is a SPOF** | `graph-builder` dies within seconds with exit **22** (= `curl -f`: HTTP ≥ 400) — the very same code ran fine elsewhere the day before | Geofabrik was having a bad day (measured live: homepage fine, PBF downloads returning broken 302s or connecting without ever answering) — and the download path knew **exactly one source**. Fix: a per-country **mirror cascade** (Geofabrik → GWDG resp. osm.fr, 3 rounds each) plus **stall detection** (`--speed-limit/--speed-time`: abort only below 10 KiB/s for 60 s — a total timeout would be wall-clock guessing again for multi-hour first downloads). Important: the `.part` resume must **never continue across sources** (sidecar note `.part.src`) — mirrors are not byte-identical, a mixed `.part` would be silently corrupt. Rule of thumb: anything with exactly one upstream fails exactly when you demo it. |
| **`restart: unless-stopped` + a crashing one-time import = infinite loop** | The overlay counts the cities up **again and again**, "running for 3 min" after 12 hours, SSDs glowing all night (~18 GB written **per round**) | The Photon import (one single, long Java run) crashed (cause: duplicates, see next row — first wrongly blamed on the heap), the container exited, and `restart: unless-stopped` dutifully started over. A one-shot step inside an always-restart container **must** have a crash counter: after 3 failed attempts the entrypoint now halts honestly (`sleep infinity`), the status names attempt and remedy, and changed settings reset the counter automatically (the import heap has been tunable via `.env` since). Rule of thumb: "running for 3 minutes" after 12 hours is not a clock — it's a roundabout. |
| **"It already deduplicates" — asserted, never verified** | The 19-city import dies after 4.35 M places: `version_conflict_engine_exception … 2911 failed items in bulk` — while every city imports fine on its own | City margins overlap on purpose (every file is self-contained — a place may live in several). The docs claimed "Photon deduplicates via the place_id" — **an assumption written down as fact**: Photon imports with `op_type=create`, every duplicate is a 409, and the whole import blows up. It surfaced only on the first real multi-city import — single-city tests *cannot* find this bug, because only the overlap creates it. Fix: dedup while merging in the entrypoint (jq splits batch lines, awk: first occurrence per `place_id` wins). Rule of thumb: whatever the docs claim about third-party behaviour is fiction until a test confirms it — and overlap features need overlap tests. |
| **`set -euo pipefail` + SIGPIPE = silent death** | `bash start.sh` on Linux: the prompt returns immediately, **zero output** (exit code 141) | Password generation read the endless `/dev/urandom` through `tr` and cut with `head -c 24`: `head` closes the pipe after 24 chars, `tr` dies of **SIGPIPE** (128+13 = 141), `pipefail` turns that into a pipeline failure and `set -e` aborts — **before the first message**. Of all things, the robustness flags made the bug invisible; it surfaced only on the very first Linux run of the script (Windows uses `start.ps1`). Fix: read a finite amount (`head -c 512 /dev/urandom \| tr -dc …`) and trim **in bash** (`${raw:0:24}`) — every consumer now reads to EOF, nobody closes early. Plus a banner as the very first line, so the script can never again die *completely* silent. Rule of thumb: exit 141 with no output = SIGPIPE under `pipefail` — `head`/`grep -m`/`… \| true` downstream of infinite sources are the usual suspects. |
| **A security claim nobody measured** | For months this document said "the web client forwards read-only services only (no admin access, no WFS-T)" — in fact GeoServer's REST administration, web UI, login and info pages were reachable through the public address | nginx forwarded `location /geoserver/` **wholesale**, which made binding the GeoServer port to `127.0.0.1` pointless; the only barrier was the admin password. The claim had never been measured. Fix: an **allow-list** instead of pass-through (only the three client addresses), WFS set to `BASIC`. A deny-list would not have been enough: GeoServer matches paths case-insensitively (`/REST/` works like `/rest/`) and ships more pages than one thinks to list. Rule of thumb: a reverse proxy that forwards a whole prefix publishes everything the service behind it can do — not just what your own client uses. |
| **nginx: a `;` in a regex ends the directive** | web container in a restart loop: `directive "location" has no opening "{"` | A `location ~ …([/;]\|$)` without quotes — nginx reads the `;` as the end of the directive. Patterns with special characters belong in quotes. Caught locally; on the server the whole site would have gone down. Rule of thumb: always run `nginx -t` inside the built container before rolling out proxy rules. |
| **A service nobody watches ages unnoticed** | GraphHopper 10.0 was publicly reachable while a critical vulnerability had been known for two months: unauthenticated code execution through the `custom_model` of a routing request (GHSA-mg8w-mq9r-f9c6, affecting 3.0 to 11.0) — the very feature the client uses to avoid allergy zones | It only surfaced because an update plan looked up every version. Fix: GraphHopper 11.1. Rule of thumb: every component reachable from the network needs someone who reads its security advisories — "it runs" says nothing about security. |
| **GraphHopper 11: sorting step + incomplete ways** | After the update to 11.1 the container builds the graph, dies and starts over — 42 rounds before anyone looked: `ArrayIndexOutOfBoundsException: Index -1` in `sortEdges` | GraphHopper 11 sorts the graph after the import. That step crashes when ways reference nodes missing from the file (GraphHopper issue #3409, fixed for 12.0) — and `osmium extract -s simple` leaves exactly such ways at the edges of the city extracts. GraphHopper 10 silently tolerated them. First fix: `graph.sort: false`, plus a crash brake in the entrypoint. Final fix: cutting the island with complete ways (`-s complete_ways`: 0 instead of 256,474 missing nodes); since then sorting is back on. The local test had run with **one** city and found nothing; five cities did not trigger it either. Rule of thumb: a test on a slice of the data proves nothing about the whole — anything that rebuilds the graph gets built with all cities before rollout. |
| **The island was missing the route networks** | After switching the extract strategy, 24 of 155 comparison routes change — although nothing about GraphHopper changed | `osmium extract -s simple` not only leaves ways incomplete at the edges, it also drops relations: the old island lacked 14,028 relations, among them 1,291 hiking and cycling routes for ways it did contain. GraphHopper derives a way's priority from such route relations — so the same way carried different priority values (bike priority 1.5 did not occur in the old graph at all). `complete_ways` includes the relations together with their parent relations. Sorting itself changes no route (155 of 155 identical), nor does the move from Java 21 to 25. Rule of thumb: two changes in one experiment cannot be interpreted — only the fourth run (new island **without** sorting) showed where the differences came from. |
| **PostgreSQL 18: the data directory moves** | After changing the image tag everything works — until the next `docker compose down` + `up`: database empty | Up to PostgreSQL 17 the image keeps its data directory at `/var/lib/postgresql/data`, from 18 on it is version-specific at `/var/lib/postgresql/18/docker`; the image now declares `/var/lib/postgresql` as the volume. Keeping the old mount target writes the data into an anonymous volume. Fix: mount the parent directory — and give the volume a new name (`pgdata18`), because PostgreSQL will not start on another major version's data directory. The old volume stays as a way back; the database itself is rebuilt by the loader from the signed city files in under a minute (same content: table checksums compared). |
| **Photon: a version change is a one-way street** | Back to the old Photon version: the container restarts every few seconds, `cannot downgrade a node from version [3.8.0] to version [3.7.0]` | Photon 1.3.0 opens the index of 1.2.1 without a re-import and returns the same hits — but restamps it to the bundled OpenSearch version. The older version can no longer read it afterwards. Fix: the entrypoint records in `index_photon_version` which version opened the index last; if the image is older, it rebuilds the index instead of trying in vain to open it. The search service also got a crash brake (so far only the import had one): after three failed starts in a row the container stays put and reports the error in the status overlay. Rule of thumb: before an update, check whether there is a way back — not only whether the way forward works. |
| **Tiles that outlive the import** | After a data update the browser view keeps showing the old state in the overview while the server view already shows the new one | GeoServer's tile cache (GeoWebCache) keeps finished tiles indefinitely and learns nothing about an import into the database. Noticed while comparing fixed requests: the city-points tile stayed at 126 bytes instead of 1,519 after importing 29 more cities. Trees and zones did not stand out because their cache was emptied on every loader run anyway — presumably a side effect of the loader re-setting their style (not verified). Fix: the loader empties the cache of all six tile layers whenever a run imported at least one city (`/gwc/rest/masstruncate`) and leaves it alone otherwise. Verifiable via the response header `geowebcache-cache-result: HIT` or `MISS`. |
| **MapLibre 6: the worker does not arrive by itself** | The browser view shows the base map but not a single tree — without any error message in the app | MapLibre 6 ships its worker as a separate file (`maplibre-gl-worker.mjs`). Two things must be right, and each on its own leaves the map silently empty: **(1)** in bundled projects MapLibre cannot find the file itself — it is shipped as an asset (`angular.json`) and announced via `setWorkerUrl()` (as the migration guide says; our first attempt at v6 lacked exactly that, and we stayed on v5). **(2)** nginx does not know the `.mjs` extension and serves `application/octet-stream`; browsers refuse module scripts with the wrong type (`Failed to load module script … non-JavaScript MIME type`) → a dedicated `location` with `text/javascript`. While testing, the browser cache added to it by keeping the file with the wrong type. Rule of thumb: "raster there, vector gone, no error message" with MapLibre almost always means the worker did not arrive — the browser console says why. |
| **A test that never ran** | `mvn test -Pit` reported "BUILD SUCCESS" for years — the integration test against PostGIS was never part of it | Three layers on top of each other: Surefire only sees `*Test` classes by default (not `*IT`); an empty `<excludedGroups/>` in the profile does not lift the exclusion; and when the test finally started, Testcontainers 1.19 could no longer find Docker Engine 29 and the test itself had a bug nobody could ever see. It only surfaced because the number of tests run was the same with and without the profile. Rule of thumb: "green" only proves something if you know **how many** tests ran — a test that does not run cannot fail. |
| **The popup that depended on the zoom** | The same tree showed different details depending on zoom level and view: sometimes six neighbouring trees, sometimes no tree at all, and a random one of several zones | Each view showed whatever its query happened to return. The server view fetched up to six trees within 10 pixels (60 m at low zoom — the clicked tree could even be missing). The browser view only hit trees exactly under the pointer (a circle of 2.5–5 pixels). And of all zones at the spot only the first in the list made it into the popup. Now one shared rule applies (`popup-pick.ts`): the single nearest tree within the catch radius, the zone of its own genus, all other zones as one hint line — looked up at the tree's location, not at the click point. The browser view asks the server for this as well (`popup-query.ts`) although the data is in its tiles: at low zoom tiles carry rounded positions and simplified zone outlines, and the same Vienna tree yielded 22 instead of 23 further zones from them. For the same reason the tree query uses WFS rather than WMS GetFeatureInfo: GetFeatureInfo rounds positions depending on scale (the same tree sat 0.38 m away at zoom 14–16 from where it was at zoom 17–19). Zoomed out further than zoom 14 a click no longer picks a single tree and only shows the zones. Side finding: in a CQL filter GeoServer reads a point as (lat lon) under WFS 2.0.0 and as (lon lat) under 1.0.0 — the wrong order silently returns 0 hits. |
| **A graph cache belongs to one version** | GraphHopper 11.1 will not start on a cache built by 10.0: `Unexpected version for 'edges'. Got: 23, expected: 24` | The cache format changes between major versions. The entrypoint therefore keeps a version stamp next to the cache and discards a foreign cache itself. Rehearsed before rollout — this case went smoothly on the server. |

---

## Version status (December 2026)

In December 2026 every component was brought to its newest sustainable version, one at a time
and each checked against a recorded "before" picture. The sections below tell the larger
changes in detail.

| Component | before | now | Note |
|---|---|---|---|
| GraphHopper | 10.0 | **11.1** | security release (vulnerability up to 11.0), see pitfalls |
| GeoServer | 3.0.0 | **3.0.2** | patch release, data directory carried over unchanged |
| PostgreSQL / PostGIS | 17 / 3.5 | **18 / 3.7** | new volume `pgdata18`, re-import |
| Photon | 1.2.1 | **1.3.0** | opens the old index, but with no way back |
| Java (GraphHopper, Photon) | 21 | **25** | the loader already ran on 25 |
| graph-builder | Debian 12, osmium 1.15 | **Debian 13, osmium 1.18** | island with complete ways |
| nginx | 1.27 | **1.30** (stable) | |
| Node (build only) | 24.18 | **26.15** | build output byte-identical |
| Angular | 22.0 | **22.3** | |
| OpenLayers | 10.9 | **10.11** | |
| MapLibre GL | 5.24 | **6.22** | worker as a separate file, WebGL2 required |
| vitest / jsdom | 4.1 / 28.1 | **5.1 / 31.2** | tests only |
| Maven (build) | 3.9 | **3.10** | |
| Jackson | 2.17 | **3.3** | new coordinates `tools.jackson.core` |
| SLF4J / JUnit / Testcontainers | 1.7 / 5.10 / 1.19 | **2.0 / 6.1 / 2.0** | Testcontainers 2 finds Docker 29 again |

Deliberately not at the newest version: **TypeScript** stays on 6.0 because Angular 22.3 only
allows `>=6.0 <6.1`; **PostgreSQL 19** is only a few weeks old and the image maintainer still
recommends 18 for production; **Java 27** is not an LTS release.

---

## Version change: the data-holding services (December 2026)

Four changes in one round — PostgreSQL 17 → 18 (PostGIS 3.5 → 3.7), the graph-builder on
Debian 13 with complete ways, GraphHopper and Photon on Java 25, Photon 1.2.1 → 1.3.0.
Each was checked on its own and, unlike the move to GraphHopper 11.1, **with all 31 cities**.

| What | Before → after | Measured |
|---|---|---|
| Database | PostgreSQL 17.5 / PostGIS 3.5 → 18.7 / 3.7, new volume `pgdata18` | re-import of all cities in 38 s; trees, statistics and grid cells identical in content (checksums), zones equal to 7 decimal places |
| Island | `osmium` 1.15 `-s simple` → 1.18 `-s complete_ways` | missing nodes in ways: 256,474 → 0; file +1.8 %; memory per run 2.4 → 4.1 GB |
| Routing | `graph.sort: false` → `true`, Java 21 → 25 | old island with sorting: crash after 55 s (the failure of the first rollout, now reproduced); new island: graph build in about 100 s; sorting and Java change none of 155 comparison routes, the new island changes 24 (see pitfalls) |
| Search | Photon 1.2.1 → 1.3.0, Java 21 → 25 | opens the existing index without re-import (full index: 4 s); 18 of 20 queries identical, 2 return the same hits in a different order |

The ways back differ in quality: the old database volume stays untouched, the graph-builder
can rebuild the old island from the cached country files at any time — only Photon knows no
way back other than a re-import (about 20 minutes for all cities on the development PC).

---

## Version change: GraphHopper 10.0 → 11.1 (December 2026)

The trigger was a critical security vulnerability (see pitfalls), not a wish for something new.
Neither the client nor the profiles in `config.yml` needed changing: six comparison routes
(on foot and by bike, without avoidance and with two avoidance strengths) are identical under
10.0 and 11.1 in distance, time and geometry.

The update still had to bring three things: the **version stamp** for the graph cache (11.1
cannot read a 10.0 cache), **`graph.sort: false`** (the new sorting step cannot cope with our
island cut by `osmium extract -s simple`) and the **crash brake**. The island is now built
with complete ways and sorting is back on (see the section above).

---

## Version change: GeoServer 2.28.4 → 3.0.0 (August 2026)

It took **one line** — `GEOSERVER_VERSION` in `.env`. Neither the loader nor the client
nor nginx had to be touched: outwards we speak standards (WMS 1.3.0, WFS 2.0, OGC API
Features, MVT), the GeoServer configuration is written by the loader via REST anyway, and
the data lives in PostGIS, not in GeoServer. What changed internally — Spring 7, Jakarta
EE, GeoTools 35, GeoWebCache 2.0, ImageN instead of JAI — is invisible to us.

**Measured, not assumed:** let 2.28.0 create and provision the data directory, swap the
container, start 3.0.0 on the same volume → 9 layers, 6 tile layers, byte-identical
responses on WMS, WFS, OGC API and MVT, no migration in the log
(`security migration check … 2.6 (previous was 2.6)`). The data directory format is
unchanged from 2.28.

**The one pitfall was picking the version.** In the OSGeo registry, `<branch>.x` means
**nightly snapshot**, not "latest patch release": `3.0.x` is `3.0.0-SNAPSHOT` (same digest
as `nightly`), `3.1.x` is `3.1-SNAPSHOT` of a version that does not exist yet — the
GeoServer repository does not even have a `3.1.x` branch. Hence the hard pin to `3.0.0`;
`3.0-latest` would follow patch releases automatically, and `2.28.4` is the way back.

**Without containers this looks different:** 3.0 requires Jakarta EE Servlet 6.1 and thus
**Tomcat 11** (10.1 is not enough — it only ships Servlet 6.0). The image settles that;
on a grown Tomcat 9 server it is the actual work.

---

## Related documents

- [Building the WebGIS from scratch](webgis_bootstrap_en.md) — from-scratch guide: what to download where, how the seven containers are wired, verification per phase
- [Glossary](glossary_en.md) — every term, service and standard used here, explained
- [`webgis/README.md`](../webgis/README.md) — quick start, service table, configuration
- [Backend / data-processor](backend_architecture_en.md) — the producing side of the pipeline (incl. GeocoderCutter)
- [Data structure & third party](data_structure_en.md) — `catalog.json`, database schema, building your own consumers
- [App architecture](app_architecture_en.md) — the Android side of the same datasets

**Diagrams for this document:** [data flow](architecture/08_webgis_architecture.png) · [routing & geocoding](architecture/09_webgis_route_geocoding.png) · [layers in classic terms](architecture/10_webgis_layers_en.png) · [client class structure](architecture/11_webgis_client_classes_en.png) — sources as `.puml` in the same folder.
