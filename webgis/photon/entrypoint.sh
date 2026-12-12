#!/usr/bin/env bash
# Baut den Photon-Suchindex aus den pro-Stadt-Geocoder-Dateien des BaumRadar-Katalogs
# (CITY_FILTER wie beim Loader; leer = alle Städte mit Geocoder-Daten) und startet
# dann den Suchdienst. Der Index liegt im Volume und wird nur neu gebaut, wenn sich
# die geocoderVersion einer gewählten Stadt geändert hat.
#
# Datenquellen-Vorrang: Liegt das Repo lokal vor (Mount /local-data = docs/data),
# werden Katalog und Häppchen DIREKT von dort gelesen — kein GitHub-Download.
#
# Lade-Fortschritt wird nach /status/photon.json gespiegelt (geteiltes Volume),
# damit der Web-Client den Zustand anzeigen kann.
set -euo pipefail

DATA_DIR=/photon
JAR=/photon-app/photon.jar
CATALOG_URL="${CATALOG_URL:?CATALOG_URL fehlt}"
CITY_FILTER="${CITY_FILTER:-}"
LOCAL_DATA=/local-data

# Phase + Detail für die Status-Anzeige des Web-Clients (Best-Effort).
status() {
  [ -d /status ] || return 0
  printf '{"phase":"%s","detail":"%s","updatedAt":"%s"}\n' \
    "$1" "${2:-}" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > /status/photon.json 2>/dev/null || true
}

# Lucene (in Photons Suchkern) ruft unter Java 25 nativen Code über die neue
# Foreign-Function-Schnittstelle auf. Ohne diese Freigabe warnt die JVM bei jedem
# Start, der Zugriff werde "in a future release" gesperrt.
NATIVE="--enable-native-access=ALL-UNNAMED"

mkdir -p "$DATA_DIR"
status "startet"

if [ -f "$LOCAL_DATA/catalog.json" ]; then
  echo "Katalog: nutze lokales Repo ($LOCAL_DATA/catalog.json)"
  CAT="$(cat "$LOCAL_DATA/catalog.json")"
else
  echo "Katalog laden: $CATALOG_URL"
  CAT="$(curl -fsSL "$CATALOG_URL")"
fi

