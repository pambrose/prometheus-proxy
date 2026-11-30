#!/bin/sh
# The bakery's counter (docker/compose.yml), where the customers' orders come in: each order is a menu item's name,
# pushed onto the Redis list `orders`, which every oven takes from. It runs in the Redis image, whose redis-cli it
# uses, with busybox's sh.
#
#   counter.sh          a steady trickle, about one and a half orders a second, so the graphs move; one oven keeps up
#   counter.sh rush N   a rush of N more orders, ten a second, which `demo.sh rush` starts beside the trickle

REDIS_HOST="${REDIS_HOST:-redis}"
# The items the ovens bake (app/src/main/kotlin/bakery/Oven.kt's MenuItem)
MENU="cookie muffin croissant baguette sourdough"

# Ends at once on a SIGTERM, as docker stop sends, or a Ctrl-C. The container's process 1 gets no signal it has no
# handler for, so without the trap each stop of the counter waited out Docker's grace period, then killed it.
trap 'exit 0' TERM INT

# Waits the given seconds. sh runs a trap only once the command in the foreground ends, so the sleep runs in the
# background, and the wait for it, which a signal ends, in the foreground.
pause() {
  sleep "$1" &
  wait $!
}

# A menu item, at random
item() {
  # shellcheck disable=SC2086 # one positional parameter per item
  set -- $MENU
  # shellcheck disable=SC3028 # busybox's sh, which runs this, has RANDOM
  shift $((RANDOM % $#))
  echo "$1"
}

# Pushes the given number of orders, each a random item, in one call
push() {
  n="$1"
  items=""
  while [ "$n" -gt 0 ]; do
    items="$items $(item)"
    n=$((n - 1))
  done
  # shellcheck disable=SC2086 # one argument per item
  redis-cli -h "$REDIS_HOST" RPUSH orders $items >/dev/null
}

case "${1:-trickle}" in
trickle)
  # A failed push, while Redis starts, is retried on the next order
  while :; do
    push 1 || pause 1
    pause 0.65
  done
  ;;
rush)
  left="${2:-500}"
  while [ "$left" -gt 0 ]; do
    batch=$((left < 10 ? left : 10))
    push "$batch" || true
    left=$((left - batch))
    pause 1
  done
  ;;
*)
  echo "usage: counter.sh [trickle | rush <orders>]" >&2
  exit 1
  ;;
esac
