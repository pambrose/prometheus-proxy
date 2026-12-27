#!/usr/bin/env bash
# Drives the Prometheus Proxy Rust demo (see README.md): starts and stops it, and runs the scenarios its tour shows. The
# Makefile beside it wraps the lifecycle commands (`make up` runs `demo.sh up`).
# Run with no arguments for the list.
set -euo pipefail

DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# The code every demo's script shares, bin/demo-lib.sh: REPO_DIR, MAKE and MAKE_NAME, and the helpers for the output,
# the tool and release checks, make open, and the tour.
# shellcheck source-path=SCRIPTDIR/../.. source=bin/demo-lib.sh
source "$DEMO_DIR/../../bin/demo-lib.sh"
COMPOSE=(docker compose -f "$DEMO_DIR/docker/compose.yml")
# The profile of the stolen machines, which only the thief scenario starts (docker/compose.yml).
ON_DEMAND=(--profile thief)
THIEVES=(thief-no-cert thief-office)
MACHINES=(gym-machine office-machine station-machine)
# Where up keeps the host ports moved with the *_PORT variables (docker/compose.yml's list), so each later command, and
# docker compose, which reads this file on its own, uses them with no variable set again. It holds the CA the machines
# trust too (save_ca). Not committed. Delete a port's line to go back to its default.
PORTS_FILE="$DEMO_DIR/docker/.env"
# The ports saved there that the environment doesn't set, so the URLs below match what compose publishes.
load_saved_ports

# The images the demo runs, under these tags whichever way they came. The proxies' is pulled from Docker Hub (up) or
# built from this checkout (up-local), under the tag the other demos use, so there's one copy of it. The machines' is
# built from this checkout, inside Docker, either way.
IMAGES=(prometheus-proxy-demo/proxy:local prometheus-proxy-demo/rust-app:local)
RELEASED_IMAGES=(pambrose/prometheus-proxy)
# The newest release that lacks something the demo shows (the screens page). up runs the release the docs give (make
# site-version) once it's later than this and its proxy image is on Docker Hub, and otherwise builds the proxy from this
# checkout, as up-local does, so nothing here changes with a release. When the demo comes to use something no release
# has yet, set this to the latest release on Docker Hub.
NEEDS_RELEASE_AFTER=4.7.0

# This demo's page on the docs site, which shows its layout and what each part of its tour shows. The demo points only
# there, never to a raw Markdown file, which isn't readable without a viewer.
PAGE_URL="https://prometheus-proxy.com/rust-demo/"
DASHBOARD_URL="http://localhost:${RUST_DEMO_DASHBOARD_PORT:-8894}/dashboard"
GRAFANA_URL="http://localhost:${RUST_DEMO_GRAFANA_PORT:-3800}"
PROMETHEUS_URL="http://localhost:${RUST_DEMO_PROMETHEUS_PORT:-9890}"
# The primary's scrape port, and the standby's.
PROXY_URL="http://localhost:${RUST_DEMO_PROXY_PORT:-8880}"
STANDBY_URL="http://localhost:${RUST_DEMO_STANDBY_PORT:-8881}"
# The standby's screens page, which holds both proxies' dashboards, Grafana, and Prometheus in one browser tab
# (proxy-standby.conf's screens). The standby serves it since the tour stops the primary. The tour links into it:
# ${SCREENS_URL}#<screen>, #<screen>/<view>, or #<screen>+<screen> for two side by side, where primary is the primary's
# dashboard and proxy the standby's.
SCREENS_URL="http://localhost:${RUST_DEMO_STANDBY_DASHBOARD_PORT:-8895}/screens"
# The standby's dashboard port's root, which leads to the screens page: the short address make up prints.
SCREENS_HOME_URL="http://localhost:${RUST_DEMO_STANDBY_DASHBOARD_PORT:-8895}/"

