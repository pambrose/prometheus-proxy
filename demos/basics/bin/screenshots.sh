#!/usr/bin/env bash
# Retakes the screenshots on the website's Basics Demo page (website/prometheus-proxy/docs/basics-demo.md), and the
# login page's and the Agents, Paths, Activity, and Settings views' on its Proxy Dashboard page (web-dashboard.md), and
# the screens page's on the Screens Page (screens-page.md), from the running demo: it plays the page's scenarios,
# captures them in headless Chrome at three times the pixel density in both themes, each a whole window, and writes
# lossless WebP to website/prometheus-proxy/docs/images/demo/: <name>.webp in the dark theme and <name>-light.webp in
# the light one, which the page shows by the reader's theme. It puts the demo back to normal when it finishes, or when
# it fails.
#
# The demo page's shots are of the proxy's screens page, where the tour has the reader work, each opened on the screen
# and view its scene shows: the proxy's dashboard, agent-rogue's, or Grafana. The Proxy Dashboard page documents the
# dashboard itself, for a proxy with no screens too, so its four views are the dashboard alone, as layout-<view>, taken
# beside the screens page's shot of the same view. The login page is the dashboard's on both, as /screens sends the
# reader there before it shows anything. The Agent Dashboard page's Connection, Activity, and Settings views are
# agent-east's direct dashboard alone, as agent-<view>, the first two with the proxy stopped, as a reader of the demo
# page sees them in its lost proxy scenario, since no relayed dashboard shows an agent that can't reach its proxy.
#
# Where a page's text reads only some of a shot's rows and columns, the page shows an excerpt of them, cut from the shot
# (excerpt_shot, crop_shot, and stack_shot in bin/screenshots-lib.sh) narrow enough that a phone's column shows its text
# at about 10px, and its lightbox opens the whole shot. Each excerpt's regions follow the rows and columns its scene
# shows, so a change to the dashboard's layout moves them; its page's figure gives its width in pixels, as
# --pp-shot-px, which sizes it there (website/prometheus-proxy/docs/stylesheets/extra.css).
#
# `make screenshots`, in demos/basics, builds the demo from this checkout and starts it first, so the screenshots
# show the dashboard as it is in the code. Needs Chrome or Chromium (set CHROME to choose one), ImageMagick 7
# (`magick`), and `cwebp`.
#
# Two settings, for running it again and again while checking a change; the defaults take the site's screenshots:
#   WAIT_SECS=<n>       how long each wait for the demo to reach a scene's state may take before the script fails
#                       (default 150)
#   SKIP_UPTIME_WAIT=1  skip the wait of up to a minute, after a fresh start, for the agents' uptimes to read in
#                       minutes; the shots then show uptimes in seconds, so they're for checking a change, not for the
#                       site
set -euo pipefail

# This script is in the demo's bin/, and the demo two levels below the repository root, whose bin/ holds the code the
# demos' screenshot scripts share.
DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source-path=SCRIPTDIR/../../.. source=bin/screenshots-lib.sh
source "$DEMO_DIR/../../bin/screenshots-lib.sh"
DEMO="$DEMO_DIR/demo.sh"
COMPOSE=(docker compose -f "$DEMO_DIR/docker/compose.yml")
OUT_DIR="$REPO_DIR/website/prometheus-proxy/docs/images/demo"

load_saved_ports
DASHBOARD_URL="http://localhost:${DEMO_DASHBOARD_PORT:-8094}/dashboard"
SCREENS_URL="http://localhost:${DEMO_DASHBOARD_PORT:-8094}/screens"
EAST_DASHBOARD_URL="http://localhost:${DEMO_AGENT_EAST_DASHBOARD_PORT:-8095}/dashboard"
ROGUE_DASHBOARD_URL="http://localhost:${DEMO_AGENT_ROGUE_DASHBOARD_PORT:-8098}/dashboard"
PROMETHEUS_URL="http://localhost:${DEMO_PROMETHEUS_PORT:-9090}"

# The setting in the header beside WAIT_SECS, which the shared code reads. SKIP_UPTIME_WAIT takes exactly 1; any other
# value leaves the wait in.
SKIP_UPTIME_WAIT="${SKIP_UPTIME_WAIT:-}"

