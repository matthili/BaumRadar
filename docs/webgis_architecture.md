# WebGIS-Architektur (Tech-Demo)

Das BaumRadar-WebGIS ist ein **vollständig lokal betreibbares Geoinformationssystem** im Ordner [`webgis/`](../webgis/): PostGIS, GeoServer, ein Angular-Client mit **zwei umschaltbaren Karten-Motoren** (OpenLayers und MapLibre), GraphHopper-Routing und ein Photon-Geocoder — alles als Docker-Compose-Stack, gestartet mit einem einzigen Skript. Es konsumiert **dieselben signierten Datenbestände wie die Android-App** (GitHub Pages, `docs/data/`) und zeigt, wie man aus einer Open-Data-Pipeline heraus ein OGC-konformes GIS samt Offline-Routing und Offline-Adresssuche aufbaut.

![WebGIS-Architektur](architecture/08_webgis_architecture.png)

---

## Die Schichten im klassischen Modell

Wer bei den vielen Akronymen den Faden verliert: Der ganze Stack ist die vertraute Kette **„Browser → Webserver → Server-Programm → Datenbank"** — nur dass die Server-Programm-Ebene aus drei Spezialisten besteht und jeder seinen eigenen Datenspeicher mitbringt.

![WebGIS-Schichten im klassischen Modell](architecture/10_webgis_layers.png)

