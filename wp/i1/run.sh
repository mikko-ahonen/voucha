#!/bin/bash
# I1 + I2: install the census as an mu-plugin, drive a page view, a checkout and an admin page, and report.
set -u; source /src/wp/bed/env.sh
CEN=$B/run/census.tsv; rm -f $CEN
mkdir -p $WWW/wp-content/mu-plugins
cp /src/wp/i1/hook-census.php $WWW/wp-content/mu-plugins/hook-census.php
bash /src/wp/bed/serve.sh stop > /dev/null; BED_CENSUS=$CEN bash /src/wp/bed/serve.sh start > /dev/null
python3 /src/wp/bed/traffic.py --rounds 1 --out /dev/null --label i1 > $B/run/i1-traffic.log 2>&1 || true
tail -1 $B/run/i1-traffic.log
bash /src/wp/bed/serve.sh stop > /dev/null
rm -f $WWW/wp-content/mu-plugins/hook-census.php
bash /src/wp/bed/serve.sh start > /dev/null
echo "census lines: $(wc -l < $CEN)"