# Undoes every scenario, whatever state a failure left the demo in. proxy-up starts a proxy proxy-down stopped, and
# leaves a running one as it is. login-off leaves a proxy whose login is already off as it is, since Compose recreates
# a container only for a changed environment.
restore() {
  "$DEMO" proxy-up >/dev/null 2>&1 || true
  "$DEMO" login-off >/dev/null 2>&1 || true
  "$DEMO" agent-thaw >/dev/null 2>&1 || true
  "$DEMO" undiscover >/dev/null 2>&1 || true
  "$DEMO" recover >/dev/null 2>&1 || true
  "$DEMO" rogue-agent-stop >/dev/null 2>&1 || true
  "$DEMO" duplicate-agent-stop >/dev/null 2>&1 || true
}
start_shots "$DASHBOARD_URL"

page() { curl -fsS "$DASHBOARD_URL$1"; }

# Counts the matches of an extended regex in a dashboard page.
count_in() { page "$1" | grep -Eo "$2" | wc -l | tr -d ' '; }

# The state agent-rogue's direct dashboard gives one of its paths, or nothing. Each row of its Paths view carries its
# path and its state as data attributes (pathListInner in AgentDashboardHtml.kt), which this reads rather than the
# row's text, as agent_row does on the proxy's. The path's closing quote keeps one path from matching a longer one.
rogue_path_state() {
  local html
  html="$(curl -fsS "$ROGUE_DASHBOARD_URL" 2>/dev/null)" || return 0
  attr data-state "$(grep -Eo '<[a-z]+ [^>]*data-path="[^"]*"[^>]*>' <<<"$html" | grep -F "data-path=\"$1\"" |
    head -1 || true)"
}

# Whether agent-rogue's direct dashboard shows its payments path refused, as once the proxy has turned it away.
rogue_payments_refused() { [[ "$(rogue_path_state payments_metrics)" == refused ]]; }

# Whether agent-west-2 is connected, as once it reconnects after a thaw.
west2_connected() { [[ -n "$(agent_id agent-west-2)" ]]; }

# Whether agent-east is connected, as once it reconnects after proxy-up.
east_connected() { [[ -n "$(agent_id agent-east)" ]]; }

# Whether agent-east's direct dashboard shows its connection failing, as once it has tried the stopped proxy, and its
# Activity view the failed connect, which it lists once, on the first failure: the status bar's state, on every view,
# and the event's name.
east_failing() { page_has "$EAST_DASHBOARD_URL/connection" '>failing · '; }
east_connect_failed() { page_has "$EAST_DASHBOARD_URL/activity" '>connect failed<'; }

# Whether agent-east is listed with no paths, as once its copy has taken them.
east_has_no_paths() { [[ "$(attr data-path-count "$(agent_row agent-east)")" == 0 ]]; }

# Whether agent-east's direct dashboard answers and lists none of the services discover adds, as once it has re-read
# its emptied discovery file. Its Paths view lists every path it knows, configured, discovered, or registered.
east_discovers_none() {
  local html
  html="$(curl -fsS "$EAST_DASHBOARD_URL" 2>/dev/null)" || return 1
  ! grep -Eq 'data-path="(search|recommendations|notifications)_metrics"' <<<"$html"
}

# Whether the Paths view shows at least this many paths from service discovery, tagged "disc". A function, so each of
# wait_until's checks counts again: a count passed as an argument was taken once, as the wait began.
has_discovered_sources() { (($(count_in "/paths" '>disc<') >= $1)); }

# Whether agent-east has been connected a minute, which its detail shows as "up 1m" rather than in seconds.
east_up_a_minute() {
  local id
  id="$(agent_id agent-east)"
  [[ -n "$id" ]] && page_has "$DASHBOARD_URL/agents/$id" 'up [0-9]+[mhd]'
}

# Whether Prometheus has DemoTargetDown firing for at least this many targets.
alerts_firing() { prometheus_has "count(ALERTS{alertname=\"DemoTargetDown\",alertstate=\"firing\"}) >= $1"; }

# Whether every target's scrapes have all worked for 80 seconds. With the 20 seconds and more an outage takes to fire
# its alerts, that's longer than the minute and a half grafana-rows shows, so the proxy's recreation stays out of it.
steady() { prometheus_has 'count(min_over_time(up[80s]) == 1 and count_over_time(up[80s]) >= 15) == 9'; }

# The Last scrape times in a Paths view's HTML, one a line. Each is a <time datetime="…Z">, the view's only <time>, in
# UTC to the second, so every one has the same width and they order as strings (ProxyDashboardHtmlTest pins this): no
# date parsing, which differs between macOS's date and GNU's. Matched by that form, since the page's script mentions the
# element in a comment.
scrape_times() {
  grep -Eo 'datetime="[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z"' | cut -d'"' -f2
}

