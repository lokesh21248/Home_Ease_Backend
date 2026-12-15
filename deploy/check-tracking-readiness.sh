#!/usr/bin/env bash
# HomeEase tracking readiness: read-only diagnostics. Never prints secret values or coordinates.
#
# Run on the backend EC2 host:
#   sudo bash deploy/check-tracking-readiness.sh                 # services, shared secrets, Redis, Google Routes
#   sudo bash deploy/check-tracking-readiness.sh <bookingId>     # also: what happened to that booking's tracking
#
# The Google Routes check makes one billed computeRoutes call between two public landmarks.
# Env overrides (used for testing): SUDO, SYSTEMCTL, JOURNALCTL, NGINX_LOG_DIR, ROUTES_URL, SINCE.
set -uo pipefail

SUDO="${SUDO-}"
SYSTEMCTL="${SYSTEMCTL:-systemctl}"
JOURNALCTL="${JOURNALCTL:-journalctl}"
NGINX_LOG_DIR="${NGINX_LOG_DIR:-/var/log/nginx}"
ROUTES_URL="${ROUTES_URL:-https://routes.googleapis.com/directions/v2:computeRoutes}"
GEOCODE_URL="${GEOCODE_URL:-https://maps.googleapis.com/maps/api/geocode/json}"
SINCE="${SINCE:-24 hours ago}"
BOOKING="${1:-}"

if [ -n "$BOOKING" ] && ! printf '%s' "$BOOKING" | grep -qiE '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'; then
  echo "usage: $0 [bookingId]   (bookingId is a UUID)"; exit 2
fi

echo "HOME EASE | tracking readiness | $(date -u +%FT%TZ)"
echo "============================================"

first_unit() { local u; for u in "$@"; do $SYSTEMCTL cat "$u" >/dev/null 2>&1 && { echo "$u"; return; }; done; }
CORE="$(first_unit homeease-core homeease-backend)"
TRACKING="$(first_unit homeease-tracking)"

for unit in "$CORE" "$TRACKING" nginx; do
  [ -z "$unit" ] && continue
  state="$($SYSTEMCTL is-active "$unit" 2>/dev/null || true)"
  printf '%-26s %s\n' "$unit" "${state:-unknown}"
done
[ -z "$CORE" ] && echo "core unit not found (homeease-core / homeease-backend)"
[ -z "$TRACKING" ] && echo "tracking unit not found (homeease-tracking)"

COMPOSE_ENV=""
if [ -z "$CORE" ] && [ -z "$TRACKING" ]; then
  for candidate in "${COMPOSE_ENV_FILE:-}" ".env" "$HOME/Home_Ease_Backend/.env"; do
    [ -n "$candidate" ] && [ -f "$candidate" ] && { COMPOSE_ENV="$candidate"; break; }
  done
  if command -v docker >/dev/null 2>&1; then
    echo "--- Docker Compose containers ---"
    $SUDO docker ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}" 2>/dev/null | grep -E "NAMES|homeease" || true
  fi
fi

compose_val() {
  [ -n "$COMPOSE_ENV" ] || return 1
  $SUDO grep -h "^$1=" "$COMPOSE_ENV" 2>/dev/null | tail -n1 | cut -d= -f2- | tr -d '\r' | sed -E "s/^[\"']//; s/[\"']$//"
}

check_url() {
  local code
  code="$(curl --silent --output /dev/null --max-time 6 --write-out '%{http_code}' "$2" 2>/dev/null || true)"
  printf '%-26s HTTP %s\n' "$1" "${code:-unreachable}"
}
check_url "core actuator" "http://127.0.0.1:8080/actuator/health"
check_url "tracking health" "http://127.0.0.1:8082/api/v1/health"

