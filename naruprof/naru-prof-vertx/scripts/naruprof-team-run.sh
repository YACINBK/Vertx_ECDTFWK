#!/usr/bin/env bash
# NaruProf team run over Tailscale, Vert.x + renderer computer (Ubuntu 24.04).
# Follows docs/INTEGRATION-VERTX.md, the confirmed team configuration.
#
#   scripts/naruprof-team-run.sh start   start Vert.x (integrated profile) on $VERTX_TS_IP:8081 and the
#                                        renderer on $VERTX_TS_IP:3000; Ctrl+C stops both
#   scripts/naruprof-team-run.sh check   the handoff's probes against the running services and peers
#
# Configuration comes from the environment, or from a private file (never committed):
#   NARUPROF_ENV_FILE   default ~/.config/naruprof/team.env  (chmod 600; plain `NAME=value` lines)
# Required: NARU_TS_IP KONG_TS_IP DITTO_TS_IP NARUPROF_PROFILE_ID LH_ALLOWED_HOSTS
#           GATEWAY_TO_VERTX_TOKEN RENDERER_TO_VERTX_TOKEN VERTX_TO_NARU_TOKEN VERTX_TO_TWIN_TOKEN
# Optional: VERTX_TS_IP (default: `tailscale ip -4`), JAVA_HOME, MAVEN_BIN, NODE_BIN
# Tokens are never printed.
set -euo pipefail

MODULE="$(cd "$(dirname "$0")/.." && pwd)"
ENV_FILE="${NARUPROF_ENV_FILE:-$HOME/.config/naruprof/team.env}"
if [[ -f "$ENV_FILE" ]]; then
  if [[ "$(stat -c %a "$ENV_FILE")" != "600" ]]; then
    echo "refusing $ENV_FILE: it holds tokens, run: chmod 600 $ENV_FILE" >&2; exit 2
  fi
  set -a; # shellcheck disable=SC1090
  source "$ENV_FILE"; set +a
fi

VERTX_TS_IP="${VERTX_TS_IP:-$(tailscale ip -4 2>/dev/null | head -1 || true)}"
required=(VERTX_TS_IP NARU_TS_IP KONG_TS_IP DITTO_TS_IP NARUPROF_PROFILE_ID LH_ALLOWED_HOSTS
          GATEWAY_TO_VERTX_TOKEN RENDERER_TO_VERTX_TOKEN VERTX_TO_NARU_TOKEN VERTX_TO_TWIN_TOKEN)
