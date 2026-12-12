#!/bin/sh
# Wird vom offiziellen nginx-Image beim Containerstart ausgeführt (docker-entrypoint.d).
# Schreibt die Stack-Konfiguration als stack.json ins Web-Root: der Client erfährt so,
# welche Module dieser Stack überhaupt laden SOLL (Statusanzeige: "lädt" vs. "deaktiviert").
set -e
routing="${STACK_ROUTING:-1}"
geocoding="${STACK_GEOCODING:-1}"
cities="${CITY_FILTER:-}"
[ "$routing" = "0" ] && routing=false || routing=true
[ "$geocoding" = "0" ] && geocoding=false || geocoding=true
# Schalter PUBLIC_OGC_API: gibt OGC API Features über den Web-Port frei. Ab Werk
# aus — dann reicht nginx von GeoServer nur durch, was die App selbst braucht.
# Ist er an, entsteht hier die zusätzliche nginx-Regel (nur lesend: alles außer
# GET/HEAD wird abgewiesen), und der Client zeigt den Hinweis in der Kopfzeile.
case "${PUBLIC_OGC_API:-false}" in
    true|TRUE|1|yes|ja) ogcapi=true ;;
    *) ogcapi=false ;;
esac
optional=/etc/nginx/baumradar-optional
mkdir -p "$optional"
rm -f "$optional"/*.conf
if [ "$ogcapi" = "true" ]; then
    cat > "$optional/ogcapi.conf" <<'EOF'
location /geoserver/ogc/features/ {
    limit_except GET { deny all; }
    proxy_pass http://geoserver:8080/geoserver/ogc/features/;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_read_timeout 120s;
}
EOF
fi
printf '{"routing":%s,"geocoding":%s,"cityFilter":"%s","ogcApi":%s}\n' \
    "$routing" "$geocoding" "$cities" "$ogcapi" > /usr/share/nginx/html/stack.json