# Value of KEY from a unit's environment (EnvironmentFile first, then Environment=). Callers must never print it.
env_files() { $SYSTEMCTL show -p EnvironmentFiles --value "$1" 2>/dev/null | tr ' ' '\n' | grep '^/'; }
unit_value() { # unit key
  local f v
  for f in $(env_files "$1"); do
    v="$($SUDO grep -h "^$2=" "$f" 2>/dev/null | tail -n1 | cut -d= -f2- | tr -d '\r' | sed -E "s/^[\"']//; s/[\"']$//")"
    [ -n "$v" ] && { printf '%s' "$v"; return 0; }
  done
  v="$($SYSTEMCTL show -p Environment --value "$1" 2>/dev/null | tr ' ' '\n' | grep "^$2=" | tail -n1 | cut -d= -f2-)"
  [ -n "$v" ] && printf '%s' "$v"
}
defined_empty() { # unit key: present in an environment file with no value
  local f
  for f in $(env_files "$1"); do $SUDO grep -qE "^$2=(\"\"|'')?[[:space:]]*$" "$f" 2>/dev/null && return 0; done
  return 1
}
redis_target() { # unit -> host:port/tls without credentials
  local url host port tls
  url="$(unit_value "$1" REDIS_URL)"; [ -z "$url" ] && url="$(unit_value "$1" UPSTASH_REDIS_URL)"
  if [ -n "$url" ]; then
    case "$url" in rediss://*) tls=tls ;; *) tls=plain ;; esac
    url="${url#*://}"; url="${url##*@}"; url="${url%%\?*}"; printf '%s %s' "${url%%/*}" "$tls"
  else
    host="$(unit_value "$1" REDIS_HOST)"; port="$(unit_value "$1" REDIS_PORT)"; tls="$(unit_value "$1" REDIS_SSL_ENABLED)"
    printf '%s:%s %s' "${host:-localhost}" "${port:-6379}" "$([ "$tls" = true ] && echo tls || echo plain)"
  fi
}

echo "--- shared configuration (compared, never printed) ---"
if [ -n "$CORE" ] && [ -n "$TRACKING" ]; then
  a="$(unit_value "$CORE" JWT_SECRET)"; b="$(unit_value "$TRACKING" JWT_SECRET)"
  if [ -z "$a" ] || [ -z "$b" ]; then echo "JWT_SECRET: cannot compare (core set: $([ -n "$a" ] && echo yes || echo no), tracking set: $([ -n "$b" ] && echo yes || echo no); run with sudo)"
  elif [ "$a" = "$b" ]; then echo "JWT_SECRET: same in core and tracking"
  else echo "JWT_SECRET: DIFFERENT -> tracking rejects tokens issued by core (worker GPS gets 401)"; fi
  a="$(redis_target "$CORE")"; b="$(redis_target "$TRACKING")"
  if [ "$a" = "$b" ]; then echo "Redis server: same in core and tracking (${a##* })"
  else echo "Redis server: DIFFERENT -> core cannot see the worker's GPS (route answers WORKER_LOCATION_UNAVAILABLE)"; fi
  unset a b
elif [ -n "$COMPOSE_ENV" ]; then
  jwt_c="$(compose_val JWT_SECRET || true)"
  echo "Docker Compose .env found ($COMPOSE_ENV); core & tracking share this env_file"
  echo "JWT_SECRET set: $([ -n "$jwt_c" ] && echo yes || echo no)"
  unset jwt_c
else
  echo "skipped: units not found"
fi

echo "--- Google Routes & Geocoding APIs with the server's key ---"
key=""; source_name=""; geocode_key=""
if [ -n "$CORE" ]; then
  if defined_empty "$CORE" GOOGLE_ROUTES_API_KEY; then
    echo "GOOGLE_ROUTES_API_KEY is defined but EMPTY: core then has no routing key (it does not fall back). Remove the line or set it."
  fi
  key="$(unit_value "$CORE" GOOGLE_ROUTES_API_KEY)"; source_name=GOOGLE_ROUTES_API_KEY
  if [ -z "$key" ]; then key="$(unit_value "$CORE" GOOGLE_MAPS_API_KEY)"; source_name=GOOGLE_MAPS_API_KEY; fi
  geocode_key="$(unit_value "$CORE" GOOGLE_MAPS_API_KEY)"
elif [ -n "$COMPOSE_ENV" ]; then
  key="$(compose_val GOOGLE_ROUTES_API_KEY || true)"; source_name=GOOGLE_ROUTES_API_KEY
  if [ -z "$key" ]; then key="$(compose_val GOOGLE_MAPS_API_KEY || true)"; source_name=GOOGLE_MAPS_API_KEY; fi
  geocode_key="$(compose_val GOOGLE_MAPS_API_KEY || true)"
fi
if [ -z "$key" ]; then
  echo "no server routing key readable -> route answers ROUTING_NOT_CONFIGURED if it is really unset (run with sudo)"
