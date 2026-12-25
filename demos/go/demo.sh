#!/usr/bin/env bash
# Drives the Prometheus Proxy Go demo (see README.md): starts and stops it, and runs the scenarios its tour shows. The
# Makefile beside it wraps the lifecycle commands (`make up` runs `demo.sh up`).
# Run with no arguments for the list.
set -euo pipefail

DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# The code every demo's script shares, bin/demo-lib.sh: REPO_DIR, MAKE and MAKE_NAME, and the helpers for the output,
# the tool and release checks, make open, and the tour.
# shellcheck source-path=SCRIPTDIR/../.. source=bin/demo-lib.sh
source "$DEMO_DIR/../../bin/demo-lib.sh"
COMPOSE=(docker compose -f "$DEMO_DIR/docker/compose.yml")
# Where up keeps the host ports moved with the *_PORT variables (docker/compose.yml's list), so each later command, and
# docker compose, which reads this file on its own, uses them with no variable set again. Not committed. Delete a
# port's line to go back to its default.
PORTS_FILE="$DEMO_DIR/docker/.env"
# The ports saved there that the environment doesn't set, so the URLs below match what compose publishes.
load_saved_ports

# The images the demo runs, under these tags whichever way they came. The proxy's is pulled from Docker Hub (up) or
# built from this checkout (up-local), under the tag the other demos use, so there's one copy of it. The truck's is
# built from this checkout, inside Docker, either way.
IMAGES=(prometheus-proxy-demo/proxy:local prometheus-proxy-demo/go-app:local)
RELEASED_PROXY_IMAGE=pambrose/prometheus-proxy
# The newest release that lacks something the demo shows (native histograms). up runs the release the docs give (make
# site-version) once it's later than this and its proxy image is on Docker Hub, and otherwise builds the proxy from this
# checkout, as up-local does, so nothing here changes with a release. When the demo comes to use something no release
# has yet, set this to the latest release on Docker Hub.
NEEDS_RELEASE_AFTER=4.11.0

# The trucks, as their paths and labels name them; each one's service, and its agent, is <truck>-truck.
TRUCKS=(taco pizza noodle)
# The truck whose fridge the fridge scenario breaks.
BROKEN=taco

# This demo's page on the docs site, which shows its layout and what each part of its tour shows. The demo points only
# there, never to a raw Markdown file, which isn't readable without a viewer.
PAGE_URL="https://prometheus-proxy.com/go-demo/"
DASHBOARD_URL="http://localhost:${GO_DEMO_DASHBOARD_PORT:-8794}/dashboard"
GRAFANA_URL="http://localhost:${GO_DEMO_GRAFANA_PORT:-3700}"
PROMETHEUS_URL="http://localhost:${GO_DEMO_PROMETHEUS_PORT:-9790}"
PROXY_URL="http://localhost:${GO_DEMO_PROXY_PORT:-8780}"
# The proxy's screens page, which holds the proxy's dashboard, Grafana, and Prometheus in one browser tab (proxy.conf's
# screens). The tour links into it: ${SCREENS_URL}#<screen>, #<screen>/<view>, or #<screen>+<screen> for two side by
# side. No part of the tour stops the proxy.
SCREENS_URL="http://localhost:${GO_DEMO_DASHBOARD_PORT:-8794}/screens"
# The proxy's dashboard port's root, which leads to the screens page: the short address make up prints.
SCREENS_HOME_URL="http://localhost:${GO_DEMO_DASHBOARD_PORT:-8794}/"

usage() {
  cat <<EOF
Usage: $(basename "$0") <command> [argument]

Lifecycle:
  up                   Start the demo: the proxy released on Docker Hub, and the truck built from this checkout
  up-local             Start it with the proxy built from this checkout too (needs a JDK 17 or later)
  down                 Stop the demo and remove its containers and networks
  status               Show the containers, the trucks' paths, and the URLs
  open                 Open the proxy's screens page, which holds the proxy's dashboard, Grafana, and Prometheus
  logs [service]       Follow the logs (taco-truck, pizza-truck, noodle-truck, squid, proxy, prometheus, grafana)
  tour [part]          Walk through the demo's guided tour, pausing before each step (from part 1, or the one given)

Scenarios:
  sockets              Show that a truck publishes no port and listens on none, and that Prometheus scrapes it anyway
  histogram            Read a truck's order times as text, then as Prometheus stores them, a native histogram
  way-out              Try to reach the proxy from a truck's network directly, then through Squid
  squid-stop           Stop Squid, the trucks' only way out
  squid-start          Start it again, and wait for the agents to reconnect
  fridge <state>       Break the $BROKEN truck's fridge sensor, so its handler panics (panic) or hangs (hang), or fix
                       it (fix)
  reset                Start Squid and fix the sensor, whatever the scenarios left
EOF
}

