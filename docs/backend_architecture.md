# Backend Architektur (Data-Processor)

Das Backend von Baumradar ist ein **Java-Projekt** (`data-processor` Modul), das als Datenpipeline fungiert. Es aggregiert öffentliche Baumkataster-Daten (Open Data) von verschiedenen Städten, normalisiert sie, berechnet räumliche Geofence-Cluster und exportiert das Ergebnis als kryptografisch signierte SQLite-Datenbanken.

**Stand Dezember 2026:** 31 Städte aus 24 Provider-Klassen, rund 2,86 Mio. Bäume.

---

## Paketstruktur

```
org.viennatools.mafue.baumradar.dataprocessor
├── Main.java                    # Einstiegspunkt: liest die Argumente, wählt die Städte aus
├── Pipeline.java                # Der eigentliche Ablauf: Städte parallel verarbeiten, Katalog bauen
├── PipelineListener.java        # Rückmeldungen über den Fortschritt (Konsole: keine, Web-Oberfläche: live)
├── WebServer.java               # Lokale Web-Oberfläche (JDK-HttpServer, Port 8420)
├── models/
│   ├── TreeRecord.java          # Datenklasse: id, cityId, latitude, longitude, genusDe, genusEn, speciesDe, speciesEn
│   └── GeofenceRecord.java      # Datenklasse: id, cityId, latitude, longitude, radius, count, genusDe
├── providers/
│   ├── CityProvider.java             # Interface: getCityId(), getName(), getCountry(), getBoundingBox(), processData()
│   ├── AbstractGeoJsonProvider.java  # Basis für GeoJSON-Quellen (Seitenweise, Wiederholung bei Fehlern, ZIP)
│   ├── AbstractGmlProvider.java      # Basis für WFS-Quellen, die nur GML liefern (StAX, ohne Zusatzbibliothek)
│   ├── AbstractCsvProvider.java      # Basis für CSV-Quellen (zeilenweises Parsing, Header-Mapping)
│   ├── AbstractXlsxProvider.java     # Basis für XLSX-Quellen (z.B. Innsbruck)
│   ├── austria/
│   │   ├── ViennaProvider.java       # Wien: CSV-Export des WFS (data.wien.gv.at)
│   │   ├── LinzProvider.java         # Linz: CSV mit Semikolon und Dezimalkomma
│   │   ├── InnsbruckProvider.java    # Innsbruck: XLSX (data.gv.at)
│   │   └── GrazProvider.java         # Graz: ArcGIS REST, seitenweise GeoJSON (WGS84)
│   ├── germany/
│   │   ├── BerlinProvider.java       # Berlin: WFS mit zwei Ebenen (Straßen- und Anlagenbäume)
│   │   ├── HamburgProvider.java      # Hamburg: ZIP mit GeoJSON (WGS84)
│   │   ├── FreiburgProvider.java     # Freiburg: WFS-GeoJSON, seitenweise
│   │   ├── DortmundProvider.java     # Dortmund: GeoJSON in einem Abruf (Opendatasoft, sonst 10.000er-Grenze)
│   │   ├── RostockProvider.java      # Rostock: eine GeoJSON-Datei (deutsche und botanische Namen fertig geliefert)
│   │   ├── WuerzburgProvider.java    # Würzburg: GeoJSON in einem Abruf (Opendatasoft)
│   │   ├── LeipzigProvider.java      # Leipzig: WFS-GeoJSON, UTM 33N → WGS84
│   │   ├── FrankfurtProvider.java    # Frankfurt am Main: CSV, UTM 32N → WGS84
│   │   ├── KoelnProvider.java        # Köln: WFS-GeoJSON in großen Seiten, UTM 32N → WGS84
│   │   ├── StuttgartProvider.java    # Stuttgart: GeoServer-WFS, GeoJSON in WGS84
│   │   ├── GelsenkirchenProvider.java # Gelsenkirchen: ArcGIS REST, Esri-JSON (attributes / geometry.x,y)
│   │   ├── BonnProvider.java         # Bonn: eine GeoJSON-Datei (WGS84)
│   │   ├── WeselProvider.java        # Wesel: eine GeoJSON-Datei (WGS84)
│   │   ├── KrznProvider.java         # Niederrhein (KRZN-WFS): EINE Klasse für acht Städte, UTM 32N → WGS84
│   │   └── KrznGmlProvider.java      # Viersen: derselbe Dienst über GML (dessen GeoJSON-Ausgabe scheitert)
│   └── switzerland/
│       ├── ZurichProvider.java       # Zürich: WFS-GeoJSON, seitenweise
│       ├── BaselProvider.java        # Basel: GeoJSON in einem Abruf (Opendatasoft)
│       ├── ZugProvider.java          # Zug: eine GeoJSON-Datei (WGS84)
│       ├── LuzernProvider.java       # Luzern: ArcGIS-WFS, GeoJSON in einem Abruf (WGS84)
│       └── WinterthurProvider.java   # Winterthur: WFS mit GML, Landeskoordinaten LV95 → WGS84
└── utils/
    ├── DatabaseExporter.java    # SQLite-Erzeugung: Tabellen, Batch-Inserts, Inhalts-Fingerabdruck (dataVersion)
    ├── GeofenceClusterer.java   # Fasst Bäume einer Gattung zu Zonen zusammen (zwei Durchgänge)
    ├── CatalogBuilder.java      # Erzeugt catalog.json; nicht verarbeitete Städte behalten ihren Stand
    ├── CryptoManager.java       # Ed25519-Schlüsselverwaltung (laden/generieren), Signatur-Erzeugung
    ├── Chunks.java              # Teilt Dateien über 50 MB in nummerierte Stücke
    ├── Staging.java             # Arbeitsordner: baut neben den veröffentlichten Dateien, setzt den fertigen Satz ein
    ├── GeocoderCutter.java      # Schneidet die Adressdaten je Stadt aus dem Photon-Planet-Dump
    ├── Translator.java          # DE↔EN-Gattungen + Latein→Deutsch (germanGenusFromLatin)
    ├── CultivarNormalizer.java  # Artnamen, Schicht 1: Schreibweisen von Sorten per Regel vereinheitlichen
    ├── SpeciesAliasTable.java   # Artnamen, Schicht 2: gepflegte Tabelle Art → deutscher Name
    ├── HarmonizationReport.java # Artnamen, Schicht 3: Arbeitsliste abweichender Schreibweisen
    ├── UtmConverter.java        # UTM Zone 32N/33N → WGS84
    ├── SwissConverter.java      # Schweizer Landeskoordinaten LV95 (EPSG:2056) → WGS84
    ├── XlsxReader.java          # Schlanker XLSX-Parser (JDK zip + StAX, keine Abhängigkeit)
    └── Text.java                # Kleine Texthelfer (leere Werte, Leerzeichen)
```

