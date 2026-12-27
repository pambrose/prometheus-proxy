#!/usr/bin/env bash
# Retakes the screenshots on the website's Rust Demo page (website/prometheus-proxy/docs/rust-demo.md) from the running
# demo, in headless Chrome at three times the pixel density in both themes, each a whole window, and writes them as
# lossless WebP to website/prometheus-proxy/docs/images/rust-demo/, <name>.webp in the dark theme and <name>-light.webp
# in the light one, which the page shows by the reader's theme:
#   machines  the screens page on Grafana's Vending Machines dashboard, as part 2 of the tour opens it
#   failover  the screens page on the standby's Paths view beside Grafana, once the machines have moved to the standby,
#             as part 4 opens it
# It sends the machines back to the primary when it finishes, or when it fails.
#
# `make screenshots`, in demos/rust, builds the demo from this checkout and starts it first, so the screenshots show the
# code as it is. Needs Chrome or Chromium (set CHROME to choose one), ImageMagick 7 (`magick`), and `cwebp`.
#
# Two settings, for running it again and again while checking a change; the defaults take the site's screenshots:
#   WAIT_SECS=<n>       how long each wait for the demo to reach the scene's state may take before the script fails
#                       (default 150)
#   SKIP_HISTORY_WAIT=1 skip the wait of up to six minutes, after a fresh start or a tour, for Grafana's graphs to have
#                       some history, and nothing of the tour in it; the shots then show short graphs, so it's for
#                       checking a change, not for the site
set -euo pipefail

# This script is in the demo's bin/, and the demo two levels below the repository root, whose bin/ holds the code the
# demos' screenshot scripts share.
DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source-path=SCRIPTDIR/../../.. source=bin/screenshots-lib.sh
source "$DEMO_DIR/../../bin/screenshots-lib.sh"
OUT_DIR="$REPO_DIR/website/prometheus-proxy/docs/images/rust-demo"

load_saved_ports
# The screens page is the standby's.
SCREENS_URL="http://localhost:${RUST_DEMO_STANDBY_DASHBOARD_PORT:-8895}/screens"
PROMETHEUS_URL="http://localhost:${RUST_DEMO_PROMETHEUS_PORT:-9890}"
STANDBY_URL="http://localhost:${RUST_DEMO_STANDBY_PORT:-8881}"

# The setting in the header beside WAIT_SECS, which the shared code reads. SKIP_HISTORY_WAIT takes exactly 1; any other
# value leaves the wait in.
SKIP_HISTORY_WAIT="${SKIP_HISTORY_WAIT:-}"

# The Vending Machines dashboard in kiosk mode, over the last five minutes but for 15 seconds: the capture's virtual
# time runs ahead of the clock, and past Prometheus's last scrape the sales would seem to fall. A {theme} becomes the
# theme's name: Grafana doesn't follow the browser's scheme.
GRAFANA_DASHBOARD="grafana/d/vending-machines?orgId=1&kiosk&from=now-5m&to=now-15s&theme={theme}"

# Puts the demo back when the script ends, or fails.
restore() { run_demo reset || true; }
start_shots "$STANDBY_URL/discovery"

# Whether every machine has been scraped through the primary for at least this many seconds, and nothing refused in the
# last five minutes, so the graphs have some history, with nothing of an earlier tour's thieves or failovers in it.
steady_for() {
  prometheus_has "count(sum_over_time(up{job=\"vending\",instance=\"proxy:8080\"}[${1}s]) * 5 >= $1 - 10) == 3" &&
    prometheus_has "(sum(increase(proxy_tls_handshake_failures_total[5m])) or vector(0))
      + (sum(increase(proxy_path_rejections_total[5m])) or vector(0)) == 0"
}

# Whether the standby has had every machine for 30 seconds, and Prometheus has scraped each through it all the while.
moved() {
  prometheus_has 'min_over_time(proxy_agent_map_size{job="prometheus-proxy-standby"}[30s]) == 3' &&
    prometheus_has 'count(sum_over_time(up{job="vending",instance="proxy-standby:8080"}[30s]) * 5 >= 20) == 3'
}

step "Sending the machines to the primary, if an earlier scenario left them on the standby"
run_demo reset
if [[ "$SKIP_HISTORY_WAIT" == 1 ]]; then
  step "Skipping the wait for Grafana's graphs to have some history (SKIP_HISTORY_WAIT=1): the shots are for" \
    "checking a change, not for the site"
else
  # Half a minute more than the graphs show, so the machines' move to the primary, or their start, is out of view.
  step "Waiting up to six minutes, until Grafana's five minutes of graphs show nothing but scrapes that worked"
  WAIT_SECS=$((WAIT_SECS > 390 ? WAIT_SECS : 390)) wait_until "five minutes of scrapes that all worked" steady_for 330
fi

step "The machines, in Grafana"
shoot_screens machines "$GRAFANA_DASHBOARD"

step "Stopping the primary proxy"
run_demo proxy-stop
wait_until "the machines to be scraped through the standby for 30 seconds" moved
shoot_screens failover "proxy/paths+$GRAFANA_DASHBOARD"

step "Sending the machines back to the primary"
run_demo reset

write_webp machines failover
step "Done; both proxies are running, and the machines are on the primary"
