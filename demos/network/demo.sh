#!/usr/bin/env bash
# Drives the Prometheus Proxy network demo (see README.md): starts and stops it, and runs the scenarios a presenter
# shows, most of them by changing the simulated WAN between the agents and the proxies. The Makefile beside it wraps the
# lifecycle commands (`make up` runs `demo.sh up`). Run with no arguments for the list.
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

# The proxy and agent images the demo runs, under these tags whichever way they came: pulled from Docker Hub (up)
# or built from this checkout (up-local). The other demos run the same tags, so there's one copy of each.
IMAGES=(prometheus-proxy-demo/proxy:local prometheus-proxy-demo/agent:local)
# Their releases on Docker Hub, in the same order, which up pulls at the latest release.
RELEASED_IMAGES=(pambrose/prometheus-proxy pambrose/prometheus-agent)
# The newest release that lacks something the demo shows. up runs the release the docs give (make site-version)
# once it's later than this and its images are on Docker Hub, and otherwise builds the proxy and agent from this
# checkout, as up-local does, so nothing here changes with a release. When the demo comes to use something no
# release has yet, set this to the latest release on Docker Hub. 4.8.0 lacks the proxy's record of how long each agent
# was connected, which Grafana's 'Connection age at removal, p50 by proxy and reason' shows, and which comes after it.
NEEDS_RELEASE_AFTER=4.8.0
AGENTS=(agent-hq agent-branch)
PROXIES=(proxy proxy-standby)
# The WAN's links (config/toxiproxy.json), one per agent per proxy. An agent's are named for its site, the part of its
# name after "agent-": <site>-to-proxy, which it dials first, and <site>-to-standby.
LINKS=(hq-to-proxy hq-to-standby branch-to-proxy branch-to-standby)

# What each scenario sets on a link. The toxics have fixed names, so running a scenario again replaces its own, and
# heal removes them all.
FAR_LATENCY_MS=250   # each way, so a scrape's round trip gains about twice this
FAR_JITTER_MS=50
THIN_RATE_KBS=8      # KB/s from the agent to the proxy
CUT_HOLD_MS=3600000  # how long a cut link holds a close, the agent's included: until heal, in practice

# What a connection through a flaky link carries toward the proxy before the link closes it: about 15 seconds of the
# agent's traffic, which agent-branch's inventory payload makes about 11 KB/s, and agent-hq's small paths about 0.5.
flaky_bytes() { if [[ "$1" == agent-branch ]]; then echo 170000; else echo 7500; fi; }
# A byte count in KB, as the text gives it: 7.5, or 170.
kb() { awk -v bytes="$1" 'BEGIN { printf "%g", bytes / 1000 }'; }

# This demo's page on the docs site, which shows its layout and what each part of its tour shows. The demo points only
# there, never to a raw Markdown file, which isn't readable without a viewer.
PAGE_URL="https://prometheus-proxy.com/network-demo/"
DASHBOARD_URL="http://localhost:${NETWORK_DEMO_DASHBOARD_PORT:-8194}/dashboard"
STANDBY_DASHBOARD_URL="http://localhost:${NETWORK_DEMO_STANDBY_DASHBOARD_PORT:-8195}/dashboard"
# Each agent's direct dashboard, behind the firewall with it (agent.dashboard in config/agent-*.conf).
HQ_DASHBOARD_URL="http://localhost:${NETWORK_DEMO_HQ_DASHBOARD_PORT:-8196}/dashboard"
BRANCH_DASHBOARD_URL="http://localhost:${NETWORK_DEMO_BRANCH_DASHBOARD_PORT:-8197}/dashboard"
GRAFANA_URL="http://localhost:${NETWORK_DEMO_GRAFANA_PORT:-3100}"
PROMETHEUS_URL="http://localhost:${NETWORK_DEMO_PROMETHEUS_PORT:-9190}"
ZIPKIN_URL="http://localhost:${NETWORK_DEMO_ZIPKIN_PORT:-9511}"
PROXY_URL="http://localhost:${NETWORK_DEMO_PROXY_PORT:-8180}"
# The standby's screens page, which holds every screen above in one browser tab (proxy-standby.conf's screens): the
# standby's rather than the primary's, since part 4 stops the primary and no part stops the standby. The tour links
# into it: ${SCREENS_URL}#<screen>, #<screen>/<view>, or #<screen>+<screen> for two side by side; the standby's
# dashboard is #proxy, and the primary's #primary.
SCREENS_URL="http://localhost:${NETWORK_DEMO_STANDBY_DASHBOARD_PORT:-8195}/screens"
# The standby's dashboard port's root, which leads to the screens page: the short address make up prints.
SCREENS_HOME_URL="http://localhost:${NETWORK_DEMO_STANDBY_DASHBOARD_PORT:-8195}/"

usage() {
  cat <<EOF
Usage: $(basename "$0") <command> [argument]

Lifecycle:
  up                       Start the demo with the proxy and agent released on Docker Hub
  up-local                 Start it with the proxy and agent built from this checkout (needs a JDK 17 or later)
  down                     Stop the demo and remove its containers and network
  status                   Show the containers, the WAN's links and their toxics, and the URLs
  open                     Open the standby's screens page: every dashboard, Prometheus, Grafana, and Zipkin in one tab
  logs [service]           Follow the logs (proxy, agent-branch, wan, ...)
  tour [part]              Walk through the demo's guided tour, pausing before each step (from part 1, or the one given)

Scenarios (the agent defaults to agent-branch):
  far [agent]              Add ${FAR_LATENCY_MS}ms, give or take ${FAR_JITTER_MS}ms, each way on the agent's links
  thin [agent]             Cap both of the agent's links at ${THIN_RATE_KBS} KB/s toward the proxies
  filter                   Restart agent-branch with a filter that drops the inventory's per-item prices
  unfilter                 Restart it without the filter
  proxy-down [proxy]       Stop a proxy; the agents on it move to the other (default: proxy, the primary)
  proxy-up [proxy]         Start it again
  cut [agent]              Silently stop all traffic on the agent's link to the primary, without closing it
  flaky [agent]            Close each connection through the agent's link to the primary after about 15s of traffic
  wan-down                 Take every link down
  wan-up                   Bring every link back
  heal                     Remove every toxic, bring every link and proxy back, and return each agent to the primary

Agents:  ${AGENTS[*]}
Proxies: ${PROXIES[*]}
Links:   ${LINKS[*]}
EOF
}

print_urls() {
  echo
  bold "Prometheus Proxy network demo"
  echo "  All screens:      $SCREENS_HOME_URL"
  echo "  Proxy discovery:  $PROXY_URL/discovery"
  echo
  wrap "" "" "Demo overview: ${PAGE_URL}#what-this-demo-shows"
  echo
  echo "To take the guided tour, run $MAKE_NAME tour, or $0 tour."
}

