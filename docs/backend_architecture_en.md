# Backend Architecture (Data-Processor)

The Baumradar backend is a **Java project** (`data-processor` module) that acts as a data pipeline. It aggregates public tree cadastre data (Open Data) from various cities, normalizes it, computes spatial geofence clusters, and exports the result as cryptographically signed SQLite databases.

**As of December 2026:** 31 cities from 24 provider classes, about 2.86 M trees.

---

## Package Structure

```
org.viennatools.mafue.baumradar.dataprocessor
├── Main.java                    # Entry point: reads the arguments, selects the cities
├── Pipeline.java                # The actual workflow: process cities in parallel, build the catalog
├── PipelineListener.java        # Progress callbacks (console: none, web UI: live)
├── WebServer.java               # Local web UI (JDK HttpServer, port 8420)
├── models/
│   ├── TreeRecord.java          # Data class: id, cityId, latitude, longitude, genusDe, genusEn, speciesDe, speciesEn
│   └── GeofenceRecord.java      # Data class: id, cityId, latitude, longitude, radius, count, genusDe
├── providers/
│   ├── CityProvider.java             # Interface: getCityId(), getName(), getCountry(), getBoundingBox(), processData()
│   ├── AbstractGeoJsonProvider.java  # Base for GeoJSON sources (paging, retry on failure, ZIP)
│   ├── AbstractGmlProvider.java      # Base for WFS sources that only deliver GML (StAX, no extra library)
│   ├── AbstractCsvProvider.java      # Base for CSV sources (line-by-line parsing, header mapping)
│   ├── AbstractXlsxProvider.java     # Base for XLSX sources (e.g. Innsbruck)
│   ├── austria/
│   │   ├── ViennaProvider.java       # Vienna: CSV export of the WFS (data.wien.gv.at)
│   │   ├── LinzProvider.java         # Linz: CSV with semicolons and decimal commas
│   │   ├── InnsbruckProvider.java    # Innsbruck: XLSX (data.gv.at)
│   │   └── GrazProvider.java         # Graz: ArcGIS REST, paged GeoJSON (WGS84)
│   ├── germany/
│   │   ├── BerlinProvider.java       # Berlin: WFS with two layers (street and park trees)
│   │   ├── HamburgProvider.java      # Hamburg: ZIP containing GeoJSON (WGS84)
│   │   ├── FreiburgProvider.java     # Freiburg: WFS GeoJSON, paged
│   │   ├── DortmundProvider.java     # Dortmund: GeoJSON in one request (Opendatasoft, otherwise capped at 10,000)
│   │   ├── RostockProvider.java      # Rostock: one GeoJSON file (German and botanical names ready-made)
│   │   ├── WuerzburgProvider.java    # Würzburg: GeoJSON in one request (Opendatasoft)
│   │   ├── LeipzigProvider.java      # Leipzig: WFS GeoJSON, UTM 33N → WGS84
│   │   ├── FrankfurtProvider.java    # Frankfurt am Main: CSV, UTM 32N → WGS84
│   │   ├── KoelnProvider.java        # Cologne: WFS GeoJSON in large pages, UTM 32N → WGS84
│   │   ├── StuttgartProvider.java    # Stuttgart: GeoServer WFS, GeoJSON in WGS84
│   │   ├── GelsenkirchenProvider.java # Gelsenkirchen: ArcGIS REST, Esri JSON (attributes / geometry.x,y)
│   │   ├── BonnProvider.java         # Bonn: one GeoJSON file (WGS84)
│   │   ├── WeselProvider.java        # Wesel: one GeoJSON file (WGS84)
│   │   ├── KrznProvider.java         # Lower Rhine (KRZN WFS): ONE class for eight cities, UTM 32N → WGS84
│   │   └── KrznGmlProvider.java      # Viersen: the same service via GML (its GeoJSON output fails)
│   └── switzerland/
│       ├── ZurichProvider.java       # Zurich: WFS GeoJSON, paged
│       ├── BaselProvider.java        # Basel: GeoJSON in one request (Opendatasoft)
│       ├── ZugProvider.java          # Zug: one GeoJSON file (WGS84)
│       ├── LuzernProvider.java       # Lucerne: ArcGIS WFS, GeoJSON in one request (WGS84)
│       └── WinterthurProvider.java   # Winterthur: WFS with GML, national coordinates LV95 → WGS84
└── utils/
    ├── DatabaseExporter.java    # SQLite creation: tables, batch inserts, content fingerprint (dataVersion)
    ├── GeofenceClusterer.java   # Groups trees of one genus into zones (two passes)
    ├── CatalogBuilder.java      # Generates catalog.json; cities not processed keep their state
    ├── CryptoManager.java       # Ed25519 key management (load/generate), signature creation
    ├── Chunks.java              # Splits files over 50 MB into numbered parts
    ├── Staging.java             # Work folder: builds next to the published files, swaps the finished set in
    ├── GeocoderCutter.java      # Cuts the per-city address data out of the Photon planet dump
    ├── Translator.java          # DE↔EN genus dict + Latin→German (germanGenusFromLatin)
    ├── CultivarNormalizer.java  # Species names, layer 1: unify cultivar spellings by rule
    ├── SpeciesAliasTable.java   # Species names, layer 2: curated table species → German name
    ├── HarmonizationReport.java # Species names, layer 3: work list of diverging spellings
    ├── UtmConverter.java        # UTM zone 32N/33N → WGS84
    ├── SwissConverter.java      # Swiss national coordinates LV95 (EPSG:2056) → WGS84
    ├── XlsxReader.java          # Lean XLSX parser (JDK zip + StAX, no dependency)
    └── Text.java                # Small text helpers (empty values, whitespace)
```