| Klassisch | Hier | Aufgabe in einem Satz |
|---|---|---|
| Webseite (HTML + JS) | **Angular-App** | Die Bedienoberfläche; OpenLayers steckt als Karten-Bibliothek *in* ihr — beim Build zusammengefügt, wie eine DLL im Programm (nicht von nginx „verheiratet"). |
| Webserver + Reverse-Proxy | **nginx** | Ein Darsteller in Doppelrolle: liefert die fertige App aus **und** reicht `/geoserver`, `/graphhopper`, `/photon` an die Dienste weiter. |
| „das PHP" (Server-Programme) | **GeoServer** · **GraphHopper** · **Photon** | Malt Kartenbilder + liefert Rohdaten · berechnet Routen · findet Adressen — drei fertige Spezialisten statt eines Skripts, alle sprechen nur HTTP. |
| „das MySQL" (Datenspeicher) | **PostGIS** · Graph-Datei · Suchindex | Nur GeoServer hängt an der Datenbank (PostgreSQL + Geo-Erweiterung); GraphHopper liest seinen Graphen ins RAM, Photon seinen Index von der Platte — ein Speicher pro Spezialist. |
| Installationsprogramm | **loader** · **graph-builder** | Einmal-Jobs: befüllen Datenbank bzw. Graph-Datei und beenden sich — im Anfrageweg kommen sie nie vor. |

Merksatz zur MapLibre-Frage: Der Tausch betrifft **genau ein Kästchen** — die Karten-Bibliothek in der Angular-App. Genau das ist seit der Zwei-Renderer-Demo eingebaut: Der Panel-Schalter **„Rendering: Server | Browser (lokal)"** wechselt live zwischen OpenLayers (WMS-Bilder) und MapLibre (Vektorkacheln aus GeoServers Kachel-Cache, vom Loader in Zoom-Stufen generalisiert: Stadtpunkte → Rasterzellen mit dominanter Gattung → Einzelbäume). Kamera, Filter und Route wandern beim Wechsel mit; ein Automatik-Hinweis schlägt die Server-Ansicht vor, wenn GPU-WebGL fehlt oder die Messung dauerhaft unter ~30 fps liegt. Alle Ebenen darunter bleiben unverändert — siehe [Glossar](glossary.md).

---

## Leitidee: kleine, signierte Häppchen pro Stadt

Die zentrale Design-Entscheidung des gesamten Projekts zieht sich auch durchs WebGIS: **Daten werden einmal zentral aufbereitet und pro Stadt publiziert** — jede Instanz lädt nur, was sie braucht.

| Datenart | Quelle (roh) | publiziert pro Stadt | Beispiel Zug | Beispiel Köln |
|---|---|---|---|---|
| Bäume + Allergiezonen | 31 Baumkataster (CSV/GeoJSON/WFS/GML/XLSX) | `<stadt>.db.gz` + `.sig` | ~2 MB | ~7 MB |
| Geocoder (Adressen + POIs) | Photon-Planet-Dump (**25,9 GB**) | `geocoder_<stadt>.jsonl.gz` + `.sig` | 25 MB | 176 MB |
| Routing-Graph | Geofabrik-Länder-PBFs (DE ~4 GB) | *(lokal geschnitten: Insel-PBF)* | — | — |

Der Effekt in Zahlen: Wer die Webapp nur mit Zug ausprobiert, lädt für die **Adresssuche 25 MB statt der 11 GB**, die die fertigen Photon-Länder-Indizes (DE+AT+CH) wiegen würden — bei **identischer Suchqualität** innerhalb des Stadtgebiets, denn es ist derselbe Photon mit denselben Dokumenten, nur räumlich beschnitten.

Alle publizierten Artefakte sind **Ed25519-signiert** und tragen eine **inhaltsbasierte Version** (`dataVersion` bzw. `geocoderVersion`) im [`catalog.json`](data_structure.md) — Konsumenten erkennen daran sowohl Manipulation als auch Veraltetes.

---

## Container im Überblick

| Service | Technik | Aufgabe | Compose-Profil |
|---|---|---|---|
| `loader` | Java 25, Maven, Virtual Threads | Katalog laden → Signaturen prüfen → PostGIS-Import → GeoServer-Provisionierung | *(Basis)* |
| `postgis` | PostgreSQL 18 mit PostGIS 3.7 | Datenbank (PostgreSQL + Geo-Erweiterung): `trees`, `allergy_zones`, Statistiken | *(Basis)* |
| `geoserver` | GeoServer 3.0 | OGC-Dienste: WMS 1.3.0, WFS 2.0 (+CQL), OGC API Features **+ Vektorkacheln (MVT)** | *(Basis)* |
| `web` | nginx + Angular 22, OpenLayers 10 **und** MapLibre GL 6 | Karte (umschaltbarer Renderer), Filter, Routing-UI; same-origin-Proxys | *(Basis)* |
| `graph-builder` | osmium-tool, jq | Stadt-BBoxen aus Länder-PBFs schneiden → `island.osm.pbf` | `routing` |
| `graphhopper` | GraphHopper 11 | foot/bike-Routing, Zonen-Vermeidung per Custom Model | `routing` |
| `photon` | Photon 1.3 (OpenSearch) | lokale Adress- & POI-Suche aus den Stadt-Häppchen | `geocoding` |

Der Start ist bewusst trivial gehalten (**nur Docker nötig** — kein Java, kein Node auf dem Host):

```powershell
cd webgis
.\start.cmd -Cities zug     # Linux/macOS: ./start.sh --cities zug
```

Das Skript erzeugt beim ersten Lauf die `.env` **mit zufälligen Passwörtern**, baut die Images und startet den Stack — **Routing und Adresssuche laufen standardmäßig mit** (abwählbar per `-NoRouting`/`-NoGeocoding`). `CITY_FILTER` gilt einheitlich für Loader, Routing **und** Geocoder.

---

## Der Loader: Verify → Import → Provisionierung

Der Loader ist das Java-Gegenstück zum `data-processor` — nur konsumierend statt produzierend, und bewusst als **eigenständiges Maven-Projekt** (der App-Teil ist durch AGP an Gradle gebunden; hier gibt es keine Android-Rücksichten, daher Java 25 mit Virtual Threads, Records und `java.net.http`).

1. **Katalog + Stadt-Auswahl**: `catalog.json` von GitHub Pages, gefiltert über `CITY_FILTER`.
2. **Idempotenz**: Pro Stadt wird die importierte `dataVersion` in `import_state` gemerkt — ein erneutes `docker compose up` überspringt unveränderte Städte in Millisekunden.
3. **Signaturprüfung ohne Krypto-Dependency**: Ed25519 steckt seit JDK 15 in der Standard-JCE (`KeyFactory.getInstance("Ed25519")`). Die App bündelt BouncyCastle nur, damit die Prüfung auch auf älteren Android-*Geräten* funktioniert (unterstützt ab Android 10, wo der System-Provider Ed25519 noch nicht kennt) — der Loader auf Desktop-JDK braucht das nicht.
4. **Geodätisch korrekte Zonen**: Die Allergiezonen liegen als *Mittelpunkt + Radius in Metern* vor. Ein Buffer in Grad wäre breitengradabhängig falsch; deshalb:
   ```sql
   ST_Buffer(ST_SetSRID(ST_MakePoint(lon, lat), 4326)::geography, radius_m)::geometry
   ```
   Der Umweg über den `geography`-Typ buffert in echten Metern auf dem Ellipsoid.
5. **Generalisierung für die Vektorkacheln**: Nach dem Import entstehen `city_points` (ein Punkt je Stadt) und `tree_cells` (Rasterzellen in drei Zoom-Bändern, je mit Baumzahl und dominanter Gattung) — die Grundlage der Browser-Ansicht, siehe unten.
6. **Statistiken als Tabellen statt Views**: `genus_stats` (global) und `genus_stats_city` (je Stadt) werden nach jedem Import per `GROUP BY` neu befüllt — damit WFS-Zugriffe des Clients nicht bei jedem Request 2,8 Mio Zeilen aggregieren.
7. **GeoServer als Code**: Workspace, PostGIS-Datastore, SLD-Styles und alle Layer entstehen idempotent über die **REST-API** — keine Klick-Konfiguration, der Stack ist reproduzierbar.

---

## OGC-Dienste

GeoServer publiziert die PostGIS-Tabellen standardkonform:

- **WMS 1.3.0** rendert Bäume und Zonen serverseitig (SLD-Styles); der Client fordert nur sichtbare Kacheln an — 2,8 Mio Punkte bleiben performant.
- **WFS 2.0 + CQL** liefert Features als GeoJSON; der Client nutzt es für Statistiken, die Such-Grundlage und die **Korridor-Zonen des Routings**.
- **OGC API Features** (stabile Extension ab GeoServer 2.27) ist der moderne REST/JSON-Zugang zu denselben Daten.

Filter werden als CQL kombiniert — Gattungs-Auswahl und Stadt-Scoping wirken auf WMS **und** WFS gleich:

```
genus_de IN ('Birke','Hasel') AND city_id = 'wien'
```

---

## Client: Angular 22 + OpenLayers, ohne Wrapper

- **Zoneless + Signals**: Der gesamte UI-Zustand lebt in Signals; drei `effect()`s übersetzen Zustandsänderungen in imperative Karten-Aufrufe. Die OpenLayers-Karte selbst entsteht in `runOutsideAngular` — OL feuert hochfrequente Events (`pointermove`, `postrender`), die keine Change Detection auslösen sollen.
- **Same-Origin-Proxys statt CORS**: nginx reicht `/geoserver`, `/graphhopper` und `/photon` an die Container durch. Der Client kennt nur relative URLs; im Dev-Modus übernimmt `proxy.conf.json` die gleiche Rolle. Kein CORS-Setup, keine Origin-Probleme.
- **Stadt-Auswahl ist ein echter Filter**: Sie zoomt nicht nur, sondern scopt die Gattungszahlen (aus `genus_stats_city`), die Karten-Layer (CQL) und die Adresssuche (BBox-Parameter). „Ahorn" zeigt in Wien 50.241 Bäume — nicht die globale halbe Million.
- **Suche wie im App-Profil**: Gattungs- *und* Artnamen, deutsch wie botanisch („Acer" findet Ahorn); die Auswahl bleibt gattungsweit, passend zu den genus-geclusterten Zonen.

---

## Zwei Renderer, ein Unterbau

Der Panel-Schalter **„Rendering: Server | Browser (lokal)"** wechselt live zwischen zwei Karten-Motoren, die auf demselben Datenbestand sitzen. Er ist die Antwort auf eine oft gestellte Frage — „warum nicht MapLibre?" — als vorführbarer Vergleich statt als Meinung.

![Klassenstruktur des WebGIS-Clients](architecture/11_webgis_client_classes.png)

| | Server-Rendering (Standard) | Browser-Rendering (Beta) |
|---|---|---|
| Bibliothek | OpenLayers 10 | MapLibre GL 6 |
| Was über die Leitung geht | fertige **Kartenbilder** (WMS) | rohe **Vektorkacheln** (MVT) |
| Wer zeichnet | GeoServer, serverseitig | die **Grafikkarte** des Besuchers |
| Gattungsfilter | CQL-Parameter → neue Bilder vom Server | **Stil-Filter ohne Server-Umlauf** |
| Klick-Sprechblase | in beiden Ansichten dieselbe Server-Abfrage (WFS: erst der nächste Baum, dann die Zonen an dessen Standort) | wie links — bewusst **nicht** aus der Kachel, siehe Stolpersteine |
| Zoomen | stufig, Kacheln nachladen | stufenlos, Drehen und Neigen möglich |

**Der MapService ist die einzige Tür**: Die Angular-Komponente kennt keinen der beiden Motoren, sondern nur die Fassade. Die spricht mit der `MapEngine`-Schnittstelle, lädt den inaktiven Motor erst bei Bedarf nach (eigenes Bundle-Häppchen) und spielt beim Wechsel Kamera, Filter, Sichtbarkeit, Route und Marker neu ein. Ein dritter Motor müsste nur dieselben Methoden erfüllen.

**Damit Vektorkacheln überhaupt tragbar sind, wird generalisiert.** 2,8 Millionen Bäume als Rohpunkte wären in einer Übersichtskachel absurd — eine Wiener Kachel wiegt roh 4,5 MB. Der Loader rechnet deshalb beim Import Aggregate vor, und der Client blendet je nach Zoom die passende Stufe ein:

| Zoom | Was gezeigt wird | Tabelle |
|---|---|---|
| < 8 | ein Symbol je Stadt mit Gesamtzahl | `city_points` |
| 8 – 13 | Rasterzellen, gefärbt nach **dominanter Gattung** | `tree_cells` (drei Zoom-Bänder) |
| ab 14 | jeder einzelne Baum | `trees` |

Dieselbe Wiener Übersichtskachel schrumpft damit auf **~1,5 kB** — Faktor 2.900. Ausgeliefert werden die Kacheln von GeoServers `vectortiles`-Extension über dessen Kachel-Cache; die Rasterzellen sind deterministisch gerastert, damit der Cache gültig bleibt.

**Automatik statt Zumutung**: Fehlt GPU-beschleunigtes WebGL2 (MapLibre 6 setzt es voraus), bleibt es ohne Nachfrage beim Server-Rendering. Läuft die Browser-Ansicht messbar zäh (Median der Bildzeiten über 33 ms), erscheint ein dezenter Wechsel-Vorschlag — entschieden wird per Klick, nie automatisch.

---

## Routing: Insel-Graph + Korridor-Zonen

![Routen-Sequenz](architecture/09_webgis_route_geocoding.png)

**Insel-Graph:** Der `graph-builder` lädt die Geofabrik-Länder-PBFs (einmalig, Volume-gecacht), schneidet mit `osmium extract -s complete_ways` die Stadt-BBoxen (+ Rand) mit **vollständigen Wegen** heraus und merged sie zu **einem** `island.osm.pbf` (~einige hundert MB statt ~5 GB). Routing funktioniert innerhalb jeder Stadt; zwischen den Städten gibt es bewusst keine Verbindung. GraphHopper baut daraus beim ersten Start seinen Graph (Cache im Volume) — Profile `foot` und `bike`, **flexibler Modus** (kein Contraction-Hierarchies-Preprocessing), damit pro Anfrage ein Custom Model mitgegeben werden kann. Ein **Bauplan-Marker** (`island.marker`: gewählte Städte, BBoxen, Rand, Schnitt-Strategie — gleiche Idee wie Photons `imported_versions`) macht den graph-builder idempotent: Ist der Bauplan unverändert und die Insel vorhanden, überspringt ein erneuter Start Extraktion und Merge in Sekunden, und auch der GraphHopper-Cache bleibt gültig. Neubau mit frischeren OSM-Daten erzwingen: Volume `routingdata` löschen.

**Zonen-Vermeidung (Schlauch-Ansatz, zwei Pässe):** Tausende Kreis-Zonen kann man GraphHopper nicht global vorwerfen. Stattdessen holt der Client **pro Routenanfrage** nur die relevanten Zonen:

1. **Basisroute ohne Meidung** rechnen — sie definiert den **Schlauch** (Segment-BBoxen ~400 m um die Linie, als CQL-`OR`-Kette), in dem Zonen überhaupt relevant sind. Eine einzige Start–Ziel-BBox wäre bei Diagonalrouten die halbe Stadt: Zonen 10 km abseits zählten mit und fraßen das Limit auf.
2. WFS-Query der Schlauch-Zonen **je Gattung einzeln** (Budget: 800 ÷ Anzahl Gattungen; die Polygone gehen als POST-Body an GraphHopper, nginx-Limit dafür 16 MB). Wichtig: Ein gemeinsames `IN (…)`-Limit bevorzugt am Deckel die Gattung mit den „ersten" Tabellenzeilen und verschluckt andere komplett — live beobachtet: Birke+Linde ergab exakt die Birken-Route. Die Treffer werden zu **einem MultiPolygon** gebündelt (eine Custom-Model-Area, eine Bedingung). **Konvergenz:** Schiebt die Meidung die Route aus dem bisherigen Schlauch hinaus, werden die Zonen entlang der *neuen* Route nachgeladen, die Mengen vereinigt und neu gerechnet — bis nichts Neues mehr auftaucht (max. 2 Nachrunden). Erst wenn Optimierung und Zählung **dieselbe** Zonen-Menge sehen, sind die Vergleichszahlen widerspruchsfrei (vorher konnte „der Umweg" mehr Zonen queren als die Direktroute). **Zonen-Cache:** Je Strecke (Profil + Start + Ziel) merkt sich der Client Basisroute und konvergierte Zonen, Gattungen einzeln; Faktor-Wechsel kosten dann ~1,5 s statt ~10 s (Wien gemessen), neue Gattungen laden nur ihr eigenes Delta. Der Cache ist bewusst nur ein *Startwert* — die Konvergenz-Verifikation läuft immer mit und füttert ihn additiv zurück.
3. GraphHopper bekommt `priority: [{ if: "in_avoid", multiply_by: <Faktor> }]` — Kanten in Zonen werden abgewertet, aber nie verboten (**weiche Vermeidung**: eine Route, die *in* einer Zone startet, funktioniert immer). Die Stärke wählt man im Client unter „Erweiterte Optionen": *„lieber queren als N-facher Umweg"* mit N = 5/10/**20 (Standard)**/50/100 (≙ `multiply_by` 0,2 … 0,01) — bei 100-fach ist die Meidung praktisch strikt, ohne die Fallstricke einer harten Sperre.
4. **Querungs-Statistik + Direktrouten-Vergleich im Client:** GraphHopper meldet nicht, welche Areas eine Route durchquert — der Client tastet beide Linien daher in ~25-m-Schritten ab (Ray-Casting gegen die Zonen-Polygone) und zeigt „quert N Zonen (X km in Zonen)" für die Meide-Route (grün bei 0, Tooltip je Gattung) neben „M berücksichtigt" — und darunter die **Direktroute** (Pass 1 fällt ohnehin an) als gestrichelte Vergleichslinie mit den gleichen Kennzahlen. Wien-Messung (Linde, 50-fach): direkt 16,5 km mit 6,3 km *in* Zonen — Meide-Route 26,1 km mit 147 m in Zonen.

Messbeispiel (Zug, foot): Basis 1.438 m → mit 49 Ahorn-Zonen im Schlauch 1.884 m (+446 m Umweg um die Zonen). Gattungs- und Faktor-Änderungen berechnen eine bestehende Route automatisch neu.

*Bewusst verworfen:* Ein globales Vor-Aggregieren aller Zonen (die sind bereits geclustert — nochmaliges `ST_Union` verpackt nur Unverbundenes um) und das Markieren betroffener Graph-Kanten beim Import (skalierbarer, aber Custom-GraphHopper-Build; der Korridor-Ansatz kommt mit Stock-GraphHopper aus).

---

## Geocoding: der zerschnittene Planet

Adress- und POI-Suche („TU Wien", „Kolinplatz 1") lokal, ohne 11-GB-Länder-Indizes:

1. **Quelle** ist der offizielle **Photon-Planet-Dump** (`.jsonl.zst`, 25,9 GB) — zeilenweise JSON-Batches, jeder Ort mit `centroid`-Koordinate.
2. Der **GeocoderCutter** im `data-processor` streamt den Dump **einmal** (zstd → Jackson-Streaming, ~38 min für 367 Mio Orte) und verteilt jeden Ort auf die Stadt-Dateien, deren BBox+15-km-Rand ihn enthält. Jede Datei behält Kopf- und CountryInfo-Zeile — sie bleibt ein **eigenständig Photon-importierbarer Dump**.
3. Publiziert wird pro Stadt (`geocoder_<stadt>.jsonl.gz`, signiert, >50 MB gechunkt), Aktualisierung über die Backend-Runner-UI je Stadt einzeln — Straßennamen ändern sich träge, quartalsweise reicht.
4. Der **photon-Container** besorgt sich beim ersten Start die Häppchen der `CITY_FILTER`-Städte — liegt das Repository vollständig lokal vor, direkt aus `docs/data/` (read-only-Mount `/local-data`, **kein GitHub-Download**), sonst von GitHub Pages —, merged sie (Präambel-Zeilen der Folge-Dateien überspringen — Photon 1.x erlaubt nur *einen* Import pro Datenbank) und bedient dann `/api` inkl. Tippfehler-Toleranz, POIs und `bbox`-Scoping.
5. Fällt die lokale Instanz aus (Profil nicht gestartet), wechselt der Client transparent auf **photon.komoot.io** — mit sichtbarem Hinweis, dass Anfragen den Rechner verlassen.

Ein Ort im Überlappungsbereich zweier Stadt-Ränder (Ruhrgebiet!) landet bewusst in beiden Dateien — jede Datei ist eigenständig vollständig. Die **Deduplizierung übernimmt der photon-Entrypoint beim Zusammenführen** (jq zerlegt Batch-Zeilen mit mehreren Orten, awk lässt je `place_id` nur die erste Fundstelle durch): Photon selbst lehnt Duplikate ab (`op_type=create` → HTTP 409) und würde sonst den gesamten Import abbrechen.

---

## Lade-Status: ehrlich statt geraten

Der erste Start lädt und baut — je nach Städte-Auswahl und Leitung — Minuten bis Stunden. Der Web-Client macht das sichtbar: ein **rotierender Ring um das Logo**, solange Module fehlen; per Hover ein Overlay mit dem Stand pro Modul. Die Anzeige speist sich aus **echten Signalen** statt aus Wanduhr-Schätzungen:

1. **`stack.json`** — ein nginx-Entrypoint-Skript schreibt beim Container-Start, was dieser Stack laden *soll* (Profile `routing`/`geocoding` + `CITY_FILTER`, vom Start-Skript durchgereicht). Abgewählte Module erscheinen so als „deaktiviert" statt ewig als „lädt".
2. **`/status/<job>.json`** — die Entrypoint-Skripte von graph-builder, graphhopper und photon spiegeln ihre Fortschritts-Meldungen (`{phase, detail, updatedAt}`) in ein geteiltes Volume, das nginx read-only ausliefert. Das Overlay zeigt damit dieselbe Phase wie `docker logs` — „schneidet Stadt-Ausschnitte 3–4/12", „baut Suchindex" —, nur ohne Terminal.
3. **Live-Probes** gegen GeoServer, WFS-Daten, GraphHopper und Photon sind das einzige „bereit" — grün wird nur, was tatsächlich antwortet.

Bewusst **kein Timeout**: ein Erststart darf legitim Stunden dauern (große Städte, langsame Leitung). Stattdessen eine **Staleness-Warnung** — bewegt sich der `updatedAt`-Stempel einer laufenden Phase 15 Minuten nicht, meldet das Overlay „hängt evtl. (docker logs)". Damit lange *Einzelschritte* (5-GB-Download, stundenlanger Index-Bau in einem einzigen Java-Aufruf) nicht fälschlich als hängend gelten, stempeln sie per **Herzschlag** minütlich neu — beim Download gleich mit Fortschritt („Deutschland von download.geofabrik.de: 3.412 MB geladen"). So fällt nur ein wirklich stehender Job auf.

