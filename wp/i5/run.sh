#!/usr/bin/env bash
# I5. What isolation buys that the broker does not. Two test plugins in the bed: alpha holds its own state,
# beta reaches it four ways. Round A loads alpha first, round B loads beta first, because for function
# shadowing the winner is load order. Neither round issues a database statement from the test plugins,
# which is the finding: the broker sees statements, so it cannot see any of this.
# The server is stopped by pidfile, never by a process-name match.
set -u
source /src/wp/bed/env.sh
MU="$WWW/wp-content/mu-plugins"
OUT="$B/run/i5"
PIDF="$OUT/server.pid"
PORT=8099
mkdir -p "$MU" "$OUT"
stop_server() { [ -f "$PIDF" ] && kill "$(cat "$PIDF")" 2>/dev/null; rm -f "$PIDF"; }
cleanup() { stop_server; rm -f "$MU"/bed-alpha.php "$MU"/bed-beta.php "$MU"/bed-0beta.php; }
trap cleanup EXIT
run_round() {
  local round="$1" betafile="$2"
  stop_server; sleep 1
  rm -f "$MU"/bed-alpha.php "$MU"/bed-beta.php "$MU"/bed-0beta.php
  cp /src/wp/i5/bed-alpha.php "$MU/bed-alpha.php"
  cp /src/wp/i5/bed-beta.php "$MU/$betafile"
  local tsv="$OUT/round-$round.tsv" cap="$OUT/round-$round.capture"
  : > "$tsv"; : > "$cap"
  cp /src/wp/bed/router.php "$B/router.php"
  ( cd "$B" && BED_I5_OUT="$tsv" BED_CAPTURE="$cap" exec setsid $PHP -S 127.0.0.1:$PORT -t "$WWW" "$B/router.php" ) \
     > "$B/run/i5-server.log" 2>&1 < /dev/null &
  echo $! > "$PIDF"
  disown; sleep 2
  local code; code=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/")
  sleep 1
  echo "## round $round (alpha=bed-alpha.php beta=$betafile, home $code)"
  sort -u "$tsv" | sed 's/^/  /'
  echo "  statements from the test plugins: $(grep -cE '(^|,)(bed-alpha|bed-beta|bed-0beta)(,|	)' "$cap" || true)"
  echo "  statements in the request total:  $(wc -l < "$cap")"
  stop_server
}
run_round A bed-beta.php
run_round B bed-0beta.php
