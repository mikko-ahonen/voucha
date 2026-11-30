#!/usr/bin/env bash
# S6 gate. The bridge in the request path: a plugin records an outbound call as an intent inside the
# request's transaction, and the runtime carries it out after the commit. Three cases decide atomicity
# (no kill, a kill between the two writes, a kill after the intent but before the commit) and one case
# decides the unknown outcome: a payment whose answer is lost must leave one charge, not two.
# The server is stopped by pidfile, never by a process-name match.
set -u
source /src/wp/bed/env.sh
MU="$WWW/wp-content/mu-plugins"; OUT="$B/run/s6"; PIDF="$OUT/server.pid"; PAYPID="$OUT/pay.pid"
PORT=8097; PAYPORT=8096
mkdir -p "$MU" "$OUT"
STATE="$OUT/pay.json"; rm -f "$STATE"
stop_server() { [ -f "$PIDF" ] && kill "$(cat "$PIDF")" 2>/dev/null; rm -f "$PIDF"; }
stop_pay() { [ -f "$PAYPID" ] && kill "$(cat "$PAYPID")" 2>/dev/null; rm -f "$PAYPID"; }
cleanup() { stop_server; stop_pay; rm -f "$MU/bed-bridge.php"; bash /src/wp/bed/dropin.sh use mysql > /dev/null; }
trap cleanup EXIT

bash /src/wp/bed/dropin.sh use pg > /dev/null
cp /src/wp/s6/bed-bridge.php "$MU/bed-bridge.php"
python3 /src/wp/s1/dump-schema.py "$B/run/pg-schema.json" > /dev/null

start_server() {   # $1 = the kill point, or none
  stop_server; sleep 1
  cp /src/wp/bed/router.php "$B/router.php"
  ( cd "$B" && BED_PG=1 BED_SPAN=1 BED_RULES=1 BED_PG_LOG="$OUT/pg.log" \
      BED_PG_SCHEMA="$B/run/pg-schema.json" BED_SDI="$B/sqlite-di/sqlite-database-integration" \
      BED_BRIDGE_KILL="$1" BED_BRIDGE_TREE=E8 BED_BRIDGE_NODE=F1 \
      exec setsid $PHP -S 127.0.0.1:$PORT -t "$WWW" "$B/router.php" ) > "$OUT/server.log" 2>&1 &
  echo $! > "$PIDF"; disown; sleep 2
}

echo "=== the request path: a site write and an intent in one transaction ==="
for kill in none between before_commit; do
  key="s6-$kill-$(date +%s)"
  start_server "$kill"
  code=$(curl -s -o "$OUT/resp-$kill.json" -m 30 -w '%{http_code}' "http://127.0.0.1:$PORT/wp-json/bed/v1/intent?key=$key" || echo 000)
  sleep 1
  printf '  %-14s http %s   %s\n' "$kill" "$code" "$(python3 /src/wp/s6/check.py "$key")"
done
stop_server

echo "=== a payment whose answer is lost ==="
python3 /src/wp/s6/pay.py serve $PAYPORT "$STATE" > "$OUT/pay.log" 2>&1 &
echo $! > "$PAYPID"; sleep 1
key="s6-pay-$(date +%s)"
start_server none
code=$(curl -s -o "$OUT/resp-pay.json" -m 30 -w '%{http_code}' "http://127.0.0.1:$PORT/wp-json/bed/v1/intent?key=$key")
echo "  the request recorded the intent: http $code, $(python3 /src/wp/s6/check.py "$key")"
stop_server
echo "  the runtime carries it out after the commit:"
python3 /src/wp/s6/pay.py dispatch $PAYPORT "$STATE"
echo "  $(python3 /src/wp/s6/pay.py charges "$STATE")"
echo "  the intent's final state: $(/src/tmp/wpbed/php-bulk/php /src/wp/bed/pgsql.php "SELECT status, attempt_count FROM event_log WHERE correlation_key = '$key'")"
stop_pay