print_urls() {
  echo
  bold "Prometheus Proxy Go demo"
  echo "  All screens:            $SCREENS_HOME_URL"
  echo "  The proxy's discovery:  $PROXY_URL/discovery"
  echo
  wrap "" "" "Demo overview: ${PAGE_URL}#what-this-demo-shows"
  echo
  echo "To take the guided tour, run $MAKE_NAME tour, or $0 tour."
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

answers() { curl -fsS -o /dev/null "$1" 2>/dev/null; }

wait_for() { wait_until 120 answers "$1" || die "$2 did not answer within 120s; see '$0 logs'. It was asked at $1"; }

# Fails unless the demo is running, naming how to start it.
require_demo() {
  answers "$PROXY_URL/discovery" || die "the demo isn't running; start it with '$MAKE_NAME up' in demos/go"
}

# Fails unless the trucks' paths are registered, as they aren't while Squid is stopped.
require_trucks() {
  require_demo
  has_paths "$((2 * ${#TRUCKS[@]}))" ||
    die "the trucks' agents aren't all connected, as when Squid is stopped; run '$0 reset'"
}

# A service's container's ID, or nothing when it isn't running: container <service>
container() { "${COMPOSE[@]}" ps --quiet "$1" 2>/dev/null || true; }

# The paths the proxy's service discovery lists, one a line, without their leading slash.
discovered_paths() {
  curl -fsS "$PROXY_URL/discovery" 2>/dev/null | grep -oE '"__metrics_path__": *"/[^"]*"' |
    sed -E 's/^"__metrics_path__": *"\/(.*)"$/\1/' | sort || true
}

# Whether the proxy's service discovery lists this many paths: has_paths <count>
has_paths() { [[ "$(discovered_paths | grep -c . || true)" == "$1" ]]; }

# A query's one value in Prometheus, as an integer, or 0 when it has none.
prom_number() {
  local value
  value="$(curl -fsS --get --data-urlencode "query=$1" "$PROMETHEUS_URL/api/v1/query" 2>/dev/null |
    grep -oE '"value":\[[0-9.]+,"[^"]*"\]' | head -1 | sed -E 's/.*,"([^"]*)"\]$/\1/' || true)"
  printf '%.0f\n' "${value:-0}"
}

# Whether a query's value in Prometheus is as given: prom_is <want> <query>
prom_is() { [[ "$(prom_number "$2")" == "$1" ]]; }

# Prometheus's targets for the trucks' paths, with whether each one's last scrape succeeded, from its targets API.
print_targets() {
  curl -fsS "$PROMETHEUS_URL/api/v1/targets?state=active" 2>/dev/null |
    grep -oE '"scrapeUrl":"[^"]*"|"health":"[a-z]*"' | sed -E 's/^"[a-zA-Z]+":"(.*)"$/\1/' | paste - - |
    grep '_truck_' | sort | awk -F'\t' '{ printf "  %-44s %s\n", $1, $2 }' || true
}

# Runs a shell script in a container on a truck's network, in the truck's own network namespace, since the truck's image
# has no shell: the demo's Prometheus image, which is here already and has one. on_truck <truck> <script>
on_truck() {
  local truck image
  truck="$(container "$1-truck")"
  [[ -n "$truck" ]] || die "the $1 truck isn't running; start the demo with '$MAKE_NAME up' in demos/go"
  image="$(docker inspect -f '{{.Config.Image}}' "$(container prometheus)")"
  docker run --rm --network "container:$truck" --entrypoint sh "$image" -c "$2" 2>&1
}

# Tags a release's proxy image from Docker Hub as the demo's, pulling it only if Docker doesn't have it: a release's
# images don't change, and the demo then starts again without a network connection. pull_proxy <version>
pull_proxy() {
  local released="$RELEASED_PROXY_IMAGE:$1"
  if ! docker image inspect "$released" >/dev/null 2>&1; then
    docker pull --quiet "$released" >/dev/null ||
      die "can't pull $released; check the network, or run '$MAKE_NAME up-local' to build from this checkout"
  fi
  docker tag "$released" "${IMAGES[0]}"
}