Derselbe Ring dreht auch **während einer Routenberechnung** (Overlay-Zeile „berechnet Route …"), und auch hier gilt „nichts kann ewig drehen": jede HTTP-Anfrage hat einen harten rxjs-Timeout, das `finally` räumt immer auf, eine Sequenznummer verwirft überholte Antworten, und ein 60-s-Watchdog stoppt die Anzeige notfalls hart — ein endlos drehender Ring ist damit konstruktiv ausgeschlossen.

---

## Sicherheit (Heim-/Schulnetz-tauglich)

- **Keine Default-Passwörter**: `start.cmd`/`start.sh` generiert beim Anlegen der `.env` zufällige Zugangsdaten für PostGIS und GeoServer. (Das PostGIS-Passwort wird bei der ersten Volume-Initialisierung eingebrannt — späteres Ändern braucht `docker compose down -v`.)
- **Nur localhost**: GeoServer-Admin, PostGIS, GraphHopper und Photon binden per Default auf `127.0.0.1`. **Einzig der Web-Client (8082) ist im LAN sichtbar.** Bewusster LAN-Zugriff auf die internen Dienste: `BIND_HOST=0.0.0.0`.
- **Erlaubnisliste im Proxy**: nginx reicht von GeoServer nur die drei Adressen durch, die der Client braucht — `/geoserver/baumradar/wms`, `/geoserver/baumradar/wfs` und die Vektorkacheln unter `/geoserver/gwc/service/tms/1.0.0/`. Alles andere unter `/geoserver` endet mit 403: Verwaltung (REST, Weboberfläche, Anmeldung, Kachel-Cache-REST), Vorschau- und Infoseiten, OGC API Features. Diese Dienste gibt es weiterhin — direkt auf dem lokalen GeoServer-Port. Einzige vorgesehene Ausnahme: `PUBLIC_OGC_API=true` in der `.env` gibt OGC API Features nur lesend frei; das Startskript des Web-Containers erzeugt dann die zusätzliche nginx-Regel und meldet es dem Client über `stack.json`, der den Dienst erst dann in der Kopfzeile nennt.
- **WFS nur lesend**: Der Loader stellt die WFS-Dienststufe auf `BASIC`. Transaktionen werden weder beworben noch angenommen, auch nicht mit Admin-Passwort.
- **Absturz-Bremsen**: GraphHopper und Photon halten nach drei Fehlstarts in Folge an und melden den Fehler im Status-Overlay, statt unter `restart: unless-stopped` endlos neu zu importieren.

---

## Stolpersteine (Lessons Learned)

Dinge, die erst der echte Betrieb gezeigt hat — dokumentiert, weil man an ihnen etwas lernt:

| Stolperstein | Symptom | Ursache & Lösung |
|---|---|---|
| **CQL-BBOX-Achsenreihenfolge** | WFS-Query liefert 0 Zonen, obwohl 918 existieren | GeoServer interpretiert `BBOX(geom, …)` bei EPSG:4326 als **lat,lon**. Mit explizitem CRS gilt lon,lat: `BBOX(geom, minLon, minLat, maxLon, maxLat, 'EPSG:4326')` |
| **GraphHopper 10: Pflichtparameter** | Container startet in Endlos-Restart-Schleife | `import.osm.ignored_highways` ist ab GH 10 **zwingend** (für foot/bike: `motorway`) |
| **Photon 1.x: Import verwirft** | Nach Import mehrerer Städte ist nur die letzte suchbar | Jeder `photon import` **löscht** den bestehenden Index → alle Stadt-Dumps zu einem mergen, einmal importieren |
| **Photon 1.x: CLI + Bind** | „database not found" trotz Import; API von außen unerreichbar | Neue Command-Syntax (`photon import` / `photon serve`) und Default-Bind `127.0.0.1` → `-listen-ip 0.0.0.0` im Container |
| **Chunks sind Byte-Scheiben** | `gunzip` einzelner Chunks: „unexpected end of file" | Die 50-MB-Chunks sind Scheiben **einer** gz-Datei: erst binär konkatenieren, dann entpacken |
| **nginx + optionale Upstreams** | nginx startet nicht, wenn `graphhopper`/`photon` (Profil aus) fehlen | `resolver 127.0.0.11` + Upstream in einer **Variablen** → DNS wird erst pro Request aufgelöst, nginx startet immer |
| **Opendatasoft-Exportlimit** | Stadt liefert exakt 9.997/10.000 Bäume | `/exports/geojson` kappt bei `offset+limit>10000` → Single-Shot ohne Paging (traf Dortmund *und* Basel) |
| **`jq`: Kontext in Funktionsargumenten** | `Cannot index array with string "id"` | In `$ids \| index(.id)` wird `.id` gegen `$ids` ausgewertet — die ID **vorher binden**: `.id as $cid` |
| **PowerShell 5.1 liest UTF-8 ohne BOM als ANSI** | `start.cmd` scheitert auf frischem Rechner mit wirren Parse-Fehlern (`lÃ¤uft`, „fehlende Klammer"); später tauchte der gleiche Umlaut-Salat in der *generierten* `.env` auf | `start.cmd` ruft *Windows PowerShell 5.1* auf, die BOM-lose UTF-8-Dateien in der ANSI-Codepage liest — das betrifft **beide Richtungen**: das `.ps1` selbst (ein Gedankenstrich `E2 80 94` enthält Byte `0x94` = cp1252-**Anführungszeichen**, das Strings vorzeitig schließt) *und* alles, was das Skript per `Get-Content` liest und wieder wegschreibt (`.env.example` → `.env`). Lösung: `.ps1` **mit UTF-8-BOM** speichern, typografische Zeichen meiden, und Dateiinhalte über **explizite .NET-APIs** verarbeiten (`[IO.File]::ReadAllText/WriteAllText` mit `UTF8Encoding`) statt über `Get-Content`/`Set-Content`-Defaults. (Tückisch: unter pwsh 7 funktioniert beides auch ohne — testen muss man den `start.cmd`-Pfad.) |
| **Git `autocrlf` bricht Container-Skripte** | `graph-builder` stirbt sofort: „exit 127" — ohne jede weitere Meldung | Git für Windows checkt mit `core.autocrlf=true` Shell-Skripte mit **CRLF** aus; im Linux-Container wird der Shebang zu `bash\r` → Interpreter „nicht gefunden" = exit 127. (ZIP-Downloads sind nicht betroffen — nur Git-Checkouts!) Doppelter Schutz: `.gitattributes` mit `*.sh text eol=lf` **und** `sed -i 's/\r$//'` im Dockerfile nach dem `COPY`. |
| **Docker Desktop bricht langes `compose up`-Warten ab** | Nach Minuten: `request returned 500 Internal Server Error … dockerDesktopLinuxEngine` | Docker Desktop (Windows) wirft beim Status-Pollen über die Pipe gelegentlich interne Fehler — besonders während langer One-Shot-Jobs (PBF-Downloads). Die **detached gestarteten Container laufen weiter**; nur das CLI-Warten stirbt. Gegenmittel: Start-Skript erneut ausführen (idempotent) — und **Downloads atomar machen** (`.part` + `mv`, `curl -C -`), damit ein Abbruch nie eine halbe Datei als „fertig" hinterlässt. |
| **osmium-Multi-Extract wird vom OOM-Killer erschossen** | `graph-builder`: `Killed  osmium extract …` → exit **137** (= SIGKILL) — auf dem 96-GB-Entwicklungs-PC lief es | `osmium extract` hält **pro Extrakt eine Bitmap über den globalen Node-ID-Raum** — gemessen 2,4 GB mit der Strategie `simple` und 4,1 GB mit `complete_ways` (osmium 1.18, Deutschland-Datei), *unabhängig von der Stadtgröße* (die IDs einer Stadt sind über 20 Jahre OSM-Historie im ganzen ID-Raum verstreut). Viele Städte in einem Lauf (gemessen: 4 Städte = 15 GB) → tot selbst auf 16-GB-VMs. Fix: **eine Stadt pro osmium-Lauf** (`EXTRACT_BATCH=1`, braucht eine Docker-VM mit gut 5 GB; auf großen Maschinen erhöhen). Merksatz: exit 137 heißt fast immer „zu wenig Speicher" — und „bei mir läuft's" heißt oft nur „mein RAM ist größer". |
| **Ein einziger Daten-Upstream ist ein SPOF** | `graph-builder` stirbt nach Sekunden mit exit **22** (= `curl -f`: HTTP ≥ 400) — am Vortag lief derselbe Stand woanders fehlerfrei | Geofabrik hatte einen schlechten Tag (live gemessen: Homepage ok, PBF-Downloads mal kaputtes 302, mal Verbindung steht ohne je zu antworten) — und der Download-Pfad kannte **genau eine Quelle**. Fix: je Land eine **Mirror-Kaskade** (Geofabrik → GWDG bzw. osm.fr, je 3 Runden) plus **Stall-Erkennung** (`--speed-limit/--speed-time`: Abbruch nur bei < 10 KiB/s über 60 s — ein Gesamt-Timeout wäre bei mehrstündigen Erstdownloads wieder eine Wanduhr-Schätzung). Wichtig: das `.part`-Resume darf **nicht quellübergreifend** fortsetzen (Merkzettel `.part.src`) — Mirrors sind nicht byte-identisch, ein gemischtes `.part` wäre still korrupt. Merksatz: alles, was genau einen Upstream hat, fällt genau dann aus, wenn man es vorführen will. |
| **`restart: unless-stopped` + crashender Einmal-Import = Endlosschleife** | Overlay zählt die Städte **immer wieder von vorn** hoch, „läuft seit 3 min" nach 12 Stunden, SSDs glühen die ganze Nacht (~18 GB Schreiblast **pro Runde**) | Der Photon-Import (ein einziger, langer Java-Lauf) stürzte ab (Ursache: Duplikate, siehe nächste Zeile — zuerst fälschlich dem Heap zugeschrieben), der Container beendete sich, und `restart: unless-stopped` startete brav wieder von vorn. Ein One-Shot-Schritt in einem Immer-neu-starten-Container braucht **zwingend einen Absturz-Zähler**: nach 3 Fehlversuchen hält der Entrypoint jetzt ehrlich an (`sleep infinity`), der Status nennt Versuch und Abhilfe, und geänderte Einstellungen setzen den Zähler automatisch zurück (der Import-Heap ist seither per `.env` regelbar). Merksatz: „läuft seit 3 Minuten" nach 12 Stunden ist keine Uhr, sondern ein Kreisverkehr. |
| **„Dedupliziert schon" — behauptet statt verifiziert** | 19-Städte-Import stirbt nach 4,35 Mio Orten: `version_conflict_engine_exception … 2911 failed items in bulk` — jede Stadt einzeln importiert fehlerfrei | Die Stadt-Ränder überlappen bewusst (jede Datei ist eigenständig vollständig — ein Ort darf in mehreren liegen). Die Doku behauptete „Photon dedupliziert über die place_id" — **eine Annahme, als Fakt aufgeschrieben**: Photon importiert mit `op_type=create`, jedes Duplikat ist ein 409, und der Import platzt komplett. Aufgeflogen erst beim ersten echten Mehr-Städte-Import — Einzelstadt-Tests *können* diesen Fehler nicht finden, weil erst die Überlappung ihn erzeugt. Fix: Dedup beim Mergen im Entrypoint (jq zerlegt Batch-Zeilen, awk: erste Fundstelle je `place_id` gewinnt). Merksatz: Was die Doku über Fremdverhalten behauptet, ist so lange Fiktion, bis ein Test es bestätigt — und Überlappungs-Features brauchen Überlappungs-Tests. |
| **`set -euo pipefail` + SIGPIPE = lautloser Tod** | `bash start.sh` unter Linux: Prompt kommt sofort zurück, **null Ausgabe** (Exit-Code 141) | Die Passwort-Erzeugung las endlos `/dev/urandom` durch `tr` und kappte mit `head -c 24`: `head` schließt nach 24 Zeichen die Pipe, `tr` stirbt am **SIGPIPE** (128+13 = 141), `pipefail` macht daraus einen Pipeline-Fehler, `set -e` bricht ab — noch **vor der ersten Meldung**. Ausgerechnet die Robustheits-Flags machten den Fehler unsichtbar; aufgefallen erst beim allerersten Linux-Lauf des Skripts (Windows nutzt `start.ps1`). Fix: endliche Byte-Menge lesen (`head -c 512 /dev/urandom \| tr -dc …`) und erst **in Bash** kürzen (`${raw:0:24}`) — so liest jeder Konsument bis EOF, niemand schließt früh. Dazu eine Banner-Ausgabe als allererste Zeile, damit das Skript nie wieder *komplett* stumm sterben kann. Merksatz: Exit 141 ohne Ausgabe = SIGPIPE unter `pipefail` — `head`/`grep -m`/`… \| true` hinter unendlichen Quellen sind die üblichen Verdächtigen. |
| **Sicherheitsaussage ohne Messung** | In dieser Doku stand monatelang „der Web-Client reicht nur lesende Dienste durch (kein Admin-Zugang, kein WFS-T)" — tatsächlich waren GeoServers REST-Verwaltung, Weboberfläche, Anmeldung und Infoseiten über die öffentliche Adresse erreichbar | nginx reichte `location /geoserver/` **komplett** durch; die Bindung des GeoServer-Ports an `127.0.0.1` war damit wirkungslos, einzige Hürde das Admin-Passwort. Die Aussage war nie nachgemessen worden. Fix: **Erlaubnisliste** statt Durchreichen (nur die drei Client-Adressen), WFS auf `BASIC`. Eine Verbotsliste hätte nicht gereicht: GeoServer wertet Pfade ohne Rücksicht auf Groß-/Kleinschreibung aus (`/REST/` wirkt wie `/rest/`) und bringt mehr Seiten mit, als man aufzählt. Merksatz: Ein Reverse-Proxy, der ein ganzes Präfix durchreicht, veröffentlicht alles, was der Dienst dahinter kann — nicht nur das, was der eigene Client nutzt. |
| **nginx: `;` im Regex beendet die Anweisung** | Web-Container in Neustart-Schleife: `directive "location" has no opening "{"` | Ein `location ~ …([/;]\|$)` ohne Anführungszeichen — nginx liest das `;` als Ende der Anweisung. Muster mit Sonderzeichen gehören in Anführungszeichen. Lokal aufgefallen; auf dem Server wäre die ganze Seite ausgefallen. Merksatz: Proxy-Regeln immer mit `nginx -t` im gebauten Container prüfen, bevor sie ausgerollt werden. |
| **Ein Dienst ohne Beobachtung altert unbemerkt** | GraphHopper 10.0 lief öffentlich erreichbar, während seit zwei Monaten eine kritische Lücke bekannt war: Code-Ausführung ohne Anmeldung über das `custom_model` einer Routing-Anfrage (GHSA-mg8w-mq9r-f9c6, betroffen 3.0 bis 11.0) — genau die Funktion, mit der der Client Allergiezonen meidet | Aufgefallen ist es nur, weil ein Update-Plan alle Versionen nachschlug. Fix: GraphHopper 11.1. Merksatz: Jede aus dem Netz erreichbare Komponente braucht jemanden, der ihre Sicherheitshinweise liest — „läuft doch" ist keine Aussage über Sicherheit. |
| **GraphHopper 11: Sortierschritt + unvollständige Wege** | Nach dem Update auf 11.1 baut der Container den Graph, stirbt und beginnt von vorn — 42 Runden, bis jemand hinsah: `ArrayIndexOutOfBoundsException: Index -1` in `sortEdges` | GraphHopper 11 sortiert den Graph nach dem Import. Der Schritt stürzt ab, wenn Wege auf Knoten verweisen, die in der Datei fehlen (GraphHopper-Issue #3409, behoben für 12.0) — und `osmium extract -s simple` hinterlässt an den Rändern der Stadt-Ausschnitte genau solche Wege. GraphHopper 10 vertrug das stillschweigend. Erster Fix: `graph.sort: false`, dazu eine Absturz-Bremse im Entrypoint. Endgültiger Fix: die Insel mit vollständigen Wegen schneiden (`-s complete_ways`: 0 statt 256.474 fehlender Knoten), seitdem ist die Sortierung wieder an. Der lokale Test war mit **einer** Stadt gelaufen und fand nichts; auch fünf Städte lösten den Fehler nicht aus. Merksatz: Ein Test mit einem Ausschnitt der Daten beweist nichts über den ganzen Bestand — was den Graph neu baut, wird vor dem Ausrollen mit allen Städten gebaut. |
| **Der Insel fehlten die Routennetze** | Nach dem Wechsel der Schnitt-Strategie ändern sich 24 von 155 Vergleichsrouten — obwohl sich an GraphHopper nichts geändert hat | `osmium extract -s simple` lässt nicht nur Wege an den Rändern unvollständig, es lässt auch Relationen weg: Der alten Insel fehlten 14.028 Relationen, darunter 1.291 Wander- und Radrouten zu Wegen, die sie selbst enthielt. GraphHopper leitet aus solchen Routen-Relationen den Vorrang eines Wegs ab — auf demselben Weg standen deshalb andere Vorrang-Werte (Rad-Vorrang 1,5 kam im alten Graph gar nicht vor). `complete_ways` nimmt die Relationen samt ihrer Eltern-Relationen mit. Die Sortierung selbst ändert keine Route (155 von 155 identisch), ebenso wenig der Wechsel von Java 21 auf 25. Merksatz: Zwei Änderungen im selben Versuch lassen sich nicht deuten — erst der vierte Lauf (neue Insel **ohne** Sortierung) hat gezeigt, woher die Unterschiede kommen. |
| **PostgreSQL 18: der Datenordner zieht um** | Nach dem Wechsel des Image-Tags läuft alles — bis zum nächsten `docker compose down` + `up`: Datenbank leer | Bis PostgreSQL 17 liegt der Datenordner im Image unter `/var/lib/postgresql/data`, ab 18 versionsbezogen unter `/var/lib/postgresql/18/docker`; das Image erklärt jetzt `/var/lib/postgresql` zum Volume. Wer das alte Mount-Ziel behält, schreibt die Daten in ein anonymes Volume. Fix: Elternverzeichnis einhängen — und dem Volume einen neuen Namen geben (`pgdata18`), denn PostgreSQL startet nicht auf dem Datenordner einer anderen Hauptversion. Das alte Volume bleibt als Rückfahrkarte stehen; die Datenbank selbst baut der Loader in unter einer Minute aus den signierten Stadtdateien neu (inhaltsgleich: Prüfsummen der Tabellen verglichen). |
| **Photon: Versionswechsel ist eine Einbahnstraße** | Zurück auf die alte Photon-Version: Der Container startet im Sekundentakt neu, `cannot downgrade a node from version [3.8.0] to version [3.7.0]` | Photon 1.3.0 öffnet den Index von 1.2.1 ohne Neuimport und liefert dieselben Treffer — stempelt ihn dabei aber auf die mitgelieferte OpenSearch-Version um. Die ältere Version kann ihn danach nicht mehr lesen. Fix: Der Entrypoint merkt sich in `index_photon_version`, welche Version den Index zuletzt geöffnet hat; ist das Image älter, baut er den Index neu, statt ihn vergeblich zu öffnen. Dazu bekam auch der Suchdienst eine Absturz-Bremse (bisher hatte sie nur der Import): nach drei Fehlstarts in Folge bleibt der Container stehen und meldet den Fehler im Status-Overlay. Merksatz: Vor einem Update prüfen, ob es auch einen Rückweg gibt — nicht nur, ob der Hinweg funktioniert. |
| **Kacheln, die den Import überleben** | Nach einem Daten-Update zeigt die Browser-Ansicht in der Übersicht weiter den alten Stand, die Server-Ansicht schon den neuen | GeoServers Kachel-Cache (GeoWebCache) hebt fertige Kacheln unbegrenzt auf und erfährt von einem Import in die Datenbank nichts. Aufgefallen beim Vergleichen fester Anfragen: Die Kachel der Stadtpunkte blieb nach dem Import von 29 weiteren Städten bei 126 Bytes statt 1.519. Bäume und Zonen fielen nicht auf, weil ihr Cache bei jedem Loader-Lauf ohnehin geleert wurde — vermutlich als Nebenwirkung davon, dass der Loader ihren Stil neu setzt (nicht nachgeprüft). Fix: Der Loader leert den Cache aller sechs Kachel-Layer, sobald ein Lauf mindestens eine Stadt neu importiert hat (`/gwc/rest/masstruncate`), und lässt ihn sonst in Ruhe. Nachprüfbar an der Antwortzeile `geowebcache-cache-result: HIT` bzw. `MISS`. |
| **MapLibre 6: der Worker kommt nicht von allein** | Browser-Ansicht zeigt die Grundkarte, aber keinen einzigen Baum — ohne jede Fehlermeldung in der App | MapLibre 6 liefert seinen Worker als eigene Datei (`maplibre-gl-worker.mjs`). Zwei Dinge müssen stimmen, und jedes für sich lässt die Karte still leer: **(1)** In gebündelten Projekten findet MapLibre die Datei nicht selbst — sie wird als Asset ausgeliefert (`angular.json`) und per `setWorkerUrl()` bekannt gemacht (so steht es im Migrationsleitfaden; beim ersten Versuch mit v6 fehlte genau das, und wir blieben auf v5). **(2)** nginx kennt die Endung `.mjs` nicht und liefert `application/octet-stream`; Browser verweigern Modul-Skripte mit falschem Typ (`Failed to load module script … non-JavaScript MIME type`) → eigene `location` mit `text/javascript`. Beim Testen kam noch der Browser-Cache dazu, der die Datei mit dem falschen Typ behalten hatte. Merksatz: „Raster da, Vektor weg, keine Fehlermeldung" heißt bei MapLibre fast immer: Der Worker ist nicht angekommen — die Konsole des Browsers sagt, warum. |
| **Ein Test, der nie lief** | `mvn test -Pit` meldete jahrelang „BUILD SUCCESS" — der Integrationstest gegen PostGIS war nie dabei | Drei Schichten übereinander: Surefire sieht ab Werk nur `*Test`-Klassen (nicht `*IT`); ein leeres `<excludedGroups/>` im Profil hebt den Ausschluss nicht auf; und als der Test endlich startete, fand Testcontainers 1.19 die Docker-Engine 29 nicht mehr und der Test selbst hatte einen Fehler, den nie jemand sehen konnte. Aufgefallen nur, weil die Zahl der gelaufenen Tests mit und ohne Profil gleich war. Merksatz: „Grün" beweist nur etwas, wenn man weiß, **wie viele** Tests gelaufen sind — ein Test, der nicht läuft, schlägt auch nicht fehl. |
| **Das Popup, das vom Zoom abhing** | Derselbe Baum zeigte je nach Zoomstufe und Ansicht andere Angaben: mal sechs Nachbarbäume, mal gar keinen Baum, und von mehreren Zonen eine zufällige | Jede Ansicht zeigte, was ihre Abfrage gerade hergab. Die Server-Ansicht holte bis zu sechs Bäume im 10-Pixel-Umkreis (bei wenig Zoom sind das 60 m — der angeklickte Baum fehlte dann sogar). Die Browser-Ansicht traf nur Bäume exakt unter dem Mauszeiger (Kreis von 2,5–5 Pixeln). Und von allen Zonen an der Stelle stand nur die erste der Liste im Popup. Jetzt gilt eine gemeinsame Regel (`popup-pick.ts`): der eine nächste Baum im Fangradius, die Zone seiner eigenen Gattung, alle übrigen Zonen als Hinweiszeile — gesucht am Standort des Baums, nicht am Klickpunkt. Die Browser-Ansicht fragt dafür ebenfalls den Server (`popup-query.ts`), obwohl die Daten in ihren Kacheln stecken: Kacheln tragen bei wenig Zoom gerundete Lagen und vereinfachte Zonenränder, derselbe Wiener Baum ergab daraus 22 statt 23 weitere Zonen. Aus demselben Grund läuft die Baum-Abfrage über WFS und nicht über WMS GetFeatureInfo: GetFeatureInfo rundet die Lage je nach Maßstab (derselbe Baum lag bei Zoom 14–16 um 0,38 m neben seiner Lage bei Zoom 17–19). Weiter herausgezoomt als Zoom 14 wählt ein Klick keinen Einzelbaum mehr, sondern zeigt nur die Zonen. Nebenfund: Im CQL-Filter liest GeoServer einen Punkt unter WFS 2.0.0 als (Breite Länge), unter 1.0.0 als (Länge Breite) — die falsche Reihenfolge liefert still 0 Treffer. |
| **Graph-Cache gehört zu einer Version** | GraphHopper 11.1 startet auf einem von 10.0 gebauten Cache nicht: `Unexpected version for 'edges'. Got: 23, expected: 24` | Das Cache-Format wechselt zwischen Hauptversionen. Der Entrypoint legt deshalb einen Versionsstempel neben den Cache und verwirft einen fremden Cache selbst. Vor dem Ausrollen nachgestellt — dieser Fall lief auf dem Server glatt. |

---

## Versionsstand (Dezember 2026)

Im Dezember 2026 wurde jede Komponente auf ihre neueste tragfähige Version gebracht, eine nach
der anderen und jeweils gegen ein festgehaltenes Vorher-Bild geprüft. Die Abschnitte darunter
erzählen die größeren Wechsel im Einzelnen.

| Komponente | vorher | jetzt | Bemerkung |
|---|---|---|---|
| GraphHopper | 10.0 | **11.1** | Sicherheits-Release (Lücke bis 11.0), siehe Stolpersteine |
| GeoServer | 3.0.0 | **3.0.2** | Patch-Release, Datenordner unverändert übernommen |
| PostgreSQL / PostGIS | 17 / 3.5 | **18 / 3.7** | neues Volume `pgdata18`, Neuimport |
| Photon | 1.2.1 | **1.3.0** | öffnet den alten Index, aber ohne Rückweg |
| Java (GraphHopper, Photon) | 21 | **25** | Loader lief schon auf 25 |
| graph-builder | Debian 12, osmium 1.15 | **Debian 13, osmium 1.18** | Insel mit vollständigen Wegen |
| nginx | 1.27 | **1.30** (stable) | |
| Node (nur Build) | 24.18 | **26.15** | Build-Ergebnis byteidentisch |
| Angular | 22.0 | **22.3** | |
| OpenLayers | 10.9 | **10.11** | |
| MapLibre GL | 5.24 | **6.22** | Worker als eigene Datei, WebGL2 Pflicht |
| vitest / jsdom | 4.1 / 28.1 | **5.1 / 31.2** | nur Tests |
| Maven (Build) | 3.9 | **3.10** | |
| Jackson | 2.17 | **3.3** | neue Koordinaten `tools.jackson.core` |
| SLF4J / JUnit / Testcontainers | 1.7 / 5.10 / 1.19 | **2.0 / 6.1 / 2.0** | Testcontainers 2 findet Docker 29 wieder |

Bewusst nicht auf dem neuesten Stand: **TypeScript** bleibt auf 6.0, weil Angular 22.3 nur
`>=6.0 <6.1` zulässt; **PostgreSQL 19** ist erst wenige Wochen alt, der Image-Hersteller
empfiehlt für den Betrieb noch 18; **Java 27** ist kein LTS-Release.

---

## Versionswechsel: die datenhaltenden Dienste (Dezember 2026)

Vier Wechsel in einer Runde — PostgreSQL 17 → 18 (PostGIS 3.5 → 3.7), der graph-builder auf
Debian 13 mit vollständigen Wegen, GraphHopper und Photon auf Java 25, Photon 1.2.1 → 1.3.0.
Geprüft wurde jeder für sich und, anders als beim Wechsel auf GraphHopper 11.1, **mit allen
31 Städten**.

| Was | Vorher → nachher | Gemessen |
|---|---|---|
| Datenbank | PostgreSQL 17.5 / PostGIS 3.5 → 18.7 / 3.7, neues Volume `pgdata18` | Neuimport aller Städte in 38 s; Bäume, Statistik und Rasterzellen inhaltsgleich (Prüfsummen), Zonen auf 7 Nachkommastellen gleich |
| Insel | `osmium` 1.15 `-s simple` → 1.18 `-s complete_ways` | fehlende Knoten in Wegen: 256.474 → 0; Datei +1,8 %; Arbeitsspeicher je Lauf 2,4 → 4,1 GB |
| Routing | `graph.sort: false` → `true`, Java 21 → 25 | alte Insel mit Sortierung: Absturz nach 55 s (der Fehler vom ersten Ausrollen, jetzt nachgestellt); neue Insel: Graph-Bau in rund 100 s; Sortierung und Java ändern keine von 155 Vergleichsrouten, die neue Insel ändert 24 (siehe Stolpersteine) |
| Suche | Photon 1.2.1 → 1.3.0, Java 21 → 25 | öffnet den vorhandenen Index ohne Neuimport (voller Index: 4 s); 18 von 20 Suchanfragen identisch, bei 2 dieselben Treffer in anderer Reihenfolge |

Die Rückfahrkarten sind unterschiedlich gut: Das alte Datenbank-Volume bleibt unberührt
stehen, die alte Insel baut der graph-builder aus den gecachten Länder-Dateien jederzeit neu —
nur Photon kennt keinen Weg zurück außer dem Neuimport (rund 20 Minuten für alle Städte
auf dem Entwicklungs-PC).

---

## Versionswechsel: GraphHopper 10.0 → 11.1 (Dezember 2026)

Anlass war eine kritische Sicherheitslücke (siehe Stolpersteine), nicht der Wunsch nach Neuem.
Am Client und an den Profilen in `config.yml` war nichts zu ändern: Sechs Vergleichsrouten
(zu Fuß und per Rad, ohne Meidung und mit zwei Meidungs-Stärken) sind unter 10.0 und 11.1
in Strecke, Zeit und Geometrie identisch.

Drei Dinge musste das Update trotzdem mitbringen: den **Versionsstempel** für den Graph-Cache
(11.1 liest keinen 10.0-Cache), **`graph.sort: false`** (der neue Sortierschritt verträgt
unsere mit `osmium extract -s simple` geschnittene Insel nicht) und die **Absturz-Bremse**.
Die Insel wird inzwischen mit vollständigen Wegen gebaut, die Sortierung ist wieder an (siehe den Abschnitt darüber).

---

## Versionswechsel: GeoServer 2.28.4 → 3.0.0 (August 2026)

Zu tun war **eine Zeile** — `GEOSERVER_VERSION` in der `.env`. Weder Loader noch Client
noch nginx mussten angefasst werden: Nach außen sprechen wir Normen (WMS 1.3.0, WFS 2.0,
OGC API Features, MVT), die GeoServer-Konfiguration schreibt ohnehin der Loader per REST,
und die Daten liegen in PostGIS, nicht in GeoServer. Was sich intern änderte — Spring 7,
Jakarta EE, GeoTools 35, GeoWebCache 2.0, ImageN statt JAI — ist für uns unsichtbar.

**Nachgemessen statt angenommen:** Datenordner unter 2.28.0 anlegen und provisionieren
lassen, Container tauschen, 3.0.0 auf demselben Volume starten → 9 Layer, 6 Kachel-Layer,
byteidentische Antworten in WMS, WFS, OGC API und MVT, im Protokoll keine Migration
(`security migration check … 2.6 (previous was 2.6)`). Das Format des Datenordners ist
gegenüber 2.28 unverändert.

**Der eine Stolperstein lag in der Versionswahl.** Im OSGeo-Registry bedeutet `<zweig>.x`
**Nightly-Snapshot**, nicht „neuestes Patch-Release": `3.0.x` ist `3.0.0-SNAPSHOT`
(digestgleich mit `nightly`), `3.1.x` ist `3.1-SNAPSHOT` einer Version, die es noch gar
nicht gibt — im GeoServer-Repo existiert nicht einmal ein Zweig `3.1.x`. Deshalb pinnen
wir fest auf `3.0.0`; `3.0-latest` zöge Patch-Releases automatisch nach, `2.28.4` ist die
Rückfahrkarte.

**Ohne Container sähe das anders aus:** 3.0 verlangt Jakarta EE Servlet 6.1 und damit
**Tomcat 11** (10.1 reicht nicht, das liefert nur Servlet 6.0). Im Image ist das erledigt,
auf einem gewachsenen Tomcat-9-Server ist es die eigentliche Arbeit.

---

## Verwandte Dokumente

- [WebGIS von Grund auf aufbauen](webgis_bootstrap.md) — From-Scratch-Anleitung: was wo herunterladen, wie die sieben Container verdrahtet werden, Verifikation je Phase
- [Glossar](glossary.md) — alle hier verwendeten Begriffe, Dienste und Standards erklärt
- [`webgis/README.md`](../webgis/README.md) — Schnellstart, Dienste-Tabelle, Konfiguration
- [Backend / Data-Processor](backend_architecture.md) — die produzierende Seite der Pipeline (inkl. GeocoderCutter)
- [Datenstruktur & Third-Party](data_structure.md) — `catalog.json`, Datenbank-Schema, eigene Konsumenten bauen
- [App-Architektur](app_architecture.md) — die Android-Seite derselben Datenbestände

**Diagramme zu diesem Dokument:** [Datenfluss](architecture/08_webgis_architecture.png) · [Routing & Geocoding](architecture/09_webgis_route_geocoding.png) · [Schichten im klassischen Modell](architecture/10_webgis_layers.png) · [Klassenstruktur des Clients](architecture/11_webgis_client_classes.png) — Quellen als `.puml` im selben Ordner.