# Zeilen: id<TAB>version<TAB>url1 url2 …  (Chunks in Reihenfolge, sonst die Einzeldatei)
mapfile -t ROWS < <(jq -r --arg f "$CITY_FILTER" '
  ($f | split(",") | map(select(length > 0))) as $ids
  | .cities[]
  | select(.geocoderUrl != null)
  | .id as $cid
  | select(($ids | length) == 0 or ($ids | index($cid)))
  | [$cid, (.geocoderVersion // ""), ((.geocoderUrlChunks // [.geocoderUrl]) | join(" "))]
  | @tsv' <<<"$CAT")

if [ "${#ROWS[@]}" -eq 0 ]; then
  status "Fehler" "keine Geocoder-Daten im Katalog (CITY_FILTER=$CITY_FILTER)"
  echo "FEHLER: keine Geocoder-Daten im Katalog gefunden (CITY_FILTER='$CITY_FILTER')."
  exit 1
fi

WANT="$(printf '%s\n' "${ROWS[@]}" | awk -F'\t' '{print $1"="$2}' | sort | paste -sd';' -)"
MARKER="$DATA_DIR/imported_versions"

# Einbahnstraße Versionswechsel: Ein neueres Photon öffnet den Index eines älteren
# ohne Neuimport (gemessen 1.2.1 → 1.3.0: gleiche Treffer), stempelt ihn dabei aber
# auf seine OpenSearch-Version um. Das ältere Photon startet danach nicht mehr
# ("cannot downgrade a node from version [3.8.0] to version [3.7.0]") — und
# `restart: unless-stopped` macht daraus eine Neustart-Schleife. Deshalb merkt sich
# der Stempel, welche Version den Index zuletzt geöffnet hat; ist dieses Image
# älter, wird der Index neu gebaut statt vergeblich geöffnet.
VSTAMP="$DATA_DIR/index_photon_version"
OPENED_BY="$(cat "$VSTAMP" 2>/dev/null || true)"
THIS="${PHOTON_VERSION:-}"
if [ -d "$DATA_DIR/photon_data" ] && [ -n "$OPENED_BY" ] && [ -n "$THIS" ] && [ "$OPENED_BY" != "$THIS" ] \
   && [ "$(printf '%s\n%s\n' "$OPENED_BY" "$THIS" | sort -V | tail -n 1)" = "$OPENED_BY" ]; then
  echo "Der Index wurde zuletzt von Photon $OPENED_BY geöffnet, dieses Image ist älter ($THIS)."
  echo "Ein Rückweg existiert nicht — der Index wird neu gebaut."
  rm -f "$MARKER"
fi

if [ -d "$DATA_DIR/photon_data" ] && [ -f "$MARKER" ] && [ "$(cat "$MARKER")" = "$WANT" ]; then
  echo "Photon-Index ist aktuell — Import übersprungen."
else
  # Absturz-Wächter: `restart: unless-stopped` würde einen crashenden Import ENDLOS
  # wiederholen (~18 GB Schreiblast pro Runde auf die SSD). Nach 3 Fehlversuchen
  # ehrlich stehen bleiben. Der Zähler-Schlüssel = Java-Optionen + Fingerabdruck
  # dieses Skripts: eine geänderte Einstellung ODER ein Software-Update (neues Image
  # nach `git pull`) zählt als neuer Anlauf und setzt den Zähler zurück — sonst
  # würde der Wächter auch den bereits GEFIXTEN Import verweigern.
  ATTEMPTS_F="$DATA_DIR/import_attempts"
  OPTS_NOW="${IMPORT_JAVA_OPTS:--Xmx4g}"
  KEY="$OPTS_NOW|$(md5sum "$0" | cut -c1-12)"
  ATTEMPTS=0
  if [ -f "$ATTEMPTS_F" ]; then
    PREV="$(cat "$ATTEMPTS_F")"   # Format: <anzahl>|<java-optionen>|<skript-hash>
    if [ "${PREV#*|}" = "$KEY" ]; then ATTEMPTS="${PREV%%|*}"; fi
    case "$ATTEMPTS" in ''|*[!0-9]*) ATTEMPTS=0 ;; esac
  fi
  if [ "$ATTEMPTS" -ge 3 ]; then
    rm -rf "$DATA_DIR/tmp"
    status "Fehler" "Import ${ATTEMPTS}x abgestürzt (mit $OPTS_NOW) — Ursache in: docker logs baumradar-photon. Abhilfe: Update einspielen (git pull + start) oder PHOTON_IMPORT_JAVA_OPTS in .env erhöhen — beides setzt den Zähler zurück."
    echo "FEHLER: Import bereits ${ATTEMPTS}x abgestürzt (mit $OPTS_NOW) — halte an, statt endlos neu zu versuchen."
    echo "Abhilfe: Software-Update einspielen (git pull + start.sh) oder PHOTON_IMPORT_JAVA_OPTS ändern — beides setzt den Zähler automatisch zurück."
    sleep infinity
  fi
  printf '%s|%s' "$((ATTEMPTS + 1))" "$KEY" > "$ATTEMPTS_F"

  echo "Baue Photon-Index für: $(printf '%s\n' "${ROWS[@]}" | cut -f1 | paste -sd', ' -)"
  rm -rf "$DATA_DIR/photon_data"
  # Arbeitsdateien INS VOLUME legen, nicht nach /tmp (= Container-Layer): der
  # gemergte Dump erreicht bei 19 Städten >20 GB — im Layer ist das ein unsicht-
  # barer Plattenfresser und bleibt nach abgebrochenen Importen liegen. Im Volume
  # ist er sichtbar (docker system df), wird hier von Resten befreit und von
  # `down -v` mit entsorgt.
  TMP="$DATA_DIR/tmp"
  rm -rf "$TMP"
  mkdir -p "$TMP"
  # Photon 1.x: EIN `import` pro Datenbank (jeder Aufruf verwirft bestehende Inhalte).
  # Deshalb alle Stadt-Dateien zu EINEM Dump mergen: erste Datei komplett, bei den
  # weiteren die 2 Präambel-Zeilen (Kopf + CountryInfo) überspringen.
  # Merge + DEDUPLIZIERUNG in einem Strom. Die Stadt-Ränder überlappen sich bewusst
  # (Ruhrgebiet!), Photon importiert aber mit op_type=create: ein doppelter place_id
  # ist dort ein 409-Fehler und lässt den GESAMTEN Import platzen ("N failed items
  # in bulk"). Deshalb: jq zerlegt Batch-Zeilen (content[] kann mehrere Orte tragen)
  # in Ein-Ort-Zeilen, awk lässt je place_id nur die erste Fundstelle durch (Reihen-
  # folge und damit die Länder-Sortierung bleiben erhalten; das Duplikat trägt
  # dieselben Daten). RAM: einige hundert MB für Millionen gesehener IDs.
  # Fortschritts-Ausgaben gehen auf stderr — stdout IST hier der Datenstrom.
  DUPF="$TMP/duplicate_count"
  total="${#ROWS[@]}"
  n=0
  first=1
  {
    for row in "${ROWS[@]}"; do
      id="$(cut -f1 <<<"$row")"
      urls="$(cut -f3 <<<"$row")"
      n=$((n + 1))
      status "lädt Stadt-Daten" "$n/$total: $id"
      # Lokale Einzeldatei direkt aus dem Repo-Mount lesen (keine Kopie); Chunks und
      # Downloads landen erst vollständig in $TMP — nur komplette Dateien werden gemerged.
      if [ -f "$LOCAL_DATA/geocoder_$id.jsonl.gz" ]; then
        echo "  [$id] nutze lokale Datei" >&2
        SRC="$LOCAL_DATA/geocoder_$id.jsonl.gz"
      elif [ -f "$LOCAL_DATA/geocoder_$id.jsonl.gz.001" ]; then
        echo "  [$id] nutze lokale Chunks" >&2
        cat "$LOCAL_DATA/geocoder_$id.jsonl.gz."0* > "$TMP/$id.jsonl.gz"
        SRC="$TMP/$id.jsonl.gz"
      else
        for u in $urls; do
          echo "  [$id] lade $(basename "$u") …" >&2
          curl -fsSL "$u" >> "$TMP/$id.jsonl.gz"
        done
        SRC="$TMP/$id.jsonl.gz"
      fi
      if [ "$first" = "1" ]; then
        gunzip -c "$SRC"
        first=0
      else
        gunzip -c "$SRC" | tail -n +3
      fi
      rm -f "$TMP/$id.jsonl.gz"
    done
  } \
  | jq -c 'if .type == "Place" then (.content[] | {type: "Place", content: [.]}) else . end' \
  | awk -v dupf="$DUPF" '
      /"type":"Place"/ {
        i = index($0, "\"place_id\":\"")
        if (i > 0) {
          r = substr($0, i + 12); q = index(r, "\""); id = substr(r, 1, q - 1)
          if (id in seen) { dup++; next }
          seen[id] = 1
        }
      }
      { print }
      END { print dup + 0 > dupf }
    ' > "$TMP/merged.jsonl"
  DUPS="$(cat "$DUPF" 2>/dev/null || echo 0)"
  echo "  Duplikate aus Rand-Überlappungen übersprungen: $DUPS"
  MB="$(du -m "$TMP/merged.jsonl" | cut -f1)"
  status "baut Suchindex" "$MB MB Rohdaten"
  echo "  Importiere $MB MB (unkomprimiert) …"
  # Herzschlag: bei vielen Städten läuft der Import stundenlang in EINEM Java-Aufruf.
  # Ohne frische Stempel meldet das Status-Overlay nach 15 min fälschlich "hängt evtl.".
  S0=$SECONDS
  ( while sleep 60; do status "baut Suchindex" "$MB MB Rohdaten, läuft seit $(( (SECONDS - S0) / 60 )) min (Versuch $((ATTEMPTS + 1)))"; done ) &
  HEARTBEAT=$!
  if java $NATIVE ${IMPORT_JAVA_OPTS:--Xmx4g} -jar "$JAR" import -data-dir "$DATA_DIR" \
       -import-file "$TMP/merged.jsonl"; then
    kill "$HEARTBEAT" 2>/dev/null || true
  else
    kill "$HEARTBEAT" 2>/dev/null || true
    rm -rf "$TMP"
    status "Fehler" "Import abgestürzt (Versuch $((ATTEMPTS + 1)) von 3) — docker logs baumradar-photon"
    echo "FEHLER: Photon-Import abgestürzt (Versuch $((ATTEMPTS + 1)) von 3)."
    exit 1
  fi
  rm -rf "$TMP"
  rm -f "$ATTEMPTS_F"
  echo "$WANT" > "$MARKER"
  echo "Import abgeschlossen."
fi

# Absturz-Bremse auch für den Suchdienst: `restart: unless-stopped` würde einen
# Dienst, der beim Start stirbt, im Sekundentakt endlos neu starten (so gemessen beim
# Versuch, einen von 1.3.0 geöffneten Index mit 1.2.1 zu starten: 10 Neustarts in
# 94 s). Nach 3 Fehlstarts in Folge ehrlich stehen bleiben. Der Schlüssel aus Version,
# Java-Optionen und diesem Skript sorgt dafür, dass jede Änderung daran als neuer
# Anlauf zählt. Gelöscht wird der Zähler vom Wächter unten, sobald die Suche antwortet.
SERVE_ATTEMPTS_F="$DATA_DIR/serve_attempts"
SERVE_KEY="$THIS|${JAVA_OPTS:--Xmx1g}|$(md5sum "$0" | cut -c1-12)"
SERVE_ATTEMPTS=0
if [ -f "$SERVE_ATTEMPTS_F" ]; then
  PREV="$(cat "$SERVE_ATTEMPTS_F")"   # Format: <anzahl>|<schlüssel>
  if [ "${PREV#*|}" = "$SERVE_KEY" ]; then SERVE_ATTEMPTS="${PREV%%|*}"; fi
  case "$SERVE_ATTEMPTS" in ''|*[!0-9]*) SERVE_ATTEMPTS=0 ;; esac
fi
if [ "$SERVE_ATTEMPTS" -ge 3 ]; then
  status "Fehler" "Suchdienst ${SERVE_ATTEMPTS}x beim Start abgestürzt - Ursache in: docker logs baumradar-photon"
  echo "FEHLER: Suchdienst bereits ${SERVE_ATTEMPTS}x beim Start abgestürzt — halte an, statt endlos neu zu versuchen."
  echo "Abhilfe: Ursache beheben (Update, PHOTON_JAVA_OPTS, PHOTON_VERSION) — jede Änderung setzt den Zähler zurück."
  sleep infinity
fi
printf '%s|%s' "$((SERVE_ATTEMPTS + 1))" "$SERVE_KEY" > "$SERVE_ATTEMPTS_F"
( while sleep 5; do curl -sf -o /dev/null 'http://127.0.0.1:2322/api?q=a&limit=1' && { rm -f "$SERVE_ATTEMPTS_F"; break; }; done ) &

[ -n "$THIS" ] && printf '%s' "$THIS" > "$VSTAMP"
status "startet Suchdienst"
echo "Starte Photon auf :2322 …"
exec java $NATIVE ${JAVA_OPTS:--Xmx1g} -jar "$JAR" serve -data-dir "$DATA_DIR" \
  -listen-ip 0.0.0.0 -listen-port 2322