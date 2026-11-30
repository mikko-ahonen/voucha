#!/usr/bin/env bash
# S7 gate. The host's workflow, end to end, with no action by the site's owner: run the site in learning
# mode, propose a policy from what was captured, read the broker's state, switch to enforcing, and serve
# the traffic oracle with nothing wrongly refused. The WP-CLI surface is the only thing the host touches.
# The server is stopped by pidfile, never by a process-name match.
set -u
source /src/wp/bed/env.sh
MU="$WWW/wp-content/mu-plugins"; OUT="$B/run/s7"; PIDF="$OUT/server.pid"; PORT=8095
CAP="$OUT/capture.log"; POL="$OUT/policy.json"; RL="$OUT/rules.log"
mkdir -p "$MU" "$OUT"; : > "$CAP"; : > "$RL"; rm -f "$POL"
stop_server() { [ -f "$PIDF" ] && kill "$(cat "$PIDF")" 2>/dev/null; rm -f "$PIDF"; }
cleanup() { stop_server; rm -f "$MU/bed-ops.php" "$WWW/wp-content/bed-policy.php"; }
trap cleanup EXIT
cp /src/wp/s7/bed-ops.php "$MU/bed-ops.php"
# the checker the drop-in loads, and the policy file it reads through BED_POLICY
cp /src/wp/e9/policy.php "$WWW/wp-content/bed-policy.php"

start() {   # $@ = extra environment assignments
  stop_server; sleep 1
  cp /src/wp/bed/router.php "$B/router.php"
  # the variables are exported rather than passed to env, because exec is a shell builtin and env
  # would look for a program by that name
  ( cd "$B" && for kv in "$@"; do export "$kv"; done
    export BED_RULES=1 BED_SPAN=1 BED_CAPTURE="$CAP" BED_RULES_LOG="$RL"
    exec setsid $PHP -S 127.0.0.1:$PORT -t "$WWW" "$B/router.php" ) > "$OUT/server.log" 2>&1 &
  echo $! > "$PIDF"; disown; sleep 2
}
cli() { BED_POLICY="$POL" BED_CAPTURE="$CAP" BED_RULES_LOG="$RL" $WP "$@" 2>&1 | grep -v "^Notice\|^Warning\|_load_textdomain"; }

echo "=== 1. learning mode: the site serves, the broker watches ==="
start BED_LEARNING=1
python3 /src/wp/bed/traffic.py --base http://127.0.0.1:$PORT --rounds 1 --out "$OUT/learn.csv" --label s7 2>&1 | tail -1 | sed 's/^/  /'
stop_server
echo "  statements captured: $(wc -l < "$CAP")"
echo "  refusals in learning mode: $(grep -c refused "$RL" 2>/dev/null || echo 0)"

echo "=== 2. the host proposes a policy from the capture ==="
cli bed propose --capture="$CAP" | sed 's/^/  /'

echo "=== 3. the broker's state, as the host reads it ==="
cli bed status | sed 's/^/  /'

echo "=== 4. enforcing mode: the same traffic, with the policy in force ==="
: > "$RL"
start BED_POLICY="$POL" BED_GRANTS=1
python3 /src/wp/bed/traffic.py --base http://127.0.0.1:$PORT --rounds 1 --out "$OUT/enforce.csv" --label s7e 2>&1 | tail -1 | sed 's/^/  /'
stop_server
echo "  refused in enforcing mode: $(grep -c $'\trefused\t' "$RL" 2>/dev/null || echo 0)"
echo "  distinct refusal reasons:"
grep $'\trefused\t' "$RL" 2>/dev/null | awk -F'\t' '{print $3}' | sort | uniq -c | sort -rn | head -6 | sed 's/^/    /'

echo "=== 5. the refusal log, as the host reads it ==="
cli bed refusals --limit=5 | sed 's/^/  /'
