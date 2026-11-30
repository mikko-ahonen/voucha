#!/usr/bin/env bash
# S6: the scheduled work, run from outside the page load. WordPress checks for due events on a visitor's
# request and spawns a loopback request to run them, so a visitor pays for the site's maintenance and a
# site with no visitors never runs it. This is the runtime's side of that: one pass over the due events,
# driven on a timer by whatever schedules the fleet, with what it ran recorded.
#   cron.sh once      one pass
#   cron.sh every 60  a pass a minute, until stopped
set -u
source /src/wp/bed/env.sh
LOG="${BED_CRON_LOG:-$B/run/bed-cron.log}"
pass() {
  local due ran
  due=$(BED_CRON_EXTERNAL=1 $WP cron event list --fields=hook --due-now --format=count 2>/dev/null | tail -1)
  due=${due:-0}
  ran=$(BED_CRON_EXTERNAL=1 $WP cron event run --due-now 2>&1 | grep -c "Executed the cron event" || true)
  printf '%s\tdue %s\tran %s\n' "$(date -Is)" "$due" "$ran" >> "$LOG"
  echo "due $due, ran $ran"
}
case "${1:-once}" in
  once)  pass ;;
  every) while true; do pass; sleep "${2:-60}"; done ;;
  *) echo "usage: cron.sh once | every <seconds>" >&2; exit 2 ;;
esac
