#!/usr/bin/env bash
# Drives the Prometheus Proxy Ktor demo (see README.md): starts and stops it, and runs the scenarios a presenter
# shows. The Makefile beside it wraps the lifecycle commands (`make up` runs `demo.sh up`).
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
# built from this checkout (up-local), under the tag the other demos use, so there's one copy of it; the coffee shop's
# is built either way, against the latest release (up) or this checkout (up-local).
IMAGES=(prometheus-proxy-demo/proxy:local prometheus-proxy-demo/ktor-app:local)
RELEASED_PROXY_IMAGE=pambrose/prometheus-proxy
# The newest release that lacks something the demo shows (the agent's TLS certificate expiry metric, which comes after
# 4.8.0). up runs the release the docs give (make site-version) once it's later than this and its proxy image is on
# Docker Hub, and otherwise builds everything from this checkout, as up-local does, so nothing here changes with a
# release. When the demo comes to use something no release has yet, set this to the latest release on Docker Hub.
NEEDS_RELEASE_AFTER=4.8.0
# The secrets the demo's containers read (compose.yml), which up writes the first time it runs.
ENV_FILE="$DEMO_DIR/docker/.env"
CERTS_DIR="$REPO_DIR/testing/certs"
# The services only a scenario starts, so down and status cover them too.
ON_DEMAND=(--profile deploy)

# This demo's page on the docs site, which shows its layout and what each part of its tour shows. The demo points only
# there, never to a raw Markdown file, which isn't readable without a viewer.
PAGE_URL="https://prometheus-proxy.com/ktor-demo/"
APP_URL="http://localhost:${KTOR_DEMO_APP_PORT:-8390}"
DASHBOARD_URL="http://localhost:${KTOR_DEMO_DASHBOARD_PORT:-8394}/dashboard"
GRAFANA_URL="http://localhost:${KTOR_DEMO_GRAFANA_PORT:-3300}"
PROMETHEUS_URL="http://localhost:${KTOR_DEMO_PROMETHEUS_PORT:-9390}"
PROXY_URL="http://localhost:${KTOR_DEMO_PROXY_PORT:-8380}"
AGENT_ADMIN_URL="http://localhost:${KTOR_DEMO_AGENT_ADMIN_PORT:-8393}"
# The direct dashboard of version 1.0's agent. 1.1's, which runs only after a deploy, needs no URL here: the tour and
# the deploy scenario open only its relayed agent dashboard, in the screens page.
AGENT_DASHBOARD_URL="http://localhost:${KTOR_DEMO_AGENT_DASHBOARD_PORT:-8395}/dashboard"
# The proxy's screens page, which holds every screen above in one browser tab (proxy.conf's screens), and each version's
# relayed agent dashboard, shown through the proxy (its agentScreens). The tour links into it: ${SCREENS_URL}#<screen>,
# #<screen>/<view>, or #<screen>+<screen> for two side by side, an agent's screen named by the agent's name, as
# #coffee-shop-1-0 for coffee-shop-1.0. It's the proxy's, so while part 6 has the proxy stopped, the tour gives each
# screen's address instead.
SCREENS_URL="http://localhost:${KTOR_DEMO_DASHBOARD_PORT:-8394}/screens"
# The proxy's dashboard port's root, which leads to the screens page: the short address make up prints.
SCREENS_HOME_URL="http://localhost:${KTOR_DEMO_DASHBOARD_PORT:-8394}/"

# One of the agent's admin endpoints and what it answered, the answer's later lines indented under its first:
# endpoint <path> <answer>
endpoint() { awk -v path="$1" '{ printf "  %-13s %s\n", (NR == 1 ? path : ""), $0 }' <<<"$2"; }
# What to do once the agent works, under a separate heading, after what to watch for.
once_it_works() {
  printf '\033[36m%s\033[0m\n' "Once the agent works:"
  wrap "  " "  " "$*"
}

usage() {
  cat <<EOF
Usage: $(basename "$0") <command> [argument]

Lifecycle:
  up                 Start the demo: the proxy released on Docker Hub, and the coffee shop built against that release
  up-local           Start it with the library, the proxy, and the coffee shop built from this checkout (needs a JDK 17
                     or later)
  down               Stop the demo and remove its containers and network
  status             Show the containers, the coffee shop's state, and the URLs
  open               Open the proxy's screens page: the coffee shop, every dashboard, Prometheus, and Grafana in
                     the browser
  logs [service]     Follow the logs (coffee-shop, load-balancer, proxy, prometheus, grafana)
  tour [part]        Walk through the demo's guided tour, pausing before each step (from part 1, or the one given)

Scenarios:
  peek               Look for the coffee shop's /metrics, which it doesn't have, then read its metrics through the proxy
  order [drink]      Order a drink at the counter (default: latte)
  rush               Start a rush: customers order three times as often
  baristas <count>   Put this many baristas on shift (1 to 12; the shop opens with 3)
  calm               End the rush and send the extra baristas home
  break-machine      Break the espresso machine, so every espresso drink fails
  fix-machine        Fix it
  deploy             Start version 1.1 of the coffee shop beside 1.0, which keeps running
  finish-deploy      Stop 1.0, so 1.1 serves the shop (starting 1.1 first if no deploy is under way)
  rollback           Put 1.0 back, and remove 1.1
  proxy-stop         Stop the proxy
  proxy-start        Start it again
  debug              Call each of the agent's admin endpoints, and show its /debug page
  secrets            Show where the coffee shop and the proxy get their secrets

Drinks: espresso, latte, cappuccino, mocha, tea, cold-brew
EOF
}

print_urls() {
  echo
  bold "Prometheus Proxy Ktor demo"
  echo "  All screens:        $SCREENS_HOME_URL"
  echo "  Through the proxy:  $PROXY_URL/coffee_shop_metrics"
  echo
  wrap "" "" "Demo overview: ${PAGE_URL}#what-this-demo-shows"
  echo
  echo "To take the guided tour, run $MAKE_NAME tour, or $0 tour."
}