else
  tmp="$(mktemp -d)"; ( umask 077; printf 'X-Goog-Api-Key: %s\n' "$key" > "$tmp/h" ); unset key
  code="$(curl --silent --max-time 10 --output "$tmp/body" --write-out '%{http_code}' -X POST "$ROUTES_URL" \
    -H @"$tmp/h" -H 'Content-Type: application/json' -H 'X-Goog-FieldMask: routes.distanceMeters,routes.polyline.encodedPolyline' \
    -d '{"origin":{"location":{"latLng":{"latitude":17.3616,"longitude":78.4747}}},"destination":{"location":{"latLng":{"latitude":17.4504,"longitude":78.3810}}},"travelMode":"DRIVE"}' || true)"
  if [ "$code" = 200 ] && grep -q 'encodedPolyline' "$tmp/body"; then
    echo "$source_name (Routes API): HTTP 200, road polyline returned"
  else
    echo "$source_name (Routes API): HTTP ${code:-none} $(grep -oE '"(status|reason)"[[:space:]]*:[[:space:]]*"[A-Z_]+"' "$tmp/body" 2>/dev/null | sed -E 's/.*"([A-Z_]+)"$/\1/' | tr '\n' ' ')"
  fi
  if [ -n "$geocode_key" ]; then
    ( umask 077; printf 'url = "%s?latlng=17.4485,78.3748&key=%s"\n' "$GEOCODE_URL" "$geocode_key" > "$tmp/geo.cfg" ); unset geocode_key
    gcode="$(curl --silent --max-time 10 --output "$tmp/gbody" --write-out '%{http_code}' -K "$tmp/geo.cfg" || true)"
    gstatus="$(grep -oE '"status"[[:space:]]*:[[:space:]]*"[A-Z_]+"' "$tmp/gbody" 2>/dev/null | head -n1 | sed -E 's/.*"([A-Z_]+)"$/\1/' || true)"
    if [ "$gcode" = 200 ] && [ "$gstatus" = "OK" ]; then
      echo "GOOGLE_MAPS_API_KEY (Geocoding API): HTTP 200, status OK"
    else
      echo "GOOGLE_MAPS_API_KEY (Geocoding API): HTTP ${gcode:-none} status=${gstatus:-unknown}"
    fi
  else
    echo "GOOGLE_MAPS_API_KEY (Geocoding API): not set"
  fi
  rm -rf "$tmp"
fi

if [ -n "$BOOKING" ]; then
  echo "--- booking $BOOKING: requests seen by Nginx (count, method, path, status) ---"
  requests="$($SUDO cat "$NGINX_LOG_DIR"/access.log.1 "$NGINX_LOG_DIR"/access.log 2>/dev/null | grep -i -- "$BOOKING" \
    | sed -nE 's/.*"(GET|POST|PUT|PATCH|DELETE) ([^ ?"]+)[^"]*" ([0-9]{3}) .*/\1 \2 \3/p' \
    | sed "s/$BOOKING/{id}/Ig" | sort | uniq -c | sort -rn)"
  if [ -n "$requests" ]; then echo "$requests"; else echo "none found in $NGINX_LOG_DIR/access.log (run with sudo; check the log path)"; fi

  echo "--- booking $BOOKING: service log lines since '$SINCE' (last 60, coordinates and tokens hidden) ---"
  units=(); [ -n "$CORE" ] && units+=(-u "$CORE"); [ -n "$TRACKING" ] && units+=(-u "$TRACKING")
  $SUDO $JOURNALCTL "${units[@]}" --since "$SINCE" --no-pager 2>/dev/null \
    | grep -iE "$BOOKING|Road routing is DISABLED|Routes API (rejected|error|quota)" | tail -n 60 \
    | sed -E 's/Bearer [A-Za-z0-9._-]+/Bearer <hidden>/g; s/-?[0-9]{1,3}\.[0-9]{4,}/<hidden>/g; s/((lat|lng|lon|latitude|longitude)=)-?[0-9]+(\.[0-9]+)?/\1<hidden>/Ig'
  cat <<'GUIDE'
--- how to read it ---
POST .../{id}/location  200 GPS stored | 400 fix rejected (accuracy over 50 m, bad time) | 401 worker token refused
                        403 no assignment or another worker | 409 booking not ON_THE_WAY or already ended
GET  .../{id}/route     200 line sent  | 401/403 caller not allowed | 409 not travelling, or no/old worker GPS
                        422 service address has no location | 503 Google key | 502/504 Google failed
                        The exact code is on the "[ROUTE_DIAG]" log line.
No .../location requests at all: the worker app is not sending GPS (permission, trip not started, or old build).
No .../route requests at all: the customer app never received a worker position, or is an old build.
GUIDE
fi
echo "--- done (read-only; no secrets or coordinates printed) ---"
