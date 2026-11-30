#!/bin/bash
# E3: capture ROUNDS rounds of traffic (plus one cron pass) with the shim logging every statement, then the
# shapes and their parse rate with the WordPress SQLite driver's MySQL parser.
set -u; source /src/wp/bed/env.sh
ROUNDS=${ROUNDS:-10}; CAP=$B/run/capture-e3.log; rm -f $CAP
bash /src/wp/e2/install.sh > /dev/null
bash /src/wp/bed/serve.sh stop > /dev/null; BED_CAPTURE=$CAP bash /src/wp/bed/serve.sh start > /dev/null
python3 /src/wp/bed/traffic.py --rounds $ROUNDS --out $B/run/e3-traffic.csv --label e3 > $B/run/e3-traffic.log 2>&1 || echo "traffic failed (see run/e3-traffic.log)"
tail -1 $B/run/e3-traffic.log
cd $WWW && BED_CAPTURE=$CAP $WP cron event run --all > /dev/null 2>&1 || true
bash /src/wp/bed/serve.sh stop > /dev/null; bash /src/wp/bed/serve.sh start > /dev/null
python3 /src/wp/e3/shapes.py $CAP --out $B/run/e3-shapes.txt
echo; echo "parse check (WordPress SQLite driver's MySQL parser):"
$PHP /src/wp/e3/parse-check.php $B/sqlite-di/sqlite-database-integration < $B/run/e3-shapes.txt > $B/run/e3-parse.txt
grep -c "^ok" $B/run/e3-parse.txt | sed 's/^/  ok: /'; grep "^FAIL" $B/run/e3-parse.txt | head -20 | cut -c1-200