Die acht Städte des `KrznProvider` sind Krefeld, Moers, Kleve, Emmerich am Rhein, Xanten, Issum, Schwalmtal und Bedburg-Hau: Ein offener WFS führt je Kommune eine Ebene mit gleichem Aufbau, deshalb genügt eine Klasse, die in `Main` achtmal mit Stadt, Ebene und Ausschnitt angemeldet wird.

![Klassen-Diagramm Backend](architecture/05_backend_classes.png)

---

## Starten

Der Data-Processor läuft über Gradle aus dem Projektordner (unter Windows `gradlew.bat` statt `./gradlew`):

```
./gradlew :data-processor:run                              # alle Städte
./gradlew :data-processor:run --args="basel dortmund"      # nur diese Städte
./gradlew :data-processor:run --args="--ui"                # Web-Oberfläche statt Sofortstart
./gradlew :data-processor:run --args="--geocoder wien"     # Bäume UND Adressdaten für Wien
./gradlew :data-processor:run --args="--geocoder-only wien" # nur die Adressdaten
```

- **Ohne Argument** werden alle Städte verarbeitet.
- **Stadt-IDs** (klein geschrieben, durch Leerzeichen oder Komma getrennt) beschränken den Lauf. Eine unbekannte ID bricht den Lauf mit einer Liste der bekannten IDs ab, bevor etwas geschrieben wird.
- **`--ui`** öffnet im Browser eine lokale Seite (`http://localhost:8420`): Städte ankreuzen, je Stadt wahlweise eine andere Quell-Adresse eintragen, Adressdaten mitschneiden, starten. Der Fortschritt je Stadt erscheint live. Nach dem Lauf schreibt der Data-Processor eine Zusammenfassung als `last_run.html` in den Projektordner und beendet sich. Die Umgebungsvariable `BAUMRADAR_NO_BROWSER` unterdrückt das Öffnen des Browsers.