The eight cities of `KrznProvider` are Krefeld, Moers, Kleve, Emmerich am Rhein, Xanten, Issum, Schwalmtal and Bedburg-Hau: one open WFS carries one layer per municipality with the same structure, so a single class suffices, registered eight times in `Main` with city, layer and extent.

![Backend Class Diagram](architecture/05_backend_classes.png)

---

## Running

The data processor runs via Gradle from the project folder (on Windows `gradlew.bat` instead of `./gradlew`):

```
./gradlew :data-processor:run                              # all cities
./gradlew :data-processor:run --args="basel dortmund"      # only these cities
./gradlew :data-processor:run --args="--ui"                # web UI instead of an immediate run
./gradlew :data-processor:run --args="--geocoder wien"     # trees AND address data for Vienna
./gradlew :data-processor:run --args="--geocoder-only wien" # address data only
```

- **Without arguments** all cities are processed.
- **City ids** (lower case, separated by spaces or commas) restrict the run. An unknown id aborts the run with a list of the known ids before anything is written.
- **`--ui`** opens a local page in the browser (`http://localhost:8420`): tick cities, optionally enter a different source address per city, include address data, start. Per-city progress appears live. After the run the data processor writes a summary as `last_run.html` into the project folder and exits. The environment variable `BAUMRADAR_NO_BROWSER` suppresses opening the browser.

---

## Pipeline Workflow (Pipeline.java)

![Data Ingestion Workflow](architecture/02_data_ingestion.png)

`Main` only decides **which** cities run; the workflow itself lives in `Pipeline.run()`. Console and web UI call the same method.

### Step 1: Cryptographic Setup
```
CryptoManager.loadOrGenerateKeyPair(privFile, pubFile)
```
If an Ed25519 key pair already exists on disk (`private_key.b64`, `public_key.b64`), it is loaded. Otherwise, a new pair is generated and saved. The private key **never** leaves the backend; only the public key is committed.

### Step 2: Parallel City Processing
The selected `CityProvider` instances are processed simultaneously via `ExecutorService` (thread pool). Each city is built in a work folder of its own (`docs/data/.staging/<city>/`) and replaces its published files only at the very end, once archive and signature are complete. If a city fails before that – while downloading, reading, compressing or signing – the others carry on and its last published files stay in place unchanged. The work folder, including the raw database (`<city>.db`), is removed in every case. Per city:

