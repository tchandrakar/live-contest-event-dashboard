#!/usr/bin/env bash
#
# One command to get the live contest leaderboard running.
#
#   ./run.sh          install anything missing, then start Postgres and the API
#   ./run.sh doctor   report what is installed and what is missing, change nothing
#   ./run.sh install  install prerequisites only
#   ./run.sh test     run the full test suite (needs Docker for Testcontainers)
#   ./run.sh stop     stop Postgres and remove the container
#   ./run.sh reset    stop Postgres and delete its volume, wiping all contests
#   ./run.sh demo     start everything, then seed a live contest with players
#
# On a machine with nothing installed this will offer to install a JDK and
# Docker for you. It always asks first and always shows the exact command it is
# about to run; set LEADERBOARD_AUTO_INSTALL=1 to skip the prompts in CI.

set -euo pipefail

cd "$(dirname "$0")"

readonly APP_PORT="${LEADERBOARD_HTTP_PORT:-8080}"
readonly DB_PORT="${LEADERBOARD_DB_PORT:-5432}"
readonly COMPOSE_SERVICE="postgres"
readonly JDK_FORMULA="openjdk@21"
readonly AUTO_INSTALL="${LEADERBOARD_AUTO_INSTALL:-0}"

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

# --- installing prerequisites -----------------------------------------------

# Ask before changing the machine. Installing software is the one thing in this
# script a user might not want done on their behalf, so it is always opt-in:
# explicit consent, or LEADERBOARD_AUTO_INSTALL=1, or we stop and print the
# command for them to run themselves.
confirm_install() {
  local what="$1" how="$2"

  if [[ "$AUTO_INSTALL" == "1" ]]; then
    info "installing ${what} (LEADERBOARD_AUTO_INSTALL=1)"
    return 0
  fi

  if [[ ! -t 0 ]]; then
    die "${what} is missing and this is not an interactive shell.
       Install it with:  ${how}
       Or re-run with:   LEADERBOARD_AUTO_INSTALL=1 ./run.sh"
  fi

  printf '\n    %s%s is missing.%s\n' "$C_BOLD" "$what" "$C_RESET"
  printf '    I can install it by running:  %s%s%s\n' "$C_BOLD" "$how" "$C_RESET"
  local reply
  read -r -p "    Install it now? [y/N] " reply
  case "$reply" in
    [yY] | [yY][eE][sS]) return 0 ;;
    *) die "declined. Install ${what} yourself with:  ${how}" ;;
  esac
}

os_name() {
  case "$(uname -s)" in
    Darwin) echo macos ;;
    Linux) echo linux ;;
    *) echo other ;;
  esac
}

have_brew() { command -v brew >/dev/null 2>&1; }

require_brew() {
  have_brew && return 0
  confirm_install "Homebrew" \
    '/bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"'
  step "Installing Homebrew"
  /bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"
  # A fresh install is not on PATH until the shell profile is re-read.
  if [[ -x /opt/homebrew/bin/brew ]]; then
    eval "$(/opt/homebrew/bin/brew shellenv)"
  elif [[ -x /usr/local/bin/brew ]]; then
    eval "$(/usr/local/bin/brew shellenv)"
  fi
  have_brew || die "Homebrew installed but is not on PATH. Open a new terminal and re-run."
}

# Gradle itself needs a JDK 17+; the build then provisions Java 21 via its
# toolchain, so any recent JDK is enough to bootstrap.
java_present() {
  command -v java >/dev/null 2>&1 && return 0
  [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]] && return 0
  return 1
}

# Homebrew's JDKs are keg-only and never land on PATH, so find one and export
# JAVA_HOME for the Gradle wrapper rather than asking the user to do it.
adopt_brew_jdk() {
  have_brew || return 1
  local prefix
  for formula in "$JDK_FORMULA" openjdk openjdk@17; do
    prefix="$(brew --prefix "$formula" 2>/dev/null || true)"
    if [[ -n "$prefix" && -x "${prefix}/bin/java" ]]; then
      export JAVA_HOME="${prefix}"
      export PATH="${prefix}/bin:${PATH}"
      return 0
    fi
  done
  return 1
}

ensure_java() {
  java_present && return 0
  adopt_brew_jdk && return 0

  case "$(os_name)" in
    macos)
      require_brew
      confirm_install "a JDK (${JDK_FORMULA})" "brew install ${JDK_FORMULA}"
      step "Installing ${JDK_FORMULA}"
      brew install "$JDK_FORMULA"
      adopt_brew_jdk || die "installed ${JDK_FORMULA} but could not locate it"
      ;;
    linux)
      die "no JDK found. Install one with your package manager, for example:
       sudo apt-get install -y openjdk-21-jdk     # Debian/Ubuntu
       sudo dnf install -y java-21-openjdk-devel  # Fedora/RHEL"
      ;;
    *)
      die "no JDK found and I do not know how to install one on this platform.
       Install a JDK 17 or newer and re-run."
      ;;
  esac
}

docker_cli_present() { command -v docker >/dev/null 2>&1; }
docker_daemon_up() { docker info >/dev/null 2>&1; }

ensure_docker_cli() {
  docker_cli_present && return 0

  case "$(os_name)" in
    macos)
      require_brew
      confirm_install "Docker (colima runtime + docker CLI)" \
        "brew install colima docker docker-compose"
      step "Installing colima, docker and docker-compose"
      brew install colima docker docker-compose
      ;;
    linux)
      die "no docker found. Install it with, for example:
       curl -fsSL https://get.docker.com | sudo sh
       sudo usermod -aG docker \"\$USER\"   # then log out and back in"
      ;;
    *)
      die "no docker found and I do not know how to install it on this platform."
      ;;
  esac
  docker_cli_present || die "docker installed but is not on PATH. Open a new terminal and re-run."
}

