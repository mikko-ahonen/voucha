#!/bin/bash
# S1 gate: dump the PostgreSQL schema the translator needs, then run the corpus differentially.
set -u; source /src/wp/bed/env.sh
python3 /src/wp/s1/dump-schema.py $B/run/pg-schema.json
python3 /src/wp/s1/replay.py $B/run/wide-shapes.json ${1:-250}