1. **Download & Parse**: Depending on the base class:
   - `AbstractGeoJsonProvider`: GeoJSON, optionally paged (the ArcGIS service of Graz, for instance, returns at most 2000 features per request) and from a ZIP. Each page is read completely **before** anything goes into the database. A failing page gets up to six attempts; if all fail, the city aborts rather than continuing with incomplete data.
   - `AbstractGmlProvider`: the same for WFS services that only deliver GML. Read as a stream (StAX), independent of the service's namespaces.
   - `AbstractCsvProvider`: line-by-line parsing with a configurable delimiter (`getSplitRegex()`). The header row is analysed via `processHeaders()`.
   - `AbstractXlsxProvider`: reads the first worksheet through the project's own `XlsxReader`.

   All four base classes abort if **not a single tree** was read in the end. That way an outage of the source never publishes an empty database.

2. **Normalization**:
   - **Genus:** `Translator.germanGenusFromLatin()` derives the German genus from the botanical name, `translateGenus()` supplies the English one.
   - **Coordinates:** Most sources deliver WGS84. `UtmConverter` converts UTM (zone 32N: Frankfurt, Cologne, Lower Rhine; zone 33N: Leipzig), `SwissConverter` the Swiss national coordinates of Winterthur.
   - **Species names** in three layers, while writing to the database: `CultivarNormalizer` unifies cultivar spellings by rule and repairs broken umlauts; `SpeciesAliasTable` inserts the uniform German species name from a curated table; `HarmonizationReport` collects which spellings collapsed into one and finally writes `harmonization_report.txt` into the project folder – the work list for maintaining the table.

3. **Geofence Clustering** (`GeofenceClusterer`), in two passes:
   - **Grid:** Trees of the same genus in the same cell of a 0.001° grid (about 100 m) form a group.
   - **Merge:** Neighbouring groups of the same genus (the eight surrounding cells) are united as long as the result reaches no further than 150 m from its centre. This removes zones that would only be separate because of a grid boundary.
   - **Centre:** arithmetic mean of all tree coordinates of the zone.
   - **Radius:** the zone's actual extent from the centre plus a 20 m safety margin, at least 50 m. A single tree thus gets 50 m; across all cities the radii range from 50 to 170 m.

4. **SQLite Export**: `DatabaseExporter` creates a SQLite database with pragmas tuned for speed (`journal_mode=OFF`, `synchronous=0`, `cache_size=100000`) and writes data in batches of 5000 into the `trees` and `geofences` tables.

5. **Content fingerprint (`dataVersion`)**: While writing, a 16-character value is computed over position, genus, species and number of all trees. Order and tree ids deliberately do **not** enter – some sources provide no permanent ids. So the value only changes when the data changes, and that is how app and WebGIS tell whether a city has to be reloaded.

6. **GZIP Compression**: The finished `.db` file is compressed as `.db.gz` in the work folder.

7. **Signing**: `CryptoManager.signFile()` creates an Ed25519 signature (`.db.gz.sig`) covering the entire compressed file.

8. **Chunking** (if > 50MB): The `.db.gz` is split into 50MB chunks (`.001`, `.002`, ...). The original file is deleted, the signature remains – it applies to the reassembled file. At present no city database is that large.

9. **Swapping in** (`Staging.publish()`): The city's files published so far (archive, signature, chunks) move into a backup folder and the new ones take their place. This also removes the old chunks of a city that has shrunk below the 50 MB limit again. Archive and signature are two files, so the swap is a short series of renames rather than one single step: if one of them fails, the ones already done are undone and the old state is back. Only after the swap does the catalog take over the new `dataVersion`.

