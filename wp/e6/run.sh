#!/bin/bash
# E6 end to end, on an idle bed: copy the site into PostgreSQL, classify the E3 shapes, replay the SELECT shapes.
# The copy and the replay run back to back with the web server stopped, so the two databases hold the same rows.
set -u; cd /src; source wp/bed/env.sh
bash wp/bed/serve.sh stop > /dev/null; bash wp/bed/postgres.sh start > /dev/null
echo "== load"; python3 wp/e6/load-pg.py | tail -1
echo "== classify"; python3 wp/e6/classify.py $B/run/capture-e3.log $B/run/e3-parse.txt $B/run/e6-shapes.json
echo "== replay"; python3 wp/e6/replay.py $B/run/e6-shapes.json --sample 200 --out $B/run/e6-replay.json
bash wp/bed/serve.sh start > /dev/null
