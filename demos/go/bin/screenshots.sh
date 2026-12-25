#!/usr/bin/env bash
# Retakes the screenshots on the website's Go Demo page (website/prometheus-proxy/docs/go-demo.md) from the running
# demo, in headless Chrome at three times the pixel density in both themes, each a whole window, and writes them as
# lossless WebP to website/prometheus-proxy/docs/images/go-demo/, <name>.webp in the dark theme and <name>-light.webp in
# the light one, which the page shows by the reader's theme:
#   order-times  the screens page on Grafana's Food Trucks dashboard, with the pizza truck's order times as a heatmap,
#                as part 3 of the tour opens it
#   paths        the screens page on the proxy dashboard's Paths view, while the taco truck's fridge sensor is unplugged,
#                in part 5. The tour opens it beside Grafana, in a pane too narrow for the Status column, which has the
#                503s the shot is for.
# It fixes the sensor when it finishes, or when it fails.
#
# `make screenshots`, in demos/go, builds the demo from this checkout and starts it first, so the screenshots show the
# code as it is. Needs Chrome or Chromium (set CHROME to choose one), ImageMagick 7 (`magick`), and `cwebp`.
#
# Two settings, for running it again and again while checking a change; the defaults take the site's screenshots:
#   WAIT_SECS=<n>       how long each wait for the demo to reach the scene's state may take before the script fails
#                       (default 150)
#   SKIP_HISTORY_WAIT=1 skip the wait of a few minutes, after a fresh start, for Grafana's graphs to have some history;
#                       the shots then show short graphs, so it's for checking a change, not for the site
set -euo pipefail

# This script is in the demo's bin/, and the demo two levels below the repository root, whose bin/ holds the code the
# demos' screenshot scripts share.
DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source-path=SCRIPTDIR/../../.. source=bin/screenshots-lib.sh
source "$DEMO_DIR/../../bin/screenshots-lib.sh"
DEMO="$DEMO_DIR/demo.sh"
OUT_DIR="$REPO_DIR/website/prometheus-proxy/docs/images/go-demo"

load_saved_ports
SCREENS_URL="http://localhost:${GO_DEMO_DASHBOARD_PORT:-8794}/screens"
PROMETHEUS_URL="http://localhost:${GO_DEMO_PROMETHEUS_PORT:-9790}"
PROXY_URL="http://localhost:${GO_DEMO_PROXY_PORT:-8780}"

# The setting in the header beside WAIT_SECS, which the shared code reads. SKIP_HISTORY_WAIT takes exactly 1; any other
# value leaves the wait in.
SKIP_HISTORY_WAIT="${SKIP_HISTORY_WAIT:-}"

# Puts the demo back when the script ends, or fails.
restore() { "$DEMO" reset >/dev/null 2>&1 || true; }
start_shots "$PROXY_URL/discovery"

# Whether every path has been up for at least this many seconds, so Grafana's graphs have some history, and none of an
# earlier run's faults or outages.
steady_for() {
  prometheus_has "count(sum_over_time(up{job=~\"truck|fridge\"}[${1}s]) * 5 >= $1 - 10) == 6"
}

# Whether the taco truck's fridge's last scrapes, for 20 seconds, all failed, while its orders' didn't.
fridge_down() {
  prometheus_has 'max_over_time(up{job="fridge",truck="taco"}[20s]) == 0' &&
    prometheus_has 'min_over_time(up{job="truck",truck="taco"}[20s]) == 1'
}

step "Starting Squid and fixing the sensor, if an earlier scenario left either as it was"
run_demo reset
if [[ "$SKIP_HISTORY_WAIT" == 1 ]]; then
  step "Skipping the wait for Grafana's graphs to have some history (SKIP_HISTORY_WAIT=1): the shots are for" \
    "checking a change, not for the site"
else
  step "Waiting up to five minutes so Grafana's graphs have five minutes of history: the demo was just started"
  WAIT_SECS=$((WAIT_SECS > 330 ? WAIT_SECS : 330)) wait_until "five minutes of scrapes that all worked" steady_for 300
fi

step "The pizza truck's order times, as a heatmap"
shoot_screens order-times "grafana/d/food-trucks?orgId=1&kiosk&from=now-5m&to=now&theme={theme}"

step "Unplugging the taco truck's fridge sensor"
run_demo fridge panic
wait_until "the taco truck's fridge's scrapes to fail for 20 seconds" fridge_down
shoot_screens paths-window proxy/paths 8000
# The window down to a little below its six rows, in the capture's pixels, three to each of the page's
crop_shot paths-window paths 5040x1320+0+0

step "Fixing the sensor"
run_demo fridge fix

write_webp order-times paths
step "Done; Squid is running, and the fridges' sensors work"
