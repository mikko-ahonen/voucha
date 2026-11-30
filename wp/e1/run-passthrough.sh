#!/bin/bash
# E1b: the same alternation against a byte-forwarding proxy (no parsing), to split the hop from ShardingSphere's work.
set -u; source /src/wp/bed/env.sh
ROUNDS=${ROUNDS:-3}; ALT=${ALT:-2}; OUT=$B/run/e1-pass.csv; rm -f $OUT
pkill -f "[p]assthrough.py"; setsid nohup python3 /src/wp/e1/passthrough.py > $B/run/passthrough.log 2>&1 < /dev/null & sleep 1
switch() { bash /src/wp/bed/serve.sh stop > /dev/null; BED_DB_HOST=$1 bash /src/wp/bed/serve.sh start > /dev/null; curl -s -o /dev/null http://127.0.0.1:8080/; }
for a in $(seq 1 $ALT); do
  for cond in direct:127.0.0.1:3307 proxy:127.0.0.1:3309; do
    label=${cond%%:*}; host=${cond#*:}; switch $host
    python3 /src/wp/bed/traffic.py --rounds $ROUNDS --out $OUT --label $label > $B/run/e1b-$label-$a.log 2>&1 || echo "traffic failed: $label $a"
    echo "$label alternation $a: $(tail -1 $B/run/e1b-$label-$a.log)"
  done
done
switch 127.0.0.1:3307; pkill -f "[p]assthrough.py"
echo; echo "label proxy = byte-forwarding proxy"; python3 /src/wp/e1/analyze.py $OUT
