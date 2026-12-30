# shellcheck shell=bash
# shellcheck disable=SC2153,SC2154 # The variables a demo.sh sets, listed below
# The code the demos' scripts, demos/*/demo.sh, share, which each sources once it has set DEMO_DIR, its demo's
# directory: the make to run, the output's wrapping and headings, the ports and other settings a compose demo saves in
# docker/.env, the release and tool checks, make up's choice of a release or this checkout, the pull of a release's
# images and the removal of old ones, the steps around a demo's start, the waits, the reads of the proxy's service
# discovery, of Prometheus, and of what a service has open and uses, the start and removal of a service only one
# scenario runs, make open, make down, and the tour's parts and steps. What's left in each demo.sh is its demo's own:
# its services and URLs, its commands and scenarios, and its tour's text. Change a shared step here, for every demo,
# rather than in one demo.sh: the copies each demo once had drifted apart.
#
# A demo.sh sets, before the functions that read them run:
#   DEMO_DIR          its directory, before it sources this file
#   PORTS_FILE        a compose demo's docker/.env, where load_saved_ports and save_ports keep its moved ports, and
#                     save_env whatever else compose reads there
#   PAGE_URL          its page on the docs site, which the tour links to
#   SCREENS_HOME_URL  the proxy's dashboard port's root, which leads to the screens page, for cmd_open
#   PROXY_URL         the proxy's scrape port, for discovered_paths given no other proxy's
#   PROMETHEUS_URL    its Prometheus, for prom_number and print_targets
#   COMPOSE           a compose demo's docker compose command, for each function here that asks compose something
#   ON_DEMAND         the --profile flags of the services only a scenario starts, if it has any, for compose_all
#   IMAGES            the images it runs, the released ones first, which pull_images tags, for bring_up too
#   RELEASED_IMAGES   those images on Docker Hub, in the same order, for pull_images and cmd_up
#   NEEDS_RELEASE_AFTER  the newest release that lacks something the demo shows, for cmd_up
#   BUILDS            what it builds from this checkout with no release to run, such as "the proxy", for cmd_up
#   BUILD_TAKES       what that build takes, for cmd_up, if it's more than the JDK every demo's does
#   TOUR_PARTS        its tour's parts, each "<minutes> <title>", or "<minutes> <title> #<section>" for a part its
#                     page covers in a dedicated section, the one the page's What This Demo Shows table links it to
#   TOUR_HEALS        1 where its tour puts the demo back before the first part, as the network and nginx demos' do
# and defines print_urls, which cmd_open prints with no way to open a browser, and start_demo, which cmd_up and
# cmd_up_local run: start_demo <version> with a release, or start_demo with what this checkout builds. A compose demo's
# has bring_up run the function that starts its services, then waits for its URLs.
#
# A demo.sh that needs another version of a function here defines its own after sourcing this file, which takes its
# place, as the Kubernetes demo's check_tools does.

# curl, Prometheus, and Docker print a number with a point, which bash's printf refuses where the locale's decimal
# separator is a comma. So a demo reads and prints numbers as the C locale does, and leaves the rest of the locale the
# user's: LC_ALL, which would override LC_NUMERIC, goes to LANG, the default of every category.
if [[ -n "${LC_ALL:-}" ]]; then
  export LANG="$LC_ALL"
  unset LC_ALL
fi
export LC_NUMERIC=C

# This file is in the repository's bin/.
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# The make that runs the repository's targets: the one that ran the demo's script, which the Makefile beside it exports
# as MAKE, or, run directly, make, or else gmake, the name GNU make has on some systems. MAKE_NAME is the one the
# messages tell the reader to type.
MAKE="${MAKE:-$(command -v make || command -v gmake || echo make)}"
MAKE_NAME="${MAKE##*/}"

# Every curl a demo runs gives up after 10 seconds, so a port that takes a connection and never answers, as a paused
# container's does, fails one try of a wait rather than hanging it. A curl given a --max-time keeps it.
curl() { command curl --max-time 10 "$@"; }

bold() { printf '\033[1m%s\033[0m\n' "$*"; }
die() {
  echo "Error: $*" >&2
  exit 1
}

# The width text is wrapped to: the terminal's, from 60 to 110 columns, or 100 with no terminal to ask.
text_width() {
  local cols
  cols="$({ stty size </dev/tty | cut -d' ' -f2; } 2>/dev/null || true)"
  [[ "$cols" =~ ^[0-9]+$ ]] || cols=100
  ((cols >= 60)) || cols=60
  echo $((cols < 110 ? cols : 110))
}

