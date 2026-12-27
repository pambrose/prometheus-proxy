# shellcheck shell=bash
# shellcheck disable=SC2153,SC2154 # DEMO_DIR, OUT_DIR, SCREENS_URL, PROMETHEUS_URL, and DASHBOARD_URL are a script's
# The code the demos' screenshot scripts, demos/*/bin/screenshots.sh, share, which each sources once it has set
# DEMO_DIR, its demo's directory: finding Chrome, capturing a page in headless Chrome in both themes, waiting for a
# scene's state, running the demo's commands, reading the proxy dashboard's agent rows, and writing the shots to the
# website as lossless WebP. bin/screenshots-all.sh, which runs them all at once, sources it too, and so does each
# demo's make screenshots, to check the tools before any demo starts.
# What's left in each script is its demo's own: its URLs, its scenes and the checks they wait on, and how it puts the
# demo back. Change a shared step here, for every demo, rather than in a script: the copies each script once had drifted
# apart.
#
# A script sets, before the functions that read them run:
#   OUT_DIR             where write_webp writes, a directory under website/prometheus-proxy/docs/images/
#   SCREENS_URL         the proxy's screens page, which shoot_screens opens
#   PROMETHEUS_URL      the demo's Prometheus, which prometheus_has asks
#   DASHBOARD_URL       the proxy's dashboard, where agent_row finds an agent unless it's given another
#   SKIP_PATHLESS_ROWS  1 for agent_row to pass over an agent's row that lists no paths
# and may define restore, which the exit trap start_shots sets runs, to put the demo back when the script ends or
# fails.
#
# One setting, from the environment, beside a script's own:
#   WAIT_SECS=<n>  how long each wait for the demo to reach a scene's state may take before the script fails
#                  (default 150)

# This file is in the repository's bin/.
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

WAIT_SECS="${WAIT_SECS:-150}"

# Every curl a script runs gives up after 10 seconds, as a demo.sh's does (bin/demo-lib.sh), so a port that takes a
# connection and never answers, as a paused container's does, fails one try of a wait rather than hanging it, and the
# run. A curl given its own --max-time keeps that.
curl() { command curl --max-time 10 "$@"; }

# Every screenshot is a whole browser window, 16:10, WIDTH x HEIGHT in CSS pixels, rather than a strip cut to its
# content, so each fills the same space on the website's page and in the lightbox that opens it full size. A page that
# needs more room is taken in a wider window of the same shape, WIDE_WIDTH x WIDE_HEIGHT: the screens page, where Split
# gives each pane half the window, and a dashboard table wider than WIDTH, which would scroll and lose its right edge.
# THEMES are the themes each is taken in.
WIDTH=1280
HEIGHT=800
WIDE_WIDTH=1680
WIDE_HEIGHT=1050
THEMES=(dark light)
# SCALE is the pixel density each is taken at, device pixels to the CSS pixel: at 3, the website's lightbox, which
# opens a screenshot at up to one and a half times its window's size, has a pixel for each of a Retina screen's
# (website/prometheus-proxy/docs/javascripts/screenshots.js), so its text stays sharp.
SCALE=3

# A screenshot's file name in a theme: the dark one keeps the plain name.
named() { if [[ "$2" == dark ]]; then echo "$1"; else echo "$1-$2"; fi; }

die() {
  echo "Error: $*" >&2
  exit 1
}
step() { printf '\033[1m%s\033[0m\n' "$*"; }

