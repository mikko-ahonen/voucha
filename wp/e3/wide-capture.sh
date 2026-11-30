#!/bin/bash
# A wide statement capture: the traffic rounds, plus WP-CLI operations that exercise admin write paths,
# cron, search, feeds, and the REST surface, all with the shim capturing. Produces a larger shape set.
set -u; source /src/wp/bed/env.sh
CAP=$B/run/capture-wide.log; rm -f $CAP
bash /src/wp/e2/install.sh > /dev/null
bash /src/wp/bed/serve.sh stop > /dev/null; BED_CAPTURE=$CAP bash /src/wp/bed/serve.sh start > /dev/null
# storefront + admin + store API traffic
python3 /src/wp/bed/traffic.py --rounds 3 --out /dev/null --label wide > /dev/null 2>&1 || true
cd $WWW
# WP-CLI write/read paths capture too (they go through the same db.php)
run() { BED_CAPTURE=$CAP $WP "$@" > /dev/null 2>&1 || true; }
run cron event run --all
run post list --post_type=product --format=ids
run user list --format=ids
run option list --format=count
run term list category --format=ids
run wc product list --user=admin --format=ids
run wc order list --user=admin --format=ids
run media list --format=ids
run comment list --format=ids
run post-type list
run taxonomy list
run rewrite list
run transient delete --all
run cache flush
# feeds and search and pagination over HTTP
for u in "/feed/" "/comments/feed/" "/?s=shirt" "/?s=music&post_type=product" "/page/2/" "/shop/page/2/" "/?p=1" "/sitemap_index.xml" "/wp-json/" "/wp-json/wp/v2/posts" "/wp-json/wp/v2/products" "/wp-json/wc/store/v1/products/collection-data"; do
  curl -s -o /dev/null "http://127.0.0.1:8080$u" || true
done
bash /src/wp/bed/serve.sh stop > /dev/null; bash /src/wp/bed/serve.sh start > /dev/null
echo "captured $(wc -l < $CAP) statements"