# The newest Last scrape in the Paths view, or nothing while no path has one.
newest_scrape() {
  local paths
  paths="$(page "/paths" 2>/dev/null)" || return 1
  scrape_times <<<"$paths" | LC_ALL=C sort | tail -1 || true
}

# This many paths, every one answering 200 on a scrape later than a stamp from newest_scrape, nothing departed: the
# state the first two screenshots show. Sets UNMET to the first of those it finds missing.
healthy() {
  local count="$1" since="$2" paths ok fresh
  if ! paths="$(page "/paths" 2>/dev/null)"; then
    UNMET="the dashboard didn't answer"
    return 1
  fi
  ok="$(grep -Eo 'class="pill ok"' <<<"$paths" | wc -l | tr -d ' ')"
  fresh="$(scrape_times <<<"$paths" | LC_ALL=C awk -v since="$since" '$0 > since' | wc -l | tr -d ' ')"
  if grep -q 'class="pill crit"' <<<"$paths"; then
    UNMET="a path's last scrape failed"
  elif grep -Eq '<span class="crit">[0-9]+ departed</span>' <<<"$paths"; then
    UNMET="a path has departed"
  elif ((ok != count)); then
    UNMET="$ok of $count paths answer 200"
  elif ((fresh != count)); then
    UNMET="$fresh of $count were scraped after it"
  else
    return 0
  fi
  return 1
}

# Waits until healthy passes for this many paths on scrapes since the wait began: each path's last scrape later than the
# newest one the Paths view showed as it began. Without that, the wait passed at once after an agent restarted, on its
# paths' last scrapes from before the restart. The mark is the proxy's own time, not this machine's, which a
# container's clock can be seconds apart from. Later rather than at the same time, since the scrapes that set the mark
# were already in the view: a scrape in the mark's second waits for the path's next one, 5 seconds on.
wait_healthy() {
  local what="$1" count="$2" since
  since="$(newest_scrape)" || die "the dashboard didn't answer at $DASHBOARD_URL/paths"
  wait_until "$what, each scraped after ${since:-the wait began}" healthy "$count" "$since"
}

# The screens page on a dashboard's view, in each theme: shoot_dashboard <name> <link>. Its panes are dashboards, so
# it takes less virtual time than Grafana's. The screens page's window is the wide one, so the Paths table, with the
# Identity, History, and Links columns, and the discovered services' longer paths and a gone row's tag, about 1,600px
# wide in the eviction scene, has the room it needs.
shoot_dashboard() { shoot_screens "$1" "$2" 8000; }

step "Waiting for every path to answer 200"
# Neither of the agents only a scene starts, which restore stops but an interrupted tour can leave running:
# agent-rogue registers a tenth path, so the wait for nine would never pass, and agent-east-copy holds agent-east's.
run_demo rogue-agent-stop
run_demo duplicate-agent-stop
# Every agent running and unfrozen, whatever the scenarios run before left, so each registers its paths again: a
# stopped agent's paths stay departed until it does. Thawing or starting an agent that runs changes nothing.
for agent in agent-east agent-west-1 agent-west-2; do
  "$DEMO" agent-thaw "$agent" >/dev/null 2>&1 || true
  "$DEMO" agent-start "$agent" >/dev/null 2>&1 || true
done
"$DEMO" undiscover >/dev/null
"$DEMO" recover >/dev/null
# healthy refuses a departed path, and the proxy lists one for an hour (proxy.dashboard.departedPathRetentionSecs):
# agent-rogue's after rogue-agent-stop, or a discovered one after undiscover, this script's own above included. make
# screenshots' up-local leaves an unchanged proxy running, so this recreates it, and the new one starts with no paths.
# First agent-east re-reads its emptied discovery file, or it would register the discovered paths with the new proxy,
# then drop them. The agents reconnect within seconds.
wait_until "agent-east to drop its discovered paths" east_discovers_none
"${COMPOSE[@]}" --progress quiet up --detach --force-recreate --no-deps --no-build proxy
wait_until "the recreated proxy's dashboard to answer" curl -fs -o /dev/null "$DASHBOARD_URL"
wait_healthy "nine healthy paths" 9
# make screenshots starts the demo just before this, so every agent's uptime would read a few seconds. Waiting until
# agent-east has been up a minute makes the first shots look like a demo that has been running. Say why, since the
# script otherwise looks stuck, or that SKIP_UPTIME_WAIT skipped it.
if ! east_up_a_minute; then
  if [[ "$SKIP_UPTIME_WAIT" == 1 ]]; then
    step "Skipping the wait for the agents' uptimes to read in minutes (SKIP_UPTIME_WAIT=1): the shots show them in" \
      "seconds, so they're for checking a change, not for the site"
  else
    step "Waiting up to a minute so the agents' uptimes read in minutes, not seconds: the demo was just started"
    wait_until "agent-east to be up a minute" east_up_a_minute
  fi