missing=()
for name in "${required[@]}"; do [[ -n "${!name:-}" ]] || missing+=("$name"); done
if (( ${#missing[@]} )); then
  echo "missing: ${missing[*]}" >&2
  echo "set them in $ENV_FILE (chmod 600) or the environment; see docs/INTEGRATION-VERTX.md" >&2
  exit 2
fi

# The handoff's settings, derived from the addresses.
export VERTX_HOST="$VERTX_TS_IP" VERTX_PORT=8081
export VERTX_URL="http://${VERTX_TS_IP}:8081"
export NARU_HTTP_URL="http://${NARU_TS_IP}:8082"
export TWIN_URL="http://${DITTO_TS_IP}:8083"
export LH_DESKTOP_SERVER=false
export NARUPROF_PROFILE_ID LH_ALLOWED_HOSTS GATEWAY_TO_VERTX_TOKEN RENDERER_TO_VERTX_TOKEN VERTX_TO_NARU_TOKEN VERTX_TO_TWIN_TOKEN
PUBLIC="http://${KONG_TS_IP}:8080"
MAVEN="${MAVEN_BIN:-mvn}"
NODE="${NODE_BIN:-node}"

start() {
  local logs="$MODULE/.team-run/logs"; mkdir -p "$logs"
  local pids=()
  stop() { trap - INT TERM EXIT; echo; echo "stopping…"; for pid in "${pids[@]}"; do kill -TERM -- "-$pid" 2>/dev/null || true; done; wait || true; }
  trap stop INT TERM EXIT

  echo "Vert.x facade → ${VERTX_HOST}:8081   (log: $logs/vertx.log)"
  ( cd "$MODULE" && exec setsid "$MAVEN" -o -q spring-boot:run ) >"$logs/vertx.log" 2>&1 &
  pids+=($!)
  for _ in $(seq 1 120); do
    curl -fsS --max-time 2 "http://${VERTX_HOST}:8081/internal/health/ready" >/dev/null 2>&1 && break
    kill -0 "${pids[0]}" 2>/dev/null || { echo "Vert.x exited; last lines:"; tail -20 "$logs/vertx.log"; exit 1; }
    sleep 1
  done
  curl -fsS --max-time 2 "http://${VERTX_HOST}:8081/internal/health/ready" >/dev/null || { echo "Vert.x not ready after 120 s"; exit 1; }
  echo "  ready"

  echo "renderer      → ${VERTX_TS_IP}:3000   (log: $logs/renderer.log)"
  mkdir -p "$MODULE/.team-run/renderer-data"
  ( cd "$MODULE/learnharness" && HOSTNAME="$VERTX_TS_IP" PORT=3000 LH_DATA_DIR="$MODULE/.team-run/renderer-data" \
      exec setsid "$NODE" scripts/naruprof-renderer-start.mjs ) >"$logs/renderer.log" 2>&1 &
  pids+=($!)
  for _ in $(seq 1 60); do
    curl -fsS -o /dev/null --max-time 5 "http://${VERTX_TS_IP}:3000/" 2>/dev/null && break
    kill -0 "${pids[1]}" 2>/dev/null || { echo "renderer exited; last lines:"; tail -20 "$logs/renderer.log"; exit 1; }
    sleep 1
  done
  echo "  ready"
  echo
  echo "Give the NARU and Kong owners: facade http://${VERTX_TS_IP}:8081  renderer http://${VERTX_TS_IP}:3000"
  echo "Testers open Kong: ${PUBLIC}/      Run '$0 check' in another terminal.  Ctrl+C stops both."
  wait -n "${pids[@]}" || true
  echo "a service exited; see $logs"
}

PASS=0; FAIL=0
ok()   { echo "  PASS  $*"; PASS=$((PASS + 1)); }
bad()  { echo "  FAIL  $*"; FAIL=$((FAIL + 1)); }
note() { echo "  INFO  $*"; }
# status_of URL [curl args…] → HTTP status (000 when unreachable)
status_of() { local url="$1"; shift; curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$@" "$url" || true; }
body_of()   { local url="$1"; shift; curl -s --max-time 10 "$@" "$url" || true; }
gateway()   { printf '%s\n' -H "Authorization: Bearer ${GATEWAY_TO_VERTX_TOKEN}" -H "Host: ${KONG_TS_IP}:8080" \
                -H "X-Forwarded-Proto: http" -H "Origin: ${PUBLIC}"; }

# listening PORT → true when something listens on $VERTX_TS_IP:PORT (Java shows [::ffff:a.b.c.d]:port)
listening() { ss -ltnH "sport = :$1" | awk '{print $4}' | grep -qE "(^|\[::ffff:)${VERTX_TS_IP//./\\.}\]?:$1\$"; }

check() {
  echo "== network"
  # `tailscale ping` exits 1 when no DIRECT path forms, even after a relayed (DERP) pong; a pong is reachability.
  local pong; pong=$(timeout 20 tailscale ping -c 2 --timeout 5s "$NARU_TS_IP" 2>&1 | grep -m1 '^pong' || true)
  if [[ -n "$pong" ]]; then ok "tailscale reaches NARU: ${pong#pong from }"; else bad "tailscale ping NARU ${NARU_TS_IP}: no pong"; fi
  listening 8081 && ok "facade listens on ${VERTX_TS_IP}:8081" || bad "facade not listening on ${VERTX_TS_IP}:8081"
  listening 3000 && ok "renderer listens on ${VERTX_TS_IP}:3000" || bad "renderer not listening on ${VERTX_TS_IP}:3000"

  echo "== private health (no token)"
  local s
  s=$(status_of "http://${NARU_TS_IP}:8082/internal/health/ready");  [[ $s == 200 ]] && ok "NARU ready" || bad "NARU ready → $s"
  s=$(status_of "http://${DITTO_TS_IP}:8083/internal/health/ready"); [[ $s == 200 ]] && ok "twin ready" || note "twin ready → $s (503 is allowed while initializing)"
  s=$(status_of "${VERTX_URL}/internal/health/ready");               [[ $s == 200 ]] && ok "facade ready" || bad "facade ready → $s"
  s=$(status_of "http://${VERTX_TS_IP}:3000/");                      [[ $s == 200 ]] && ok "renderer / → 200" || bad "renderer / → $s"

  echo "== settings agree: NARU (Vert.x credential), facade as Kong, facade as renderer SSR"
  local naru public ssr
  naru=$(body_of "${NARU_HTTP_URL}/api/settings" -H "Authorization: Bearer ${VERTX_TO_NARU_TOKEN}")
  mapfile -t gw < <(gateway)
  public=$(body_of "${VERTX_URL}/api/settings" "${gw[@]}")
  ssr=$(body_of "${VERTX_URL}/api/settings" -H "Authorization: Bearer ${RENDERER_TO_VERTX_TOKEN}")
  [[ -n "$naru" && "$naru" == "$public" ]] && ok "public settings == NARU settings" || bad "public settings differ from NARU (or empty)"
  [[ -n "$ssr" && "$ssr" == "$public" ]] && ok "renderer SSR settings == public settings" || bad "renderer SSR settings differ (or empty)"

  echo "== boundary refusals"
  s=$(status_of "${VERTX_URL}/api/settings"); [[ $s == 401 ]] && ok "no service token → 401" || bad "no service token → $s"
  s=$(status_of "${VERTX_URL}/api/chats" -X POST -H "Authorization: Bearer ${RENDERER_TO_VERTX_TOKEN}" \
        -H 'content-type: application/json' --data '{"title":"probe"}')
  [[ $s == 403 ]] && ok "renderer credential cannot write → 403" || bad "renderer credential write → $s"
  s=$(status_of "${VERTX_URL}/api/chats" -X POST -H "Authorization: Bearer ${GATEWAY_TO_VERTX_TOKEN}" \
        -H "Host: ${KONG_TS_IP}:8080" -H "X-Forwarded-Proto: http" -H "Origin: http://evil.example" \
        -H 'content-type: application/json' --data '{"title":"probe"}')
  [[ $s == 403 ]] && ok "cross-site write through the gateway → 403" || bad "cross-site write → $s"

  echo "== twin: private summary vs public summary (bounded lag allowed)"
  local private_s public_s private_b public_b
  private_s=$(status_of "${TWIN_URL}/internal/v1/profiles/${NARUPROF_PROFILE_ID}/summary" -H "Authorization: Bearer ${VERTX_TO_TWIN_TOKEN}")
  public_s=$(status_of "${VERTX_URL}/api/naruprof/twin/summary" "${gw[@]}")
  private_b=$(body_of "${TWIN_URL}/internal/v1/profiles/${NARUPROF_PROFILE_ID}/summary" -H "Authorization: Bearer ${VERTX_TO_TWIN_TOKEN}")
  public_b=$(body_of "${VERTX_URL}/api/naruprof/twin/summary" "${gw[@]}")
  note "private ${private_s}: ${private_b}"
  note "public  ${public_s}: ${public_b}"
  [[ "$private_s" == "$public_s" ]] && ok "twin status passes through (${public_s})" || bad "twin status private ${private_s} ≠ public ${public_s}"

  echo "== through Kong (public origin, no service token)"
  s=$(status_of "${PUBLIC}/api/settings"); [[ $s == 200 ]] && ok "Kong /api/settings → 200" || bad "Kong /api/settings → $s"
  s=$(status_of "${PUBLIC}/");             [[ $s == 200 ]] && ok "Kong / (renderer) → 200" || bad "Kong / → $s"
  s=$(status_of "${PUBLIC}/internal/health/ready"); [[ $s != 200 ]] && ok "Kong blocks /internal (→ $s)" || bad "Kong exposes /internal"

  echo
  echo "passed ${PASS}, failed ${FAIL}"
  echo "Not covered here: full streaming, route inventory, browser and Electron acceptance (handoff: 'Tests and completion evidence')."
  (( FAIL == 0 ))
}

case "${1:-}" in
  start) start ;;
  check) check ;;
  *) echo "usage: $0 start|check" >&2; exit 2 ;;
esac