### Step 3: Address Data (only with `--geocoder`)
`GeocoderCutter` cuts the places of each selected city out of the official Photon planet dump (about 26 GB, downloaded on demand and kept unversioned in the `geocoder/` folder) in a single pass: city extent plus a 15 km margin. The result is one file `geocoder_<city>.jsonl.gz` per city that Photon can import directly – signed and split above 50 MB like the tree databases. This, too, happens in a work folder, and each city is swapped in only once its file and signature are finished; if the pass breaks off, every city keeps the address data it had. A failure in this step does not abort the run; the tree data is already finished by then.

### Step 4: Catalog Generation
`CatalogBuilder.build()` always writes `catalog.json` over **all** cities that have files on disk – not only the ones just processed. Cities that were not part of this run keep their files and their `dataVersion` from the previous catalog. A run for a single city therefore leaves the others untouched. The catalog is first written completely to a neighbouring file and then moved into place, so an interrupted write does not leave half a catalog behind.

An entry looks like this (Vienna, December 2026):
```json
{
  "id": "wien",
  "name": "Wien",
  "country": "Österreich",
  "boundingBox": [48.11, 16.16, 48.33, 16.58],
  "dbUrl": "https://raw.githubusercontent.com/.../wien.db.gz",
  "sigUrl": "https://raw.githubusercontent.com/.../wien.db.gz.sig",
  "geocoderUrl": "https://raw.githubusercontent.com/.../geocoder_wien.jsonl.gz",
  "geocoderUrlChunks": ["...geocoder_wien.jsonl.gz.001", "...geocoder_wien.jsonl.gz.002"],
  "geocoderSigUrl": "https://raw.githubusercontent.com/.../geocoder_wien.jsonl.gz.sig",
  "geocoderVersion": "76dbfd0a899df4cb",
  "dataVersion": "fd59e7114df7b351"
}
```
The `boundingBox` is ordered `[minLat, minLon, maxLat, maxLon]`. If a tree database is chunked, `dbUrlChunks` is added. All fields are explained in [Data Structure & 3rd-Party Usage](data_structure_en.md).

![System Architecture Overview](architecture/01_system_architecture.png)

---

## Adding a New City Provider

1. Create a new class (e.g., `MunichProvider`) in the appropriate country package. It extends the base class matching the source format: `AbstractGeoJsonProvider`, `AbstractGmlProvider`, `AbstractCsvProvider` or `AbstractXlsxProvider`.
2. Implement `getCityId()`, `getName()`, `getCountry()`, `getBoundingBox()` (order `[minLat, minLon, maxLat, maxLon]`) and the method that turns one record into a `TreeRecord`: `mapFeatureToTree()`, `mapFeature()` or `mapRowToTree()`. If the source does not deliver WGS84 coordinates, convert them there with `UtmConverter` or `SwissConverter`.
3. Register the provider in `Main.allProviders()`.
4. Run only the new city: `./gradlew :data-processor:run --args="muenchen"`. It is processed, signed and added to the catalog; all other cities stay as they are.
5. For the address search in the WebGIS the city additionally needs its address data: the same run with `--geocoder`.

---

## Tests

```
./gradlew :data-processor:test
```

25 test classes (JUnit 4) cover the provider base classes with sample data, plus clustering, coordinate conversion, signing, catalog, species-name harmonization, the geocoder cut, swapping finished files in (including the undo after a failure) and the pipeline's behaviour when a city aborts early (empty source) or late (signing fails). The tests need no network.

---

## Dependencies

The data processor is built for **Java 21**. Versions live in `data-processor/build.gradle.kts`.

| Library | Purpose |
|---|---|
| Jackson (Core + Databind) | GeoJSON parsing |
| SQLite JDBC | Database creation |
| BouncyCastle | Ed25519 cryptography |
| zstd-jni | Unpacking the Photon planet dump (the JDK has no Zstandard) |
| SLF4J + Logback | Logging |
| JUnit 4 | Tests |

Deliberately done **without** a library: XLSX (`XlsxReader`), GML (StAX from the JDK), the web UI (`com.sun.net.httpserver`) and the coordinate conversion.

[Back to Start](../README_en.md) | [Deutsche Version](backend_architecture.md)