usage() {
  cat <<EOF
Usage: $(basename "$0") <command> [argument]

Lifecycle:
  up                   Start the demo: the proxies released on Docker Hub, and the machine built from this checkout
  up-local             Start it with the proxies built from this checkout too (needs a JDK 17 or later)
  down                 Stop the demo and remove its containers and networks
  status               Show the containers, each proxy's machines, and the URLs
  open                 Open the screens page, which holds both proxies' dashboards, Grafana, and Prometheus
  logs [service]       Follow the logs (gym-machine, office-machine, station-machine, proxy, proxy-standby,
                       prometheus, grafana)
  tour [part]          Walk through the demo's guided tour, pausing before each step (from part 1, or the one given)

Scenarios:
  sockets              Show that a machine publishes no port and listens on none, and that Prometheus scrapes it anyway
  thief <what>         Pose as the office's machine with the gym's token, without the gym's certificate (no-cert) or
                       with it (office), then remove the thief
  proxy-stop           Stop the primary proxy, and wait for the machines to move to the standby
  proxy-start          Start it again, which moves no machine back
  standby-restart      Restart the standby, which sends its machines back to the primary
  reset                Start the primary and send every machine back to it, whatever the scenarios left
EOF
}

print_urls() {
  echo
  bold "Prometheus Proxy Rust demo"
  echo "  All screens:              $SCREENS_HOME_URL"
  echo "  The primary's discovery:  $PROXY_URL/discovery"
  echo "  The standby's discovery:  $STANDBY_URL/discovery"
  echo
  wrap "" "" "Demo overview: ${PAGE_URL}#what-this-demo-shows"
  echo
  echo "To take the guided tour, run $MAKE_NAME tour, or $0 tour."
}

# Fails unless the demo is running, naming how to start it. It asks the standby, which no scenario leaves stopped.
require_demo() {
  answers "$STANDBY_URL/discovery" || die "the demo isn't running; start it with '$MAKE_NAME up' in demos/rust"
}

# Fails unless every machine is connected to one of the proxies.
require_machines() {
  require_demo
  machines_connected || die "the machines' agents aren't all connected to a proxy; run '$0 reset'"
}

# The machines' paths a proxy's service discovery lists, one a line: machine_paths <proxy|proxy-standby>
machine_paths() {
  local PROXY_URL="$PROXY_URL"
  [[ "$1" == proxy ]] || PROXY_URL="$STANDBY_URL"
  discovered_paths | grep '_machine_metrics$' || true
}

# How many machines are connected to a proxy, each of which registers one path: machines_on <proxy|proxy-standby>
machines_on() { machine_paths "$1" | grep -c . || true; }