fi

east="$(agent_id agent-east)"
[[ -n "$east" ]] || die "agent-east isn't connected"
# Enough of agent-east's Recent scrapes to fill the shot, which the minute's wait gives but SKIP_UPTIME_WAIT doesn't.
wait_until "agent-east's scrapes" has_scrapes "$DASHBOARD_URL/agents/$east" 12
step "The Agents, Paths, and Settings views"
shoot_dashboard agents "proxy/agents/$east"
shoot_dashboard paths proxy/paths
# The demo page's: the nine paths' Path, Agent(s), and Status columns side by side, shipping_metrics' +1 among them,
# 1,234 pixels wide, which a phone's column shows at about 10px, where the whole view showed its text at 5 on a desktop.
excerpt_shot paths paths-rows 690x963+33+620 390x963+912+620 154x963+3730+620
# The Proxy Dashboard page's layouts of the same views, the dashboard alone: the Paths table in the wide window, since
# at WIDTH it scrolls and its right edge is cut off.
shoot layout-agents "$DASHBOARD_URL/agents/$east"
shoot_wide layout-paths "$DASHBOARD_URL/paths"
# The Quick Start's: the Paths view down to just below its last row.
crop_shot layout-paths layout-paths-top 5040x1340+0+0
# The Proxy Dashboard page's first: the nine paths' Path, Agent(s), and Status columns side by side, 1,226 pixels wide,
# which a phone's column shows at about 10px, where the whole view showed its text at 2 and a desktop's column at 5.
excerpt_shot layout-paths layout-paths-rows 684x963+23+374 388x963+910+374 154x963+3756+374
shoot layout-settings "$DASHBOARD_URL/settings"

step "A failing service and a hung one"
wait_until "every target to have been up for 80 seconds" steady
"$DEMO" outage >/dev/null
"$DEMO" slow >/dev/null
wait_until "DemoTargetDown to fire for payments and inventory" alerts_firing 2
shoot_dashboard outage proxy/paths
# The home page's, and this scene's on the demo page: four targets' Path, Status, and History columns side by side,
# inventory's 408 and payments' 500 among them, narrow enough that a phone's column shows its text at about 10px, where
# the Target to History columns showed it at 4. Its regions follow the rows and columns this scene shows: Path takes its
# copy and refresh buttons, which follow each path's text.
excerpt_shot outage outage-rows 616x426+56+942 154x426+3728+942 524x426+4218+942
shoot_screens grafana "$(grafana_pane prometheus-proxy-demo 15m)"
# The demo page's: Grafana's Target health panel, its title over its job names beside the panel's last minute and a
# half, where the outage, begun just before the shot, turns inventory's and payments' rows red, narrow enough that a
# phone's column shows its text at about 10px, where the whole dashboard showed it at 5 on a desktop. Each region keeps
# inside the panel's rounded border.
crop_shot grafana grafana-title 852x94+162+1150
excerpt_shot grafana grafana-health 366x860+162+1244 486x860+4462+1244
stack_shot grafana-rows grafana-title grafana-health
# The screens page as part 4 of the tour opens it: the proxy's failing paths beside Grafana. In Split each pane gets
# half the window, and at WIDTH the proxy's Paths table would show little more than its paths.
shoot_screens screens "proxy/paths?problems=1+$(grafana_pane prometheus-proxy-demo 15m)"
"$DEMO" recover >/dev/null
wait_healthy "the services to recover" 9

step "A duplicate agent, without consolidated mode"
# agent-east has to serve its scrapes before the copy starts: the copy takes every path, and with none left agent-east
# serves no more, so a copy started too soon left the shot's Recent scrapes all but empty. The healthy wait above took
# only scrapes from after the recovery, so by now it has served one for each of its six paths, rows for the shot. Its
# id stays the same once the copy has its paths.
east="$(agent_id agent-east)"
[[ -n "$east" ]] || die "agent-east isn't connected"
run_demo duplicate-agent
wait_until "agent-east-copy to take agent-east's paths" east_has_no_paths
shoot_dashboard duplicate "proxy/agents/$east"
# The agent list's first two rows: agent-east with no paths, over agent-east-copy with its six.
crop_shot duplicate duplicate-agents 783x351+33+471
run_demo duplicate-agent-stop
wait_healthy "nine healthy paths" 9

