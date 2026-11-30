#!/usr/bin/env bash
# I6. Partial isolation: how much of each plugin's code runs only out of band. Drives the bed through the
# render path, the admin, the REST routes, admin-ajax, cron and WP-CLI with the capture on, tagging each
# statement with the context it ran in, then measures what a boundary around the out-of-band paths costs.
# The server is stopped by pidfile, never by a process-name match.
set -u
source /src/wp/bed/env.sh
OUT="$B/run/i6"; PIDF="$OUT/server.pid"; PORT=8098
CAP="$OUT/capture.log"
mkdir -p "$OUT"
stop_server() { [ -f "$PIDF" ] && kill "$(cat "$PIDF")" 2>/dev/null; rm -f "$PIDF"; }
trap stop_server EXIT
: > "$CAP"
cp /src/wp/bed/router.php "$B/router.php"
( cd "$B" && BED_CAPTURE="$CAP" exec setsid $PHP -S 127.0.0.1:$PORT -t "$WWW" "$B/router.php" ) \
   > "$B/run/i6-server.log" 2>&1 < /dev/null &
echo $! > "$PIDF"
disown; sleep 2
BASE="http://127.0.0.1:$PORT"
echo "== render, rest and admin traffic"
python3 /src/wp/bed/traffic.py --base "$BASE" --rounds 1 --out "$OUT/traffic.csv" --label i6 || true
echo "== cron"
for i in 1 2 3; do curl -s -o /dev/null "$BASE/wp-cron.php?doing_wp_cron=$(date +%s)"; done
echo "== admin-ajax (unauthenticated actions, as a plugin's own endpoint sees them)"
for act in heartbeat wc-blocks-cart-fetch dismiss_notice woocommerce_get_refreshed_fragments; do
  curl -s -o /dev/null -X POST --data "action=$act" "$BASE/wp-admin/admin-ajax.php"
done
echo "== wp-cli (the cli context: scheduled and maintenance work a host runs)"
BED_CAPTURE="$CAP" $WP option get siteurl > /dev/null 2>&1 || true
BED_CAPTURE="$CAP" $WP cron event list --format=count > /dev/null 2>&1 || true
BED_CAPTURE="$CAP" $WP post list --format=count > /dev/null 2>&1 || true
export BED_WWW="$WWW"
echo "== the cost of a boundary for the out-of-band paths: one WordPress bootstrap in a fresh process"
# PHP times its own bootstrap, because /usr/bin/time is not in this image
: > "$OUT/bootstrap.txt"
for i in 1 2 3 4 5; do
  $PHP -r 'define("WP_USE_THEMES", false); $t = microtime(true); require getenv("BED_WWW") . "/wp-load.php"; fwrite(STDERR, sprintf("%.3f\n", microtime(true) - $t));' \
    2>> "$OUT/bootstrap.txt" > /dev/null
done
stop_server
echo "== analysis"
python3 /src/wp/i6/analyse.py "$CAP" --bootstrap "$OUT/bootstrap.txt" --traffic "$OUT/traffic.csv" | tee "$OUT/report.txt"