# Whether every machine is connected to this proxy: all_on <proxy|proxy-standby>
all_on() { (($(machines_on "$1") == ${#MACHINES[@]})); }

# Whether every machine is connected to one proxy or the other.
machines_connected() { (($(machines_on proxy) + $(machines_on proxy-standby) == ${#MACHINES[@]})); }

# Whether Prometheus's last scrape of every machine succeeded, which takes a few seconds after the machines connect.
machines_scraped() {
  [[ "$(prom_number 'count(max by (site) (up{job="vending"}) == 1)')" == "${#MACHINES[@]}" ]]
}

# How many machines each proxy has.
print_machines() {
  printf '  %-14s %s of the %s machines\n' "The primary:" "$(machines_on proxy)" "${#MACHINES[@]}" \
    "The standby:" "$(machines_on proxy-standby)" "${#MACHINES[@]}"
}

# The items a site's machine has sold by its own count, now, through whichever proxy it's connected to: sales <site>
sales() {
  local url
  for url in "$PROXY_URL" "$STANDBY_URL"; do
    curl -fsS "$url/$1_machine_metrics" 2>/dev/null && break
  done | awk '/^vending_sales_total/ { sum += $NF } END { printf "%d\n", sum }' || true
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
  elif ! published "$release" "${RELEASED_IMAGES[@]}"; then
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

# Saves the CA whose certificates the machines trust in docker/.env, from which compose gives it to them, in place of an
# older copy, keeping the file's other lines: the repository's test CA, its PEM as base64 on one line.
save_ca() {
  (
    umask 077
    {
      # grep finds no line when the CA was the only one, which isn't a failure
      [[ ! -f "$PORTS_FILE" ]] || grep -v '^PROXY_CA_PEM=' "$PORTS_FILE" || true
      printf 'PROXY_CA_PEM=%s\n' "$(base64 <"$REPO_DIR/testing/certs/ca.pem" | tr -d '\n')"
    } >"$PORTS_FILE.new"
    mv "$PORTS_FILE.new" "$PORTS_FILE"
  )
}

# Starts the demo, or brings a running one up to date, with a release's proxies (start_demo <version>) or with ones
# built from this checkout (start_demo). It ends with every machine on the primary, whatever a scenario left.
start_demo() {
  local old_ids id grafana_before
  save_ports
  save_ca
  # The images the demo ran, to remove below once nothing tags them: each build makes new ones. One another demo still
  # runs is in use, and stays.
  old_ids="$(docker image inspect -f '{{.Id}}' "${IMAGES[@]}" 2>/dev/null || true)"
  # The Grafana container of a demo already running, if any, which has to be restarted to read changed files.
  grafana_before="$(container grafana)"

  if [[ $# -gt 0 ]]; then
    bold "Starting the demo with the proxy of release $1, from Docker Hub, and the machine built from this checkout"
    pull_images "$1"
    # The first build downloads the crates the agent and the machine use; Docker keeps them for the next.
    "${COMPOSE[@]}" build gym-machine
  else
    check_jdk
    bold "Building the proxy and the machine from this checkout"
    # The proxy's fat jar, which its image copies.
    "$REPO_DIR/gradlew" --quiet -p "$REPO_DIR" proxyJar
    "${COMPOSE[@]}" build proxy gym-machine
  fi
  # The machines start once both proxies answer: one that found only the standby would connect to it, and stay there.
  "${COMPOSE[@]}" up --detach --no-build --wait --wait-timeout 180 proxy proxy-standby prometheus grafana
  wait_for "$PROXY_URL/discovery" "The primary proxy"
  wait_for "$STANDBY_URL/discovery" "The standby proxy"
  "${COMPOSE[@]}" up --detach --no-build --wait --wait-timeout 180 "${MACHINES[@]}"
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

  wait_for "$DASHBOARD_URL" "The primary proxy's dashboard"
  wait_for "$PROMETHEUS_URL/-/ready" "Prometheus"
  wait_for "$GRAFANA_URL/api/health" "Grafana"
  send_home
  wait_for "$SCREENS_URL" "The standby's screens page"
  print_urls
}

# Starts the primary if it's stopped, and has every machine on it. A machine on the standby stays there for as long as
# its connection does, so this restarts the standby, which ends it, and the machine's agent tries the primary first.
send_home() {
  [[ -n "$(container proxy)" ]] || "${COMPOSE[@]}" start proxy
  wait_for "$PROXY_URL/discovery" "The primary proxy"
  wait_until 60 machines_connected ||
    die "the machines' agents didn't all connect to a proxy within 60s; see '$0 logs'"
  all_on proxy || restart_standby
}

# Restarts the standby, and waits until every machine is on the primary and the standby answers again.
restart_standby() {
  "${COMPOSE[@]}" restart proxy-standby
  wait_until 60 all_on proxy ||
    die "the machines' agents didn't all connect to the primary within 60s of the standby's restart; see '$0 logs'"
  wait_for "$STANDBY_URL/discovery" "The standby proxy"
  wait_for "$SCREENS_URL" "The standby's screens page"
}

cmd_status() {
  local proxy
  "${COMPOSE[@]}" ps --all
  if answers "$STANDBY_URL/discovery"; then
    for proxy in proxy proxy-standby; do
      echo
      bold "The paths the machines' agents registered with $proxy"
      if [[ -z "$(container "$proxy")" ]]; then
        echo "  none: it's stopped"
      elif (($(machines_on "$proxy") == 0)); then
        echo "  none"
      else
        machine_paths "$proxy" | sed 's/^/  \//'
      fi
    done
  fi
  print_urls
}

cmd_sockets() {
  local machine published memory image
  require_machines
  machine="$(container gym-machine)"
  published="$(docker port "$machine" 2>/dev/null || true)"
  bold "The gym's machine publishes no port"
  echo "  docker port: ${published:-(nothing)}"
  echo
  bold "What the machine has open, from /proc/net on its network"
  print_sockets gym-machine 50051 "the proxy"
  echo
  bold "What the machine uses, its agent included"
  memory="$(docker stats --no-stream --format '{{.MemUsage}}' "$machine")"
  printf '  %-12s %s\n' "Memory:" "${memory%% /*}"
  image="$(docker image ls --format '{{.Size}}' "${IMAGES[1]}")"
  printf '  %-12s %s\n' "Image:" "$image, with one file in it, the program"
  echo
  bold "Prometheus scrapes the machines anyway, through the proxy"
  wait_until 30 machines_scraped || true
  print_targets _machine_metrics
  how_it_works "A machine is a small Rust program with no HTTP server, and compose publishes no port for it. The" \
    "agent in it makes one connection, out to the proxy, over mutual TLS, and registers one path there. For each" \
    "scrape, the proxy asks the agent over that connection, and the agent reads the machine's prometheus-client" \
    "registry, in-process. Prometheus's config names no machine: it finds the paths in the proxies' service" \
    "discovery, at $PROXY_URL/discovery for the primary."
  watch_for
  point "Nothing listens, and the one connection goes out, so a building's firewall has nothing to let in."
  point "Prometheus's targets page lists each machine's path in its vending scrape pool, scraped at the proxy's" \
    "address, proxy:8080: ${SCREENS_URL}#prometheus/targets"
}

# What a proxy logged of a thief in the past so many seconds: the first line that matches a regex, or that there's none,
# as when another thief came less than a minute before. proxy_logged <service> <seconds> <regex>
proxy_logged() {
  local line
  line="$("${COMPOSE[@]}" logs --no-log-prefix --since "$2s" "$1" 2>/dev/null | grep -E "$3" | head -1 || true)"
  echo "${line:-nothing new, since it logs a repeat within a minute only at DEBUG}"
}

cmd_thief() {
  local thief refusal proxy_line before began thief_line refuser=proxy name=primary
  local activity="${SCREENS_URL}#primary/activity"
  case "${1:-}" in
  no-cert) thief=thief-no-cert refusal=CertificateRequired proxy_line="TLS handshake on the agent port" ;;
  office) thief=thief-office refusal=NOT_AUTHORIZED proxy_line="denied registration" ;;
  *) die "say which thief to send: no-cert or office" ;;
  esac
  require_demo
  before="$(sales office)"
  began=$SECONDS
  start_briefly "$thief" "$refusal"
  # Two more of its agent's tries, and time for the office's machine to sell something meanwhile
  sleep 6
  if [[ "$1" == no-cert ]]; then
    bold "The proxy refused the thief's connection"
  else
    bold "The proxy took the thief's connection, and refused it the office's path"
  fi
  thief_line="$(service_log "$thief" | grep "$refusal" | head -1 || true)"
  # While the primary is stopped, the standby refuses the thief, whose line names the proxy it tried.
  if [[ "$thief_line" == *'proxy="proxy-standby:'* ]]; then
    refuser=proxy-standby name=standby activity="${SCREENS_URL}#proxy/activity"
  fi
  logged "The thief" "$thief_line"
  logged "The $name" "$(proxy_logged "$refuser" $((SECONDS - began + 1)) "$proxy_line")"
  remove_service "$thief"
  echo
  bold "The office's machine is scraped as before"
  echo "  Items sold before the thief came:  $before"
  echo "  Items sold now:                    $(sales office)"
  case "$1" in
  no-cert)
    how_it_works "This starts $thief, the same program as the machines, with SITE set to office and the gym's token," \
      "but no client certificate, then removes it. The proxies' tls section names the CA that signs the machines'" \
      "certificates (trustCertCollectionFilePath), so they ask each agent for one, and end the TLS handshake with an" \
      "agent that has none. That comes before anything else, so the proxy never gets to read the token."
    watch_for
    point "Neither proxy's dashboard lists the thief, since it never got as far as being an agent."
    point "In Grafana, 'Refused, last 5 min' counts the thief's handshakes within about 10 seconds:" \
      "${SCREENS_URL}#grafana"
    ;;
  office)
    how_it_works "This starts $thief, with the gym's certificate as well as its token, then removes it. The proxy" \
      "takes the connection, since its CA signed the certificate. The token then names the agent as gym, and that" \
      "identity's paths, gym_*, don't match office_machine_metrics, so the proxy refuses the path. The agent has" \
      "nothing left to serve, so it ends the connection, and tries again every 3 seconds."
    watch_for
    point "The $name's Activity view shows the refusal, and names the identity: $activity"
    point "In Grafana, 'Refused, last 5 min' goes up, and the office's lines carry on: ${SCREENS_URL}#grafana"
    ;;
  esac
}

cmd_proxy_stop() {
  local before began here
  require_demo
  if [[ -z "$(container proxy)" ]]; then
    bold "The primary proxy is stopped already"
    follow_up "To start it, run" "$0 proxy-start"
    return
  fi
  here="$(machines_on proxy)"
  before="$(sales gym)"
  began=$SECONDS
  "${COMPOSE[@]}" stop proxy
  wait_until 60 all_on proxy-standby ||
    die "the machines' agents didn't all connect to the standby within 60s of the primary's stop; see '$0 logs'"
  if ((here == 0)); then
    bold "The primary proxy is stopped. The machines were on the standby already, so nothing changes for them"
    follow_up "To start it again, run" "$0 proxy-start"
    return
  fi
  bold "The primary proxy is stopped, and the machines were on the standby within $((SECONDS - began + 1))s"
  print_machines
  echo "  Items the gym's machine sold before:  $before"
  echo "  Items it has sold now:                $(sales gym)"
  how_it_works "Each machine's PROMETHEUS_PROXY lists both proxies, the primary first. When the primary stops, each" \
    "agent's connection ends, so it tries the primary again, can't connect, and goes on to the standby. The standby's" \
    "config includes the primary's, so it knows the same tokens and asks for the same certificates."
  watch_for
  point "The machines went on selling while their agents moved, and their counters kept counting."
  point "The standby's dashboard lists the three agents, and the primary's tab turns red: ${SCREENS_URL}#proxy"
  point "In Grafana, 'Machines connected, by proxy' moves to the standby. Each machine's lines carry on, with at most" \
    "a short gap: ${SCREENS_URL}#grafana"
  follow_up "To start the primary again, run" "$0 proxy-start"
}

cmd_proxy_start() {
  require_demo
  if [[ -n "$(container proxy)" ]]; then
    bold "The primary proxy is running already"
    print_machines
    return
  fi
  "${COMPOSE[@]}" start proxy
  wait_for "$PROXY_URL/discovery" "The primary proxy"
  wait_for "$DASHBOARD_URL" "The primary proxy's dashboard"
  # Two of an agent's 3-second tries, in which a machine that was to move would have
  sleep 6
  bold "The primary proxy is running again, and the machines stayed where they were"
  print_machines
  how_it_works "An agent changes proxies only when its connection ends, and the connections to the standby are fine." \
    "Moving back as soon as the primary answers would cost a gap in the scrapes, and another each time a proxy that" \
    "keeps failing came back."
  watch_for
  point "The primary's dashboard is back, with no agents: ${SCREENS_URL}#primary"
  follow_up "To send the machines back to the primary, run" "$0 standby-restart"
}

cmd_standby_restart() {
  local began
  require_demo
  if [[ -z "$(container proxy)" ]]; then
    die "the primary proxy is stopped, so the machines would have nowhere to go; start it first with '$0 proxy-start'"
  fi
  if all_on proxy; then
    bold "The machines are on the primary already, so there's no need to restart the standby"
    return
  fi
  began=$SECONDS
  restart_standby
  bold "The standby restarted, and the machines were on the primary within $((SECONDS - began + 1))s"
  print_machines
  how_it_works "The restart ends the agents' connections to the standby. An agent whose connection ends starts again" \
    "from the head of its list, and the primary answers. With two proxies of your own, restart the standby at a quiet" \
    "time once the primary is back."
  watch_for
  point "The primary's dashboard lists the three agents again: ${SCREENS_URL}#primary"
  point "The screens page is the standby's, so an open one lost its connection for a moment, and gets it back by" \
    "itself."
}

# Puts back what the scenarios change: a thief one left, and the machines, on the primary.
cmd_reset() {
  require_demo
  "${COMPOSE[@]}" "${ON_DEMAND[@]}" rm --stop --force "${THIEVES[@]}" >/dev/null 2>&1
  send_home
  bold "Both proxies are running, and every machine is on the primary"
}

# The tour's parts, which cmd_tour shows one at a time with bin/demo-lib.sh's part, instruct, and step: each part's
# title, after about how many minutes it takes to show.
TOUR_PARTS=(
  "2 A machine with no port #a-machine-with-no-port"
  "2 The machines in Grafana #the-machines-in-grafana"
  "3 A stolen machine #a-stolen-machine"
  "3 The proxy goes down #the-proxy-goes-down"
)
# The tour puts the demo back before its first part, so any part can be started again after a scenario fails.
TOUR_HEALS=1

cmd_tour() {
  check_tour_from "${1:-}"
  require_demo
  cmd_reset >/dev/null
  tour_contents "Rust demo" "Leave about a minute between parts, so the graphs catch up."

  if part 1 "Three vending machines stand in other people's buildings, behind firewalls their operator can't open." \
    "Each has the agent embedded in it, which connects out to the operator's proxy, so the machine needs no HTTP" \
    "server and no open port."; then
    instruct "Look at the diagram at the top of the demo's page, which draws what runs in this demo: ${PAGE_URL}" \
      "The machines, each a small Rust program, are at a gym, an office, and a station, and sell to customers who" \
      "come at random. The prometheus-proxy agent runs in each. The operator has two proxies, a primary and a" \
      "standby, with Prometheus and Grafana beside them."
    step "Look for a port on the gym's machine, and at what it has open." -- sockets
    instruct "Read the code that does it, the machine's main: demos/rust/app/src/main.rs" \
      "Agent::from_env() reads the proxies, the site's token, and the CA to trust from the environment, and" \
      "client_certificate() adds the machine's certificate. Path::registry() serves the machine's prometheus-client" \
      "registry. The agent is async, and runs on a thread of its own, so the rest of the program needs no async at" \
      "all. The Machine's Code, on the demo's page, walks through it: ${PAGE_URL}#the-machines-code"
  fi

  if part 2 "Prometheus scrapes the proxy at the paths the machines' agents registered, and Grafana shows what it" \
    "collected."; then
    instruct "Open the screens page, on Grafana: ${SCREENS_URL}#grafana" \
      "This is the standby proxy's screens page, one browser tab that holds every screen in the demo: both proxies'" \
      "dashboards, Grafana, and Prometheus. The steps from here link into this page, so keep it open, and each link" \
      "opens in it. Grafana opens on the Vending Machines dashboard, with no sign-in needed. Its top row is the" \
      "machines now. Below it are each site's sales, its stock, which falls until a product sells out and the machine" \
      "refills it, and its cabinet's temperature, then how the scrapes go."
    instruct "Open the primary's dashboard, on its Agents view: ${SCREENS_URL}#primary" \
      "It lists the three machines' agents as it does any agent's, with the identity each one's token names and the" \
      "path it serves. A Rust agent is smaller than the JVM's, and has no dashboard, so the screens page has no tab" \
      "for it, as it does for the other demos' agents."
  fi

  if part 3 "Anyone can walk off with a vending machine, and with what's in it. Here somebody has the gym's, and has" \
    "it claim to be the office's, to feed the operator false sales."; then
    step "Try it with the gym's token alone, without the gym's certificate." -- thief no-cert
    step "Try it with both, as from the machine itself." -- thief office
    instruct "Read what stopped each thief, the proxy's config: demos/rust/config/proxy.conf" \
      "The certificate decides who can connect, and the token which paths an agent can have. The proxy takes any" \
      "certificate its CA signed, so without a token for each site, any machine could pose as any other. A refused" \
      "agent tries again every 3 seconds, for as long as it runs."
    instruct "Think about what the thief can still do." \
      "With the gym's certificate and token, it can take the gym's path from the gym's machine. To stop that, remove" \
      "the gym's identity from the proxies' config, or change its token, and restart them. This demo's certificates" \
      "are the repository's public test ones, one pair for every machine, and its tokens are in a public file, so use" \
      "none of them. Give each real machine its own certificate and token. A Stolen Machine, on the demo's page, says" \
      "how: ${PAGE_URL}#a-stolen-machine"
  fi

  if part 4 "The machines are out of reach, so nobody can reconfigure one when a proxy fails. Each has the standby's" \
    "address from the start, and moves to it by itself."; then
    step "Stop the primary proxy, and watch the machines arrive on the standby. Open the standby's dashboard beside" \
      "Grafana before you press Enter: ${SCREENS_URL}#proxy+grafana" -- proxy-stop
    step "Start the primary again, and see whether the machines go back." -- proxy-start
    step "Restart the standby, which ends their connections to it." -- standby-restart
  fi

  wait_after_output "Press Enter to finish the tour"
  blank_line
  tour_ending rust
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
  logs) "${COMPOSE[@]}" "${ON_DEMAND[@]}" logs --follow --tail 50 "$@" ;;
  tour) cmd_tour "$@" ;;
  sockets) cmd_sockets ;;
  thief) cmd_thief "$@" ;;
  proxy-stop) cmd_proxy_stop ;;
  proxy-start) cmd_proxy_start ;;
  standby-restart) cmd_standby_restart ;;
  reset) cmd_reset ;;
  "" | help | -h | --help) usage ;;
  *)
    usage >&2
    exit 1
    ;;
  esac
}

main "$@"