step "Three services discovered at runtime"
"$DEMO" discover >/dev/null
wait_healthy "three discovered paths" 12
wait_until "three 'disc' sources" has_discovered_sources 3
shoot_dashboard discovered proxy/paths
# The twelve paths' Path, Src, and Status columns: the three discovered ones tagged disc, the rest cfg.
excerpt_shot discovered discovered-rows 751x1284+56+620 138x1284+3113+620 154x1284+3735+620

step "An agent that goes silent, and its eviction"
west2="$(agent_id agent-west-2)"
[[ -n "$west2" ]] || die "agent-west-2 isn't connected"
run_demo agent-freeze
# Its direct dashboard's port, paused with it, never answers the screens page's check.
refuse "localhost:${DEMO_AGENT_WEST_2_DASHBOARD_PORT:-8097}"
wait_until "agent-west-2 to be idle for 16 seconds" page_has "$DASHBOARD_URL/agents/$west2" 'idle (1[6-9]|2[0-9])s'
shoot_dashboard evicting "proxy/agents/$west2"
# The detail's idle time and eviction countdown, the end of the line under its name, over its Recent scrapes' first
# seven rows, their time, path, and status: its path's 499s and the shared path's 503s, and the 200s before them.
crop_shot evicting evicting-countdown 811x102+2639+470
excerpt_shot evicting evicting-scrapes 757x832+838+892 148x832+1757+892
stack_shot evicting-rows evicting-countdown evicting-scrapes
wait_until "the proxy to evict agent-west-2" page_has "$DASHBOARD_URL/paths" '<span class="crit">[0-9]+ departed</span>'
sleep 4
shoot_dashboard evicted proxy/paths
# The twelve paths' Path and Agent(s) columns: agent-west-2's own path gone, and agent-west-1 alone on shipping's.
excerpt_shot evicted evicted-rows 751x1284+56+620 436x1284+968+620
# Thawed, as the tour has the reader do before its next part.
run_demo agent-thaw
refuse
wait_until "agent-west-2 to reconnect" west2_connected

step "A contractor's agent refused another team's path"
run_demo rogue-agent
wait_until "the proxy to refuse agent-rogue's payments path" \
  page_has "$DASHBOARD_URL/activity?q=agent-rogue" 'not authorized to register path /payments_metrics'
shoot_dashboard activity "proxy/activity?q=agent-rogue"
# Its three events' Event, Identity, and Path columns, the refusal among them.
excerpt_shot activity activity-rows 273x319+425+717 275x319+1315+717 479x319+1742+717
shoot layout-activity "$DASHBOARD_URL/activity?q=agent-rogue"
# The same refusal on agent-rogue's relayed dashboard, as the screens page shows it, with the path selected, so the
# shot shows the proxy's reason.
wait_until "agent-rogue's direct dashboard to show its payments path refused" rogue_payments_refused
shoot_relayed agent-rogue shoot_dashboard agent agent-rogue/paths/payments_metrics
# Its path list: /contractor_metrics scraped, and /payments_metrics refused.
crop_shot agent agent-paths 783x461+33+620
run_demo rogue-agent-stop

# After every other scene of the proxy's dashboard, since stopping the proxy starts its histories over, and before the
# login's, which restarts it anyway. agent-east's Activity view then holds what the scenes before did to it: the
# proxy recreated, its paths taken over by its copy and taken back, and the services discovered.
step "agent-east's direct dashboard, with its proxy and without it"
shoot agent-settings "$EAST_DASHBOARD_URL/settings"
run_demo proxy-down
wait_until "agent-east's connection to fail" east_failing
wait_until "agent-east's Activity view to list the failed connect" east_connect_failed
shoot agent-connection "$EAST_DASHBOARD_URL/connection"
shoot agent-activity "$EAST_DASHBOARD_URL/activity"
run_demo proxy-up
wait_until "agent-east to reconnect" east_connected

# Last, since turning the login on and off restarts the proxy, which starts the dashboard's histories over. The login
# page needs no session, and loads nothing, so it's captured as any other page is.
step "The dashboard's login page"
run_demo login
shoot login "$DASHBOARD_URL/login"
run_demo login-off

write_webp agents paths paths-rows layout-agents layout-paths layout-paths-top layout-paths-rows layout-settings \
  outage outage-rows grafana grafana-rows screens duplicate duplicate-agents discovered discovered-rows evicting \
  evicting-rows evicted evicted-rows activity activity-rows layout-activity agent agent-paths agent-settings \
  agent-connection agent-activity login
step "Done; the demo is back to normal"
