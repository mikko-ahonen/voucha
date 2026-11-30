#!/bin/bash
# #2: re-measure on the harder bed (more plugins + non-ASCII data at scale). Capture traffic, count shapes
# and grants, and run the differential, comparing with the seven-plugin bed (E3/E5/E6).
set -u; source /src/wp/bed/env.sh
CAP=$B/run/capture-e2b.log; rm -f $CAP
bash /src/wp/e2/install.sh > /dev/null   # ensure our shim/probe present
bash /src/wp/bed/serve.sh stop > /dev/null; BED_CAPTURE=$CAP bash /src/wp/bed/serve.sh start > /dev/null
python3 /src/wp/bed/traffic.py --rounds 2 --out $B/run/e2b-traffic.csv --label e2b > $B/run/e2b-traffic.log 2>&1 || echo "traffic failures (see log)"
tail -1 $B/run/e2b-traffic.log
cd $WWW && BED_CAPTURE=$CAP $WP cron event run --all > /dev/null 2>&1 || true
bash /src/wp/bed/serve.sh stop > /dev/null; bash /src/wp/bed/serve.sh start > /dev/null
echo "=== shapes (harder bed) ==="; python3 /src/wp/e3/shapes.py $CAP --out $B/run/e2b-shapes.txt | head -3
echo "=== parse rate ==="; $PHP /src/wp/e3/parse-check.php $B/sqlite-di/sqlite-database-integration < $B/run/e2b-shapes.txt > $B/run/e2b-parse.txt; echo "  ok $(grep -c ^ok $B/run/e2b-parse.txt) FAIL $(grep -c ^FAIL $B/run/e2b-parse.txt)"
grep ^FAIL $B/run/e2b-parse.txt | head -5 | cut -c1-120
echo "=== grants per participant (who writes control rows?) ==="; python3 /src/wp/e5/grants.py $CAP 2>/dev/null | sed -n '/=== who writes/,$p'
echo "=== non-ASCII collation cases in the capture ==="; grep -cP "[^\x00-\x7F]" $CAP | sed 's/^/  statements with non-ASCII bytes: /'
