#!/bin/bash
# E1: page times direct against MariaDB and through ShardingSphere-Proxy, alternating so drift cancels.
# Each condition gets ROUNDS rounds of traffic.py per alternation, ALT alternations. Also counts the statements one
# shop page and one checkout send, from MariaDB's Questions counter. Output: tmp/wpbed/run/e1.csv and the table.
set -u; source /src/wp/bed/env.sh
ROUNDS=${ROUNDS:-3}; ALT=${ALT:-3}; OUT=$B/run/e1.csv; rm -f $OUT
MC="$B/mariadb/bin/mariadb --socket=$B/run/mariadb.sock -uroot --skip-column-names"
questions() { $MC -e "SHOW GLOBAL STATUS LIKE 'Questions'" | awk '{print $2}'; }
switch() { bash /src/wp/bed/serve.sh stop > /dev/null; BED_DB_HOST=$1 bash /src/wp/bed/serve.sh start > /dev/null; curl -s -o /dev/null http://127.0.0.1:8080/; }
bash /src/wp/e1/proxy.sh start > /dev/null
for a in $(seq 1 $ALT); do
  for cond in direct:127.0.0.1:3307 proxy:127.0.0.1:3308; do
    label=${cond%%:*}; host=${cond#*:}
    switch $host
    python3 /src/wp/bed/traffic.py --rounds $ROUNDS --out $OUT --label $label > $B/run/e1-$label-$a.log 2>&1 || echo "traffic failed: $label $a (see run/e1-$label-$a.log)"
    echo "$label alternation $a: $(tail -1 $B/run/e1-$label-$a.log)"
  done
done
echo; echo "statements per request (MariaDB Questions delta, direct):"
switch 127.0.0.1:3307
for p in /shop/ /product/hoodie/ /wp-json/wc/store/v1/cart /wp-admin/; do q0=$(questions); curl -s -o /dev/null http://127.0.0.1:8080$p; echo "  $p $(( $(questions) - q0 ))"; done
q0=$(questions); python3 /src/wp/bed/traffic.py --rounds 1 --no-admin --out /dev/null > /dev/null 2>&1; echo "  one round without admin (22 requests, one checkout): $(( $(questions) - q0 ))"
echo; python3 /src/wp/e1/analyze.py $OUT
