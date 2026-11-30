#!/bin/bash
# #3: process the wide capture at scale: shapes, parse rate, classification, and the differential agreement
# with the emulation rules applied (replay-v2). Reports the surface size and the agreement beyond E6's 83%.
set -u; source /src/wp/bed/env.sh
CAP=$B/run/capture-wide.log
echo "=== shapes ==="; python3 /src/wp/e3/shapes.py $CAP --out $B/run/wide-shapes.txt | head -3
echo "=== parse rate (WordPress MySQL parser) ==="
$PHP /src/wp/e3/parse-check.php $B/sqlite-di/sqlite-database-integration < $B/run/wide-shapes.txt > $B/run/wide-parse.txt
echo "  ok: $(grep -c '^ok' $B/run/wide-parse.txt), FAIL: $(grep -c '^FAIL' $B/run/wide-parse.txt)"
grep '^FAIL' $B/run/wide-parse.txt | head -5 | cut -c1-120
echo "=== classify ==="; python3 /src/wp/e6/classify.py $CAP $B/run/wide-parse.txt $B/run/wide-shapes.json | head -8
echo "=== differential agreement with the emulation rules (replay-v2), sample 300 ==="
python3 /src/wp/e6/replay-v2.py $B/run/wide-shapes.json --sample 300 --out $B/run/wide-replay.json 2>&1 | head -12