# Prints text wrapped to that width, its first line after $1 and the rest after $2, which is as wide as $1 shows:
# wrap <first> <rest> <text>... It breaks lines only between words, and gives a word longer than a line, such as a
# Prometheus URL, a separate line, unbroken, so a terminal still opens it as a link.
wrap() {
  local first="$1" rest="$2" line
  # "$*" after shift, not "${*:3}", which bash 3.2 gives a DEL character for an empty argument among two or more.
  shift 2
  while IFS= read -r line; do
    printf '%s%s\n' "$first" "$line"
    first="$rest"
  done < <(awk -v width=$(($(text_width) - ${#rest})) '{
      for (i = 1; i <= NF; i++) {
        if (len > 0 && len + 1 + length($i) > width) { print out; out = ""; len = 0 }
        out = len > 0 ? out " " $i : $i
        len += (len > 0 ? 1 : 0) + length($i)
      }
    }
    END { if (len > 0) print out }' <<<"$*")
}

# What a scenario changed: a heading, then each thing to look for as a separate point, its arguments joined.
watch_for() { printf '\033[36m%s\033[0m\n' "What to watch:"; }
point() { wrap "  - " "    " "$*"; }
# How a scenario does what it does, under a separate heading, before what to watch for.
how_it_works() {
  printf '\033[36m%s\033[0m\n' "How it works:"
  wrap "  " "  " "$*"
}
# The command that undoes a scenario, or comes after it: follow_up <what> <command>
follow_up() { printf '\033[36m%s:\033[0m %s\n' "$1" "$2"; }

# A docker/.env line that names a port, and one that sets it as compose reads it: NAME_PORT=<number>, perhaps after
# export, the number perhaps quoted, perhaps with a comment after it. The name is BASH_REMATCH[2], and the number [3].
SAVED_PORT_NAME='^[[:space:]]*(export[[:space:]]+)?([A-Z0-9_]+_PORT)[[:space:]]*='
SAVED_PORT="${SAVED_PORT_NAME}[[:space:]]*[\"']?([0-9]+)[\"']?[[:space:]]*(#.*)?\$"

# Takes each port saved in docker/.env that the environment doesn't set, so the URLs a compose demo sets after it match
# what compose publishes. A variable set on the command line wins, and up saves it in turn. A line that names a port
# but gives it no number fails, rather than point the URLs at a port compose doesn't publish.
load_saved_ports() {
  local line name
  [[ -f "$PORTS_FILE" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ "$line" =~ $SAVED_PORT_NAME ]] || continue
    name="${BASH_REMATCH[2]}"
    [[ "$line" =~ $SAVED_PORT ]] ||
      die "$PORTS_FILE gives $name no port number: '$line'. Fix the line, or delete it to go back to the default port"
    [[ -n "${!name:-}" ]] || export "$name=${BASH_REMATCH[3]}"
  done <"$PORTS_FILE"
}

# Saves in docker/.env each port variable compose.yml reads that the environment sets: save_ports
save_ports() {
  local name
  local -a lines=()
  while IFS= read -r name; do
    [[ -z "${!name:-}" ]] || lines+=("$name=${!name}")
  done < <(grep -oE '\$\{[A-Z0-9_]+_PORT:-' "$DEMO_DIR/docker/compose.yml" | sed 's/^\${//; s/:-$//' | sort -u)
  ((${#lines[@]})) || return 0
  save_env "${lines[@]}"
}

# Sets variables in docker/.env, each in place of its old line, in any form compose reads, keeping the file's other
# lines: save_env <NAME=value>...
save_env() {
  local line names=""
  for line in "$@"; do names+="|${line%%=*}"; done
  (
    umask 077
    {
      # grep finds no line when every one is being set again, which isn't a failure
      [[ ! -f "$PORTS_FILE" ]] ||
        grep -vE "^[[:space:]]*(export[[:space:]]+)?(${names#|})[[:space:]]*=" "$PORTS_FILE" || true
      printf '%s\n' "$@"
    } >"$PORTS_FILE.new"
    mv "$PORTS_FILE.new" "$PORTS_FILE"
  )
}

# The release the docs give: the latest, or, from a version bump until the release is out, the next, which isn't
# published yet.
latest_release() { "$MAKE" -s --no-print-directory -C "$REPO_DIR" site-version; }

# Fails, naming them, unless both versions are three numbers, x.y.z: one of another form, such as 4.8 or
# 4.8.0-SNAPSHOT, would compare as whatever its fields happen to give. comparable_versions <version> <version>
comparable_versions() {
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$2" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] ||
    die "can't compare the versions '$1' and '$2': each should be three numbers, as in 4.8.0"
}

# Whether version $1 is at least $2, each x.y.z. Field by field, since bash 3.2, macOS's, has no sort -V everywhere,
# and in base 10, so a field with a leading zero isn't read as octal.
version_at_least() {
  local i
  local -a later earlier
  comparable_versions "$1" "$2"
  IFS=. read -r -a later <<<"$1"
  IFS=. read -r -a earlier <<<"$2"
  for i in 0 1 2; do
    ((10#${later[i]} > 10#${earlier[i]})) && return 0
    ((10#${later[i]} < 10#${earlier[i]})) && return 1
  done
  return 0
}

# Whether version $1 is later than $2, each x.y.z.
version_after() {
  comparable_versions "$1" "$2"
  ! version_at_least "$2" "$1"
}

# Whether a release's images are published: published <version> <image>... Docker has them already, since a
# release's images don't change and a demo started again without a network connection uses them, or Docker Hub has
# them. Only Docker Hub's answer that it has no such image says no, as from a version bump until its release is out;
# when Docker Hub can't be reached, the pull says so.
published() {
  local release="$1" image answer
  shift
  for image in "$@"; do
    docker image inspect "$image:$release" >/dev/null 2>&1 && continue
    answer="$(docker manifest inspect "$image:$release" 2>&1 >/dev/null)" && continue
    [[ "$answer" != *"no such manifest"* ]] || return 1
  done
}

# Tags a release's images from Docker Hub, RELEASED_IMAGES, as the demo's, the first of IMAGES, pulling one only if
# Docker doesn't have it: a release's images don't change, and the demo then starts again without a network connection.
# pull_images <version>
pull_images() {
  local i released
  for i in "${!RELEASED_IMAGES[@]}"; do
    released="${RELEASED_IMAGES[i]}:$1"
    if ! docker image inspect "$released" >/dev/null 2>&1; then
      docker pull --quiet "$released" >/dev/null ||
        die "can't pull $released; check the network, or run '$MAKE_NAME up-local' to build from this checkout"
    fi
    docker tag "$released" "${IMAGES[i]}"
  done
}

# Starts a compose demo with the release the docs give, unless it predates what the demo shows or isn't published yet,
# and then with BUILDS built from this checkout.
cmd_up() {
  local release takes="${BUILD_TAKES:-a JDK 17 or later}"
  check_tools
  release="$(latest_release)" || die "can't tell the latest release from the docs (make site-version)"
  if ! version_after "$release" "$NEEDS_RELEASE_AFTER"; then
    wrap "" "" "The latest release, $release, predates this demo, so it builds $BUILDS from this checkout, which" \
      "takes $takes."
    start_demo
  elif ! published "$release" "${RELEASED_IMAGES[@]}"; then
    wrap "" "" "Release $release, which the docs give, isn't published yet, so the demo builds $BUILDS from this" \
      "checkout, which takes $takes."
    start_demo
  else
    start_demo "$release"
  fi
}

cmd_up_local() {
  check_tools
  start_demo
}

# Starts a compose demo, or brings a running one up to date, with the function of its script that pulls or builds its
# images and starts its services: bring_up <function> [version]. Which images and which Grafana that function replaces
# is noted before it runs. Noted after, nothing would fail, but the old images would pile up, and Grafana would keep
# showing the dashboards it had.
bring_up() {
  local old_images grafana_before
  save_ports
  old_images="$(image_ids)"
  grafana_before="$(container grafana)"
  "$@"
  reload_configs "$grafana_before"
  remove_untagged "$old_images"
}

# Starts the services of a demo whose only images are the proxy's and the agent's, with a release's
# (start_proxy_and_agent <version>) or with ones built from this checkout (start_proxy_and_agent), for bring_up.
start_proxy_and_agent() {
  if [[ $# -gt 0 ]]; then
    bold "Starting the demo with the proxy and agent of release $1, from Docker Hub"
    pull_images "$1"
    "${COMPOSE[@]}" up --detach --wait --wait-timeout 180
  else
    check_jdk
    bold "Building the proxy and agent from this checkout"
    "$MAKE" --no-print-directory -C "$REPO_DIR" jars
    "${COMPOSE[@]}" up --detach --build --wait --wait-timeout 180
  fi
}

# The IDs of the images the demo runs, one a line, for remove_untagged once it runs new ones: each build makes them.
image_ids() { docker image inspect -f '{{.Id}}' "${IMAGES[@]}" 2>/dev/null || true; }

# Removes those of these images that nothing tags any more. One another demo still runs is in use, and stays.
# remove_untagged <ids, one a line>
remove_untagged() {
  local id
  for id in $1; do
    if [[ -z "$(docker image inspect -f '{{join .RepoTags ""}}' "$id" 2>/dev/null)" ]]; then
      docker image rm "$id" >/dev/null 2>&1 || true
    fi
  done
}

# Has a running Prometheus and Grafana read their files again, given the container Grafana had before compose brought
# the demo up, if any: reload_configs <container, or nothing>. Compose recreates a container when its config changes,
# not when a file it mounts does, and neither of the two reliably notices a changed file on its own. This reloads
# Prometheus's config (SIGHUP), and restarts a Grafana that was already running for its dashboards, so a demo started
# from an older checkout runs this one's. A Grafana just created read them as they are, and a demo may run none.
reload_configs() {
  "${COMPOSE[@]}" --progress quiet kill --signal SIGHUP prometheus >/dev/null
  if [[ -n "$1" && "$1" == "$(container grafana)" ]]; then
    "${COMPOSE[@]}" --progress quiet restart grafana >/dev/null
  fi
}

# Runs a command every second until it succeeds, for up to the given seconds; fails if it never does:
# wait_until <seconds> <command>...
wait_until() {
  local deadline=$((SECONDS + $1))
  shift
  until "$@"; do
    ((SECONDS < deadline)) || return 1
    sleep 1
  done
}

# Whether a URL answers with success: answers <url>
answers() { curl -fsS -o /dev/null "$1" 2>/dev/null; }

# Waits up to two minutes for a URL to answer, or ends the script: wait_for <url> <what it is>
wait_for() { wait_until 120 answers "$1" || die "$2 did not answer within 120s; see '$0 logs'. It was asked at $1"; }

# The paths the proxy's service discovery lists, one a line, without their leading slash, or another proxy's, by its
# scrape port's URL: discovered_paths [url]
discovered_paths() {
  curl -fsS "${1:-$PROXY_URL}/discovery" 2>/dev/null | grep -oE '"__metrics_path__": *"/[^"]*"' |
    sed -E 's/^"__metrics_path__": *"\/(.*)"$/\1/' | sort || true
}

# A query's one value in Prometheus, as an integer, or 0 when it has none.
prom_number() {
  local value
  value="$(curl -fsS --get --data-urlencode "query=$1" "$PROMETHEUS_URL/api/v1/query" 2>/dev/null |
    grep -oE '"value":\[[0-9.]+,"[^"]*"\]' | head -1 | sed -E 's/.*,"([^"]*)"\]$/\1/' || true)"
  printf '%.0f\n' "${value:-0}"
}

# Prometheus's targets whose scrape URL has this in it, each with whether its last scrape succeeded, from its targets
# API: print_targets <text>
print_targets() {
  curl -fsS "$PROMETHEUS_URL/api/v1/targets?state=active" 2>/dev/null |
    grep -oE '"scrapeUrl":"[^"]*"|"health":"[a-z]*"' | sed -E 's/^"[a-zA-Z]+":"(.*)"$/\1/' | paste - - |
    grep -F "$1" | sort | awk -F'\t' '{ printf "  %-56s %s\n", $1, $2 }' || true
}

# Runs a compose command that covers the services only a scenario starts too, if there are any: compose_all <command>
compose_all() { "${COMPOSE[@]}" ${ON_DEMAND[@]+"${ON_DEMAND[@]}"} "$@"; }

# A compose service's container's ID, or nothing when it isn't running: container <service>
container() { "${COMPOSE[@]}" ps --quiet "$1" 2>/dev/null || true; }

# Runs a shell script in a container on a service's network, in the service's own network namespace, for a service whose
# image has no shell: the demo's Prometheus image, which is here already and has one. on_network_of <service> <script>
on_network_of() {
  local id image
  id="$(container "$1")"
  [[ -n "$id" ]] || die "$1 isn't running; start the demo with '$MAKE_NAME up'"
  image="$(docker inspect -f '{{.Config.Image}}' "$(container prometheus)")"
  docker run --rm --network "container:$id" --entrypoint sh "$image" -c "$2" 2>&1
}

# Prints the ports a service publishes on the host, or that it publishes none: print_published <service>
print_published() {
  local published
  published="$(docker port "$(container "$1")" 2>/dev/null || true)"
  echo "  docker port: ${published:-(nothing)}"
}

# Prints the memory a service uses, and the size of its image, one that holds its program alone:
# print_usage <service> <image>
print_usage() {
  local memory image
  memory="$(docker stats --no-stream --format '{{.MemUsage}}' "$(container "$1")")"
  image="$(docker image ls --format '{{.Size}}' "$2")"
  printf '  %-12s %s\n' "Memory:" "${memory%% /*}" "Image:" "$image, with one file in it, the program"
}

# Prints the ports a service listens on, or that it listens on none, and those it has a connection to, naming the one
# it's expected to have: print_sockets <service> <port> <what's at that port>. Docker's DNS resolver, on 127.0.0.11 in
# every container's network, is left out.
print_sockets() {
  local sockets listening table hex port
  # One socket a line: "listening <TCP|UDP> <port, in hex>", or "connected <remote port, in hex>". In /proc/net's
  # tables, a TCP socket's state is 0A listening and 01 connected, and an unconnected UDP one's 07.
  # shellcheck disable=SC2016 # $t is the container's shell's
  sockets="$(on_network_of "$1" 'for t in tcp tcp6 udp udp6; do echo "== $t"; cat "/proc/net/$t" 2>/dev/null; done')" ||
    die "can't read $1's sockets${sockets:+: $sockets}"
  sockets="$(awk '
    /^== / { table = $2; next }
    { split($2, local, ":"); split($3, remote, ":") }
    local[1] == "0B00007F" { next }
    table ~ /^tcp/ && $4 == "0A" { print "listening", "TCP", local[2] }
    table ~ /^tcp/ && $4 == "01" { print "connected", remote[2] }
    table ~ /^udp/ && $4 == "07" { print "listening", "UDP", local[2] }' <<<"$sockets")"
  listening="$(awk '$1 == "listening" { print $2, $3 }' <<<"$sockets")"
  if [[ -z "$listening" ]]; then
    printf '  %-12s %s\n' "Listening:" "nothing: no TCP port, and no UDP one"
  else
    while read -r table hex; do
      printf '  %-12s %s\n' "Listening:" "$table port $((16#$hex))"
    done <<<"$listening"
  fi
  while read -r hex; do
    port=$((16#$hex))
    if ((port == $2)); then
      printf '  %-12s %s\n' "Connected:" "out to $3, on port $port"
    else
      printf '  %-12s %s\n' "Connected:" "to port $port"
    fi
  done < <(awk '$1 == "connected" { print $2 }' <<<"$sockets" | sort -u)
}

# A log line a scenario found, under a heading: logged <who> <line>
logged() { printf '\033[36m%s logged:\033[0m %s\n' "$1" "$2"; }

# A service's log, or the part these flags of compose's logs leave of it: service_log <service> [flag]...
service_log() { compose_all logs --no-log-prefix "${@:2}" "$1" 2>/dev/null || true; }

# Whether a service has logged a line for each of these, extended regexes: service_logged <service> <regex>...
service_logged() {
  local log regex
  log="$(service_log "$1")"
  shift
  for regex in "$@"; do
    grep -qE "$regex" <<<"$log" || return 1
  done
}

# The service start_briefly has started and remove_service hasn't yet removed, which remove_leftover does.
BRIEF_SERVICE=""

# Removes that service, should the script end before the scenario removes it, on a Ctrl-C or a wait that gave up:
# otherwise it would keep running, its agent retrying what the proxy refuses it.
remove_leftover() { [[ -z "$BRIEF_SERVICE" ]] || remove_service "$BRIEF_SERVICE" || true; }

# Starts one of ON_DEMAND's services, which runs only while its scenario does, and waits up to a minute for it to log a
# line for each of these, extended regexes: start_briefly <service> <regex>... A Ctrl-C removes the service, then ends
# the script as the signal would have, so a tour that runs the scenario ends too.
start_briefly() {
  BRIEF_SERVICE="$1"
  trap remove_leftover EXIT
  trap 'remove_leftover; trap - INT; kill -INT $$' INT
  compose_all up --detach --no-deps --force-recreate "$1"
  if ! wait_until 60 service_logged "$@"; then
    # Its log, before the service goes with it
    service_log "$1" | tail -20 >&2
    die "$1 didn't log what was expected within 60s; its last lines are above"
  fi
}

# Stops and removes services start_briefly started: remove_service <service>...
remove_service() {
  compose_all rm --stop --force "$@" >/dev/null 2>&1
  BRIEF_SERVICE=""
}

# Whether a program is on the PATH: need <program> <what to do if not>. type -P, not command -v, which would find a
# function too, such as the curl above.
need() { type -P "$1" >/dev/null 2>&1 || die "$1 is not on the PATH; $2"; }

# Docker, on the PATH and answering, which every demo runs on. A docker info that fails says why, whether the daemon
# isn't running, its socket is elsewhere, or this user may not use it, so its last line goes in the message.
check_docker() {
  local error
  need docker "install Docker: https://docs.docker.com/get-started/get-docker/"
  error="$(docker info 2>&1 >/dev/null)" ||
    die "Docker isn't running, or can't be reached. docker info said: ${error##*$'\n'}"
}

# The tools up and up-local need, checked before anything is pulled, built, or started. Without curl, the wait for
# each service would retry for two minutes and then blame the service.
check_tools() {
  check_docker
  docker compose version >/dev/null 2>&1 ||
    die "the demo needs Docker Compose v2, the docker compose plugin: https://docs.docker.com/compose/install/"
  need curl "install curl; the demo uses it to wait for each service to answer"
}

# Building from this checkout runs Gradle, which needs a JDK 17 or later: the one JAVA_HOME names, as the Gradle wrapper
# takes it, or else the java on the PATH. Checked before anything is built, so a missing or old one is named up front.
# java -version prints its version on the first line with 'version "', which a "Picked up JAVA_TOOL_OPTIONS" line, or
# JDK_JAVA_OPTIONS' or _JAVA_OPTIONS', comes before; macOS's java with no JDK installed prints none, and fails.
check_jdk() {
  local java="${JAVA_HOME:+$JAVA_HOME/bin/}java" output version
  command -v "$java" >/dev/null 2>&1 ||
    die "building from this checkout takes a JDK 17 or later; set JAVA_HOME to one, or get one at https://adoptium.net"
  output="$("$java" -version 2>&1)" || true
  version="$(sed -nE '/version "/{s/.*version "(1\.)?([0-9]+).*/\2/p;q;}' <<<"$output")"
  [[ "$version" =~ ^[0-9]+$ ]] ||
    die "building from this checkout takes a JDK 17 or later, and $java -version gives no Java version; set" \
      "JAVA_HOME to a JDK, or get one at https://adoptium.net"
  ((version >= 17)) || die "building from this checkout takes a JDK 17 or later, not Java $version ($java)"
}

# Stops a compose demo, and removes its containers, a service a scenario left running included, its networks, and its
# volumes, the unnamed one Prometheus's image keeps its data in included, which the next up wouldn't use.
cmd_down() { compose_all down --volumes --remove-orphans; }

# Opens the proxy's screens page, through the dashboard port's root, which leads to it, or prints the URLs with no way
# to open a browser. open is macOS's; on Debian and Ubuntu, /usr/bin/open is openvt, which opens a virtual console.
cmd_open() {
  if [[ "$(uname -s)" == Darwin ]]; then
    open "$SCREENS_HOME_URL"
  elif command -v xdg-open >/dev/null 2>&1; then
    xdg-open "$SCREENS_HOME_URL"
  else
    print_urls
  fi
}

# The tour, one part at a time. It numbers each part's steps, and waits for Enter after each one, and before it runs a
# scenario. TOUR_PART is the part it's in, which tour_failed names.
TOUR_FROM=1
TOUR_PART=0
TOUR_STEP=0
# 1 in a demo whose tour puts the demo back as up starts it before the first part, so any part can be started again
# after a scenario fails, which tour_failed then says how to do.
TOUR_HEALS=0
# Whether the last thing the tour printed was a pause, which leaves an empty line.
AFTER_PAUSE=0

# Waits for Enter, then leaves an empty line. At the end of input, as when the tour is piped, it doesn't wait.
pause() {
  read -r -p "$(printf '\033[33m> %s\033[0m ' "$1")" _ || true
  echo
  AFTER_PAUSE=1
}

# Starts a new block of the tour's output with an empty line, unless a pause has just left one.
blank_line() {
  ((AFTER_PAUSE)) || echo
  AFTER_PAUSE=0
}

# Waits for Enter before a new part, or the tour's end, when a scenario's output came last, so it isn't printed
# straight after that output: wait_after_output <prompt>
wait_after_output() {
  if ((!AFTER_PAUSE)); then
    echo
    pause "$1"
  fi
}

# Lists the parts from the one the tour starts at, with about how long each takes and in all, then waits. A demo whose
# graphs take a while to show a change gives a sentence on pacing the parts: tour_contents <the demo's name> [pacing]
tour_contents() {
  local n entry total=0
  for ((n = TOUR_FROM; n <= ${#TOUR_PARTS[@]}; n++)); do
    entry="${TOUR_PARTS[n - 1]}"
    total=$((total + ${entry%% *}))
  done
  echo
  if ((TOUR_FROM == 1)); then
    bold "A tour of the $1: ${#TOUR_PARTS[@]} parts, about $total minutes"
  else
    bold "A tour of the $1, from part $TOUR_FROM of ${#TOUR_PARTS[@]}: about $total minutes"
  fi
  for ((n = TOUR_FROM; n <= ${#TOUR_PARTS[@]}; n++)); do
    entry="${TOUR_PARTS[n - 1]}"
    printf '  %2d. %s (%s min)\n' "$n" "$(part_title "$n")" "${entry%% *}"
  done
  echo
  wrap "  " "  " "Each step waits for you to press Enter, so you set the pace." ${2:+"$2"} \
    "To start from another part, run $MAKE_NAME tour PART=<n>, or $0 tour <n>."
  wrap "  " "  " "Demo overview: ${PAGE_URL}#what-this-demo-shows"
  pause "Press Enter to start"
}

# Part n's title, its TOUR_PARTS entry without the minutes before it or the section after it: part_title <n>
part_title() {
  local entry="${TOUR_PARTS[$1 - 1]#* }"
  echo "${entry%% #*}"
}

# The section of the demo's page that covers part n, after the # its TOUR_PARTS entry ends with, or nothing for a part
# the page has no section for: part_section <n>
part_section() {
  local entry="${TOUR_PARTS[$1 - 1]}"
  if [[ "$entry" == *" #"* ]]; then
    echo "${entry##* #}"
  fi
}

# Starts part [n], unless the tour began after it: prints its title, from TOUR_PARTS, what it shows, and a link to the
# section of the demo's page that covers it, if one does. Fails for a skipped part. part <n> <what it shows>...
part() {
  local n="$1" section
  shift
  ((n >= TOUR_FROM)) || return 1
  wait_after_output "Press Enter to go on to part $n"
  TOUR_PART="$n"
  TOUR_STEP=0
  blank_line
  bold "Part $n of ${#TOUR_PARTS[@]}: $(part_title "$n")"
  wrap "  " "  " "$*"
  section="$(part_section "$n")"
  [[ -z "$section" ]] || wrap "  " "  " "The demo's page covers this part: ${PAGE_URL}#$section"
}

# Prints the part's next step, numbered: what to do, then what it shows, its words joined.
# number_step <what to do> [<what it shows>...]
number_step() {
  local indent
  TOUR_STEP=$((TOUR_STEP + 1))
  indent="$(printf '%*s' $((${#TOUR_STEP} + 4)) '')"
  blank_line
  wrap "  $TOUR_STEP. " "$indent" "$1"
  shift
  (($# == 0)) || wrap "$indent" "$indent" "$*"
}

# A step the reader takes, such as opening a page, then waits: instruct <what to do> [<what it shows>...]
instruct() {
  number_step "$@"
  pause "Press Enter to continue"
}

# Ends the tour when a scenario it ran failed: tour_failed <the command>. Where the tour puts the demo back first
# (TOUR_HEALS), it says how to start the part again.
tour_failed() {
  if ((TOUR_HEALS)); then
    die "./demo.sh $1 failed, which ends the tour. To start part $TOUR_PART again, which puts the demo back first," \
      "run $MAKE_NAME tour PART=$TOUR_PART, or $0 tour $TOUR_PART"
  fi
  die "./demo.sh $1 failed, which ends the tour"
}

# A step that runs a scenario once the reader presses Enter: step <what it does>... -- <command> [argument]. What it
# does is joined into one paragraph. It runs as ./demo.sh from the demo's directory, so the commands it prints read
# ./demo.sh too, and its stdin is closed, so docker compose or kubectl can't take the tour's input. A scenario that
# fails ends the tour.
step() {
  local -a text=()
  while [[ "$1" != -- ]]; do
    text+=("$1")
    shift
  done
  shift
  number_step "${text[*]}"
  pause "Press Enter to run ./demo.sh $*"
  (cd "$DEMO_DIR" && ./demo.sh "$@" </dev/null) || tour_failed "$*"
  AFTER_PAUSE=0
}

# Puts back what the tour changed, once the reader presses Enter, so what follows starts as the demo did. It shows
# nothing new, so it has no number, and prints only each command's headlines, its bold lines, as they come; a command
# that fails prints all it said, and ends the tour. put_back <what it puts back> <command>...
put_back() {
  local what="$1" cmd log
  shift
  blank_line
  pause "Press Enter to $what: ./demo.sh $(join_commands "$@")"
  log="$(mktemp)"
  for cmd in "$@"; do
    if ! (cd "$DEMO_DIR" && ./demo.sh "$cmd" </dev/null 2>&1) | tee "$log" |
      { grep --line-buffered $'^\033\\[1m' || true; }; then
      cat "$log"
      rm -f "$log"
      tour_failed "$cmd"
    fi
  done
  rm -f "$log"
  echo
  AFTER_PAUSE=1
}

# The commands put_back runs, as it prints them: join_commands <command>...
join_commands() {
  local first="$1"
  shift
  printf '%s' "$first"
  (($# == 0)) || printf ', then ./demo.sh %s' "$@"
}

# Checks the part the tour starts from: check_tour_from <argument>. In base 10, so 08 is part 8, not a number bash
# refuses as octal, and 010 part 10, not 8.
check_tour_from() {
  local from="${1:-1}"
  if ! [[ "$from" =~ ^[0-9]{1,4}$ ]] || ((10#$from < 1 || 10#$from > ${#TOUR_PARTS[@]})); then
    die "the part to start from is a number from 1 to ${#TOUR_PARTS[@]}"
  fi
  TOUR_FROM=$((10#$from))
}

# The tour's last words: how to start it again, the other demos, in the order the docs site's Demos page gives them,
# and how to stop this one. tour_ending <this demo's directory under demos/>
tour_ending() {
  local demo
  bold "That's the tour."
  wrap "" "" "To start again from a part, run $MAKE_NAME tour PART=<n>, or $0 tour <n>."
  echo
  bold "The other demos:"
  for demo in basics network nginx kubernetes ktor spring-boot plain-kotlin go rust; do
    [[ "$demo" != "$1" ]] || continue
    case "$demo" in
    basics)
      wrap "  - " "    " "Standalone agents behind a simulated firewall, with the proxy's dashboard, discovery," \
        "eviction, and an identity for each agent, are in the basics demo, in demos/basics."
      ;;
    network)
      wrap "  - " "    " "Proxy failover, filtering at the agent, and tracing, over a simulated WAN, are in the" \
        "network demo, in demos/network."
      ;;
    nginx)
      wrap "  - " "    " "The proxy behind nginx, a reverse proxy that ends the agents' TLS, is in the nginx demo," \
        "in demos/nginx."
      ;;
    kubernetes)
      wrap "  - " "    " "The proxy and agent deployed on Kubernetes with their Helm charts are in the Kubernetes" \
        "demo, in demos/kubernetes, which needs kind, kubectl, and Helm as well as Docker."
      ;;
    ktor)
      wrap "  - " "    " "The agent embedded in a Ktor app through the Ktor plugin, under load, with alerts and a" \
        "deploy, is in the Ktor demo, in demos/ktor."
      ;;
    spring-boot)
      wrap "  - " "    " "The agent embedded in a Spring Boot app written in Java, through the Spring Boot starter," \
        "is in the Spring Boot demo, in demos/spring-boot."
      ;;
    plain-kotlin)
      wrap "  - " "    " "The agent embedded in plain Kotlin programs with no framework or HTTP server, scaled out" \
        "and in, is in the plain Kotlin demo, in demos/plain-kotlin."
      ;;
    go)
      wrap "  - " "    " "The agent embedded in Go programs whose only way out is an HTTP proxy, with native" \
        "histograms, is in the Go demo, in demos/go."
      ;;
    rust)
      wrap "  - " "    " "The agent embedded in Rust programs, with mutual TLS, a token for each, and a standby" \
        "proxy, is in the Rust demo, in demos/rust."
      ;;
    esac
  done
  echo
  if [[ "$1" == kubernetes ]]; then
    wrap "" "" "This demo's two kind clusters take a few GB of memory. To delete them and free it, run" \
      "$MAKE_NAME down, or $0 down."
  else
    wrap "" "" "The demos use different ports, so they can run side by side, but each takes memory and CPU." \
      "To stop this one and free its resources, run $MAKE_NAME down, or $0 down."
  fi
}
