#!/usr/bin/env bash
set -euo pipefail
PBF=/data/island.osm.pbf
CACHE=/data/graph-cache

# Phase für die Status-Anzeige des Web-Clients (Best-Effort).
status() {
  [ -d /status ] || return 0
  printf '{"phase":"%s","detail":"%s","updatedAt":"%s"}\n' \
    "$1" "${2:-}" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > /status/graphhopper.json 2>/dev/null || true
}

if [ ! -f "$PBF" ]; then
  status "Fehler" "island.osm.pbf fehlt - graph-builder zuerst"
  echo "FEHLT: $PBF — bitte zuerst den graph-builder laufen lassen."
  exit 1
fi

# Graph neu bauen, wenn das Insel-PBF neuer ist als der Cache (frische Städte).
if [ -d "$CACHE" ] && [ "$PBF" -nt "$CACHE" ]; then
  echo "Insel-PBF ist neuer als der Graph-Cache — verwerfe den Cache."
  rm -rf "$CACHE"
fi

# Graph neu bauen, wenn er von einer ANDEREN GraphHopper-Version oder mit einer
# ANDEREN Konfiguration gebaut wurde: Das Cache-Format wechselt zwischen
# Hauptversionen, und Einstellungen wie Profile, Kanten-Werte oder die Sortierung
# stecken im gebauten Graph — ein unpassender Cache ließe den Dienst beim Start
# scheitern oder (Sortierung) stillschweigend im alten Zustand weiterlaufen. Ein
# Cache ohne passenden Stempel gilt als fremd. Der Stempel liegt NEBEN dem
# Cache-Ordner, damit GraphHopper in seinem Verzeichnis nichts Unbekanntes vorfindet.
STAMP=/data/graph-cache.version
BUILT_WITH="${GH_VERSION:-unbekannt}|$(md5sum < config.yml | cut -c1-12)"
if [ -d "$CACHE" ] && [ "$(cat "$STAMP" 2>/dev/null || true)" != "$BUILT_WITH" ]; then
  echo "Graph-Cache passt nicht zu GraphHopper ${GH_VERSION:-unbekannt} mit dieser Konfiguration — verwerfe den Cache."
  rm -rf "$CACHE"
fi
printf '%s' "$BUILT_WITH" > "$STAMP"

# Absturz-Bremse: `restart: unless-stopped` würde einen abstürzenden Graph-Bau
# ENDLOS wiederholen (so geschehen beim Wechsel auf 11.1: 42 Runden Import, bis
# jemand hinsah). Nach 3 Fehlstarts in Folge ehrlich stehen bleiben. Der Schlüssel
# aus Version, Java-Optionen, Konfiguration, diesem Skript und dem Stand der
# Insel sorgt dafür, dass jede Änderung daran als neuer Anlauf zählt. Gelöscht
# wird der Zähler vom Wächter unten, sobald der Dienst antwortet.
ATTEMPTS_F=/data/graphhopper_attempts
KEY="${GH_VERSION:-unbekannt}|${JAVA_OPTS:-}|$(cat config.yml "$0" | md5sum | cut -c1-12)|$(stat -c %Y "$PBF")"
ATTEMPTS=0
if [ -f "$ATTEMPTS_F" ]; then
  PREV="$(cat "$ATTEMPTS_F")"   # Format: <anzahl>|<schlüssel>
  if [ "${PREV#*|}" = "$KEY" ]; then ATTEMPTS="${PREV%%|*}"; fi
  case "$ATTEMPTS" in ''|*[!0-9]*) ATTEMPTS=0 ;; esac
fi
if [ "$ATTEMPTS" -ge 3 ]; then
  status "Fehler" "Routing-Dienst ${ATTEMPTS}x beim Start abgestürzt - Ursache in: docker logs baumradar-graphhopper"
  echo "FEHLER: bereits ${ATTEMPTS}x beim Start abgestürzt — halte an, statt endlos neu zu versuchen."
  echo "Abhilfe: Ursache beheben (Update, Konfiguration, GH_JAVA_OPTS) — jede Änderung setzt den Zähler zurück."
  sleep infinity
fi
printf '%s|%s' "$((ATTEMPTS + 1))" "$KEY" > "$ATTEMPTS_F"
( while sleep 5; do curl -sf -o /dev/null http://127.0.0.1:8989/info && { rm -f "$ATTEMPTS_F"; break; }; done ) &

if [ -d "$CACHE" ]; then
  status "startet Routing-Dienst"
else
  MB="$(du -m "$PBF" | cut -f1)"
  status "baut Routing-Graph" "$MB MB OSM-Daten"
  # Herzschlag, bis der Dienst antwortet: der Graph-Bau läuft komplett im exec'ten
  # Java-Prozess — ohne frische Stempel meldet das Overlay nach 15 min "hängt evtl.".
  ( S0=$SECONDS
    while sleep 60; do
      curl -sf -o /dev/null http://127.0.0.1:8989/info && break || true
      status "baut Routing-Graph" "$MB MB OSM-Daten, läuft seit $(( (SECONDS - S0) / 60 )) min"
    done ) &
fi

exec java ${JAVA_OPTS:--Xmx2g -Xms1g} -jar graphhopper-web.jar server config.yml
