#!/usr/bin/env bash
# I3 gate. One plugin in a runtime of its own, measured against the same site without it. The gate is the
# oracle's verdict, the pages byte for byte, and the two numbers nobody had: calls per request in each
# direction, and what the boundary costs.
set -u
source /src/wp/bed/env.sh
SLUG="${1:-classic-editor}"
OUT="$B/run/i3"; mkdir -p "$OUT"
SOCK="/tmp/bed-q-$SLUG.sock"
stop_guest() { pkill -f "[g]uest.php $SOCK" 2>/dev/null; rm -f "$SOCK"; }
cleanup() { stop_guest; rm -f "$WWW/wp-content/mu-plugins/bed-quarantine.php"; bash /src/wp/bed/serve.sh stop >/dev/null; bash /src/wp/bed/serve.sh start >/dev/null; }
trap cleanup EXIT

echo "=== the shim, generated from what the plugin calls ==="
$B/php-bulk/php /src/wp/i3/shimgen.php "$WWW" "$SLUG" "$OUT/shim-$SLUG.php" > "$OUT/shim-$SLUG.php" 2>&1
$B/php-bulk/php /src/wp/i3/shimgen.php "$WWW" "$SLUG" "$OUT/shim-$SLUG.php" 2>&1 >"$OUT/shim-$SLUG.php" | sed 's/^/  /'

echo "=== baseline: the plugin in process, as usual ==="
rm -f "$WWW/wp-content/mu-plugins/bed-quarantine.php"
bash /src/wp/bed/serve.sh stop >/dev/null; bash /src/wp/bed/serve.sh start >/dev/null
for u in / /shop/ "/?p=1"; do curl -sL -o "$OUT/base-$(echo $u | tr -c 'a-z0-9' '_').html" "http://127.0.0.1:8080$u"; done
for i in 1 2 3 4 5; do curl -s -o /dev/null -w '%{time_total}\n' http://127.0.0.1:8080/; done | sort -n | sed -n 3p | sed 's/^/  median page time /'
python3 /src/wp/bed/traffic.py --rounds 1 --out /dev/null --label base 2>&1 | tail -1 | sed 's/^/  /'

echo "=== quarantined: the plugin in a runtime of its own ==="
stop_guest
setsid $B/php-bulk/php /src/wp/i3/guest.php "$SOCK" "$WWW" "$SLUG" "$OUT/shim-$SLUG.php" > "$OUT/guest.log" 2>&1 < /dev/null &
sleep 2
cp /src/wp/i3/bed-quarantine.php "$WWW/wp-content/mu-plugins/"
rm -f "$OUT/q.log"
bash /src/wp/bed/serve.sh stop >/dev/null
BED_QUARANTINE="$SLUG" BED_Q_LOG="$OUT/q.log" BED_Q_PHP="$B/php-bulk/php" \
  BED_Q_GUEST=/src/wp/i3/guest.php BED_Q_SHIM="$OUT/shim-$SLUG.php" \
  BED_Q_GLOBALS="$OUT/globals-$SLUG.json" bash /src/wp/bed/serve.sh start >/dev/null
for u in / /shop/ "/?p=1"; do curl -sL -o "$OUT/q-$(echo $u | tr -c 'a-z0-9' '_').html" "http://127.0.0.1:8080$u"; done
for i in 1 2 3 4 5; do curl -s -o /dev/null -w '%{time_total}\n' http://127.0.0.1:8080/; done | sort -n | sed -n 3p | sed 's/^/  median page time /'
python3 /src/wp/bed/traffic.py --rounds 1 --out /dev/null --label quarantined 2>&1 | tail -1 | sed 's/^/  /'

echo "=== are the pages the same ==="
for f in "$OUT"/base-*.html; do b="$OUT/q-$(basename "$f" | sed 's/^base-//')"; [ -f "$b" ] || continue
  printf '  %-14s %7sB vs %7sB  %s\n' "$(basename "$f" .html | sed 's/^base-//')" "$(wc -c <"$f")" "$(wc -c <"$b")" "$(cmp -s "$f" "$b" && echo identical || echo "differs in $(cmp -l "$f" "$b" 2>/dev/null | wc -l) bytes)")"
done
echo "=== the two numbers nobody had ==="
grep SUMMARY "$OUT/q.log" | awk -F'\t' '
  { for (i = 3; i <= NF; i++) { split($i, kv, " "); v[kv[1]] += kv[length(kv)] } n++ }
  END { printf "  requests measured %d\n  dispatches out, total %d\n  calls back in, total %d\n  failures %d\n",
        n, v["dispatches"], v["calls"], v["failed"] }' 2>/dev/null || true
grep SUMMARY "$OUT/q.log" | sed -n '1,4p' | sed 's/^/  /'
echo "=== what the worker could not be given ==="
grep -c "does not exist here" "$OUT/q.log" 2>/dev/null || echo 0
grep "does not exist here" "$OUT/q.log" 2>/dev/null | sed 's/.*asked for /  /' | sort -u | head -8
