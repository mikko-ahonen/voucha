#!/bin/bash
# E1 again with a persistent object cache in place (the file-backed drop-in of E7 in write-through mode, which is
# how a Redis cache behaves): statements per page, and page times direct against ShardingSphere-Proxy.
set -u; source /src/wp/bed/env.sh
ROUNDS=${ROUNDS:-2}; ALT=${ALT:-2}; OUT=$B/run/e1-cached.csv; rm -f $OUT
MC="$B/mariadb/bin/mariadb --socket=$B/run/mariadb.sock -uroot --skip-column-names"
questions() { $MC -e "SHOW GLOBAL STATUS LIKE 'Questions'" | awk '{print $2}'; }
rm -f $WWW/wp-content/db.php; cp /src/wp/e7/object-cache.php $WWW/wp-content/object-cache.php; rm -rf $B/run/bed-cache
export BED_CACHE_DIR=$B/run/bed-cache BED_CACHE_WRITE_THROUGH=1
switch() { bash /src/wp/bed/serve.sh stop > /dev/null; BED_DB_HOST=$1 bash /src/wp/bed/serve.sh start > /dev/null; for i in 1 2; do curl -s -o /dev/null http://127.0.0.1:8080/; curl -s -o /dev/null http://127.0.0.1:8080/shop/; done; }
bash /src/wp/e1/proxy.sh start > /dev/null
switch 127.0.0.1:3307
python3 /src/wp/bed/traffic.py --rounds 1 --out /dev/null --no-admin > /dev/null 2>&1    # warm the persistent cache
echo "statements per request with the persistent cache (direct):"
for p in /shop/ /product/hoodie/ /wp-json/wc/store/v1/cart /wp-admin/; do q0=$(questions); curl -s -o /dev/null http://127.0.0.1:8080$p; echo "  $p $(( $(questions) - q0 ))"; done
for a in $(seq 1 $ALT); do
  for cond in direct:127.0.0.1:3307 proxy:127.0.0.1:3308; do
    label=${cond%%:*}; host=${cond#*:}; switch $host
    python3 /src/wp/bed/traffic.py --rounds $ROUNDS --out $OUT --label $label > $B/run/e1c-$label-$a.log 2>&1 || echo "traffic failed: $label $a"
    echo "$label alternation $a: $(tail -1 $B/run/e1c-$label-$a.log)"
  done
done
echo; python3 /src/wp/e1/analyze.py $OUT
rm -f $WWW/wp-content/object-cache.php; switch 127.0.0.1:3307