# The release the docs give, unless it predates what the demo shows or isn't published yet.
cmd_up() {
  local release
  check_tools
  release="$(latest_release)" || die "can't tell the latest release from the docs (make site-version)"
  if ! version_after "$release" "$NEEDS_RELEASE_AFTER"; then
    wrap "" "" "The latest release, $release, predates this demo, so it builds the proxy from this checkout, which" \
      "takes a JDK 17 or later."
    start_demo
  elif ! published "$release" "$RELEASED_PROXY_IMAGE"; then
    wrap "" "" "Release $release, which the docs give, isn't published yet, so the demo builds the proxy from this" \
      "checkout, which takes a JDK 17 or later."
    start_demo
  else
    start_demo "$release"
  fi
}

cmd_up_local() {
  check_tools
  start_demo
}

# Starts the demo, or brings a running one up to date, with a release's proxy (start_demo <version>) or with one built
# from this checkout (start_demo). It starts with Squid up and every sensor working, whatever a scenario left.
start_demo() {
  local old_ids id grafana_before
  save_ports
  # The images the demo ran, to remove below once nothing tags them: each build makes new ones. One another demo still
  # runs is in use, and stays.
  old_ids="$(docker image inspect -f '{{.Id}}' "${IMAGES[@]}" 2>/dev/null || true)"
  # The Grafana container of a demo already running, if any, which has to be restarted to read changed files.
  grafana_before="$(container grafana)"

  if [[ $# -gt 0 ]]; then
    bold "Starting the demo with the proxy of release $1, from Docker Hub, and the truck built from this checkout"
    pull_proxy "$1"
    # The first build downloads the agent's and the Prometheus client's modules; Docker keeps them for the next.
    "${COMPOSE[@]}" build taco-truck
  else
    check_jdk
    bold "Building the proxy and the truck from this checkout"
    # The proxy's fat jar, which its image copies.
    "$REPO_DIR/gradlew" --quiet -p "$REPO_DIR" proxyJar
    "${COMPOSE[@]}" build proxy taco-truck
  fi
  "${COMPOSE[@]}" up --detach --no-build --wait --wait-timeout 180
  # Compose recreates a container when its config changes, not when a file it mounts does, and neither Prometheus
  # nor Grafana reliably notices a changed file on its own. Reload Prometheus's config (SIGHUP), and restart a Grafana
  # that was already running for its dashboards, so a demo started from an older checkout runs this one's. A Grafana
  # just created read them as they are.
  "${COMPOSE[@]}" --progress quiet kill --signal SIGHUP prometheus >/dev/null
  if [[ -n "$grafana_before" && "$grafana_before" == "$(container grafana)" ]]; then
    "${COMPOSE[@]}" --progress quiet restart grafana >/dev/null
  fi

  for id in $old_ids; do
    if [[ -z "$(docker image inspect -f '{{join .RepoTags ""}}' "$id" 2>/dev/null)" ]]; then
      docker image rm "$id" >/dev/null 2>&1 || true
    fi
  done

  wait_for "$PROXY_URL/discovery" "The proxy"
  wait_for "$DASHBOARD_URL" "The proxy dashboard"
  wait_for "$PROMETHEUS_URL/-/ready" "Prometheus"
  wait_for "$GRAFANA_URL/api/health" "Grafana"
  wait_for "$SCREENS_URL" "The proxy's screens page"
  wait_until 60 has_paths "$((2 * ${#TRUCKS[@]}))" ||
    die "the trucks' agents didn't register their paths with the proxy within 60s; see '$0 logs'"
  # Once the trucks are open, so they're listening for the signal
  set_sensor fix
  print_urls
}

cmd_down() { "${COMPOSE[@]}" down --remove-orphans; }

cmd_status() {
  "${COMPOSE[@]}" ps --all
  if answers "$PROXY_URL/discovery"; then
    echo
    bold "The paths the trucks' agents registered with the proxy"
    if has_paths 0; then
      echo "  none: no agent is connected, as when Squid is stopped"
    else
      discovered_paths | sed 's/^/  \//'
    fi
  fi
  print_urls
}

cmd_sockets() {
  local truck published sockets listening memory image table port hex remote="Connected:"
  require_trucks
  truck="$(container taco-truck)"
  published="$(docker port "$truck" 2>/dev/null || true)"
  bold "The taco truck publishes no port"
  echo "  docker port: ${published:-(nothing)}"
  echo
  # The sockets in the truck's network namespace, which only the truck and Docker's DNS resolver, on 127.0.0.11, have
  # any in, one a line: "listening <tcp|udp> <port, in hex>", or "connected <remote port, in hex>". In /proc/net's
  # tables, a TCP socket's state is 0A listening and 01 connected.
  # shellcheck disable=SC2016 # $t is the container's shell's
  sockets="$(on_truck taco 'for t in tcp tcp6 udp udp6; do echo "== $t"; cat "/proc/net/$t" 2>/dev/null; done' | awk '
    /^== / { table = $2; next }
    { split($2, local, ":"); split($3, remote, ":") }
    local[1] == "0B00007F" { next }
    table ~ /^tcp/ && $4 == "0A" { print "listening", "TCP", local[2] }
    table ~ /^tcp/ && $4 == "01" { print "connected", remote[2] }
    table ~ /^udp/ && $4 == "07" { print "listening", "UDP", local[2] }')"
  bold "What the truck has open, from /proc/net on its network"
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
    if ((port == 3128)); then
      printf '  %-12s %s\n' "$remote" "out to Squid, the HTTP proxy, on port $port"
    else
      printf '  %-12s %s\n' "$remote" "to port $port"
    fi
    remote=""
  done < <(awk '$1 == "connected" { print $2 }' <<<"$sockets" | sort -u)
  echo
  bold "What the truck uses, its agent included"
  memory="$(docker stats --no-stream --format '{{.MemUsage}}' "$truck")"
  printf '  %-12s %s\n' "Memory:" "${memory%% /*}"
  image="$(docker image ls --format '{{.Size}}' "${IMAGES[1]}")"
  printf '  %-12s %s\n' "Image:" "$image, with one file in it, the program"
  echo
  bold "Prometheus scrapes the trucks anyway, through the proxy"
  print_targets
  how_it_works "A truck is a small Go program with no HTTP server, and compose publishes no port for it. The agent in" \
    "it makes one connection, out to the proxy, and registers two paths there. For each scrape, the proxy asks the" \
    "agent over that connection, and the agent calls the truck's metrics handler, an ordinary http.Handler, as a" \
    "function, in-process. Prometheus's config names no truck: it finds the paths in the proxy's service discovery," \
    "at $PROXY_URL/discovery"
  watch_for
  point "Nothing listens, and the one connection out goes to Squid, not to the proxy. To see why, run $0 way-out"
  point "Prometheus's targets page lists each truck's two paths in its truck scrape pool, each scraped at the proxy's" \
    "address, proxy:8080: ${SCREENS_URL}#prometheus/targets"
}

# How many populated buckets the pizza truck's native histogram has in Prometheus. Each is an array in its answer, whose
# first item is a number that tells which of its bounds it includes.
native_buckets() {
  curl -fsS --get --data-urlencode 'query=truck_order_seconds{truck="pizza"}' "$PROMETHEUS_URL/api/v1/query" \
    2>/dev/null | grep -oE '\[[0-3],"' | wc -l | tr -d ' '
}

cmd_histogram() {
  local path="$PROXY_URL/pizza_truck_metrics" body type
  local protobuf='application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited'
  require_trucks
  body="$(curl -fsS "$path")" || die "the proxy didn't serve the pizza truck's metrics, at $path"
  bold "As text, which curl gets: $path"
  grep '^truck_order_seconds' <<<"$body" | sed 's/^/  /' || true
  echo "  $(grep -c '^truck_order_seconds' <<<"$body" || true) series, for the buckets the truck's code lists"
  echo
  type="$(curl -fsS -o /dev/null -w '%{content_type}' -H "Accept: $protobuf" "$path")"
  bold "As Prometheus asks for it"
  echo "  Content-Type: ${type%%;*}"
  echo
  bold "What Prometheus stored for the pizza truck"
  printf '  %-34s %s\n' "truck_order_seconds_bucket" \
    "$(prom_number 'count(truck_order_seconds_bucket{truck="pizza"})') series"
  printf '  %-34s %s\n' "truck_order_seconds" \
    "$(prom_number 'count(truck_order_seconds{truck="pizza"})') series, with $(native_buckets) buckets in use"
  how_it_works "The truck's histogram has both forms: the classic one, with the six buckets its code lists, and a" \
    "native one (NativeHistogramBucketFactor), whose buckets the client makes as orders come, each at most 10% wider" \
    "than the one below. Text can't carry the native form. Prometheus's job sets scrape_native_histograms, so it" \
    "asks for protobuf, which can. The proxy passes that on to the agent, the agent to the truck's handler, and the" \
    "answer comes back as it is."
  watch_for
  point "Prometheus stores the histogram as one series, with finer buckets than the classic one's nine series give."
  point "In Grafana, 'Order times at the pizza truck' draws those buckets as a heatmap. Its two bands are the two" \
    "dishes, slices at about half a second and whole pizzas at about four: ${SCREENS_URL}#grafana"
}

cmd_way_out() {
  local answers
  require_trucks
  bold "The truck's settings, all in its environment"
  docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$(container taco-truck)" |
    grep -E '^(HTTPS_PROXY|PROMETHEUS_PROXY)=' | sed 's/^/  /'
  echo
  # One helper container for all three, since starting each takes longer than asking. nc's head takes the answer's
  # first line, and leaves the tunnel.
  # shellcheck disable=SC2016 # $1 is the container's shell's
  answers="$(on_truck taco '
    tunnel() { printf "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n" "$1" "$1" | nc -w 2 squid 3128 2>&1 | head -1; }
    wget -T 3 -q -O /dev/null http://proxy:443/ 2>&1 | head -1
    tunnel proxy:443
    tunnel proxy:50051' | tr -d '\r')"
  bold "From the truck's network"
  printf '  %-36s %s\n' "Straight to proxy:443" "$(sed -n 1p <<<"$answers")"
  printf '  %-36s %s\n' "Through Squid, to proxy:443" "$(sed -n 2p <<<"$answers")"
  printf '  %-36s %s\n' "Through Squid, to proxy:50051" "$(sed -n 3p <<<"$answers")"
  how_it_works "The trucks' network is internal: it has no route out, and a truck can't even look up the proxy's" \
    "name. Squid, on that network and the proxy's, is the one way off it. The agent's gRPC reads HTTPS_PROXY, as many" \
    "programs do, asks Squid for a tunnel to proxy:443, and Squid looks the name up. Squid's usual rules allow a" \
    "tunnel only to port 443, so this proxy takes its agents there (proxy.agent.port) rather than on 50051. Going Out" \
    "through an HTTP Proxy, in the agent's configuration, covers the logins and exceptions:" \
    "https://prometheus-proxy.com/configuration/agent/#going-out-through-an-http-proxy"
  watch_for
  point "The direct attempt can't find the proxy, the first tunnel opens, and Squid forbids the second."
  point "The truck's code has nothing about Squid in it."
}

# The orders the taco truck has served by its own count, now, through the proxy.
taco_orders() {
  curl -fsS "$PROXY_URL/taco_truck_metrics" 2>/dev/null |
    awk '/^truck_orders_total/ { sum += $NF } END { printf "%d\n", sum }' || echo 0
}

cmd_squid_stop() {
  local orders
  require_demo
  if [[ -z "$(container squid)" ]]; then
    bold "Squid is stopped already"
    follow_up "To start it, run" "$0 squid-start"
    return
  fi
  orders="$(taco_orders)"
  "${COMPOSE[@]}" stop squid
  wait_until 30 has_paths 0 || die "the trucks' paths are still registered, 30s after Squid stopped; see '$0 logs'"
  bold "Squid is stopped, and the proxy has dropped the trucks' six paths"
  echo "  The taco truck had served $orders orders"
  how_it_works "This stops Squid's container, and every agent's connection, which ran through it, ends at once. The" \
    "proxy drops the agents' paths. Each agent tries again every 3 seconds, for as long as it takes, on a goroutine" \
    "beside the truck's, so the trucks go on selling."
  watch_for
  point "The proxy dashboard's Agents view is empty, and its Paths view lists the six paths as 'gone':" \
    "${SCREENS_URL}#proxy/paths"
  point "Grafana's top row turns red, and its graphs stop: ${SCREENS_URL}#grafana"
  point "The taco truck's log has one warning for all its attempts, since a repeat within 10 minutes is logged at" \
    "DEBUG: $0 logs taco-truck"
  follow_up "To start Squid again, run" "$0 squid-start"
}

# The orders the taco truck had served at Prometheus's last scrape of it.
last_scraped_orders() { prom_number 'sum(last_over_time(truck_orders_total{truck="taco"}[1h]))'; }

cmd_squid_start() {
  local before started
  require_demo
  if [[ -n "$(container squid)" ]] && has_paths "$((2 * ${#TRUCKS[@]}))"; then
    bold "Squid is running, and every truck's agent is connected"
    return
  fi
  before="$(last_scraped_orders)"
  "${COMPOSE[@]}" start squid
  started=$SECONDS
  wait_until 60 has_paths "$((2 * ${#TRUCKS[@]}))" ||
    die "the trucks' agents didn't reconnect within 60s of Squid's start; see '$0 logs'"
  bold "Squid is running, and the trucks' agents connected again within $((SECONDS - started + 1))s of its start"
  echo "  The taco truck's orders at the last scrape before the outage:  $before"
  echo "  Its orders now:                                                $(taco_orders)"
  how_it_works "Nothing restarted the trucks, or told them Squid was back. Each agent's next try got through, and" \
    "registered its paths again, and Prometheus found them in the proxy's service discovery within 5 seconds."
  watch_for
  point "The counters kept counting, so the orders from the outage are in the totals. Prometheus missed the scrapes" \
    "in between, so Grafana's graphs have a gap, but increase() over the outage counts its orders."
  point "The proxy dashboard's Activity view lists each agent's disconnect and its new connection:" \
    "${SCREENS_URL}#proxy/activity"
}

# Tells the broken truck's sensor to change, or, for fix, every truck's: set_sensor <panic|hang|fix>
set_sensor() {
  case "$1" in
  panic) "${COMPOSE[@]}" --progress quiet kill --signal SIGUSR1 "$BROKEN-truck" >/dev/null ;;
  hang) "${COMPOSE[@]}" --progress quiet kill --signal SIGUSR2 "$BROKEN-truck" >/dev/null ;;
  fix) "${COMPOSE[@]}" --progress quiet kill --signal SIGHUP "${TRUCKS[@]/%/-truck}" >/dev/null ;;
  esac
}