---

## Pipeline-Ablauf (Pipeline.java)

![Daten-Ingestion Ablauf](architecture/02_data_ingestion.png)

`Main` entscheidet nur, **welche** Städte laufen; den Ablauf selbst enthält `Pipeline.run()`. Konsole und Web-Oberfläche rufen dieselbe Methode auf.

### Schritt 1: Kryptografisches Setup
```
CryptoManager.loadOrGenerateKeyPair(privFile, pubFile)
```
Falls bereits ein Ed25519-Schlüsselpaar auf der Festplatte liegt (`private_key.b64`, `public_key.b64`), wird es geladen. Andernfalls wird ein neues Paar generiert und gespeichert. Der Private Key verlässt **niemals** das Backend; nur der Public Key wird mit committet.

### Schritt 2: Parallele Stadt-Verarbeitung
Die ausgewählten `CityProvider` werden gleichzeitig via `ExecutorService` (Thread-Pool) verarbeitet. Jede Stadt entsteht in einem eigenen Arbeitsordner (`docs/data/.staging/<stadt>/`) und ersetzt ihre veröffentlichten Dateien erst ganz am Ende, wenn Archiv und Signatur vollständig sind. Scheitert eine Stadt vorher – beim Laden, Lesen, Komprimieren oder Signieren –, laufen die anderen weiter, und ihre zuletzt veröffentlichten Dateien bleiben unverändert stehen. Der Arbeitsordner samt der Rohdatenbank (`<stadt>.db`) wird in jedem Fall entfernt. Pro Stadt:

1. **Daten herunterladen & parsen**: Je nach Basisklasse:
   - `AbstractGeoJsonProvider`: GeoJSON, wahlweise seitenweise (der ArcGIS-Dienst von Graz etwa liefert höchstens 2000 Objekte pro Anfrage) und aus einem ZIP. Jede Seite wird vollständig gelesen, **bevor** etwas in die Datenbank geht. Eine fehlerhafte Seite bekommt bis zu sechs Versuche; scheitern alle, bricht die Stadt ab, statt mit lückenhaften Daten weiterzumachen.
   - `AbstractGmlProvider`: dasselbe für WFS-Dienste, die nur GML liefern. Gelesen wird als Datenstrom (StAX), unabhängig von den Namensräumen des Dienstes.
   - `AbstractCsvProvider`: zeilenweises Parsing mit einstellbarem Trennzeichen (`getSplitRegex()`). Die Kopfzeile wird über `processHeaders()` ausgewertet.
   - `AbstractXlsxProvider`: liest das erste Tabellenblatt über den eigenen `XlsxReader`.

   Alle vier Basisklassen brechen ab, wenn am Ende **kein einziger Baum** gelesen wurde. So veröffentlicht ein Aussetzer der Quelle keine leere Datenbank.

2. **Normalisierung**:
   - **Gattung:** `Translator.germanGenusFromLatin()` leitet aus dem botanischen Namen die deutsche Gattung ab, `translateGenus()` liefert die englische.
   - **Koordinaten:** Die meisten Quellen liefern WGS84. `UtmConverter` rechnet UTM um (Zone 32N: Frankfurt, Köln, Niederrhein; Zone 33N: Leipzig), `SwissConverter` die Schweizer Landeskoordinaten von Winterthur.
   - **Artnamen** in drei Schichten, beim Schreiben in die Datenbank: `CultivarNormalizer` vereinheitlicht die Schreibweise von Sorten per Regel und repariert kaputte Umlaute; `SpeciesAliasTable` setzt aus einer gepflegten Tabelle den einheitlichen deutschen Artnamen ein; `HarmonizationReport` sammelt, welche Schreibweisen zusammengefallen sind, und schreibt am Ende `harmonization_report.txt` in den Projektordner – die Arbeitsliste für die Pflege der Tabelle.