# Runs toxiproxy-cli inside the wan container, so its API needs no published port.
wan() { "${COMPOSE[@]}" exec -T wan /toxiproxy-cli "$@"; }

# Whether the WAN has a link by this name. list prints each link's name, listen address, upstream, and state,
# tab-separated, and is taken whole before awk reads it, as in holds_cut.
has_link() {
  local links
  links="$(wan list)"
  awk -v link="$1" '$1 == link { found = 1 } END { exit !found }' <<<"$links"
}

# Stops a command that needs a link the WAN lacks, as a Ctrl-C between recreate_link's delete and its create leaves it.
no_link() { die "the WAN has no link named $1; run '$0 heal', which creates it again from config/toxiproxy.json"; }

# Whether a link holds a cut: its slow_close toxics keep the closes of the connections through it from crossing. The
# output is taken whole before grep reads it: grep -q stops at its match, and under pipefail a writer it cut off would
# fail the check. A link the WAN lacks stops the command, with how to get it back, rather than fail at the next call.
holds_cut() {
  local toxics
  toxics="$(wan inspect "$1")" || has_link "$1" || no_link "$1"
  grep -q 'type=slow_close' <<<"$toxics"
}

# Adds a toxic to a link, replacing one of the same name: add_toxic <link> <name> <upstream|downstream> <type>
# [key=value ...]. Upstream is from the agent to the proxy, downstream from the proxy to the agent. A link that holds a
# cut takes no more: Toxiproxy 2.13.0 panics adding a toxic to a link with a connection whose close it is holding, and
# drops every connection as it restarts (see reset_wan).
add_toxic() {
  local link="$1" name="$2" stream="$3" type="$4" attribute
  local attributes=()
  [[ "$type" == slow_close ]] || ! holds_cut "$link" || die "$link is cut; run '$0 heal' first"
  shift 4
  for attribute in "$@"; do attributes+=(--attribute "$attribute"); done
  wan toxic remove --toxicName "$name" "$link" >/dev/null 2>&1 || true
  wan toxic add --type "$type" --toxicName "$name" "--$stream" "${attributes[@]}" "$link" >/dev/null
}

# Removes every toxic from a link. inspect prints one line per toxic, its name first, and nothing when there are none.
remove_toxics() {
  local link="$1" name
  for name in $(wan inspect "$link" | awk '{print $1}'); do
    wan toxic remove --toxicName "$name" "$link" >/dev/null
  done
}

# Enables or disables a link. The CLI can only toggle one, so this toggles only a link in the other state; list prints
# each link's name, listen address, upstream, and state, tab-separated.
set_link() {
  local link="$1" want="$2" state
  state="$(wan list | awk -v link="$link" '$1 == link {print $4}')"
  [[ -n "$state" ]] || no_link "$link"
  [[ "$state" == "$want" ]] || wan toggle "$link" >/dev/null
}

# Disables a link for a moment, which closes every connection through it, then enables it again.
reset_link() {
  set_link "$1" disabled
  sleep 1
  set_link "$1" enabled
}

# A link's listen address and upstream, as config/toxiproxy.json gives them to the wan service when it starts:
# link_config <link>. The file gives each key on a separate line, so awk splits each line at its quotes, and prints
# the link's two when its object closes.
link_config() {
  awk -F'"' -v link="$1" '
    $2 == "name" { name = $4 }
    $2 == "listen" { listen = $4 }
    $2 == "upstream" { upstream = $4 }
    /}/ {
      if (name == link) { print listen, upstream; exit }
      name = listen = upstream = ""
    }' "$DEMO_DIR/config/toxiproxy.json"
}

# Creates a link as config/toxiproxy.json gives it, on its port and to its proxy, as the wan service does as it starts.
create_link() {
  local config
  config="$(link_config "$1")"
  [[ -n "$config" ]] || die "config/toxiproxy.json has no link named $1"
  wan create --listen "${config% *}" --upstream "${config#* }" "$1" >/dev/null
}

# Deletes a link and creates it again: every connection through it closes, and its toxics go. A Ctrl-C between the two
# leaves the WAN without the link, which reset_wan, and so heal, make up, and make tour, then create again.
recreate_link() {
  wan delete "$1" >/dev/null
  create_link "$1"
}

# Every link the demo expects, enabled, with no toxics. A link the WAN lacks is created again. A link a cut held closes
# on is created again rather than cleared: removing its slow_close toxics leaves the connections whose close they held
# stuck in it, and Toxiproxy 2.13.0 panics the next time a toxic is added to that link. The connections it closes are
# dead already: the agent gave up on them.
reset_wan() {
  local link
  for link in "${LINKS[@]}"; do
    if ! has_link "$link"; then
      create_link "$link"
    elif holds_cut "$link"; then
      recreate_link "$link"
    else
      remove_toxics "$link"
    fi
    set_link "$link" enabled
  done
}

wait_for() {
  local url="$1" name="$2" deadline=$((SECONDS + 120))
  until curl -fsS -o /dev/null "$url" 2>/dev/null; do
    ((SECONDS < deadline)) || die "$name did not answer within 120s; see '$0 logs'. It was asked at $url"
    sleep 2
  done
}

agent_arg() {
  local agent="${1:-agent-branch}" known
  for known in "${AGENTS[@]}"; do
    if [[ "$agent" == "$known" ]]; then
      echo "$agent"
      return
    fi
  done
  die "unknown agent '$agent'; expected one of: ${AGENTS[*]}"
}

proxy_arg() {
  local proxy="${1:-proxy}" known
  for known in "${PROXIES[@]}"; do
    if [[ "$proxy" == "$known" ]]; then
      echo "$proxy"
      return
    fi
  done
  die "unknown proxy '$proxy'; expected one of: ${PROXIES[*]}"
}

# An agent's link to the primary, and to the standby.
primary_link() { echo "${1#agent-}-to-proxy"; }
standby_link() { echo "${1#agent-}-to-standby"; }

# The agent a scenario on this one leaves alone.
other_agent() { if [[ "$1" == agent-hq ]]; then echo agent-branch; else echo agent-hq; fi; }

# An agent's direct dashboard, as a link into the screens page, whose screen ids are the agents' names (the screens in
# proxy-standby.conf). DemoScreensLinksTest reads only links written out as ${SCREENS_URL}#<screen>, so it checks
# neither this line, which printf keeps from reading as a link to a screen named $1, nor the links built from it:
# renaming an agent's screen means renaming it here too.
agent_dashboard() { printf '%s#%s' "$SCREENS_URL" "$1"; }

