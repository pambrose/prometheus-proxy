#!/usr/bin/env bash
# Retakes every demo's website screenshots at once: the root Makefile's `make screenshots`. Each demo's own `make
# screenshots`, one after another, took about 38 minutes, most of it waiting, for uptimes to read in minutes, for
# Grafana's graphs to fill, and for each scene's state.
#
# It starts the demos built from this checkout one at a time, as each one's `make up-local` does, since they share the
# proxy and agent images' :local tags and this checkout's Gradle build, and runs a demo's bin/screenshots.sh in the
# background as soon as the demo is up, so the demos still starting overlap the ones taking their shots, and every
# demo's shots run together. Each demo's output, its start's and its shots', goes to a log of its own,
# LOG_DIR/<demo>.log, which the start's also prints. A demo that fails to start, or whose shots fail, doesn't stop the
# rest: the run fails at the end, naming each one and its log. An interrupt stops every demo's shots, whose scripts put
# their demos back as they end. The demos keep running afterwards, as after a demo's own `make screenshots`, and
# `make demos-down` stops them all.
#
# Settings, from the environment:
#   DEMOS="<demo> ..."  the demos, directories under demos/ with a bin/screenshots.sh, started in this order; the root
#                       Makefile passes its DEMOS, which `make screenshots DEMOS="nginx ktor"` narrows
#   MAKE                the make that runs each demo's Makefile (default make)
#   LOG_DIR             where the demos' logs go (default build/screenshots)
# Each demo's script reads its own settings from the environment too, WAIT_SECS, SKIP_UPTIME_WAIT, and
# SKIP_HISTORY_WAIT among them, as does its demo.sh, the *_PORT variables that move its ports.
set -euo pipefail

# shellcheck source-path=SCRIPTDIR/.. source=bin/screenshots-lib.sh
source "$(dirname "${BASH_SOURCE[0]}")/screenshots-lib.sh"

read -r -a demos <<<"${DEMOS:-}"
((${#demos[@]})) || die "DEMOS names no demo; run make screenshots in the repository's root, which gives its own"
MAKE="${MAKE:-make}"
LOG_DIR="${LOG_DIR:-$REPO_DIR/build/screenshots}"

for demo in "${demos[@]}"; do
  [[ -x "$REPO_DIR/demos/$demo/bin/screenshots.sh" ]] || die "demos/$demo has no bin/screenshots.sh"
done
# The tools every demo's shots need, checked before the first demo starts rather than once the last has.
check_tools
mkdir -p "$LOG_DIR"

# A number of seconds as minutes and seconds, such as 7m05s.
duration() { printf '%dm%02ds' $(($1 / 60)) $(($1 % 60)); }

# A demo's log, as the run names it: from the repository's root, where it's under it.
log_of() { echo "${LOG_DIR#"$REPO_DIR"/}/$1.log"; }

# The demos taking their shots, each one's bin/screenshots.sh, by its process id, which is its process group's too, and
# when it began; and what failed.
shooting=()
pids=()
began=()
failed=()

# Starts a started demo's bin/screenshots.sh in the background, from its directory as its make screenshots does, adding
# its output to the demo's log: in a process group of its own, which stop_shots stops whole, and with no terminal to
# read, as a background job without job control has. shoot_demo <demo>
shoot_demo() {
  set -m
  (cd "$REPO_DIR/demos/$1" && exec ./bin/screenshots.sh) </dev/null >>"$LOG_DIR/$1.log" 2>&1 &
  set +m
  shooting+=("$1")
  pids+=("$!")
  began+=("$SECONDS")
}

# Waits for every demo's shots, saying how each ended as it does: bash 3.2, macOS's, has no wait -n, so it looks every
# second for the scripts that have ended.
wait_for_shots() {
  local i status took running=() left
  for i in "${!pids[@]}"; do running+=("$i"); done
  while ((${#running[@]})); do
    left=()
    for i in "${running[@]}"; do
      if kill -0 "${pids[$i]}" 2>/dev/null; then
        left+=("$i")
        continue
      fi
      status=0
      wait "${pids[$i]}" || status=$?
      took="$(duration $((SECONDS - began[i])))"
      if ((status == 0)); then
        printf '  %s took its screenshots in %s\n' "${shooting[$i]}" "$took"
      else
        printf '  %s failed after %s, with exit status %d\n' "${shooting[$i]}" "$took" "$status"
        failed+=("${shooting[$i]}'s screenshots failed; see $(log_of "${shooting[$i]}")")
      fi
    done
    running=(${left[@]+"${left[@]}"})
    ((${#running[@]} == 0)) || sleep 1
  done
}

# An interrupt stops every demo's shots: each demo's process group gets the TERM, Chrome and the waits included, and
# the run waits while each script's exit trap puts its demo back.
stop_shots() {
  local pid
  trap - INT TERM
  for pid in ${pids[@]+"${pids[@]}"}; do
    kill -TERM -- "-$pid" 2>/dev/null || true
  done
  wait 2>/dev/null || true
  exit 130
}
trap stop_shots INT TERM

start=$SECONDS
for demo in "${demos[@]}"; do
  : >"$LOG_DIR/$demo.log"
  step "Starting demos/$demo"
  if "$MAKE" --no-print-directory -C "$REPO_DIR/demos/$demo" up-local 2>&1 | tee -a "$LOG_DIR/$demo.log"; then
    step "Taking demos/$demo's screenshots in the background, logging to $(log_of "$demo")"
    shoot_demo "$demo"
  else
    failed+=("$demo didn't start; see $(log_of "$demo")")
  fi
done

if ((${#pids[@]})); then
  step "Waiting for the screenshots of ${#pids[@]} demos"
  wait_for_shots
fi

if ((${#failed[@]})); then
  printf 'Error: %s\n' "${failed[@]}" >&2
  exit 1
fi
step "Every demo's screenshots are taken, in $(duration $((SECONDS - start))), and in website/prometheus-proxy/docs/images/"
echo "The demos are still running; make demos-down stops them."
