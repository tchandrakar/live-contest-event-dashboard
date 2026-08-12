#!/usr/bin/env bash
#
# One command to get the live contest leaderboard running.
#
#   ./run.sh          start Postgres and the API, then serve the board on :8080
#   ./run.sh test     run the full test suite (needs Docker for Testcontainers)
#   ./run.sh stop     stop Postgres and remove the container
#   ./run.sh reset    stop Postgres and delete its volume, wiping all contests
#   ./run.sh demo     start everything, then seed a live contest with players
#
# Everything it needs beyond a JDK and Docker is fetched by the Gradle wrapper,
# so a fresh clone needs no other setup.

set -euo pipefail

cd "$(dirname "$0")"

readonly APP_PORT="${LEADERBOARD_HTTP_PORT:-8080}"
readonly DB_PORT="${LEADERBOARD_DB_PORT:-5432}"
readonly COMPOSE_SERVICE="postgres"

# --- output -----------------------------------------------------------------

if [[ -t 1 ]]; then
  readonly C_RESET=$'\033[0m' C_BOLD=$'\033[1m' C_DIM=$'\033[2m'
  readonly C_RED=$'\033[31m' C_GREEN=$'\033[32m' C_YELLOW=$'\033[33m'
else
  readonly C_RESET='' C_BOLD='' C_DIM='' C_RED='' C_GREEN='' C_YELLOW=''
fi

step() { printf '%s==>%s %s%s%s\n' "$C_GREEN" "$C_RESET" "$C_BOLD" "$1" "$C_RESET"; }
info() { printf '    %s%s%s\n' "$C_DIM" "$1" "$C_RESET"; }
warn() { printf '%swarning:%s %s\n' "$C_YELLOW" "$C_RESET" "$1" >&2; }
die() { printf '%serror:%s %s\n' "$C_RED" "$C_RESET" "$1" >&2; exit 1; }

# --- prerequisites ----------------------------------------------------------

require_java() {
  if command -v java >/dev/null 2>&1; then
    return
  fi
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
    return
  fi
  die "no java found. Install a JDK 17 or newer (the build provisions Java 21 itself):
       brew install openjdk@21"
}

# Bring the Docker daemon up if we can. On macOS this is usually colima or
# Docker Desktop; starting it here is the difference between one command and
# three.
require_docker() {
  command -v docker >/dev/null 2>&1 \
    || die "no docker found. Install Docker Desktop, or: brew install colima docker docker-compose"

  if docker info >/dev/null 2>&1; then
    return
  fi

  if command -v colima >/dev/null 2>&1; then
    step "Docker is not running — starting colima"
    # A stale lock from a previous unclean shutdown makes the VM refuse to
    # attach its disk. Clearing it is safe: the VM is already not running.
    colima start --cpu 4 --memory 6 >/dev/null 2>&1 || {
      info "first attempt failed, clearing a stale VM lock and retrying"
      colima stop --force >/dev/null 2>&1 || true
      colima start --cpu 4 --memory 6 >/dev/null 2>&1 \
        || die "could not start colima. Run 'colima start' yourself to see why."
    }
  elif [[ -d /Applications/Docker.app ]]; then
    step "Docker is not running — starting Docker Desktop"
    open -a Docker
  else
    die "the Docker daemon is not running. Start Docker Desktop or run 'colima start'."
  fi

  info "waiting for the Docker daemon"
  for _ in $(seq 1 60); do
    if docker info >/dev/null 2>&1; then
      return
    fi
    sleep 2
  done
  die "the Docker daemon did not come up within 2 minutes"
}

compose() {
  if docker compose version >/dev/null 2>&1; then
    docker compose "$@"
  elif command -v docker-compose >/dev/null 2>&1; then
    docker-compose "$@"
  else
    die "neither 'docker compose' nor 'docker-compose' is available"
  fi
}

# --- postgres ---------------------------------------------------------------

start_postgres() {
  step "Starting Postgres on :${DB_PORT}"
  compose up -d "$COMPOSE_SERVICE"

  info "waiting for it to accept connections"
  for _ in $(seq 1 60); do
    if compose exec -T "$COMPOSE_SERVICE" pg_isready -U leaderboard -d leaderboard >/dev/null 2>&1; then
      info "ready"
      return
    fi
    sleep 1
  done
  compose logs --tail 30 "$COMPOSE_SERVICE" >&2
  die "Postgres did not become ready within 60 seconds"
}

port_in_use() {
  lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
}

# --- commands ---------------------------------------------------------------