# The jobs of an agent's paths (the job label in config/agent-*.conf), as a sentence lists them.
agent_jobs() {
  if [[ "$1" == agent-hq ]]; then
    echo "orders, payments, and agent-hq"
  else
    echo "inventory, shipping, and agent-branch"
  fi
}

# Whether a service's container is running.
running() { [[ -n "$("${COMPOSE[@]}" ps --status running --quiet "$1" 2>/dev/null)" ]]; }

# Stops a command that needs the demo with a message, rather than Docker's errors, when it isn't running. The wan
# service stands for the demo: up starts it, down removes it, and no scenario stops it.
require_running() {
  running wan || die "the demo isn't running; start it with '$MAKE_NAME up' in demos/network"
}

# Whether agent-branch runs with the filter: its container's AGENT_CONFIG names the filtered config (compose.yml).
branch_filtered() {
  local id env
  id="$("${COMPOSE[@]}" ps --quiet agent-branch 2>/dev/null)"
  [[ -n "$id" ]] || return 1
  env="$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$id")"
  grep -qx 'AGENT_CONFIG=/app/agent-branch-filtered.conf' <<<"$env"
}

# Whether the dashboard at a base URL lists a connected agent by this name. Each agent's row carries its name as a
# data attribute (agentListInner in ProxyDashboardHtml.kt), and the closing quote keeps one name from matching another
# that starts with it. The page is taken whole first, as in holds_cut.
lists_agent() {
  local html
  html="$(curl -fsS "$1" 2>/dev/null)" || return 1
  grep -qF "data-agent-name=\"$2\"" <<<"$html"
}

# Restarts agent-branch on a config file in config/: compose recreates the container when AGENT_CONFIG changes.
restart_branch() {
  NETWORK_DEMO_BRANCH_CONFIG="$1" "${COMPOSE[@]}" up --detach --no-deps agent-branch
}

# Tags a release's proxy and agent images from Docker Hub as the demo's, pulling one only if Docker doesn't have it: a
# release's images don't change, and the demo then starts again without a network connection. pull_images <version>
pull_images() {
  local i released
  for i in 0 1; do
    released="${RELEASED_IMAGES[i]}:$1"
    if ! docker image inspect "$released" >/dev/null 2>&1; then
      docker pull --quiet "$released" >/dev/null ||
        die "can't pull $released; check the network, or run '$MAKE_NAME up-local' to build the images" \
          "from this checkout"
    fi
    docker tag "$released" "${IMAGES[i]}"
  done
}

# The proxy and agent of the release the docs give, unless it predates what the demo shows or isn't on Docker Hub yet.
cmd_up() {
  local release
  check_tools
  release="$(latest_release)" || die "can't tell the latest release from the docs (make site-version)"
  if ! version_after "$release" "$NEEDS_RELEASE_AFTER"; then
    wrap "" "" "The latest release, $release, predates this demo, so it runs the proxy and agent built from this" \
      "checkout, which takes a JDK 17 or later."
    start_demo
  elif ! published "$release" "${RELEASED_IMAGES[@]}"; then
    wrap "" "" "Release $release, which the docs give, isn't on Docker Hub yet, so the demo runs the proxy and agent" \
      "built from this checkout, which takes a JDK 17 or later."
    start_demo
  else
    start_demo "$release"
  fi
}

cmd_up_local() {
  check_tools
  start_demo
}

# Starts the demo, or brings a running one up to date, with a release's proxy and agent (start_demo <version>) or
# with ones built from this checkout (start_demo).
start_demo() {
  local old_ids id
  save_ports
  # The images the demo ran, to remove below once nothing tags them: a build from changed code makes new ones, and a
  # release's tags replace a build's. One another demo still runs is in use, and stays.
  old_ids="$(docker image inspect -f '{{.Id}}' "${IMAGES[@]}" 2>/dev/null || true)"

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
  # Compose recreates a container when its config changes, not when a file it mounts does, and neither Prometheus
  # nor Grafana reliably notices a changed file on its own. Reload Prometheus's config and rules (SIGHUP), and restart
  # Grafana for its dashboard, so a demo started from an older checkout runs this one's.
  "${COMPOSE[@]}" --progress quiet kill --signal SIGHUP prometheus >/dev/null
  "${COMPOSE[@]}" --progress quiet restart grafana >/dev/null

  for id in $old_ids; do
    if [[ -z "$(docker image inspect -f '{{join .RepoTags ""}}' "$id" 2>/dev/null)" ]]; then
      docker image rm "$id" >/dev/null 2>&1 || true
    fi
  done

  # A demo that was already running keeps its WAN: start this one with every link up and none degraded.
  reset_wan

  wait_for "$DASHBOARD_URL" "The proxy dashboard"
  wait_for "$STANDBY_DASHBOARD_URL" "The standby proxy's dashboard"
  wait_for "$HQ_DASHBOARD_URL" "agent-hq's direct dashboard"
  wait_for "$BRANCH_DASHBOARD_URL" "agent-branch's direct dashboard"
  wait_for "$PROMETHEUS_URL/-/ready" "Prometheus"
  wait_for "$GRAFANA_URL/api/health" "Grafana"
  wait_for "$ZIPKIN_URL/health" "Zipkin"
  wait_for "$SCREENS_URL" "The standby's screens page"
  print_urls
}

cmd_down() {
  # --volumes for the unnamed one Prometheus's image keeps its data in, which the next up wouldn't use.
  "${COMPOSE[@]}" down --volumes --remove-orphans
}

cmd_status() {
  local link links state toxics
  "${COMPOSE[@]}" ps
  if running wan; then
    echo
    bold "The WAN's links"
    links="$(wan list)"
    for link in "${LINKS[@]}"; do
      state="$(awk -v link="$link" '$1 == link {print $4}' <<<"$links")"
      if [[ -z "$state" ]]; then
        printf '  %-18s missing; %s heal creates it again\n' "$link" "$0"
        continue
      fi
      toxics="$(wan inspect "$link" | awk '{printf "%s%s", sep, $1; sep = ", "}')"
      printf '  %-18s %-9s %s\n' "$link" "$state" "${toxics:-no toxics}"
    done
  fi
  print_urls
}

# Prints which proxy an agent is connected to, primary or standby, waiting up to 20s for it to connect to one: after
# wan-up, or a heal that closed a connect attempt through a cut link, it is between connections for a few seconds.
# Prints nothing if it doesn't connect in that time.
connected_to() {
  local agent="$1" deadline=$((SECONDS + 20))
  while ((SECONDS < deadline)); do
    if lists_agent "$DASHBOARD_URL" "$agent"; then
      echo primary
      return
    elif lists_agent "$STANDBY_DASHBOARD_URL" "$agent"; then
      echo standby
      return
    fi
    sleep 1
  done
}