3. **Geofence-Clustering** (`GeofenceClusterer`), in zwei Durchgängen:
   - **Raster:** Bäume derselben Gattung in derselben Zelle eines 0,001°-Rasters (rund 100 m) bilden eine Gruppe.
   - **Zusammenlegen:** Benachbarte Gruppen derselben Gattung (die acht umliegenden Zellen) werden vereinigt, solange das Ergebnis höchstens 150 m um seinen Mittelpunkt reicht. Das beseitigt Zonen, die nur wegen einer Rastergrenze getrennt wären.
   - **Mittelpunkt:** arithmetisches Mittel aller Baum-Koordinaten der Zone.
   - **Radius:** tatsächliche Ausdehnung der Zone ab dem Mittelpunkt plus 20 m Sicherheitsabstand, mindestens 50 m. Ein einzelner Baum hat damit 50 m; über alle Städte reichen die Radien von 50 bis 170 m.

4. **SQLite-Export**: `DatabaseExporter` erzeugt eine SQLite-Datenbank mit auf Tempo eingestellten Pragmas (`journal_mode=OFF`, `synchronous=0`, `cache_size=100000`) und schreibt die Daten in Batches von je 5000 Einträgen in die Tabellen `trees` und `geofences`.

5. **Inhalts-Fingerabdruck (`dataVersion`)**: Beim Schreiben entsteht ein 16-stelliger Wert über Lage, Gattung, Art und Anzahl aller Bäume. Reihenfolge und Baum-IDs gehen bewusst **nicht** ein – manche Quellen liefern keine dauerhaften IDs. Der Wert ändert sich also nur, wenn sich die Daten ändern, und daran erkennen App und WebGIS, ob eine Stadt neu geladen werden muss.

6. **GZIP-Kompression**: Die fertige `.db` Datei wird im Arbeitsordner als `.db.gz` komprimiert.

7. **Signierung**: `CryptoManager.signFile()` erzeugt eine Ed25519-Signatur (`.db.gz.sig`), die die gesamte komprimierte Datei abdeckt.

8. **Chunking** (falls > 50MB): Die `.db.gz` wird in 50MB-Chunks (`.001`, `.002`, ...) gesplittet. Die Original-Datei wird gelöscht, die Signatur bleibt – sie gilt für die zusammengesetzte Datei. Derzeit ist keine Stadt-Datenbank so groß.

9. **Einsetzen** (`Staging.publish()`): Die bisher veröffentlichten Dateien der Stadt (Archiv, Signatur, Stücke) wandern in einen Sicherungsordner, die neuen an ihre Stelle. Dabei verschwinden auch die alten Stücke einer Stadt, die wieder unter die 50-MB-Grenze geschrumpft ist. Archiv und Signatur sind zwei Dateien, das Einsetzen ist deshalb eine kurze Folge von Umbenennungen und kein einzelner Schritt: Scheitert eine davon, werden die bereits erfolgten zurückgenommen, und der alte Stand steht wieder da. Erst nach dem Einsetzen übernimmt der Katalog die neue `dataVersion`.

### Schritt 3: Adressdaten (nur mit `--geocoder`)
`GeocoderCutter` schneidet aus dem offiziellen Photon-Planet-Dump (rund 26 GB, wird bei Bedarf geladen und liegt unversioniert im Ordner `geocoder/`) in einem Durchlauf die Orte jeder gewählten Stadt heraus: Stadt-Ausschnitt plus 15 km Rand. Das Ergebnis ist je Stadt eine Datei `geocoder_<stadt>.jsonl.gz`, die Photon direkt importieren kann – signiert und über 50 MB gestückelt wie die Baum-Datenbanken. Auch das geschieht in einem Arbeitsordner, und jede Stadt wird erst eingesetzt, wenn ihre Datei und die Signatur fertig sind; bricht der Durchlauf ab, behält jede Stadt ihre bisherigen Adressdaten. Ein Fehler in diesem Schritt bricht den Lauf nicht ab; die Baumdaten sind dann bereits fertig.