start_docker_daemon() {
  docker_daemon_up && return 0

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
    die "the Docker daemon is not running and I could not find colima or Docker Desktop."
  fi

  info "waiting for the Docker daemon"
  for _ in $(seq 1 90); do
    docker_daemon_up && return 0
    sleep 2
  done
  die "the Docker daemon did not come up within 3 minutes"
}

ensure_prerequisites() {
  ensure_java
  ensure_docker_cli
  start_docker_daemon
}

cmd_doctor() {
  local missing=0

  step "Checking prerequisites"

  if java_present || adopt_brew_jdk; then
    printf '    %s✓%s java     %s\n' "$C_GREEN" "$C_RESET" \
      "$(java -version 2>&1 | head -1)"
  else
    printf '    %s✗%s java     not found — ./run.sh install will fetch %s\n' \
      "$C_RED" "$C_RESET" "$JDK_FORMULA"
    missing=1
  fi

  if docker_cli_present; then
    printf '    %s✓%s docker   %s\n' "$C_GREEN" "$C_RESET" \
      "$(docker --version 2>/dev/null || echo 'cli present')"
  else
    printf '    %s✗%s docker   not found — ./run.sh install will fetch colima + docker\n' \
      "$C_RED" "$C_RESET"
    missing=1
  fi

  if docker_daemon_up; then
    printf '    %s✓%s daemon   running (%s)\n' "$C_GREEN" "$C_RESET" \
      "$(docker info --format '{{.ServerVersion}}' 2>/dev/null)"
  else
    printf '    %s✗%s daemon   not running — ./run.sh will start it\n' "$C_YELLOW" "$C_RESET"
  fi

  if port_in_use "$APP_PORT"; then
    printf '    %s✗%s :%s    already in use\n' "$C_YELLOW" "$C_RESET" "$APP_PORT"
  else
    printf '    %s✓%s :%s    free\n' "$C_GREEN" "$C_RESET" "$APP_PORT"
  fi

  echo
  if [[ "$missing" == "1" ]]; then
    info "run './run.sh install' to install what is missing"
  else
    info "everything needed is present — './run.sh' will start the system"
  fi
}

cmd_install() {
  ensure_prerequisites
  step "All prerequisites are installed"
  info "java:   $(java -version 2>&1 | head -1)"
  info "docker: $(docker --version 2>/dev/null)"
  info "run './run.sh' to start the system"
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
  ensure_prerequisites
  start_postgres

  if [[ "${LEADERBOARD_SEED_ON_START:-true}" == "false" ]]; then
    info "starting without seed data (--no-seed)"
  else
    info "seeding ${LEADERBOARD_SEED_PARTICIPANTS:-100000} participants on first start"
    info "already-seeded databases are detected and skipped, so restarts are instant"
  fi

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
  ensure_prerequisites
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
  ensure_prerequisites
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

  ./run.sh          install anything missing, then start Postgres and the API
  ./run.sh demo     start everything and seed a small contest with 40 players
  ./run.sh doctor   report what is installed and what is missing
  ./run.sh install  install prerequisites only, then stop
  ./run.sh test     run the full test suite
  ./run.sh stop     stop Postgres, keeping its data
  ./run.sh reset    stop Postgres and wipe its data

On a machine with nothing set up, plain './run.sh' is enough: it offers to
install a JDK and Docker, starts the Docker daemon, brings up Postgres, runs
the schema migrations, loads 100,000 participants and serves the board on :8080.

Options:
  --seed [N]    seed N participants on start   (default 100000)
  --no-seed     start with an empty database

Seeding only happens when the contest has no entries yet, so restarting an
already-seeded database costs nothing. './run.sh reset' wipes it if you want
the load to happen again.

Environment:
  LEADERBOARD_HTTP_PORT         port for the API         (default 8080)
  LEADERBOARD_DB_PORT           port Postgres binds to   (default 5432)
  LEADERBOARD_AUTO_INSTALL      set to 1 to install prerequisites without prompting
  LEADERBOARD_SEED_ON_START     true or false            (default true)
  LEADERBOARD_SEED_PARTICIPANTS how many players to load (default 100000)
  LEADERBOARD_SEED_CONTEST_ID   the seeded contest id    (default demo-100k)
USAGE
}

# Flags may appear before or after the subcommand, so './run.sh --no-seed' and
# './run.sh start --seed 5000' both work.
COMMAND=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-seed)
      export LEADERBOARD_SEED_ON_START=false
      shift
      ;;
    --seed)
      export LEADERBOARD_SEED_ON_START=true
      # An optional count: './run.sh --seed 5000' for a smaller board.
      if [[ "${2:-}" =~ ^[0-9]+$ ]]; then
        export LEADERBOARD_SEED_PARTICIPANTS="$2"
        shift
      fi
      shift
      ;;
    --seed=*)
      export LEADERBOARD_SEED_ON_START=true
      export LEADERBOARD_SEED_PARTICIPANTS="${1#*=}"
      shift
      ;;
    -*)
      usage
      die "unknown option '${1}'"
      ;;
    *)
      [[ -n "$COMMAND" ]] && die "more than one command given: '${COMMAND}' and '${1}'"
      COMMAND="$1"
      shift
      ;;
  esac
done

case "${COMMAND:-start}" in
  start) cmd_start ;;
  demo) cmd_demo ;;
  doctor) cmd_doctor ;;
  install) cmd_install ;;
  test) cmd_test ;;
  stop) cmd_stop ;;
  reset) cmd_reset ;;
  -h | --help | help) usage ;;
  *) usage; die "unknown command '${COMMAND}'" ;;
esac