# Takes each port saved in the demo's docker/.env that the environment doesn't set, as demo.sh does, so the URLs a
# script builds match what compose publishes. demo.sh's up saves there the host ports moved with the *_PORT variables;
# a variable set on the command line wins, and up saves it in turn. It reads a line as compose does, and as
# bin/demo-lib.sh's load_saved_ports does: perhaps after export, the number perhaps quoted, perhaps with a comment after
# it. A line that names a port but gives it no number fails, rather than point a capture at a port compose doesn't
# publish.
load_saved_ports() {
  local file="$DEMO_DIR/docker/.env" line name
  local named='^[[:space:]]*(export[[:space:]]+)?([A-Z0-9_]+_PORT)[[:space:]]*='
  local port="${named}[[:space:]]*[\"']?([0-9]+)[\"']?[[:space:]]*(#.*)?\$"
  [[ -f "$file" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ "$line" =~ $named ]] || continue
    name="${BASH_REMATCH[2]}"
    [[ "$line" =~ $port ]] ||
      die "$file gives $name no port number: '$line'. Fix the line, or delete it to go back to the default port"
    [[ -n "${!name:-}" ]] || export "$name=${BASH_REMATCH[3]}"
  done <"$file"
}

# The flags every headless Chrome the scripts start takes: a capture's (capture) and a page held open (hold_relay).
CHROME_FLAGS=(--headless=new --disable-gpu --no-first-run --no-default-browser-check)

# Chrome or Chromium: the one CHROME names, or else the first of the usual paths and names that's there. Each is an
# executable file by its path, or a program on the PATH by its name; type -P takes neither a directory, such as the
# .app bundle around macOS's Chrome, nor a function. A CHROME that names neither fails, rather than be passed over
# without a word for another Chrome, or for none.
find_chrome() {
  local candidate
  if [[ -n "${CHROME:-}" ]]; then
    type -P "$CHROME" >/dev/null 2>&1 ||
      die "CHROME is '$CHROME', which is neither an executable file nor a program on the PATH"
    echo "$CHROME"
    return
  fi
  for candidate in "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
    google-chrome google-chrome-stable chromium chromium-browser; do
    if type -P "$candidate" >/dev/null 2>&1; then
      echo "$candidate"
      return
    fi
  done
  die "Chrome or Chromium not found; set CHROME to its path"
}

# Whether any of these URLs answers.
answers() {
  local url
  for url in "$@"; do
    curl -fsS -o /dev/null "$url" 2>/dev/null && return 0
  done
  return 1
}

# Checks the tools every script needs, a WAIT_SECS it can use, Chrome, whose path it sets CHROME_BIN to, ImageMagick 7,
# and cwebp. find_chrome fails in a subshell, which only ends this one under set -e, so the exit is spelled out for a
# caller without it, as each demo's make screenshots is.
check_tools() {
  [[ "$WAIT_SECS" =~ ^[1-9][0-9]*$ ]] || die "WAIT_SECS must be a whole number of seconds above 0, not '$WAIT_SECS'"
  CHROME_BIN="$(find_chrome)" || exit 1
  command -v magick >/dev/null 2>&1 || die "ImageMagick 7 ('magick') is not on the PATH"
  command -v cwebp >/dev/null 2>&1 || die "cwebp is not on the PATH"
}