# Scrapes one of the broken truck's paths through the proxy, with a timeout of 2 seconds, and prints what came back:
# its status, how long it took, and, for a 200, one of its lines. show_scrape <path> <the line's prefix>
show_scrape() {
  local answer status line=""
  answer="$(curl -sS -H 'X-Prometheus-Scrape-Timeout-Seconds: 2' -w '\n%{http_code} %{time_total}' "$PROXY_URL/$1")" ||
    die "the proxy didn't answer a scrape of /$1"
  status="${answer##*$'\n'}"
  if [[ "$status" == 200* ]]; then
    line="  $(grep "^$2" <<<"$answer" | head -1)"
  fi
  printf '  /%-22s %s in %.1fs%s\n' "$1" "${status% *}" "${status#* }" "$line"
}

# The broken truck's log since it had this many lines, each cut short of a panic's stack: truck_log_after <count>
truck_log_after() {
  docker logs "$(container "$BROKEN-truck")" 2>&1 | tail -n "+$(($1 + 1))" |
    sed -e 's/ stack=.*/ stack=.../' -e 's/^/  /'
}

cmd_fridge() {
  local lines
  case "${1:-}" in
  panic | hang | fix) ;;
  *) die "give the state to put the sensor in: panic, hang, or fix" ;;
  esac
  require_trucks
  # From a working sensor, so that a call the last state left stuck isn't what the first scrape finds
  if [[ "$1" != fix ]]; then
    set_sensor fix
    sleep 0.5
  fi
  lines="$(docker logs "$(container "$BROKEN-truck")" 2>&1 | wc -l)"
  set_sensor "$1"
  # Long enough for the truck to have taken the signal, and shorter than Prometheus's 4-second timeout, after which a
  # hung call of Prometheus's would have the first scrape refused
  sleep 0.5
  case "$1" in
  panic) bold "The $BROKEN truck's fridge sensor is unplugged, and reading it panics" ;;
  hang) bold "The $BROKEN truck's fridge sensor is stuck, and reading it never returns" ;;
  fix) bold "The $BROKEN truck's fridge sensor works again" ;;
  esac
  echo "A scrape of each of its paths$([[ "$1" == hang ]] && echo ", twice"):"
  show_scrape "${BROKEN}_truck_fridge" truck_fridge_celsius
  show_scrape "${BROKEN}_truck_metrics" truck_orders_total
  if [[ "$1" == hang ]]; then
    show_scrape "${BROKEN}_truck_fridge" truck_fridge_celsius
    show_scrape "${BROKEN}_truck_metrics" truck_orders_total
  fi
  echo
  bold "What the truck logged"
  truck_log_after "$lines"
  case "$1" in
  panic)
    how_it_works "This sends the truck a signal that unplugs its sensor. The fridge's handler reads the sensor for" \
      "each scrape, so the handler panics. In a Go program, a panic nobody recovers ends the whole program. The agent" \
      "recovers this one, logs it with its stack, and answers the scrape with a 503."
    watch_for
    point "The truck is still open, and its orders path answers as before."
    point "In Grafana, 'Scrape up, by path' turns red for the taco truck's fridge alone, and its line in 'Fridge" \
      "temperature, by truck' stops: ${SCREENS_URL}#grafana"
    ;;
  hang)
    how_it_works "This sends the truck a signal that sticks its sensor: a read of it doesn't return, whatever the" \
      "scrape's timeout, as a call to a dead device or a held lock might not. Go can't stop a goroutine from outside," \
      "so at the timeout the agent answers with a 408 and leaves the call behind. Until that call returns, it" \
      "answers the path's scrapes with a 503 at once, so stuck calls don't pile up."
    watch_for
    point "The first fridge scrape took its whole 2 seconds and got the 408, and the second got the 503 at once."
    point "Both scrapes of the orders path answered at once, while the fridge's call was stuck."
    ;;
  fix)
    how_it_works "This sends the truck a signal that fixes its sensor. A stuck call returns, and the next scrape" \
      "reads the fridge as usual, with nothing restarted."
    watch_for
    point "In Grafana, 'Scrape up, by path' is green again for the taco truck's fridge: ${SCREENS_URL}#grafana"
    ;;
  esac
}