cmd_start() {
  require_java
  require_docker
  start_postgres

  if port_in_use "$APP_PORT"; then
    die "port ${APP_PORT} is already in use. Stop whatever holds it, or set
       LEADERBOARD_HTTP_PORT=8081 ./run.sh"
  fi

  step "Building and starting the API"
  info "the first build downloads the Java 21 toolchain and dependencies — expect a few minutes"
  info "schema migrations run automatically at startup"
  printf '\n    %sBoard:%s   http://localhost:%s/\n' "$C_BOLD" "$C_RESET" "$APP_PORT"
  printf '    %sHealth:%s  http://localhost:%s/healthz\n\n' "$C_BOLD" "$C_RESET" "$APP_PORT"

  exec ./gradlew run --console=plain -q
}

cmd_test() {
  require_java
  require_docker
  step "Running the test suite"
  info "integration tests start their own throwaway Postgres via Testcontainers"
  ./gradlew test --console=plain
  step "Tests passed"
  info "report: build/reports/tests/test/index.html"
}

cmd_stop() {
  step "Stopping Postgres"
  compose down
  info "data is preserved in the leaderboard-pgdata volume; use './run.sh reset' to wipe it"
}

cmd_reset() {
  step "Stopping Postgres and deleting its data"
  compose down -v
  info "all contests and entries are gone"
}

cmd_demo() {
  require_java
  require_docker
  start_postgres

  if port_in_use "$APP_PORT"; then
    die "port ${APP_PORT} is already in use"
  fi

  step "Starting the API in the background"
  ./gradlew run --console=plain -q &
  local app_pid=$!
  # Kill the whole process group: gradle's daemon spawns the JVM as a child, so
  # killing only the wrapper leaves the server holding the port.
  trap 'kill -- -'"$app_pid"' 2>/dev/null || kill '"$app_pid"' 2>/dev/null || true' EXIT INT TERM

  info "waiting for the API to answer"
  local ready=""
  for _ in $(seq 1 120); do
    if curl -fsS "http://localhost:${APP_PORT}/healthz" >/dev/null 2>&1; then
      ready=1
      break
    fi
    if ! kill -0 "$app_pid" 2>/dev/null; then
      die "the API exited during startup"
    fi
    sleep 2
  done
  [[ -n "$ready" ]] || die "the API did not answer within 4 minutes"

  step "Seeding a demo contest"
  local contest="demo-$(date +%s)"
  local ends_at
  ends_at="$(date -u -v+1H '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null \
    || date -u -d '+1 hour' '+%Y-%m-%dT%H:%M:%SZ')"

  curl -fsS -X POST "http://localhost:${APP_PORT}/contests" \
    -H 'Content-Type: application/json' \
    -d "{\"contestId\":\"${contest}\",\"name\":\"Demo Contest\",\"endsAt\":\"${ends_at}\",\"graceWindowSeconds\":5}" \
    >/dev/null
  info "created contest ${contest}, ending at ${ends_at}"

  for i in $(seq 1 40); do
    curl -fsS -X POST "http://localhost:${APP_PORT}/contests/${contest}/scores" \
      -H 'Content-Type: application/json' \
      -d "{\"userId\":\"player${i}\",\"score\":$((RANDOM % 100000))}" >/dev/null
  done
  info "submitted 40 players"

  printf '\n    %sBoard:%s  http://localhost:%s/  (enter contest id %s)\n' \
    "$C_BOLD" "$C_RESET" "$APP_PORT" "$contest"
  printf '    %sTop 10:%s curl -s http://localhost:%s/contests/%s/leaderboard?limit=10\n' \
    "$C_BOLD" "$C_RESET" "$APP_PORT" "$contest"
  printf '    %sA rank:%s curl -s http://localhost:%s/contests/%s/rank/player7\n\n' \
    "$C_BOLD" "$C_RESET" "$APP_PORT" "$contest"
  printf '    %sCtrl-C to stop.%s\n\n' "$C_DIM" "$C_RESET"

  wait "$app_pid"
}

usage() {
  cat <<'USAGE'
Live contest leaderboard

  ./run.sh          start Postgres and the API on :8080
  ./run.sh demo     start everything and seed a contest with 40 players
  ./run.sh test     run the full test suite
  ./run.sh stop     stop Postgres, keeping its data
  ./run.sh reset    stop Postgres and wipe its data

Environment:
  LEADERBOARD_HTTP_PORT   port for the API           (default 8080)
  LEADERBOARD_DB_PORT     port Postgres binds to     (default 5432)
USAGE
}

case "${1:-start}" in
  start) cmd_start ;;
  test) cmd_test ;;
  stop) cmd_stop ;;
  reset) cmd_reset ;;
  demo) cmd_demo ;;
  -h | --help | help) usage ;;
  *) usage; die "unknown command '${1}'" ;;
esac