# Checks the tools, and the demo, which answers at one of these URLs; then makes the work directory the shots are taken
# into, and sets the exit trap. start_shots <url>...
#
# The work directory is in the repository's build/screenshots/, beside bin/screenshots-all.sh's logs, not in mktemp's
# $TMPDIR: on Ubuntu, Chromium is a snap, whose /tmp is its own, so it couldn't write a shot into a directory there, and
# every capture failed. A snap may write in the home directory, where a checkout usually is.
start_shots() {
  check_tools
  answers "$@" || die "the demo isn't running at $1; start it with 'make up-local' in ${DEMO_DIR#"$REPO_DIR"/}"
  mkdir -p "$REPO_DIR/build/screenshots"
  WORK="$(mktemp -d "$REPO_DIR/build/screenshots/${DEMO_DIR##*/}.XXXXXX")"
  trap finish EXIT
}

# The exit trap: a capture's Chrome, should the script be ending in one, as on an interrupt, stops; then the script's
# restore runs, where it defines one, a page hold_relay keeps open closes, and the work directory goes, with the Chrome
# profiles in it.
finish() {
  stop_capture
  if declare -F restore >/dev/null; then
    restore
  fi
  release_relay
  rm -rf "$WORK"
}

# Runs a command of the demo's demo.sh with its output, docker compose's lines among it, in a log in WORK rather than on
# the terminal, where it would bury the script's steps. One that fails prints the log, demo.sh's reason with it, and
# fails in turn, so a scene that can't be played ends the run saying why, rather than just after its heading; a restore,
# which keeps going past a command that fails, prints the reason too. run_demo <command> [argument]...
run_demo() {
  local log="$WORK/demo.log"
  "$DEMO_DIR/demo.sh" "$@" >"$log" 2>&1 && return 0
  cat "$log" >&2
  echo "Error: ./demo.sh $* failed" >&2
  return 1
}

# Waits until a command succeeds, checking every 2 seconds, or fails after WAIT_SECS with what it was waiting for. A
# check may set UNMET to what it last found missing, which the failure adds.
wait_until() {
  local what="$1" deadline=$((SECONDS + WAIT_SECS))
  shift
  UNMET=""
  until "$@"; do
    ((SECONDS < deadline)) ||
      die "timed out after ${WAIT_SECS}s waiting for $what${UNMET:+: $UNMET}; WAIT_SECS raises the limit"
    sleep 2
  done
}

# Waits until Grafana's graphs have some history, for WAIT_SECS or for a limit of its own, whichever is longer, or not
# at all with SKIP_HISTORY_WAIT=1, exactly, whose shots show short graphs:
# wait_for_history <step> <limit> <what> <check>...
wait_for_history() {
  local limit=$((WAIT_SECS > $2 ? WAIT_SECS : $2))
  if [[ "${SKIP_HISTORY_WAIT:-}" == 1 ]]; then
    step "Skipping the wait for Grafana's graphs to have some history (SKIP_HISTORY_WAIT=1): the shots are for" \
      "checking a change, not for the site"
    return
  fi
  step "$1"
  WAIT_SECS=$limit wait_until "${@:3}"
}

# Waits this many seconds, so a graph or a countdown can move: wait_until with a check that passes once they're up.
elapsed_since() { ((SECONDS >= $1)); }
wait_secs() {
  local until=$((SECONDS + $1))
  wait_until "$1 seconds to pass" elapsed_since "$until"
}

# Whether a page, by URL, matches an extended regex. The page is taken whole before grep reads it: grep -q stops at its
# match, and under pipefail a curl it cut off would fail the check.
page_has() {
  local body
  body="$(curl -fsS "$1" 2>/dev/null)" || return 1
  grep -Eq "$2" <<<"$body"
}

# Whether a PromQL query to the demo's Prometheus returns a result.
prometheus_has() {
  local body
  body="$(curl -fsS -G "$PROMETHEUS_URL/api/v1/query" --data-urlencode "query=$1" 2>/dev/null)" || return 1
  grep -q '"value"' <<<"$body"
}

# The agent list's row for the connected agent with this name, on the proxy dashboard at a base URL (DASHBOARD_URL
# unless given): its start tag, or nothing. The row carries the agent's id, name, and path count as data attributes
# (agentListInner in ProxyDashboardHtml.kt), which the checks read: they matched the row's text before, and every change
# to how the row looks, a tag, an LED, or a word, broke one. The name's closing quote keeps agent-east from matching
# agent-east-copy, and the proxy escapes every value, so no ">" ends a tag early. With SKIP_PATHLESS_ROWS=1, a row that
# lists no paths is passed over, for a demo where an agent's old connection stays listed, with none, beside its new one.
agent_row() {
  local html rows
  html="$(curl -fsS "${2:-$DASHBOARD_URL}" 2>/dev/null)" || return 0
  rows="$(grep -Eo '<[a-z]+ [^>]*data-agent-name="[^"]*"[^>]*>' <<<"$html" | grep -F "data-agent-name=\"$1\"" || true)"
  if [[ "${SKIP_PATHLESS_ROWS:-}" == 1 ]]; then
    rows="$(grep -vF 'data-path-count="0"' <<<"$rows" || true)"
  fi
  head -1 <<<"$rows"
}

# An attribute's value in a start tag, or nothing.
attr() { sed -nE "s/.* $1=\"([^\"]*)\".*/\1/p" <<<"$2"; }

# The id of the connected agent with this name, on the proxy dashboard at a base URL (DASHBOARD_URL unless given), or
# nothing.
agent_id() { attr data-agent "$(agent_row "$@")"; }

# Whether the connected agent with this name serves this many paths.
serves_paths() { [[ "$(attr data-path-count "$(agent_row "$1")")" == "$2" ]]; }

# Whether an agent's detail page, by URL, counts at least this many recent scrapes: enough rows to fill the window.
# The count is data on the detail's Recent scrapes header (detailInner in ProxyDashboardHtml.kt).
has_scrapes() {
  local count
  count="$(curl -fsS "$1" 2>/dev/null | grep -Eo 'data-scrape-count="[0-9]+"' | grep -Eo '[0-9]+' | head -1)"
  [[ -n "$count" ]] && ((count >= $2))
}

# An agent's dashboard as the proxy shows it, through the agent's connection (proxy.dashboard.agentScreens): its page's
# address, from the proxy's agent list, by the id a link names the agent's tab by, its name's (the list's alias). Only a
# connected launch's: the list also names, for a while, the launches of agents that left, as after a restart. Empty
# while no agent of that name is connected. relay_url <alias>
relay_url() {
  local path
  path="$(curl -fsS "$DASHBOARD_URL/agent-screens" 2>/dev/null |
    grep -oE "\"alias\":\"$1\",\"url\":\"[^\"]+\",\"up\":(true|false),\"connected\":true" | tail -1 |
    sed -E 's/.*"url":"([^"]+)".*/\1/')" || true
  [[ -z "$path" ]] || echo "${DASHBOARD_URL%/dashboard}$path"
}

# Whether the proxy's agent list has a connected agent whose tab the alias names. relay_listed <alias>
relay_listed() { [[ -n "$(relay_url "$1")" ]]; }

# Whether the proxy draws an agent's page, at its relay_url, from the agent's state, rather than as its waiting page.
relay_has_state() {
  local html
  html="$(curl -fsS "$1" 2>/dev/null)" && [[ -n "$html" && "$html" != *"Waiting for the agent"* ]]
}

# Keeps an agent's dashboard, as the proxy shows it, open in a headless Chrome of its own until release_relay, and waits
# until the proxy holds the agent's state, which it keeps only while a page of the agent is open. A screens-page shot of
# an agent's tab opens its frame under virtual time, which skips past the state's coming over the frame's WebSocket, so
# without one the frame shows its waiting page; with one, the frame's first draw is the agent's state. An agent that's
# reconnecting is waited for, and its launch keeps the page's address. One at a time. hold_relay <alias>
RELAY_PID=""
RELAY_PROFILE=""
hold_relay() {
  local url
  wait_until "the proxy to list $1's tab" relay_listed "$1"
  url="$(relay_url "$1")"
  RELAY_PROFILE="$(mktemp -d "$WORK/relay-profile.XXXXXX")"
  "$CHROME_BIN" "${CHROME_FLAGS[@]}" --user-data-dir="$RELAY_PROFILE" --remote-debugging-port=0 "$url" >/dev/null 2>&1 &
  RELAY_PID=$!
  wait_until "the proxy to hold $1's state, with a page of it open" relay_has_state "$url"
}

# Closes the page hold_relay keeps open, if any: watchdog sends its Chrome a TERM at once, and a KILL 5 seconds on if it
# hasn't gone, since a Chrome can lose a TERM that comes while it's still starting, as the exit trap's can on an
# interrupt just after hold_relay starts it, and a wait for it with no limit held the run up for ever. The watchdog is
# disowned, as within's is, and stopped once Chrome has gone, before its KILL could reach a process given the id since.
release_relay() {
  local stopper
  [[ -n "$RELAY_PID" ]] || return 0
  watchdog "$RELAY_PID" 0 "$WORK/relay.stopped" </dev/null >/dev/null 2>&1 &
  stopper=$!
  disown "$stopper"
  wait "$RELAY_PID" 2>/dev/null || true
  kill -KILL "$stopper" 2>/dev/null || true
  rm -rf "$RELAY_PROFILE"
  RELAY_PID=""
}

# Runs a shot of an agent's tab, a shoot command and its arguments, with the agent's page held open (hold_relay).
# shoot_relayed <alias> <command> [argument]...
shoot_relayed() {
  hold_relay "$1"
  shift
  "$@"
  release_relay
}

# The addresses, each a host:port, that captures find refusing connections, for a screen whose container is paused.
# The screens page checks each screen with a request it gives up on after a few seconds, but a paused container's port
# takes the connection and never answers, and virtual time doesn't pass while a request is pending, so the check never
# gives up and the capture never ends. Refused, the check fails at once, and the screen shows as not answering, as it
# does in a browser once the check gives up. refuse <host:port>...; refuse with none clears them.
REFUSED_RULES=""
refuse() {
  local address
  REFUSED_RULES=""
  for address in "$@"; do REFUSED_RULES+="${REFUSED_RULES:+, }MAP $address 127.0.0.1:1"; done
}

# Captures a page, by URL, to a PNG, in a theme, at SCALE: the dashboards, the screens page, Prometheus, and the demos'
# apps follow the browser's preferred color scheme. The timing is the virtual time the page gets to load and run, in
# milliseconds, 3000 unless given (Grafana, which renders after loading its data, takes 28000), or Chrome's
# --timeout=<ms>, real time, for a page waiting on something virtual time skips past, such as a WebSocket's answer. The
# window is WIDTH x HEIGHT CSS pixels unless given. capture <url> <png> <theme> [timing] [width] [height]
#
# Chrome runs at most CAPTURE_SECS (within), with its profile in WORK, which finish removes whatever ends the script.
# Whether it wrote the shot decides whether the capture worked, its exit status aside, and an old shot is removed
# first, so a retake that fails isn't taken for one that worked; a capture that fails says so, after the last lines
# Chrome printed, which may say why.
CAPTURE_SECS=120
capture() {
  local url="$1" png="$2" theme="$3" timing="${4:-3000}" width="${5:-$WIDTH}" height="${6:-$HEIGHT}" scheme=0 profile
  local status=0
  [[ "$timing" == --* ]] || timing="--virtual-time-budget=$timing"
  [[ "$theme" == dark ]] || scheme=1
  profile="$(mktemp -d "$WORK/profile.XXXXXX")"
  rm -f "$png"
  within "$CAPTURE_SECS" "$WORK/chrome.log" "$CHROME_BIN" "${CHROME_FLAGS[@]}" --hide-scrollbars \
    --user-data-dir="$profile" --force-device-scale-factor="$SCALE" --blink-settings=preferredColorScheme=$scheme \
    ${REFUSED_RULES:+"--host-resolver-rules=$REFUSED_RULES"} \
    --window-size="$width,$height" "$timing" --screenshot="$png" "$url" || status=$?
  rm -rf "$profile"
  if ((status == 124)); then
    capture_failed "Chrome took more than ${CAPTURE_SECS}s to capture $url, and was stopped"
  fi
  [[ -s "$png" ]] || capture_failed "Chrome wrote no screenshot for $url, and exited with status $status"
}

# Fails a capture, after the last lines Chrome printed: capture_failed <why>
capture_failed() {
  echo "Chrome's last lines:" >&2
  tail -n 10 "$WORK/chrome.log" >&2
  die "$1"
}

# The command within runs, and its watchdog, while they run, for finish to stop.
RUNNING_PID=""
WATCHDOG_PID=""

# Runs a command, its output to a log, and waits for it, stopping it once it has run this many seconds, as timeout(1),
# which macOS doesn't have, would: a page that never finishes loading, such as one whose request a port takes and never
# answers, which virtual time doesn't pass while it waits on, held a capture, and the run, for ever. Its status is the
# command's, or 124, timeout's, for one it stopped. The command runs in the background, where it ignores the interrupt
# a Ctrl-C sends, so finish stops it. The log is the command's alone: a redirection of this function's output would
# hold while the exit trap runs, should a TERM end the script during the wait, and take finish's output into the log.
# The watchdog is disowned, so its end, a KILL once the command is done, isn't reported.
# within <seconds> <log> <command> [argument]...
within() {
  local secs="$1" log="$2" mark="$2.stopped" status=0
  shift 2
  rm -f "$mark"
  "$@" >"$log" 2>&1 &
  RUNNING_PID=$!
  watchdog "$RUNNING_PID" "$secs" "$mark" </dev/null >/dev/null 2>&1 &
  WATCHDOG_PID=$!
  disown "$WATCHDOG_PID"
  wait "$RUNNING_PID" || status=$?
  RUNNING_PID=""
  stop_watchdog
  [[ ! -e "$mark" ]] || return 124
  return "$status"
}

# Stops a process, by its id, once this many seconds have passed, leaving a mark, a file, for within first: TERM, then
# KILL 5 seconds on if it's still running. It sleeps a second at a time, so the sleep a KILL of it leaves runs on for a
# second at most. watchdog <pid> <seconds> <mark>
watchdog() {
  local i
  for ((i = 0; i < $2; i++)); do sleep 1; done
  : >"$3"
  kill -TERM "$1" 2>/dev/null || return 0
  for ((i = 0; i < 5; i++)); do sleep 1; done
  kill -KILL "$1" 2>/dev/null || true
}

# Stops within's watchdog, if one runs, with KILL, which nothing can catch or lose.
stop_watchdog() {
  [[ -n "$WATCHDOG_PID" ]] || return 0
  kill -KILL "$WATCHDOG_PID" 2>/dev/null || true
  WATCHDOG_PID=""
}

# Stops the command within runs, if one runs, as the script ends, and its watchdog: the command with KILL, since
# Chrome's profile is about to go. It's waited for by its id: a wait with none would wait for hold_relay's Chrome.
stop_capture() {
  if [[ -n "$RUNNING_PID" ]]; then
    kill -KILL "$RUNNING_PID" 2>/dev/null || true
    wait "$RUNNING_PID" 2>/dev/null || true
    RUNNING_PID=""
  fi
  stop_watchdog
}

# A page in each theme, a whole WIDTH x HEIGHT window, by URL. The timing is capture's. shoot <name> <url> [timing]
shoot() {
  local name="$1" url="$2" timing="${3:-}" theme
  for theme in "${THEMES[@]}"; do
    capture "$url" "$WORK/$(named "$name" "$theme").png" "$theme" "$timing"
  done
}

# A page in each theme, a whole WIDE_WIDTH x WIDE_HEIGHT window, by a URL in which a {theme} becomes the theme's name.
# The timing is capture's. shoot_wide <name> <url> [timing]
shoot_wide() {
  local name="$1" url="$2" timing="${3:-}" theme
  for theme in "${THEMES[@]}"; do
    capture "${url//\{theme\}/$theme}" "$WORK/$(named "$name" "$theme").png" "$theme" "$timing" \
      "$WIDE_WIDTH" "$WIDE_HEIGHT"
  done
}

# The proxy's screens page in each theme, opened on a link (its part after the #), a whole WIDE_WIDTH x WIDE_HEIGHT
# window. A {theme} in the link becomes the theme's name, for a Grafana pane (grafana_pane). The timing is capture's,
# Grafana's 28000 unless given. shoot_screens <name> <link> [timing]
shoot_screens() { shoot_wide "$1" "$SCREENS_URL#$2" "${3:-28000}"; }

# A screens link's Grafana pane: a dashboard, by its uid, in kiosk mode, over the last while, in the theme being shot,
# which Grafana doesn't take from the browser: grafana_pane <uid> <window>, as grafana_pane bakery 5m.
#
# Its refresh is longer than the virtual time shoot_screens gives it, so its panels are drawn once. That time passes in
# a second or so, and with the demos' dashboards' refresh, every 5 seconds, the last draw would end 10 seconds after
# Prometheus's last scrape, where every graph of a rate falls, and the panels' numbers with it. Nor can that time be
# much shorter: no later draw makes up for a graph Chrome hasn't painted when it takes the shot, which with 15 seconds
# left one blank in a quarter of the shots, and with 28 in none of 40.
grafana_pane() { echo "grafana/d/$1?orgId=1&kiosk&from=now-$2&to=now&refresh=30s&theme={theme}"; }

# Cuts a region out of a shot, in every theme, as a shot of its own, for a page that shows only part of a capture at a
# size its text can be read at. The region is in the capture's pixels, WxH+X+Y. crop_shot <name> <new name> <region>
crop_shot() {
  local theme
  for theme in "${THEMES[@]}"; do
    magick "$WORK/$(named "$1" "$theme").png" -crop "$3" +repage "$WORK/$(named "$2" "$theme").png"
  done
}

# Cuts regions out of a shot, in every theme, and sets them side by side as a shot of its own, for a page that shows a
# table's chosen columns, narrower than the table, at a size a phone's column can read. Each region is in the capture's
# pixels, WxH+X+Y, all of one height and Y, each with the column's own margins, so the rows' rules join across.
# excerpt_shot <name> <new name> <region>...
excerpt_shot() {
  local name="$1" new="$2" theme region
  shift 2
  for theme in "${THEMES[@]}"; do
    local pieces=()
    for region in "$@"; do
      pieces+=("(" "$WORK/$(named "$name" "$theme").png" -crop "$region" +repage ")")
    done
    magick "${pieces[@]}" +append "$WORK/$(named "$new" "$theme").png"
  done
}

# Sets shots one above another, in every theme, as a shot of its own, for a page that shows parts of a capture that sit
# apart in it, as a line of an agent's detail over its table's rows, at a size a phone's column can read. Each is cut
# first, with crop_shot or excerpt_shot, and set at the left; one narrower than the widest is filled out on its right
# with its own ground, the color of its top right corner, so the widest should be the one with rules across it, which
# a fill would stop short. stack_shot <new name> <name>...
stack_shot() {
  local new="$1" theme name png width widest ground
  shift
  for theme in "${THEMES[@]}"; do
    local pieces=()
    widest=0
    for name in "$@"; do
      width="$(magick identify -format '%w' "$WORK/$(named "$name" "$theme").png")"
      if ((width > widest)); then widest="$width"; fi
    done
    for name in "$@"; do
      png="$WORK/$(named "$name" "$theme").png"
      ground="$(magick "$png" -format '%[pixel:p{w-1,0}]' info:)"
      pieces+=("(" "$png" -background "$ground" -gravity west -extent "${widest}x%[h]" ")")
    done
    magick "${pieces[@]}" -append "$WORK/$(named "$new" "$theme").png"
  done
}

# Writes a shot, by its file name with no extension, to OUT_DIR as lossless WebP, and lists it with its size in
# pixels.
webp() {
  cwebp -quiet -lossless -z 9 "$WORK/$1.png" -o "$OUT_DIR/$1.webp"
  printf '  %-34s %s\n' "$1.webp" "$(magick identify -format '%wx%h' "$WORK/$1.png")"
}

# Writes the shots, by name, each in every theme, to OUT_DIR as lossless WebP. write_webp <name>...
write_webp() {
  local name theme
  step "Writing WebP to ${OUT_DIR#"$REPO_DIR"/}"
  mkdir -p "$OUT_DIR"
  for name in "$@"; do
    for theme in "${THEMES[@]}"; do
      webp "$(named "$name" "$theme")"
    done
  done
}