# Puts back what the scenarios change: Squid, if it's stopped, and the sensor.
cmd_reset() {
  require_demo
  if [[ -z "$(container squid)" ]]; then
    "${COMPOSE[@]}" start squid
  fi
  wait_until 60 has_paths "$((2 * ${#TRUCKS[@]}))" ||
    die "the trucks' agents didn't connect within 60s; see '$0 logs'"
  set_sensor fix
  bold "Squid is running, every truck's agent is connected, and the fridges' sensors work"
}

# The tour's parts, which cmd_tour shows one at a time with bin/demo-lib.sh's part, instruct, and step: each part's
# title, after about how many minutes it takes to show.
TOUR_PARTS=(
  "2 A truck with no port at all #a-truck-with-no-port-at-all"
  "2 The trucks in Grafana #the-trucks-in-grafana"
  "2 Order times as native histograms #order-times-as-native-histograms"
  "3 An HTTP proxy is the only way out #an-http-proxy-is-the-only-way-out"
  "3 A broken sensor fails only its path #a-broken-sensor-fails-only-its-path"
)
# The tour puts the demo back before its first part, so any part can be started again after a scenario fails.
TOUR_HEALS=1

cmd_tour() {
  check_tour_from "${1:-}"
  require_demo
  cmd_reset >/dev/null
  tour_contents "Go demo" "Leave about a minute between parts, so the graphs catch up."

  if part 1 "A Go program usually serves its metrics on a port, which Prometheus has to be able to reach. Here each" \
    "food truck has the agent embedded in it instead, which connects out to the proxy, so the truck has no HTTP" \
    "server at all."; then
    instruct "Look at the diagram at the top of the demo's page, which draws what runs in this demo: ${PAGE_URL}" \
      "Three food trucks, each a small Go program, sell their dishes to customers who come at random. The" \
      "prometheus-proxy agent runs in each. The trucks are on a network whose only way out is Squid, an HTTP proxy." \
      "On the other side of it are the Prometheus proxy, Prometheus, and Grafana."
    step "Look for a port on the taco truck, and at what it has open." -- sockets
    instruct "Read the code that does it, the truck's main: demos/go/app/main.go" \
      "agent.ConfigFromEnv() reads the proxy and the token from PROMETHEUS_PROXY and PROMETHEUS_AGENT_TOKEN. Paths" \
      "lists what the agent serves: the truck's metrics and its fridge's, each an http.Handler at a separate path." \
      "agent.New() checks the settings, and Run() connects, on a goroutine beside the truck, until the context is" \
      "done. The Truck's Code, on the demo's page, walks through it: ${PAGE_URL}#the-trucks-code"
  fi

  if part 2 "Prometheus scrapes the proxy at the paths the trucks' agents registered, and Grafana shows what it" \
    "collected."; then
    instruct "Open the proxy's screens page, on Grafana: ${SCREENS_URL}#grafana" \
      "This is the proxy's screens page, one browser tab that holds every screen in the demo: the proxy's dashboard," \
      "Grafana, and Prometheus. The steps from here link into this page, so keep it open, and each link opens in it." \
      "Grafana opens on the Food Trucks dashboard, with no sign-in needed. Its top row is the trucks now: trucks and" \
      "fridges scraped, agents connected, orders a minute, and how long an order takes. Below it are each truck's" \
      "orders, its order times, and its fridge's temperature, then how the scrapes go."
    instruct "Open the proxy dashboard's Agents view: ${SCREENS_URL}#proxy" \
      "It lists the three trucks' agents as it does any agent's, with the paths each serves. They all come from one" \
      "address, Squid's. A Go agent is smaller than the JVM's, and has no dashboard, so the screens page has no tab" \
      "for it, as it does for the other demos' agents."
  fi

  if part 3 "A native histogram makes its buckets as values come, so nobody has to choose them, and Prometheus stores" \
    "it as one series. Each truck keeps its order times in one, which reaches Prometheus only in protobuf."; then
    step "Read the pizza truck's order times both ways." -- histogram
    instruct "Open Grafana, and look at 'Order times at the pizza truck': ${SCREENS_URL}#grafana" \
      "Each column is a few seconds of orders, and each cell one of the histogram's buckets: the more it stands out" \
      "from the background, the more orders it holds. 'Order time p95, by truck' gives the same truck one number," \
      "which can't show that its orders come in two kinds."
  fi

  if part 4 "Many networks let programs out only through an HTTP proxy. The agent follows HTTPS_PROXY, and what it" \
    "loses when the way out goes down, it gets back by itself."; then
    step "Try the ways from a truck to the proxy." -- way-out
    step "Now stop Squid, and watch the trucks' paths leave the proxy, and their graphs stop. Open the proxy" \
      "dashboard's Paths view beside Grafana before you press Enter: ${SCREENS_URL}#proxy/paths+grafana" -- squid-stop
    step "Leave it for half a minute, so the graphs show the gap, then start Squid again." -- squid-start
  fi

  if part 5 "The agent runs in the truck's process, so it matters what it does when a handler goes wrong. Each truck" \
    "serves its fridge's temperature at a separate path, whose handler reads a sensor. Here you break it, twice."; then
    step "Unplug the taco truck's sensor, which makes its handler panic. Watch 'Scrape up, by path', at the bottom of" \
      "Grafana's Food Trucks dashboard: ${SCREENS_URL}#grafana" -- fridge panic
    step "Make the sensor hang instead." -- fridge hang
    instruct "Open the proxy dashboard's Paths view: ${SCREENS_URL}#proxy/paths" \
      "The taco truck's fridge path is failing, and its orders path isn't. Select the fridge's path to see its recent" \
      "scrapes, with the status each got and why."
    step "Fix the sensor." -- fridge fix
  fi

  wait_after_output "Press Enter to finish the tour"
  blank_line
  tour_ending go
}

main() {
  local cmd="${1:-}"
  [[ $# -gt 0 ]] && shift
  case "$cmd" in
  up) cmd_up ;;
  up-local) cmd_up_local ;;
  down) cmd_down ;;
  status) cmd_status ;;
  open) cmd_open ;;
  logs) "${COMPOSE[@]}" logs --follow --tail 50 "$@" ;;
  tour) cmd_tour "$@" ;;
  sockets) cmd_sockets ;;
  histogram) cmd_histogram ;;
  way-out) cmd_way_out ;;
  squid-stop) cmd_squid_stop ;;
  squid-start) cmd_squid_start ;;
  fridge) cmd_fridge "$@" ;;
  reset) cmd_reset ;;
  "" | help | -h | --help) usage ;;
  *)
    usage >&2
    exit 1
    ;;
  esac
}

main "$@"