cmd_heal() {
  local proxy agent returned=() lost=()
  reset_wan
  for proxy in "${PROXIES[@]}"; do
    running "$proxy" || "${COMPOSE[@]}" start "$proxy"
  done
  wait_for "$DASHBOARD_URL" "The proxy dashboard"
  wait_for "$STANDBY_DASHBOARD_URL" "The standby proxy's dashboard"
  # An agent returns to the head of its list only when a connection it registered on drops, so close its connection
  # to the standby once, through the link, and it reconnects through its link to the primary.
  for agent in "${AGENTS[@]}"; do
    case "$(connected_to "$agent")" in
    standby)
      reset_link "$(standby_link "$agent")"
      returned+=("$agent")
      ;;
    primary) ;;
    *) lost+=("$agent") ;;
    esac
  done
  bold "Every link is up with no toxics, and both proxies are running"
  how_it_works "This removes every toxic from every link, recreating a link that holds a cut, creates any link the" \
    "WAN lacks from config/toxiproxy.json, enables every link, and starts any proxy that's stopped. An agent goes" \
    "back to the head of its endpoints list only when a connection it registered on drops, so for each agent on the" \
    "standby it disables that agent's link to the standby for a second, which closes the connection, and the agent" \
    "reconnects through its link to the primary."
  watch_for
  # Each list may be empty, which bash 3.2, macOS's, takes as unset under set -u unless expanded this way.
  for agent in ${returned[@]+"${returned[@]}"}; do
    point "$agent reconnects through $(primary_link "$agent") within a few seconds, and leaves the standby's" \
      "dashboard. On its direct dashboard, the Connection view drops the 'failed over' tag and clears the error" \
      "against $(primary_link "$agent"), and the Activity view adds disconnected, back to primary, and connected:" \
      "$(agent_dashboard "$agent")/activity"
  done
  if ((${#returned[@]} > 0)); then
    point "Grafana's 'Agents off their primary' returns to 0, and NetworkAgentNotOnPrimary resolves."
  fi
  for agent in ${lost[@]+"${lost[@]}"}; do
    point "$agent hasn't connected to either proxy in 20 seconds. To see why, run: $0 logs $agent"
  done
  if ((${#returned[@]} + ${#lost[@]} == 0)); then
    point "Every agent is on the primary already, and its scrapes are back to normal within a scrape or two (5" \
      "seconds)."
  fi
}

# The tour heals the demo before its first part, so a part can be started again after a scenario fails.
TOUR_HEALS=1
# The tour's parts, which cmd_tour shows one at a time with bin/demo-lib.sh's part, instruct, and step: each part's
# title, after about how many minutes it takes to show.
TOUR_PARTS=(
  "4 Two agents reach the proxy over a simulated WAN"
  "2 A high-latency link #a-high-latency-link-slows-scrapes-but-nothing-fails"
  "4 A low-bandwidth link and a filter #a-low-bandwidth-link-fails-scrapes-filtering-at-the-agent-fixes-it"
  "4 Failover to the standby #the-primary-proxy-stops-and-the-agents-fail-over-to-the-standby"
  "4 A link goes silent #a-link-goes-silent-the-agent-detects-it-and-fails-over"
  "3 A flaky link, traced in Zipkin #a-link-that-keeps-dropping-the-agent-reconnects-traced-in-zipkin"
  "3 The whole WAN goes down #the-whole-wan-goes-down-an-alert-fires-and-the-agents-reconnect"
)

cmd_tour() {
  check_tour_from "${1:-}"
  require_running
  # A tour stopped part-way leaves the demo as that part left it, with a proxy stopped, a link cut, or agent-branch
  # filtered, and every part expects it as up starts it. heal puts back the WAN, the proxies, and the agents, and
  # unfilter puts back agent-branch's config. unfilter runs only when agent-branch has the filter, since compose would
  # also recreate an unfiltered agent-branch whose image another demo has rebuilt since.
  echo
  wrap "" "" "Putting the demo back as $MAKE_NAME up starts it, which each part expects: every link healed, both" \
    "proxies running, both agents on the primary, and agent-branch without the filter."
  { "$DEMO_DIR/demo.sh" heal && { ! branch_filtered || "$DEMO_DIR/demo.sh" unfilter; }; } </dev/null >/dev/null 2>&1 ||
    die "the demo couldn't be put back as $MAKE_NAME up starts it; to see why, run $0 heal"
  tour_contents "network demo" "Leave about a minute between parts, so the graphs catch up."

  if part 1 "This demo runs the basics demo's proxy and agents with a simulated WAN between them, so you can" \
    "change the network the agents connect through. It builds on the basics demo, so start with that one if" \
    "you haven't seen it."; then
    instruct "The setup: two agents, two proxies, and a WAN between them." \
      "Two agents run behind the firewall: agent-hq, at headquarters, with two small services, and agent-branch, at" \
      "a branch office, with a large inventory payload and a small shipping service. Each agent has two links" \
      "through the WAN, one to the primary proxy and one to the standby, a second proxy it turns to only when it" \
      "can't reach the primary. The WAN is Toxiproxy, the wan service, which relays each link's connections and can" \
      "be told to misbehave: most scenarios add what Toxiproxy calls a toxic to a link, which delays, throttles," \
      "silences, or closes what passes through it. The scenarios that change one agent's links change" \
      "agent-branch's and leave agent-hq's alone, so agent-hq is the steady reference."
    instruct "Open the standby proxy's screens page: $SCREENS_URL" \
      "This is the standby proxy's screens page, one browser tab that holds every screen in the demo: the standby's" \
      "dashboard, the primary's, each agent's direct agent dashboard, which the agent serves on a separate port," \
      "Prometheus, Grafana, and Zipkin. The standby serves it because part 4 stops the primary, and no part of" \
      "the tour stops the standby, so the page stays up through it. An agent also gets a relayed agent dashboard, a" \
      "tab marked with a signal, which the standby shows through the agent's connection once the agent connects to" \
      "it, as part 4's failover has it do. The steps from here link into this page, so keep it open, and each link" \
      "opens in it."
    instruct "Open the primary proxy's dashboard: ${SCREENS_URL}#primary" \
      "Two agents are connected. Click agent-hq: it's connected 'via hq-to-proxy:50051 (1 of 2)', its link to the" \
      "primary, the first of its two endpoints. agent-branch is connected 'via branch-to-proxy:50053 (1 of 2)'."
    instruct "Open the standby proxy's dashboard, the page's first tab: ${SCREENS_URL}#proxy" \
      "It has no agents. The standby serves nothing until an agent can't reach the primary."
    instruct "Open agent-branch's direct dashboard: ${SCREENS_URL}#agent-branch" \
      "Each agent serves a dashboard from behind the firewall, showing what only the agent can see. The" \
      "Paths view lists agent-branch's three paths, each registered with the proxy, with a green light and its last" \
      "scrapes under its URL. Click the Connection tab: agent-branch is connected through branch-to-proxy:50053, and" \
      "under Proxy endpoints its two links are listed in failover order, the one in use tagged 'in use'. The later" \
      "parts come back to this view and its Activity tab. agent-hq's direct dashboard is the page's agent-hq tab." \
      "An agent's direct dashboard is off by default, and the Agent Dashboard page covers turning it on:" \
      "https://prometheus-proxy.com/agent-dashboard/#enabling-it"
    instruct "Open Grafana: ${SCREENS_URL}#grafana" \
      "Every target is up on 'Target health', and 'Scrape time through the WAN, by agent' shows the two agents side" \
      "by side, each well under a tenth of a second."
  fi

  if part 2 "A far-away site adds a round trip's delay to every scrape. Here you add a quarter of a second each" \
    "way to agent-branch's links."; then
    step "Add ${FAR_LATENCY_MS} ms, give or take ${FAR_JITTER_MS} ms, each way to agent-branch's links." -- far
    put_back "remove the delay, once you've seen agent-branch's scrape time step up in Grafana" heal
  fi

  if part 3 "A thin link can't carry a large payload in time. Here you limit agent-branch's links to" \
    "${THIN_RATE_KBS} KB/s toward the proxies, watch its scrapes fail, and then fix them by filtering at the" \
    "agent."; then
    step "Limit agent-branch's links to ${THIN_RATE_KBS} KB/s toward the proxies." -- thin
    step "Once its paths have failed on Grafana's 'Target health', after about 15 seconds, restart agent-branch with" \
      "a filter that drops the inventory's per-item price list, which no dashboard uses." -- filter
    put_back "remove the bandwidth limit, and restart agent-branch without the filter" heal unfilter
  fi

  if part 4 "Here you stop the primary proxy. Its connections close, so both agents know at once, and move to" \
    "the standby with nobody touching them."; then
    step "Stop the primary proxy, and watch agent-branch's Connection view beside the standby's dashboard. The page" \
      "stays up, since the standby serves it, and the primary's tab turns red. The proxies can show an agent only" \
      "once it has connected to them; the Connection view shows the agent's side of the failover as it happens:" \
      "the endpoint it's on or trying, and the last error it got connecting to each. Open the two side by side" \
      "before you press Enter: ${SCREENS_URL}#agent-branch/connection+proxy" -- proxy-down
    step "Start the primary proxy again." -- proxy-up
    step "Send the agents back to the primary: heal closes each agent's connection through its link to the standby" \
      "once, so the agent reconnects through its link to the primary." -- heal
  fi

  if part 5 "Unlike part 4, nothing closes here. agent-branch's link to the primary stops passing anything, the" \
    "agent's goodbye included, which is what a stateful firewall or NAT does when it drops a connection. Neither" \
    "end is told. It takes about 50 seconds to play out; the basics demo's frozen agent showed the proxy's" \
    "side of an eviction, and this shows the agent's."; then
    step "Silence agent-branch's link to the primary, without closing it, and watch agent-branch's Connection view" \
      "beside the primary's dashboard: the primary's dashboard shows what the proxy hears from agent-branch, and the" \
      "Connection view what the agent tries. Open the two side by side before you press Enter:" \
      "${SCREENS_URL}#agent-branch/connection+primary" -- cut
    put_back "restore the link, once agent-branch is on the standby's dashboard, after about 50 seconds" heal
  fi

  if part 6 "Here agent-branch's link to the primary closes its connection about every 15 seconds. The agent" \
    "reconnects each time, and Zipkin shows every reconnect."; then
    step "Make agent-branch's link to the primary close each connection after about 15 seconds of traffic." \
      -- flaky
    put_back "restore the link, once you've looked at the traces in Zipkin" heal
  fi

  if part 7 "Here every link goes down at once, as if the WAN failed, and then comes back."; then
    step "Take every link down." -- wan-down
    step "Once NetworkNoAgentsConnected shows in Grafana's 'Firing alerts', after about 20 seconds, bring every link" \
      "back. Grafana is at ${SCREENS_URL}#grafana" -- wan-up
    put_back "return any agent that landed on the standby to the primary" heal
  fi

  wait_after_output "Press Enter to finish the tour"
  blank_line
  tour_ending network
}

main() {
  local cmd="${1:-}"
  [[ $# -gt 0 ]] && shift
  # Every scenario changes the running demo (the tour checks for it too).
  case "$cmd" in
  far | thin | filter | unfilter | proxy-down | proxy-up | cut | flaky | wan-down | wan-up | heal) require_running ;;
  esac
  case "$cmd" in
  up) cmd_up ;;
  up-local) cmd_up_local ;;
  down) cmd_down ;;
  status) cmd_status ;;
  open) cmd_open ;;
  logs) "${COMPOSE[@]}" logs --follow --tail 50 "$@" ;;
  tour) cmd_tour "$@" ;;
  far)
    local agent link
    agent="$(agent_arg "${1:-}")"
    for link in "$(primary_link "$agent")" "$(standby_link "$agent")"; do
      add_toxic "$link" far-up upstream latency "latency=$FAR_LATENCY_MS" "jitter=$FAR_JITTER_MS"
      add_toxic "$link" far-down downstream latency "latency=$FAR_LATENCY_MS" "jitter=$FAR_JITTER_MS"
    done
    bold "$agent's links now add ${FAR_LATENCY_MS} ms, give or take ${FAR_JITTER_MS} ms, each way"
    how_it_works "Each agent reaches each proxy only through a link of Toxiproxy, the wan service, which relays the" \
      "connection and can be told to misbehave. This adds a latency toxic to both directions of $agent's two links," \
      "$(primary_link "$agent") and $(standby_link "$agent"), which holds every piece of data for" \
      "${FAR_LATENCY_MS} ms, give or take ${FAR_JITTER_MS}, before passing it on."
    watch_for
    point "In Grafana's 'Scrape time through the WAN, by agent' panel, $agent's line steps up from under 0.1" \
      "seconds to about 0.5: one round trip more. $(other_agent "$agent")'s line stays flat. Grafana is at" \
      "${SCREENS_URL}#grafana"
    point "Click $agent on the primary's dashboard, and every scrape in its 'Recent scrapes' still succeeds:" \
      "${SCREENS_URL}#primary"
    point "Nothing fails, because the agent's connection is already open: a scrape needs no new handshake through" \
      "the firewall, so it costs one round trip and nothing more."
    follow_up "To undo it, run" "$0 heal"
    ;;
  thin)
    local agent link
    agent="$(agent_arg "${1:-}")"
    for link in "$(primary_link "$agent")" "$(standby_link "$agent")"; do
      add_toxic "$link" thin-up upstream bandwidth "rate=$THIN_RATE_KBS"
    done
    bold "$agent's links now carry ${THIN_RATE_KBS} KB/s toward the proxies"
    how_it_works "Each agent reaches each proxy only through a link of Toxiproxy, the wan service, which relays the" \
      "connection and can be told to misbehave. This adds a bandwidth toxic to $agent's two links," \
      "$(primary_link "$agent") and $(standby_link "$agent"), in the direction toward the proxies only, which passes" \
      "at most ${THIN_RATE_KBS} KB a second. Scrape requests still reach the agent at full speed; its answers crawl" \
      "back."
    watch_for
    if [[ "$agent" == agent-branch ]]; then
      point "The inventory payload is about 56 KB gzipped, which takes 7 seconds on this link, and Prometheus" \
        "gives up after 4."
      point "Every path shares the link, so they back up behind the inventory: within about 15 seconds the shipping" \
        "service and the agent's own metrics fail too, and at about 30 seconds NetworkTargetDown fires for all three." \
        "Grafana's 'Target health' shows each one turn red: ${SCREENS_URL}#grafana"
      point "agent-branch stays connected the whole time. Its answers keep arriving, too late for Prometheus, and" \
        "each one tells the proxy the agent is alive, so its 'idle' time stays near zero and nothing is evicted: a" \
        "saturated link is slow, not dead. Click agent-branch on the primary's dashboard to see its idle time:" \
        "${SCREENS_URL}#primary"
      point "agent-branch's direct dashboard shows the other side. On its Paths view every path's last scrape is a" \
        "success, fetched from its target in a fraction of a second: the targets are fine, and the time goes on the" \
        "link. Open it at ${SCREENS_URL}#agent-branch"
      point "agent-hq, on separate links, is untouched."
      follow_up "Next, run" "$0 filter"
      follow_up "To remove the limit, run" "$0 heal"
    else
      point "$agent's payloads are small, so they still fit: its scrapes take a little longer, and none fails."
      follow_up "To undo it, run" "$0 heal"
    fi
    ;;
  filter)
    restart_branch agent-branch-filtered.conf
    bold "agent-branch restarted with a filter that drops inventory_item_price_dollars"
    how_it_works "This recreates agent-branch's container with config/agent-branch-filtered.conf in place of" \
      "config/agent-branch.conf. The new config adds an agent.filters entry for /inventory_metrics that drops the" \
      "inventory_item_price_dollars metric family from every scrape, at the agent, before it compresses and chunks" \
      "the payload and sends it across the WAN. Agent Configuration covers writing a filter:" \
      "https://prometheus-proxy.com/configuration/agent/#metric-filtering"
    watch_for
    point "The restart makes a new connection, so click agent-branch on the primary's dashboard again, the row with" \
      "paths, and its 'Recent scrapes' show the inventory at about 199,000 characters, down from about 496,000:" \
      "${SCREENS_URL}#primary"
    point "With thin's limit on the link, the inventory, now about 21 KB gzipped, takes about 3 seconds a scrape," \
      "inside Prometheus's 4, so every path is green again within about 5 seconds. Grafana's 'Filter bytes saved at" \
      "the agent' climbs to about 60 KB/s: what never crosses the WAN costs nothing to send, store, or query."
    point "The restarted agent connects at once. With thin's limit on, its old connection stays on the proxy" \
      "dashboard's agent list, with no paths, for about 10 seconds more, until what it had queued drains through" \
      "the thin link."
    point "agent-branch's direct dashboard reconnects to the restarted agent by itself. On the inventory path's page" \
      "it shows the filter's rules and how many lines and bytes it has dropped so far, and its Recent scrapes give" \
      "each body's size before and after the filter: ${SCREENS_URL}#agent-branch/paths/inventory_metrics"
    follow_up "To remove the filter, run" "$0 unfilter"
    ;;
  unfilter)
    restart_branch agent-branch.conf
    bold "agent-branch restarted without the filter"
    how_it_works "This recreates agent-branch's container with config/agent-branch.conf, which has no filter."
    watch_for
    point "The restart makes a new connection, so click agent-branch on the primary's dashboard again, and its" \
      "'Recent scrapes' show the inventory back at about 496,000 characters: ${SCREENS_URL}#primary"
    ;;
  proxy-down)
    local proxy agent on_standby=() back=()
    proxy="$(proxy_arg "${1:-}")"
    # A proxy stopped already has no connections to close, so no agent moves, and its dashboard can't list any.
    if ! running "$proxy"; then
      bold "$proxy is stopped already, so nothing changes"
      follow_up "To bring it back, run" "$0 proxy-up $proxy"
      return
    fi
    # The agents the standby serves, read before it stops, when its dashboard can still list them.
    if [[ "$proxy" == proxy-standby ]]; then
      for agent in "${AGENTS[@]}"; do
        ! lists_agent "$STANDBY_DASHBOARD_URL" "$agent" || on_standby+=("$agent")
      done
    fi
    "${COMPOSE[@]}" stop "$proxy"
    bold "$proxy stopped"
    how_it_works "This runs docker compose stop $proxy, which shuts the proxy down. Its connections close as it" \
      "exits. An agent whose connection closed tries the head of its agent.proxy.endpoints list first, the primary," \
      "and when that connect fails, the next endpoint in the list. Agent Configuration covers setting up the list:" \
      "https://prometheus-proxy.com/configuration/agent/#proxy-failover"
    watch_for
    if [[ "$proxy" == proxy ]]; then
      point "The primary's connections close, so both agents know at once, and fail over within about 4 seconds" \
        "with nobody touching them."
      point "The standby's dashboard shows each agent 'via' its link to the standby, '(2 of 2)', marked" \
        "'failed over': ${SCREENS_URL}#proxy"
      point "The standby's screens page gains each agent's relayed dashboard, a tab marked with a signal, shown" \
        "through the standby now that the agent is connected to it, beside the agent's direct dashboard, which the" \
        "page already had."
      point "agent-branch's direct dashboard shows the agent's side, which no proxy can. On its Connection view it" \
        "reads connecting, then failing, as its connect through branch-to-proxy fails, and then connected through" \
        "branch-to-standby, marked 'failed over'. Under Proxy endpoints, branch-to-proxy keeps the error its connect" \
        "got: a proxy that's down shows there, not only in the agent's log. The view is at" \
        "${SCREENS_URL}#agent-branch/connection"
      point "Its Activity view lists what the agent went through, newest first: disconnected, connect failed on" \
        "branch-to-proxy, failed over from branch-to-proxy to branch-to-standby, connected, and registered, one line" \
        "for its three paths. agent-hq's direct dashboard shows the same for its links:" \
        "${SCREENS_URL}#agent-hq/activity"
      point "In Grafana, every service is up again on 'Target health' within about 15 seconds, scraped through the" \
        "standby, and 'Connected agents, by proxy' moves to the standby. Only prometheus-proxy, the primary's own" \
        "metrics, stays down, and NetworkTargetDown fires for it alone."
      point "Grafana's 'Agents off their primary' shows each agent at 1, the second endpoint in its list, from" \
        "agent_proxy_endpoint_index, which each agent reports itself, and about 20 seconds later" \
        "NetworkAgentNotOnPrimary fires for both."
      follow_up "To bring it back, run" "$0 proxy-up"
    else
      # The list may be empty, which bash 3.2, macOS's, takes as unset under set -u unless expanded this way.
      for agent in ${on_standby[@]+"${on_standby[@]}"}; do
        if ! running proxy; then
          point "$agent was on the standby, and the primary is stopped too, so it has no proxy to reach. It keeps" \
            "retrying both of its links, until a proxy starts again."
        elif holds_cut "$(primary_link "$agent")"; then
          point "$agent was on the standby, and its link to the primary is cut, so it has no proxy to reach. It keeps" \
            "retrying both of its links, until the standby starts again or heal restores the link."
        else
          back+=("$agent")
        fi
      done
      if ((${#back[@]} == 0)); then
        ((${#on_standby[@]} > 0)) ||
          point "The standby had no agents, so none moves, and the primary keeps serving every path."
      else
        if ((${#back[@]} == 1)); then
          point "${back[0]} was on the standby, so its connection closes, and it reconnects from the head of its" \
            "list, as a connection that registered and then dropped does. Within a few seconds the primary's" \
            "dashboard shows it 'via' its link to the primary, '(1 of 2)': $DASHBOARD_URL"
        else
          point "Both agents were on the standby, so their connections close, and each reconnects from the head of" \
            "its list, as a connection that registered and then dropped does. Within a few seconds the primary's" \
            "dashboard shows each 'via' its link to the primary, '(1 of 2)': $DASHBOARD_URL"
        fi
        point "In Grafana's 'Agents off their primary', each agent back on the primary returns to 0, and" \
          "NetworkAgentNotOnPrimary resolves for it."
      fi
      point "In Grafana, prometheus-proxy-standby, the standby's own metrics, goes down on 'Target health', and" \
        "NetworkTargetDown fires for it."
      point "The screens page is the standby's, so it stopped too: a page already open keeps its other tabs, and" \
        "until the standby is back, each screen answers at its own address, which the demo's page lists:" \
        "${PAGE_URL}#running-it"
      follow_up "To bring it back, run" "$0 proxy-up proxy-standby"
    fi
    ;;
  proxy-up)
    local proxy
    proxy="$(proxy_arg "${1:-}")"
    # A proxy running already isn't coming back, which is what the text below describes.
    if running "$proxy"; then
      bold "$proxy is running already, so nothing changes"
      return
    fi
    "${COMPOSE[@]}" start "$proxy"
    bold "$proxy started"
    how_it_works "This runs docker compose start $proxy. Starting a proxy draws no agent to it: an agent changes" \
      "proxies only when its connection drops."
    watch_for
    if [[ "$proxy" == proxy ]]; then
      point "The primary is back, but the agents stay on the standby: an agent goes back to the head of its list" \
        "only when its connection drops. So NetworkAgentNotOnPrimary keeps firing, until heal sends them back."
      point "agent-branch's Connection view doesn't change. The agent stays on branch-to-standby, and branch-to-proxy" \
        "keeps its error, since only a connect through it clears that: ${SCREENS_URL}#agent-branch/connection"
      follow_up "To send them back to the primary, run" "$0 heal"
    else
      point "The standby is ready again, and has no agents until one can't connect to the primary."
    fi
    ;;
  cut)
    local agent link
    agent="$(agent_arg "${1:-}")"
    link="$(primary_link "$agent")"
    add_toxic "$link" cut-up upstream timeout timeout=0
    add_toxic "$link" cut-down downstream timeout timeout=0
    add_toxic "$link" cut-hold-up upstream slow_close "delay=$CUT_HOLD_MS"
    add_toxic "$link" cut-hold-down downstream slow_close "delay=$CUT_HOLD_MS"
    bold "$link now passes nothing either way, and closes nothing"
    how_it_works "Each agent reaches each proxy only through a link of Toxiproxy, the wan service, which relays the" \
      "connection and can be told to misbehave. This adds four toxics to $link, $agent's link to the primary. Two" \
      "timeout toxics with a timeout of 0 drop all data both ways without closing the connection, and two slow_close" \
      "toxics hold any close for an hour, the agent's included. To both ends the connection stays open but" \
      "silent, as when a firewall drops a connection without telling either side, so only timeouts can find it: the" \
      "agent's heartbeat and connect deadlines, and the proxy's eviction of an agent it hasn't heard from in" \
      "proxy.internal.maxAgentInactivitySecs, which the demo sets to 30 seconds from its default of 60:" \
      "https://prometheus-proxy.com/configuration/proxy/#internal-settings"
    watch_for
    point "Nothing tells the agent. Within about 10 seconds its scrapes start timing out. Click $agent on the" \
      "primary's dashboard, and its 'idle' time climbs and its 'evicted in' countdown runs."
    point "Prometheus can't scrape $agent's paths through either proxy, so NetworkTargetDown goes pending for" \
      "$(agent_jobs "$agent") at about 10 seconds, and fires at about 25. It clears at about 50 seconds, about when" \
      "the agent reaches the standby."
    point "The agent's heartbeat fails three times, with a 5-second deadline each, so at about 20 seconds it gives" \
      "up on the connection. It dials the head of its list again, the same dead link, where the connect waits out" \
      "its 30-second deadline."
    point "On $agent's direct dashboard, the Connection view shows that wait: from about 20 seconds it reads" \
      "connecting, with $(primary_link "$agent") tagged 'trying', for the 30 seconds the connect takes to give up." \
      "Then that endpoint gets its error, DEADLINE_EXCEEDED, and the agent fails over. The view is at" \
      "$(agent_dashboard "$agent")/connection"
    point "Meanwhile the primary, which hears nothing, evicts the agent at about 30 seconds, and NetworkAgentEvicted" \
      "fires. Grafana's 'Disconnects, by proxy and reason' shows it as an eviction at the primary."
    point "At about 50 seconds the agent connects through $(standby_link "$agent"), and the standby's dashboard" \
      "shows it '(2 of 2)', 'failed over', while the primary is still up. $(other_agent "$agent") is untouched" \
      "throughout."
    point "Grafana's 'Agents off their primary' shows $agent at 1, and about 20 seconds later" \
      "NetworkAgentNotOnPrimary fires for it alone, until heal brings it back."
    point "$agent's Activity view keeps the whole sequence, newest first: disconnected, connect failed on" \
      "$(primary_link "$agent"), failed over to $(standby_link "$agent"), connected, and registered. The proxies" \
      "saw only the eviction and the new connection: $(agent_dashboard "$agent")/activity"
    follow_up "To undo it, run" "$0 heal"
    ;;
  flaky)
    local agent link bytes
    agent="$(agent_arg "${1:-}")"
    link="$(primary_link "$agent")"
    bytes="$(flaky_bytes "$agent")"
    add_toxic "$link" flaky upstream limit_data "bytes=$bytes"
    bold "$link now closes each connection once it has carried $(kb "$bytes") KB toward the proxy"
    how_it_works "Each agent reaches each proxy only through a link of Toxiproxy, the wan service, which relays the" \
      "connection and can be told to misbehave. This adds a limit_data toxic to $link, $agent's link to the" \
      "primary, which closes each connection through it once that connection has carried $(kb "$bytes") KB toward" \
      "the proxy. The count starts over with each new connection, so the link keeps dropping the agent at about the" \
      "same interval."
    watch_for
    point "That's about 15 seconds of $agent's traffic. Each time the link closes, the agent reconnects within" \
      "milliseconds and stays on the primary: a connection that registered and then dropped retries from the head" \
      "of the list."
    point "In Grafana, 'Agent connects, by agent' climbs, and 'Disconnects, by proxy and reason' shows each drop at" \
      "the primary as a termination: the connection closed, rather than going quiet. Most scrapes succeed; the one in" \
      "flight as a connection drops fails as agent_disconnected in 'Scrape outcomes at the proxies'."
    point "Beside it, 'Connection age at removal, p50 by proxy and reason' shows how long those connections lasted:" \
      "under half a minute each, as long as the link lets one carry, where a steady connection lasts until something" \
      "ends it. Connections that end young, by the dozen, are the mark of a flaky link or an agent that keeps" \
      "restarting."
    point "On the Connection view of $agent's direct dashboard, the line under its state counts its connects, one" \
      "more with each drop, and the agent stays on $(primary_link "$agent"), with no 'failed over' tag. Its" \
      "Activity view shows each drop as disconnected, then connected and registered:" \
      "$(agent_dashboard "$agent")/activity"
    point "Every proxy and agent reports a span to Zipkin for each gRPC call between them but heartbeats and the" \
      "stream of path notices, under its service name. To see $agent's reconnects, open Zipkin's search for" \
      "serviceName = $agent and spanName = proxyservice/connectagent, which this link fills in, and click Run Query:" \
      "${SCREENS_URL}#zipkin/zipkin/?serviceName=$agent&spanName=proxyservice%2Fconnectagent"
    point "Each reconnect is a connectagent trace, followed by registeragent and a registerpath for each path." \
      "Zipkin joins the agent's side and the proxy's side of each call into one span, so the trace names both." \
      "Tracing is off by default, and the zipkin settings under proxy.internal and agent.internal turn it on:" \
      "https://prometheus-proxy.com/advanced/#zipkin-tracing"
    follow_up "To undo it, run" "$0 heal"
    ;;
  wan-down)
    local link
    for link in "${LINKS[@]}"; do set_link "$link" disabled; done
    bold "Every link is down"
    how_it_works "This disables all four links of Toxiproxy, the wan service that relays each agent's connections to" \
      "each proxy. A disabled link closes every connection through it and refuses new ones, so both agents lose both" \
      "proxies at once, as in a WAN outage. The proxies, Prometheus, and Grafana keep running on their side of the" \
      "WAN."
    watch_for
    point "Both agents leave both proxies' dashboards at once, and retry every 3 seconds, alternating between their" \
      "two links."
    point "Their paths leave the proxies' /discovery, so within about 15 seconds their targets vanish from" \
      "Prometheus rather than staying red: on Grafana's 'Target health' their rows go red for a scrape or two, then" \
      "stop."
    point "Prometheus scrapes the proxies directly, on its side of the WAN, so it still sees them. The 'Agents'" \
      "stat reads 0, and at about 20 seconds NetworkNoAgentsConnected fires. The alerting rules the project ships" \
      "have one like it for production, ProxyNoAgentsConnected, which waits 5 minutes:" \
      "https://prometheus-proxy.com/grafana/#alerting-rules"
    point "The proxies can't show an agent that can't reach them, but its direct dashboard can. On agent-branch's" \
      "Connection view the state reads failing, and the endpoint it's trying alternates between its two links, each" \
      "with the error from its last connect: ${SCREENS_URL}#agent-branch/connection"
    point "Its Activity view records disconnected, then connect failed once for each link, since a repeat of the" \
      "same failure isn't listed again, and failed over, which repeats on each pass back through its link to the" \
      "primary, counted on one line rather than listed each time: ${SCREENS_URL}#agent-branch/activity"
    follow_up "To bring the links back, run" "$0 wan-up"
    ;;
  wan-up)
    local link
    for link in "${LINKS[@]}"; do set_link "$link" enabled; done
    bold "Every link is back"
    how_it_works "This enables all four links again, and each agent's next retry connects through whichever of its" \
      "links it tries next."
    watch_for
    point "Within a few seconds both agents are connected again, and one may be on the standby's dashboard rather" \
      "than the primary's."
    point "agent-branch's Connection view reads connected again, marked 'failed over' if it reached its link to the" \
      "standby. Only the endpoint it connected through loses its error; the other keeps its error until a connect" \
      "through it succeeds: ${SCREENS_URL}#agent-branch/connection"
    point "Their targets return, NetworkNoAgentsConnected resolves, and the graphs keep a gap where nothing could" \
      "be scraped."
    point "An agent that lands on the standby shows at 1 on Grafana's 'Agents off their primary', and about 20" \
      "seconds later NetworkAgentNotOnPrimary fires for it, until heal returns it to the primary."
    follow_up "To return any agent on the standby to the primary, run" "$0 heal"
    ;;
  heal) cmd_heal ;;
  "" | help | -h | --help) usage ;;
  *)
    usage >&2
    exit 1
    ;;
  esac
}

main "$@"