### Schritt 4: Katalog-Erzeugung
`CatalogBuilder.build()` schreibt `catalog.json` immer über **alle** Städte, zu denen Dateien vorliegen – nicht nur über die gerade verarbeiteten. Städte, die in diesem Lauf nicht dran waren, behalten ihre Dateien und ihre `dataVersion` aus dem vorigen Katalog. Ein Lauf für eine einzelne Stadt lässt die anderen deshalb unberührt. Der Katalog wird zuerst vollständig in eine Nachbardatei geschrieben und dann an seine Stelle geschoben; ein abgebrochenes Schreiben hinterlässt also keinen halben Katalog.

Ein Eintrag sieht so aus (Wien, Dezember 2026):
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
Die `boundingBox` steht in der Reihenfolge `[minLat, minLon, maxLat, maxLon]`. Ist eine Baum-Datenbank gestückelt, kommt `dbUrlChunks` hinzu. Alle Felder erklärt [Datenstruktur & 3rd-Party Nutzung](data_structure.md).

![System-Architektur Übersicht](architecture/01_system_architecture.png)

---

## Einen neuen Stadt-Provider hinzufügen

1. Erstelle eine neue Klasse (z.B. `MunichProvider`) im passenden Länder-Package. Sie erweitert die Basisklasse, die zum Format der Quelle passt: `AbstractGeoJsonProvider`, `AbstractGmlProvider`, `AbstractCsvProvider` oder `AbstractXlsxProvider`.
2. Implementiere `getCityId()`, `getName()`, `getCountry()`, `getBoundingBox()` (Reihenfolge `[minLat, minLon, maxLat, maxLon]`) und die Methode, die einen Datensatz in einen `TreeRecord` übersetzt: `mapFeatureToTree()`, `mapFeature()` oder `mapRowToTree()`. Liefert die Quelle keine WGS84-Koordinaten, rechne dort mit `UtmConverter` oder `SwissConverter` um.
3. Registriere den Provider in `Main.allProviders()`.
4. Lass nur die neue Stadt laufen: `./gradlew :data-processor:run --args="muenchen"`. Sie wird verarbeitet, signiert und in den Katalog aufgenommen; alle anderen Städte bleiben, wie sie sind.
5. Für die Adresssuche im WebGIS braucht die Stadt zusätzlich ihre Adressdaten: derselbe Lauf mit `--geocoder`.

---

## Tests

```
./gradlew :data-processor:test
```

25 Testklassen (JUnit 4) decken die Provider-Basisklassen mit Beispieldaten ab, dazu Clustering, Koordinaten-Umrechnung, Signatur, Katalog, Artnamen-Harmonisierung, den Geocoder-Schnitt, das Einsetzen fertiger Dateien samt Rücknahme bei einem Fehler und das Verhalten der Pipeline, wenn eine Stadt früh (Quelle leer) oder spät (Signieren scheitert) abbricht. Die Tests brauchen kein Netz.

---

## Abhängigkeiten

Der Data-Processor ist für **Java 21** gebaut. Die Versionen stehen in `data-processor/build.gradle.kts`.

| Bibliothek | Zweck |
|---|---|
| Jackson (Core + Databind) | GeoJSON-Parsing |
| SQLite JDBC | Datenbank-Erzeugung |
| BouncyCastle | Ed25519-Kryptografie |
| zstd-jni | Entpacken des Photon-Planet-Dumps (das JDK kann kein Zstandard) |
| SLF4J + Logback | Logging |
| JUnit 4 | Tests |

Bewusst **ohne** Bibliothek auskommen: XLSX (`XlsxReader`), GML (StAX aus dem JDK), die Web-Oberfläche (`com.sun.net.httpserver`) und die Koordinaten-Umrechnung.

[Zurück zur Startseite](../README.md) | [English Version](backend_architecture_en.md)