# POSTs to the coffee shop's knobs, on its published port, and prints its answer: shop <path>. When the shop
# refuses, its answer says why, and that's the error; with no answer, the shop isn't there. The status code comes from
# -w, as order reads it, not from --fail-with-body, which curl has only from 7.76, later than RHEL 8's or Ubuntu
# 20.04's.
shop() {
  local answer code
  answer="$(curl -s -w '%{http_code}' -X POST "$APP_URL$1")" ||
    die "the coffee shop didn't answer $1; is the demo running? See '$0 status'"
  # The status code is the last three characters, after the answer's newline.
  code="${answer: -3}"
  answer="${answer%???}"
  answer="${answer%$'\n'}"
  ((code < 400)) || die "the coffee shop refused $1: ${answer:-it answered $code}"
  echo "$answer"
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

# Fails unless the demo is running, naming how to start it. The coffee shop's address answers while either version runs.
require_demo() {
  answers "$APP_URL/healthz" || die "the demo isn't running; start it with '$MAKE_NAME up' in demos/ktor"
}

wait_for() { wait_until 120 answers "$1" || die "$2 did not answer within 120s; see '$0 logs'. It was asked at $1"; }

# Whether the coffee shop's address, its load balancer, answers from version $1.
serves_version() { curl -fsS "$APP_URL/status" 2>/dev/null | grep -Eq "^Version: +$1\$"; }

wait_for_version() {
  wait_until 30 serves_version "$1" || die "the coffee shop didn't answer as version $1 within 30s; see '$0 logs'"
}

# Whether a service's container is running, an on-demand one's included: running <service>
running() { [[ -n "$("${COMPOSE[@]}" "${ON_DEMAND[@]}" ps --quiet --status running "$1" 2>/dev/null)" ]]; }

# A service's log lines that match an extended regex, one a line, or nothing: service_lines <service> <regex>
service_lines() { "${COMPOSE[@]}" "${ON_DEMAND[@]}" logs --no-log-prefix "$1" 2>/dev/null | grep -E "$2" || true; }

# How many lines some text has, not counting an empty one.
count_lines() { grep -c . <<<"$1" || true; }

# How many of a service's log lines match an extended regex: service_count <service> <regex>
service_count() { count_lines "$(service_lines "$1" "$2")"; }

# Whether more than $3 of service $1's log lines match the extended regex $2, which it keeps in service_matches.
service_logged_more() { service_matches="$(service_lines "$1" "$2")" && (($(count_lines "$service_matches") > $3)); }

# Prints a service's latest log line matching an extended regex, after who logged it, once there are more than [after]
# of them, waiting up to 30s; prints nothing if none comes. It reads the log once a second:
# said <service> <who> <regex> [after]
said() {
  wait_until 30 service_logged_more "$1" "$3" "${4:-0}" || return 0
  printf '\033[36m%s logged:\033[0m %s\n' "$2" "$(tail -1 <<<"$service_matches")"
}

# What 1.0's or 1.1's agent logs when the proxy tells it the other version's agent has taken the coffee shop's path,
# and what it logs when it takes the path back.
TAKEN_OVER="Proxy gave path /coffee_shop_metrics to "
TOOK_BACK="Took back path /coffee_shop_metrics "

# Starts version 1.1 beside 1.0, and prints the warning 1.0's agent logs once the proxy tells it 1.1's took its path.
start_next() {
  local taken
  taken="$(service_count coffee-shop "$TAKEN_OVER")"
  bold "Deploying version 1.1 beside version 1.0"
  "${COMPOSE[@]}" --profile deploy up --detach --no-deps --wait coffee-shop-next
  said coffee-shop "Version 1.0's agent" "$TAKEN_OVER" "$taken"
}

# Writes the secrets the containers read, the first time the demo starts: the proxy's TLS certificate and key, as
# base64, the certificate of the CA that signed it, which the coffee shop's agent trusts, and a token the agent
# presents. The certificates are the repository's test ones (testing/certs), public, so this suits a demo on a laptop
# and nothing else; the Cloud Platforms page shows how to make your own.
write_env() {
  grep -q '^AGENT_TOKEN=' "$ENV_FILE" 2>/dev/null && return
  b64() { base64 <"$CERTS_DIR/$1" | tr -d '\n'; }
  random_hex() { od -An -N16 -tx1 /dev/urandom | tr -d ' \n'; }
  (
    umask 077
    cat >>"$ENV_FILE" <<EOF
# Written by demos/ktor/demo.sh, and read by docker compose (compose.yml): these secrets, and any host ports make up
# saved, moved with the KTOR_DEMO_*_PORT variables. Not committed. Delete a port's line to put it back to its default,
# or the whole file, and the next make up writes a new one, with a new token.
CERT_CHAIN_PEM=$(b64 server1.pem)
PRIVATE_KEY_PEM=$(b64 server1.key)
PROXY_CA_PEM=$(b64 ca.pem)
AGENT_TOKEN=$(random_hex)
EOF
  )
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

# The release the docs give, its proxy and library, unless it predates what the demo shows or isn't published yet.
cmd_up() {
  local release
  check_tools
  release="$(latest_release)" || die "can't tell the latest release from the docs (make site-version)"
  if ! version_after "$release" "$NEEDS_RELEASE_AFTER"; then
    wrap "" "" "The latest release, $release, predates this demo, so it builds the library, the proxy, and the coffee" \
      "shop from this checkout, which takes a JDK 17 or later."
    start_demo
  elif ! published "$release" "$RELEASED_PROXY_IMAGE"; then
    wrap "" "" "Release $release, which the docs give, isn't published yet, so the demo builds the library, the" \
      "proxy, and the coffee shop from this checkout, which takes a JDK 17 or later."
    start_demo
  else
    start_demo "$release"
  fi
}

cmd_up_local() {
  check_tools
  start_demo
}

# Starts the demo, or brings a running one up to date, with a release's proxy and library (start_demo <version>) or
# with ones built from this checkout (start_demo).
start_demo() {
  local old_ids id grafana_before
  # The images the demo ran, to remove below once nothing tags them: each build makes new ones. One another demo still
  # runs is in use, and stays.
  old_ids="$(docker image inspect -f '{{.Id}}' "${IMAGES[@]}" 2>/dev/null || true)"
  # The Grafana container of a demo already running, if any, which has to be restarted to read changed files.
  grafana_before="$("${COMPOSE[@]}" ps --quiet grafana 2>/dev/null || true)"
  write_env
  save_ports

  if [[ $# -gt 0 ]]; then
    bold "Starting the demo with the proxy of release $1, from Docker Hub, and the coffee shop built against it"
    pull_proxy "$1"
    # The first build downloads Gradle's dependencies, which takes a few minutes; Docker keeps them for the next.
    KTOR_DEMO_APP_BUILD=compiled KTOR_DEMO_PROXY_VERSION="$1" "${COMPOSE[@]}" build coffee-shop
    "${COMPOSE[@]}" up --detach --wait --wait-timeout 180
  else
    check_jdk
    bold "Building the proxy, and the coffee shop against the library, from this checkout"
    # The proxy's fat jar, which its image copies; the coffee shop takes the library from the checkout itself.
    "$REPO_DIR/gradlew" --quiet -p "$REPO_DIR" proxyJar
    "$REPO_DIR/gradlew" --quiet -p "$DEMO_DIR/app" -PlocalProxy installDist
    KTOR_DEMO_APP_BUILD=prebuilt "${COMPOSE[@]}" up --detach --build --wait --wait-timeout 180
  fi
  # Compose recreates a container when its config changes, not when a file it mounts does, and neither Prometheus
  # nor Grafana reliably notices a changed file on its own. Reload Prometheus's config and rules (SIGHUP), and restart
  # a Grafana that was already running for its dashboards, so a demo started from an older checkout runs this one's. A
  # Grafana just created read them as they are.
  "${COMPOSE[@]}" --progress quiet kill --signal SIGHUP prometheus >/dev/null
  if [[ -n "$grafana_before" && "$grafana_before" == "$("${COMPOSE[@]}" ps --quiet grafana)" ]]; then
    "${COMPOSE[@]}" --progress quiet restart grafana >/dev/null
  fi

  for id in $old_ids; do
    if [[ -z "$(docker image inspect -f '{{join .RepoTags ""}}' "$id" 2>/dev/null)" ]]; then
      docker image rm "$id" >/dev/null 2>&1 || true
    fi
  done

  wait_for "$APP_URL/healthz" "The coffee shop"
  wait_for "$DASHBOARD_URL" "The proxy dashboard"
  wait_for "$AGENT_DASHBOARD_URL" "The coffee shop agent's direct dashboard"
  wait_for "$PROMETHEUS_URL/-/ready" "Prometheus"
  wait_for "$GRAFANA_URL/api/health" "Grafana"
  wait_for "$SCREENS_URL" "The proxy's screens page"
  print_urls
}

cmd_down() {
  # With the on-demand services' profiles, so one left running goes too.
  "${COMPOSE[@]}" "${ON_DEMAND[@]}" down --remove-orphans
}

cmd_status() {
  "${COMPOSE[@]}" "${ON_DEMAND[@]}" ps
  if answers "$APP_URL/healthz"; then
    echo
    bold "The coffee shop"
    curl -fsS "$APP_URL/status"
  fi
  print_urls
}

# The tour's parts, which cmd_tour shows one at a time with bin/demo-lib.sh's part, instruct, and step: each part's
# title, after about how many minutes it takes to show.
TOUR_PARTS=(
  "2 An app with the agent embedded, and no port open for Prometheus #the-app-and-its-agent"
  "3 Relayed and direct agent dashboards, served from inside the app #the-agents-own-dashboard"
  "4 The coffee shop's metrics in Grafana, and an alert #the-coffee-shop-in-grafana"
  "4 A deploy hands the path to the new version #a-deploy"
  "2 The agent's admin endpoints, for debugging it #debugging-the-agent"
  "3 The proxy goes away, and the shop keeps serving #the-proxy-goes-away"
  "2 The secrets come from the environment #secrets-from-the-environment"
)

cmd_tour() {
  check_tour_from "${1:-}"
  require_demo
  tour_contents "Ktor demo" "Leave about a minute between parts, so the graphs catch up."

  if part 1 "An app on a platform such as ECS, Cloud Run, or Azure Container Apps can't be scraped by a Prometheus" \
    "outside the platform without opening its metrics to the internet. Here the agent runs inside the app instead," \
    "and connects out to the proxy."; then
    instruct "Look at the diagram at the top of the demo's page, which draws what runs in this demo: ${PAGE_URL}" \
      "The coffee shop is a Ktor app, with built-in customers who order over HTTP on their own. The" \
      "prometheus-proxy agent runs inside it, started from the app's code: one container, one JVM. Outside it" \
      "are the proxy," \
      "Prometheus, and Grafana, as on a proxy host in the cloud, and a load balancer in front of the coffee shop," \
      "its one address, as a platform has."
    instruct "Open the proxy's screens page, on the coffee shop's status page: ${SCREENS_URL}#coffee-shop" \
      "This is the proxy's screens page, one browser tab that holds every screen in the demo: the proxy's" \
      "dashboard, the coffee shop, the agent's /debug page, Prometheus, Grafana, and a relayed agent dashboard," \
      "marked with a signal, which the proxy shows through the agent's connection. An agent's tab comes when it" \
      "connects, so 1.1's comes with part 4's deploy. The steps from here link into this page, so keep it open, and" \
      "each link opens in it. The status page shows the queue, the baristas on shift, and the drinks served so far," \
      "and refreshes every two seconds."
    step "Look for the coffee shop's /metrics, then read its metrics through the proxy." \
      -- peek
    instruct "Read the code that embeds the agent: demos/ktor/app/src/main/kotlin/coffeeshop/PrometheusAgent.kt" \
      "installPrometheusAgent installs the Ktor plugin, install(PrometheusProxyAgent), which serves the registry that" \
      "Ktor's metrics and the shop's share at the proxy's /coffee_shop_metrics. Its agent { } block names the agent" \
      "after the app's version, reads the proxy, the token, and the certificate from the environment with" \
      "fromEnvironment(), and serves the agent's own metrics at /coffee_shop_agent_metrics with agentMetricsAt(). The" \
      "plugin starts the agent once the app has loaded, and stops it as the server stops. Without PROMETHEUS_PROXY," \
      "the agent stays off, and the shop serves either way. Where the Agent Is Configured, on the demo's page, walks" \
      "through it: ${PAGE_URL}#where-the-agent-is-configured"
    instruct "Open the proxy dashboard: ${SCREENS_URL}#proxy" \
      "Its Agents view lists one agent, coffee-shop-1.0, named after the app's version, with two paths: the coffee" \
      "shop's metrics, and the agent's own. The agent connected to the proxy over TLS, and registered them. The" \
      "version in its name is what makes part 4's deploy, from 1.0 to 1.1, plain on the dashboard."
  fi

  if part 2 "The proxy's dashboard shows only what reaches the proxy. The agent has a dashboard too, from" \
    "inside the app, that shows its side: its connection, each path's registration, its scrapes as it saw them, and" \
    "what it did, in order. The screens page shows it as a relayed agent dashboard, through the agent's connection," \
    "with nothing in the app's code."; then
    instruct "Open the coffee shop agent's relayed dashboard, its tab named after the agent:" \
      "${SCREENS_URL}#coffee-shop-1-0" \
      "Its Paths view lists the agent's two paths, each with a green light; select one and its header reads" \
      "registered: the proxy routes its scrapes to this agent. Beside each are the status of its last scrape and its" \
      "recent scrapes, a strip of dots, green for a success, which fills as Prometheus scrapes every five seconds."
    instruct "Select coffee_shop_metrics." \
      "Its target reads in-process: the agent reads the app's metrics registry itself, with no URL, port, or" \
      "password. Recent scrapes lists the last ones Prometheus asked for, newest first: when each ran, the status," \
      "how long the agent's read took, and the body's size and whether the agent gzipped it."
    instruct "Press Scrape now." \
      "The agent reads the coffee shop's registry at once, from inside the app, and shows what came back: the" \
      "status, the size, the metric families and samples, and the start of the body, as Prometheus would get it. It" \
      "works whether or not the proxy has the path, so when a path doesn't scrape, it tells you whether the agent can" \
      "read the app's metrics. It leaves no trace in Recent scrapes or the agent's metrics."
    instruct "Open the dashboard's Connection view: ${SCREENS_URL}#coffee-shop-1-0/connection" \
      "It reads connected, to proxy:50051, the one proxy endpoint the coffee shop gives its agent, over TLS. When" \
      "the agent can't reach the proxy, this view says why. The Settings view, the last tab, lists the settings the" \
      "agent resolved, its token shown only as set: ${SCREENS_URL}#coffee-shop-1-0/settings"
    instruct "Open the dashboard's Activity view: ${SCREENS_URL}#coffee-shop-1-0/activity" \
      "It lists what the agent did, newest first: registered, the two paths on one line, above connected, to" \
      "proxy:50051, from when the app started. If the agent tried before the proxy was listening, a connect failed" \
      "sits below them. The search box and Problems only narrow the list."
    instruct "Open the direct agent dashboard, the same dashboard on a separate port: $AGENT_DASHBOARD_URL" \
      "The relayed agent dashboard needs nothing from the app: the proxy turns agent screens on (agentScreens in" \
      "config/proxy.conf), and an agent shows its dashboard there unless setting(\"dashboard.showOnProxy\", false)," \
      "in the plugin's agent { }, says not to. The coffee shop's environment also sets DASHBOARD_ENABLED=true for" \
      "both versions, and DASHBOARD_PORT, 8395 for 1.0 and 8396 for 1.1 (docker/compose.yml), which the agent reads" \
      "itself, so it serves the direct agent dashboard on that port, which part 6 reads while the proxy is down," \
      "where the relayed one can't; turning it off, or on again, takes a restart and no new build. In code," \
      "dashboard(port = 8395) in the plugin's agent { } does the same, though the environment overrides it. It has no" \
      "login unless DASHBOARD_PASSWORD sets one, so the demo publishes it on 127.0.0.1, and on a platform its port" \
      "would stay on the internal network. The Agent Dashboard page shows each way to turn it on:" \
      "https://prometheus-proxy.com/agent-dashboard/#enabling-it, and compares direct and relayed agent dashboards:" \
      "https://prometheus-proxy.com/agent-dashboard/#direct-and-relayed-agent-dashboards"
  fi

  if part 3 "Prometheus scrapes the proxy at the paths the agent registered, and Grafana shows what it" \
    "collected. The shop's own metrics drive alerts through the proxy as any app's do, as a rush shows."; then
    instruct "Open Grafana's section 'The coffee shop, scraped through its embedded agent': ${SCREENS_URL}#grafana" \
      "Grafana opens on the 'Coffee Shop' dashboard, with no sign-in needed. The section's first row is the shop" \
      "right now: drinks served a minute, the queue, the baristas, the rush, the espresso" \
      "machine, whether Prometheus's last scrape through the proxy succeeded, whether the agent is connected to the" \
      "proxy, and the days left on the certificate it trusts the proxy by. Below them are drinks by type, orders by" \
      "outcome, the queue against the baristas, brew time, and the order counter's HTTP statuses."
    instruct "Look at the section titled 'The app and its runtime'." \
      "These are Ktor's HTTP latency and the JVM's heap, from Micrometer, as any Ktor app has, and how long each" \
      "scrape through the proxy took. Nothing in the app had to change for Prometheus to get them. The 'Prometheus" \
      "Agents' link at the top opens the dashboard the project ships for its agents, which shows the embedded agent" \
      "like any other, so it needs no separate tooling. Debugging an Embedded Agent shows how to give your own" \
      "app's agent the same: https://prometheus-proxy.com/embedded-debugging/#on-the-agents-dashboard"
    step "Start a rush, which triples the orders, and watch the queue on the coffee shop's status page and in" \
      "Grafana. Open the two side by side before you press Enter: ${SCREENS_URL}#coffee-shop+grafana" -- rush
    instruct "Once CoffeeQueueBacklog has fired, find the rest of the shop's story in the Scenario Reference:" \
      "The alert fired on the queue the agent sent through the proxy, from the app's registry, with the proxy" \
      "and the agent untouched: the app's metrics report its trouble, as any app's do. baristas 8 drains the queue," \
      "and break-machine fails the espresso drinks and fires CoffeeShopErrors, each a separate scenario:" \
      "${PAGE_URL}#scenario-reference"
    put_back "end the rush" calm
  fi

  if part 4 "A rolling deploy starts the new version beside the old one, then stops the old. Each runs an" \
    "agent, which registers the same path. Here you deploy version 1.1 and watch the path move to it with no gap in" \
    "the metrics, roll the deploy back, as after a failure, and watch the path come back, then deploy to the end."; then
    step "Deploy version 1.1 beside 1.0, and watch the agents on the proxy dashboard's Agents view, beside the" \
      "version the shop answers from on its status page. Open the two side by side before you press Enter:" \
      "${SCREENS_URL}#coffee-shop+proxy" -- deploy
    instruct "Open 1.0's relayed agent dashboard: ${SCREENS_URL}#coffee-shop-1-0" \
      "Its Paths view shows both paths as retrying, taken over by coffee-shop-1.1: the proxy tells an agent when it" \
      "gives one of its paths to another, and the agent takes the path back if the other goes away first. 1.1's" \
      "relayed dashboard, whose tab came as its agent connected, lists them registered: ${SCREENS_URL}#coffee-shop-1-1"
    step "Roll the deploy back, as you would if 1.1 misbehaved, and watch 1.0's agent dashboard take the paths back" \
      "within seconds." -- rollback
    step "Deploy again, to the end this time: 1.1 starts, then 1.0 stops, and the status page reads Version 1.1 at" \
      "the same address: ${SCREENS_URL}#coffee-shop+proxy" -- finish-deploy
    put_back "put version 1.0 back, so the tour can be run again" rollback
  fi

  if part 5 "When an embedded agent doesn't connect, or a path doesn't scrape, its admin endpoints show what" \
    "it's doing. The coffee shop's environment turns them on with ADMIN_ENABLED, and its /debug page with" \
    "DEBUG_ENABLED, with nothing in its code."; then
    step "Call each of the agent's admin endpoints, and read its /debug page." -- debug
    instruct "Open the agent's /debug page: ${SCREENS_URL}#debug" \
      "It's there because the coffee shop's environment sets DEBUG_ENABLED=true, beside ADMIN_ENABLED=true. The next" \
      "part comes back to it, with the proxy down, at its address. As with the dashboard, the environment" \
      "turns the admin endpoints off once the agent works, or on again later, with a restart and no new build;" \
      "ADMIN_PORT moves them from 8093. In code, setting(\"admin.enabled\", true) and" \
      "setting(\"admin.debugEnabled\", true) do the same, though the environment overrides them. Debugging an" \
      "Embedded Agent shows how to turn them on in your own app:" \
      "https://prometheus-proxy.com/embedded-debugging/#admin-and-debug-endpoints"
  fi

  if part 6 "A health check that restarted the app whenever the proxy was down would turn a proxy outage into an" \
    "app outage. The agent's /healthcheck reports the agent itself, not its connection, and the app never waits on" \
    "its agent. Here the proxy goes away: the shop keeps serving and stays healthy while its metrics stop, then" \
    "resume on their own."; then
    step "Stop the proxy." -- proxy-stop
    instruct "Open the agent's /healthcheck on its own: $AGENT_ADMIN_URL/healthcheck" \
      "The screens page is the proxy's, so while the proxy is down, a link into it can't load; the page you have" \
      "open keeps working, and until the proxy is back, these steps give each screen's address. /healthcheck" \
      "still reads healthy, since it reports the agent's state, not its connection, so a platform that checks it" \
      "keeps the shop in service. On the agent's /debug page, the AgentId is empty: the agent has lost its" \
      "connection, and has no ID until the proxy gives it one again. ProxyHost is the proxy it keeps trying:" \
      "$AGENT_ADMIN_URL/debug"
    instruct "Open the direct agent dashboard, at its Connection view: $AGENT_DASHBOARD_URL/connection" \
      "It reads failing, with the error from the agent's last try to reach proxy:50051, and its Paths view has both" \
      "paths pending. The agent serves the direct agent dashboard itself, so it answers while the proxy is down," \
      "where the relayed agent dashboard, which comes through the proxy, can't. Once the proxy is back, its Activity" \
      "view tells the outage in order, as any agent's does. The basics demo's part 9 walks through both views:" \
      "https://prometheus-proxy.com/basics-demo/#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy"
    step "Once CoffeeShopDown has fired, start the proxy again. Prometheus's alerts page shows the alert:" \
      "$PROMETHEUS_URL/alerts" -- proxy-start
  fi

  if part 7 "The coffee shop and the proxy hold a token and TLS certificates, and neither reads them from a" \
    "file: the setup a platform that passes secrets as environment variables needs."; then
    step "Show where the coffee shop and the proxy get their secrets." -- secrets
    instruct "Look at Grafana's 'TLS certificate expires in' stat, at the end of its top row: ${SCREENS_URL}#grafana" \
      "It counts the days left on the CA certificate the agent trusts the proxy by, from the agent's" \
      "agent_tls_cert_expiry_timestamp_seconds, which the agent reports for each TLS collection it's given, from a" \
      "PEM in its environment as from a file. The demo's test certificates last until 2126, so it's green. It turns" \
      "orange under 30 days, and red under 14, when Prometheus's AgentTlsCertExpiringSoon alert warns of it."
    instruct "Read the website's Cloud Platforms page: https://prometheus-proxy.com/cloud-platforms/" \
      "It sets up the same thing for real: the app on ECS, Cloud Run, or Azure Container Apps, and the proxy on" \
      "AWS, GCP, Azure, DigitalOcean, or Railway, with your own certificate and token."
  fi

  wait_after_output "Press Enter to finish the tour"
  blank_line
  tour_ending ktor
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
  peek)
    local code
    require_demo
    code="$(curl -s -o /dev/null -w '%{http_code}' "$APP_URL/metrics")"
    bold "The coffee shop has no /metrics: it answers $code"
    echo
    bold "Through the proxy, $PROXY_URL/coffee_shop_metrics answers with the metrics:"
    # head stops reading early, so pipefail would see grep's broken pipe as a failure.
    curl -fsS "$PROXY_URL/coffee_shop_metrics" | grep -E '^coffee_(orders_total|queue_depth|baristas)' | head -6 ||
      true
    echo "  ..."
    how_it_works "The coffee shop serves no metrics endpoint at all. Its embedded agent, which the app installs" \
      "with the Ktor plugin, reads the app's metrics registry in-process for each scrape, and sends the metrics to" \
      "the proxy over the connection it opened. Prometheus scrapes the proxy at the path the agent registered," \
      "/coffee_shop_metrics, and needs no password, port, or way into the app."
    watch_for
    point "Past these lines are Ktor's HTTP metrics and the JVM's, which Micrometer keeps in the same registry, so" \
      "the one path carries them all. Open it in a browser to see the whole page: $PROXY_URL/coffee_shop_metrics"
    point "The agent's own metrics, its connection and its scrapes, come through the proxy too, at a separate path" \
      "that the app's code adds with agentMetricsAt: $PROXY_URL/coffee_shop_agent_metrics"
    ;;
  order)
    local drink="${1:-latte}" reply code
    reply="$(curl -sS -w '%{http_code}' -X POST "$APP_URL/orders?drink=$drink")" ||
      die "the coffee shop didn't answer; is the demo running? See '$0 status'"
    # The status code is the last three characters, after the answer's newline.
    code="${reply: -3}"
    reply="${reply%???}"
    bold "The counter answered $code: ${reply%$'\n'}"
    how_it_works "This sends POST /orders?drink=$drink to the coffee shop, through its load balancer: the request its" \
      "built-in customers send about one and a half times a second. The counter queues the order for a barista with" \
      "a 202, or turns it away: with a 429 while the queue is full, or a 503 for an espresso drink while the machine" \
      "is broken."
    watch_for
    point "The app answers on its own: with the proxy stopped ($0 proxy-stop), an order still goes through, since" \
      "the app's requests never wait on its agent."
    point "A queued order is counted under Served on the status page once a barista has brewed it: $APP_URL"
    ;;
  rush)
    shop "/admin/rush?on=true" >/dev/null
    bold "A rush: customers now order three times as often"
    how_it_works "This asks the coffee shop, through POST /admin/rush?on=true, to have its customers order about" \
      "four and a half drinks a second, more than its three baristas can brew. Orders wait in the queue, which" \
      "holds 40; past that, the counter turns customers away with a 429."
    watch_for
    point "On the status page and in Grafana's 'Queue and baristas', the queue climbs."
    point "Once it has passed 30 for 15 seconds, CoffeeQueueBacklog fires on Prometheus's alerts page:" \
      "${SCREENS_URL}#prometheus/alerts"
    point "When the queue is full, 'Orders / sec, by outcome' shows rejected orders, and 'Order requests / sec, by" \
      "status' shows the counter's 429s."
    follow_up "To drain the queue, run" "$0 baristas 8"
    ;;
  baristas)
    local count="${1:-}"
    [[ "$count" =~ ^[0-9]+$ ]] || die "give the number of baristas, from 1 to 12"
    # 10# reads a count such as 08 as decimal, where bash would take it for octal.
    ((10#$count >= 1 && 10#$count <= 12)) || die "the coffee shop takes from 1 to 12 baristas, not $count"
    count=$((10#$count))
    shop "/admin/baristas?count=$count" >/dev/null
    bold "$count baristas on shift"
    how_it_works "This asks the coffee shop, through POST /admin/baristas?count=$count, to have $count baristas brew" \
      "the queue's orders at once. One sent home finishes the drink in hand first."
    watch_for
    point "'Baristas' reads $count, and with enough of them the queue drains, and 'Drinks served / sec, by drink'" \
      "rises to meet the orders."
    follow_up "To end the rush and send the extra baristas home, run" "$0 calm"
    ;;
  calm)
    shop "/admin/rush?on=false" >/dev/null
    shop "/admin/baristas?count=3" >/dev/null
    bold "The rush is over, and three baristas are on shift again"
    how_it_works "This asks the coffee shop to end the rush (POST /admin/rush?on=false) and keep three baristas" \
      "(POST /admin/baristas?count=3), as it opened."
    watch_for
    point "The orders fall back to about one and a half a second, the queue empties, and CoffeeQueueBacklog" \
      "resolves."
    ;;
  break-machine)
    shop "/admin/machine?broken=true" >/dev/null
    bold "The espresso machine is broken"
    how_it_works "This asks the coffee shop, through POST /admin/machine?broken=true, to fail every order that needs" \
      "the espresso machine, the espresso, latte, cappuccino, and mocha, with a 503. The tea and the cold brew are" \
      "still served."
    watch_for
    point "'Espresso' turns red, and 'Orders / sec, by outcome' shows failed orders, about three of every four," \
      "and 'Order requests / sec, by status' shows the counter's 503s."
    point "CoffeeShopErrors fires within about half a minute, not at once: its rule reads the failed orders' share" \
      "over a 30-second window, which takes a few scrapes to cross one in ten, and then has to stay above it for 10" \
      "seconds. Watch it go from pending to firing on Prometheus's alerts page: ${SCREENS_URL}#prometheus/alerts"
    point "The proxy, the agent, and the scrapes are untouched: the metrics report the failure, they don't fail."
    follow_up "To fix it, run" "$0 fix-machine"
    ;;
  fix-machine)
    shop "/admin/machine?broken=false" >/dev/null
    bold "The espresso machine is fixed"
    how_it_works "This asks the coffee shop, through POST /admin/machine?broken=false, to serve espresso drinks again."
    watch_for
    point "The failed orders stop, 'Espresso' turns green, and CoffeeShopErrors resolves."
    ;;
  deploy)
    if ! running coffee-shop; then
      if running coffee-shop-next; then
        bold "Version 1.1 already serves the shop, and version 1.0 has stopped: there's nothing to deploy"
        follow_up "To put 1.0 back, run" "$0 rollback"
      else
        bold "Neither version of the coffee shop is running, so there's nothing to deploy beside"
        follow_up "To start version 1.0 again, run" "$0 rollback"
      fi
      return 0
    fi
    if running coffee-shop-next; then
      bold "Version 1.1 already runs beside version 1.0, with its paths: the deploy is under way"
      follow_up "To finish it, stopping 1.0, run" "$0 finish-deploy"
      follow_up "To roll it back, removing 1.1, run" "$0 rollback"
      return 0
    fi
    start_next
    bold "Version 1.1 runs beside version 1.0, and has taken its paths"
    how_it_works "This starts coffee-shop-next, version 1.1 of the same image, which the compose file keeps in a" \
      "separate profile, deploy. Its agent registers the same paths as 1.0's, with the same token, and the proxy" \
      "gives each path to the newer registration and tells 1.0's agent, which logged the warning above. 1.0 keeps" \
      "running, as it would while a rolling deploy checks the new version, and its agent stays connected, ready to" \
      "take the paths back should 1.1 go away. The load balancer in front of the shop, its one address, sends" \
      "requests to 1.0 while it runs."
    watch_for
    point "On the proxy dashboard's Agents view, coffee-shop-1.1 has the two paths, and coffee-shop-1.0, still" \
      "connected, has none: ${SCREENS_URL}#proxy"
    point "1.0's agent dashboard shows both paths as retrying, taken over by coffee-shop-1.1, and its Activity view" \
      "says the proxy gave them away: ${SCREENS_URL}#coffee-shop-1-0"
    point "Version 1.1's agent has a dashboard too, inside its app. Its relayed dashboard, in a new tab" \
      "on the screens page, lists the two paths registered: ${SCREENS_URL}#coffee-shop-1-1"
    point "The coffee shop's page still reads Version 1.0, since the load balancer sends its requests to 1.0 while" \
      "it runs. Each version's customers order from inside its app, so in Grafana the graphs go on without a" \
      "gap, now from 1.1's metrics."
    follow_up "To finish the deploy, stopping 1.0, run" "$0 finish-deploy"
    follow_up "To roll it back, as after a failed deploy, run" "$0 rollback"
    ;;
  finish-deploy)
    if ! running coffee-shop; then
      if running coffee-shop-next; then
        bold "Version 1.1 already serves the shop, and version 1.0 has stopped: the deploy is finished"
        follow_up "To put 1.0 back, run" "$0 rollback"
      else
        bold "Neither version of the coffee shop is running, so there's no deploy to finish"
        follow_up "To start version 1.0 again, run" "$0 rollback"
      fi
      return 0
    fi
    running coffee-shop-next || start_next
    "${COMPOSE[@]}" stop coffee-shop
    wait_for_version 1.1
    bold "Version 1.1 serves the shop and its paths, and version 1.0 has stopped"
    how_it_works "This stops coffee-shop, as the end of a rolling deploy does, once coffee-shop-next runs, and starts" \
      "coffee-shop-next first when no deploy was under way. 1.0's agent stops with its app, and the load balancer" \
      "sends the shop's requests to 1.1 once 1.0 has stopped."
    watch_for
    point "1.1 is a new process, so its counts start from zero, and its queue, baristas, and machine are as the shop" \
      "opened: the knobs now act on it. The coffee shop's page, at the same address, now reads Version 1.1:" \
      "${SCREENS_URL}#coffee-shop"
    point "On the proxy dashboard's Agents view, coffee-shop-1.0 goes, and coffee-shop-1.1 keeps the two paths."
    point "1.0's relayed agent dashboard stopped with its app: its tab on the screens page turns red, keeping the" \
      "last state it showed. Once its tab is off screen, the proxy keeps that state for 10 minutes, then lets go" \
      "of it, and the screens page removes the tab."
    point "In Grafana, the graphs go on without a gap: Prometheus scraped the path through 1.0's agent, then 1.1's," \
      "and rate() takes the counters starting again in its stride."
    follow_up "To put 1.0 back, run" "$0 rollback"
    ;;
  rollback)
    local taken old_ran=0 next_ran=0
    running coffee-shop && old_ran=1
    running coffee-shop-next && next_ran=1
    if ((old_ran && !next_ran)); then
      bold "There's nothing to roll back: version 1.0 serves the shop, and version 1.1 isn't running"
      follow_up "To deploy version 1.1, run" "$0 deploy"
      return 0
    fi
    if ((old_ran)); then
      # A deploy under way: once 1.1 has gone, 1.0's agent takes its paths back, which it logs.
      taken="$(service_count coffee-shop "$TOOK_BACK")"
      "${COMPOSE[@]}" --profile deploy rm --stop --force coffee-shop-next
      said coffee-shop "Version 1.0's agent" "$TOOK_BACK" "$taken"
      wait_for_version 1.0
      bold "Version 1.1 is removed, and version 1.0's agent has taken its paths back"
      how_it_works "This stops and removes coffee-shop-next, as a deploy whose new version fails is rolled back. Its" \
        "agent disconnects, the proxy tells 1.0's agent the paths are free, and that agent registers them again," \
        "with nothing restarted. 1.0 served the shop's requests throughout."
      watch_for
      point "1.0's agent dashboard shows the two paths registered again, and its Activity view has them registered" \
        "once more after the takeover: ${SCREENS_URL}#coffee-shop-1-0"
      point "On the proxy dashboard's Agents view, coffee-shop-1.0 has the paths again, and coffee-shop-1.1 is gone."
      point "1.0 never stopped, so its counts carry on, and Grafana's graphs go on through the change back."
      return 0
    fi
    # 1.1 alone, after a finished deploy: 1.0, started again, takes the paths from 1.1's agent, which logs it.
    taken="$(service_count coffee-shop-next "$TAKEN_OVER")"
    "${COMPOSE[@]}" up --detach --no-deps --wait coffee-shop
    if ((next_ran)); then
      said coffee-shop-next "Version 1.1's agent" "$TAKEN_OVER" "$taken"
    fi
    "${COMPOSE[@]}" --profile deploy rm --stop --force coffee-shop-next
    wait_for_version 1.0
    bold "Version 1.0 serves the shop and its paths again, and version 1.1 is removed"
    how_it_works "This starts coffee-shop again, whose agent takes the paths from 1.1's the same way, then stops and" \
      "removes coffee-shop-next. The load balancer sends requests to 1.0 again as soon as it answers."
    watch_for
    point "The coffee shop's page reads Version 1.0 again, starting from zero."
    point "coffee-shop-1.0 has the paths again on the Agents view, and coffee-shop-1.1 is gone."
    point "1.0 is a new process, whose agent takes its tab on the screens page back, green again, its dashboard" \
      "starting over, and 1.1's tab turns red, as its agent has gone with its container:" \
      "${SCREENS_URL}#coffee-shop-1-0"
    ;;
  proxy-stop)
    "${COMPOSE[@]}" stop proxy
    bold "The proxy has stopped"
    how_it_works "This runs docker compose stop proxy. The coffee shop's agent loses its connection and retries every" \
      "few seconds, in the background: the app's requests never wait on it."
    watch_for
    point "The coffee shop keeps serving: its status page counts drinks as before, and an order still goes through:" \
      "$0 order"
    point "Grafana's 'Scrape' turns Down, 'Agent' reads Disconnected, and its graphs stop, since Prometheus" \
      "can't reach the proxy." \
      "Within about half a minute, a failed scrape and then the alert's 15 seconds, CoffeeShopDown fires on" \
      "Prometheus's alerts page: $PROMETHEUS_URL/alerts"
    point "The coffee shop's log shows its agent retrying: $0 logs coffee-shop"
    point "The agent's /debug page shows an empty AgentId, and the proxy it keeps trying, while its /healthcheck" \
      "stays healthy: $0 debug"
    point "On the direct agent dashboard, which answers while the proxy is down, the Connection view reads failing," \
      "with the error the agent's last try to reach proxy:50051 got, and the Paths view has both paths pending:" \
      "$AGENT_DASHBOARD_URL/connection"
    follow_up "To bring it back, run" "$0 proxy-start"
    ;;
  proxy-start)
    "${COMPOSE[@]}" start proxy
    # The links below open the proxy's screens page, so they wait until it answers.
    wait_for "$SCREENS_URL" "The proxy's screens page"
    bold "The proxy has started"
    how_it_works "This runs docker compose start proxy. The coffee shop's agent, still retrying, connects within a" \
      "few seconds, and registers its paths again. Nothing in the app was restarted or told."
    watch_for
    point "coffee-shop-1.0 reappears on the proxy dashboard's Agents view, with its two paths."
    point "Grafana's graphs resume, with a gap for the time the proxy was down, and CoffeeShopDown resolves."
    point "The agent's /debug page shows an AgentId again, the one the proxy gave it when it reconnected:" \
      "${SCREENS_URL}#debug"
    point "On the relayed agent dashboard, back on the screens page, the Connection view reads connected again, and" \
      "the Activity view tells the outage in order: disconnected, connect failed, then connected and the two paths" \
      "registered:" \
      "${SCREENS_URL}#coffee-shop-1-0/activity"
    ;;
  debug)
    local checks health threads
    answers "$AGENT_ADMIN_URL/ping" ||
      die "the coffee shop's agent didn't answer on its admin port; is version 1.0 running? See '$0 status'"
    # Without -f, which would drop the JSON an unhealthy agent's /healthcheck answers with its 500, the case this is
    # for; curl still fails when nothing answers.
    checks="$(curl -sS "$AGENT_ADMIN_URL/healthcheck")" ||
      die "the coffee shop's agent didn't answer /healthcheck on its admin port; see '$0 status'"
    # Each health check's name and result, from the JSON, which also holds a timestamp and a duration for each.
    health="$(grep -oE '"[a-z_]+":\{"healthy":(true|false)' <<<"$checks" |
      sed -E -e 's/^"([a-z_]+)":\{"healthy":/\1: /' -e 's/: true$/: healthy/' -e 's/: false$/: unhealthy/' || true)"
    # Each thread in the dump starts with its name in quotes.
    threads="$(curl -fsS "$AGENT_ADMIN_URL/threaddump" | grep -c '^"' || true)"
    bold "What each of the agent's admin endpoints answered, on $AGENT_ADMIN_URL"
    endpoint /ping "$(curl -fsS "$AGENT_ADMIN_URL/ping")"
    endpoint /version "$(curl -fsS "$AGENT_ADMIN_URL/version" |
      sed -E 's/^.*"version":"([^"]*)".*"release_date":"([^"]*)".*"build_time":"([^"]*)".*$/\1, released \2, built \3/')"
    endpoint /healthcheck "$health"
    endpoint /threaddump "$threads threads: the coffee shop's JVM, the app's as well as the agent's"
    endpoint /debug "the page below, which DEBUG_ENABLED adds"
    echo
    bold "The agent's /debug page, at $AGENT_ADMIN_URL/debug"
    # awk ends the page's last line, which has no newline, and leaves its blank lines empty.
    curl -fsS "$AGENT_ADMIN_URL/debug" | awk '{ print ($0 == "" ? "" : "  " $0) }'
    how_it_works "The agent in the coffee shop reads ADMIN_ENABLED=true from the container's environment" \
      "(docker/compose.yml), which turns on its admin endpoints, and DEBUG_ENABLED=true, which adds /debug; without" \
      "it, the admin port serves the other four. Nothing in the app's code sets them. They answer on port 8093 in" \
      "the container, which the demo publishes on 127.0.0.1."
    watch_for
    point "/debug is the agent as it sees itself: its name, the ID the proxy gave it when it connected, which is" \
      "empty while it isn't connected, the proxy it's connected to or trying, and each path with the URL the agent" \
      "scrapes, or in-process for the app's registry. When a path doesn't scrape, its target here is the first thing" \
      "to check."
    point "/healthcheck is the agent's health, not its connection: it stays healthy while the proxy is down." \
      "To see /debug tell them apart, run $0 proxy-stop, then $0 debug again."
    point "/ping is for a liveness probe, and /version tells you which release of the agent the app runs."
    once_it_works "Take ADMIN_ENABLED and DEBUG_ENABLED out of the app's environment, and restart it. The admin port" \
      "has no authentication, and /threaddump shows every thread in the app."
    ;;
  secrets)
    local proxy_id shop=coffee-shop
    require_demo
    # The version that serves the shop: 1.0, or 1.1 once finish-deploy has stopped 1.0.
    running coffee-shop || shop=coffee-shop-next
    bold "The coffee shop's settings for its agent, by name (their values stay in the container):"
    "${COMPOSE[@]}" "${ON_DEMAND[@]}" exec -T "$shop" printenv | cut -d= -f1 | { grep -E '^PROMETHEUS_' || true; } |
      sort | sed 's/^/  /'
    bold "What the coffee shop's container holds, besides the JRE: the app, and no config file"
    "${COMPOSE[@]}" "${ON_DEMAND[@]}" exec -T "$shop" ls /app | sed 's/^/  /'
    # The proxy's container, stopped too, as proxy-stop leaves it, whose settings docker inspect reads all the same.
    proxy_id="$("${COMPOSE[@]}" ps --all --quiet proxy)"
    bold "The proxy's secrets, by name:"
    docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$proxy_id" | cut -d= -f1 |
      { grep -E '^(AGENT_TOKEN|CERT_CHAIN_PEM|PRIVATE_KEY_PEM)$' || true; } | sed 's/^/  /'
    how_it_works "The coffee shop builds its agent's settings in code from its environment, in the Ktor plugin's" \
      "agent { } block, so the token and the certificate it trusts never sit in a file" \
      "(app/src/main/kotlin/coffeeshop/PrometheusAgent.kt). The proxy is the stock image, which" \
      "has no shell to write a variable to a file, and takes its TLS certificate and key as PEM, base64-encoded, in" \
      "CERT_CHAIN_PEM and PRIVATE_KEY_PEM. demo.sh wrote all of them to docker/.env, which docker compose reads; on a" \
      "cloud platform they're the service's variables."
    watch_for
    point "The proxy logs only whether each PEM setting is set, never its value, as the line below shows."
    said proxy "The proxy" "privateKeyPem: \(set\)"
    ;;
  "" | help | -h | --help) usage ;;
  *)
    usage >&2
    exit 1
    ;;
  esac
}

main "$@"
