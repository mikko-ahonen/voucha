#!/bin/bash
# S8 gate: the request span under concurrency.
#
# One request is one transaction is the whole design, and until now the bed has only ever had one request.
# PHP's built-in server is single-threaded, so every stage before this one measured a queue of length one.
# Fork the server and the design meets the thing it was never tested against: a row this request wrote is
# locked until this request ends, so two requests that want the same rows must wait for each other, and two
# that want them in opposite orders cannot both finish.
#
# The gate asks what the site does about it. A slowdown is a cost to state. A 500 is honest. A 200 over a
# transaction the database threw away is a client told its work was done when it was not, and that would be
# a defect in the protocol rather than a cost of it.
set -u; source /src/wp/bed/env.sh
MU="$WWW/wp-content/mu-plugins"; OUT="$B/run/s8"; mkdir -p "$OUT"
LOG=$OUT/pg.log; RULES=$OUT/rules.log; rm -f $LOG $RULES $OUT/*.csv
WORKERS=${BED_WORKERS:-8}

cleanup() {
  rm -f "$MU/bed-contend.php"
  bash /src/wp/bed/dropin.sh use mysql > /dev/null
  bash /src/wp/bed/serve.sh stop > /dev/null
  bash /src/wp/bed/serve.sh start > /dev/null
}
trap cleanup EXIT
cp /src/wp/s8/bed-contend.php "$MU/"
python3 /src/wp/s1/dump-schema.py $B/run/pg-schema.json > /dev/null

serve() {   # $1 = workers, rest = environment
  local w="$1"; shift
  bash /src/wp/bed/serve.sh stop > /dev/null; sleep 1
  env "$@" BED_WORKERS=$w BED_PG=1 BED_PG_LOG=$LOG BED_PG_SCHEMA=$B/run/pg-schema.json \
    BED_SDI=$B/sqlite-di/sqlite-database-integration BED_RULES=1 BED_SPAN=1 BED_RULES_LOG=$RULES \
    bash /src/wp/bed/serve.sh start > /dev/null
}

echo "##### s8"
bash /src/wp/bed/dropin.sh use pg > /dev/null
serve $WORKERS BED_X=1

echo "=== 1. is the server actually serving two at once ==="
# Without this check every number below could be a queue wearing a costume. Time one request that holds a
# second, then two of them together. The comparison has to be against the measured single request and not
# against the one second, because the page itself costs more than the hold does.
ONE=$(curl -s -o /dev/null -m 60 -w '%{time_total}' \
  "http://127.0.0.1:8080/wp-json/bed/v1/contend?rows=p,q&hold=1000")
S=$(date +%s.%N)
curl -s -o /dev/null -m 60 "http://127.0.0.1:8080/wp-json/bed/v1/contend?rows=p,q&hold=1000" &
curl -s -o /dev/null -m 60 "http://127.0.0.1:8080/wp-json/bed/v1/contend?rows=r,s&hold=1000" &
wait
E=$(date +%s.%N)
awk -v s=$S -v e=$E -v one=$ONE 'BEGIN{d=e-s;
  printf "  one such request %.2fs, two together %.2fs: %s\n", one, d, (d < 1.5*one ? "overlapping" : "still a queue")}'

echo "=== 2. throughput, the same work one at a time and $WORKERS at a time ==="
# Same total requests either way, so the two numbers are comparable. Each client writes the same two
# option rows, which is the contention a real site has on wp_options all day.
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --clients 1 --rounds 16 \
  --mix read,contend --rows a,b --out $OUT/serial.csv --label serial 2>&1 | sed 's/^/  /'
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --clients $WORKERS --rounds 2 \
  --mix read,contend --rows a,b --out $OUT/parallel.csv --label parallel 2>&1 | sed 's/^/  /'

echo "=== 3. reads only, to separate the lock from the span ==="
# If reads scale and writes do not, the cost is the lock the span holds, not the span itself.
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --clients $WORKERS --rounds 2 \
  --mix read --out $OUT/reads.csv --label reads 2>&1 | sed 's/^/  /'

echo "=== 4. two spans that want the same two rows in opposite orders ==="
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --deadlock --pairs 10 --rows a,b --hold 400 \
  --out $OUT/deadlock.csv --label deadlock 2>&1 | sed 's/^/  /'

echo "=== 5. the protocol, as the broker recorded it ==="
for k in "span opened" "span committed" "span rolled back"; do
  printf '  %-22s %s\n' "$k:" "$(grep -c "$k" $RULES 2>/dev/null || echo 0)"
done
printf '  %-22s %s\n' "statements refused:" "$(grep -c $'\trefused\t' $RULES 2>/dev/null || echo 0)"

echo "=== 6. what PostgreSQL said ==="
printf '  %-22s %s\n' "errors:" "$(grep -c PGERROR $LOG 2>/dev/null || echo 0)"
grep PGERROR $LOG 2>/dev/null | awk -F'\t' '{print $2}' | sed 's/ERROR:  //' | cut -c1-70 \
  | sort | uniq -c | sort -rn | head -8 | sed 's/^/    /'

echo "=== 7. what holding the answer costs ==="
# The broker keeps the response in a buffer while a span is open, because rule 7 cannot decide the answer
# until the request ends. Nothing streams while it does that, so the cost belongs in the gate.
answer_cost() {   # $1 = label, rest = the broker's own switches, so this one can turn them off
  local label="$1"; shift
  bash /src/wp/bed/serve.sh stop > /dev/null; sleep 1
  env "$@" BED_WORKERS=$WORKERS BED_PG=1 BED_PG_SCHEMA=$B/run/pg-schema.json \
    BED_SDI=$B/sqlite-di/sqlite-database-integration BED_RULES_LOG=$RULES \
    bash /src/wp/bed/serve.sh start > /dev/null
  python3 /src/wp/s8/answer-cost.py "$label"
}
answer_cost "no span"         BED_X=1
answer_cost "span, streaming" BED_RULES=1 BED_SPAN=1 BED_STREAM=1
answer_cost "span, held"      BED_RULES=1 BED_SPAN=1

echo "=== 8. the same two questions on MariaDB, for contrast ==="
bash /src/wp/bed/serve.sh stop > /dev/null; sleep 1
bash /src/wp/bed/dropin.sh use mysql > /dev/null
rm -f $OUT/rules-my.log
env BED_WORKERS=$WORKERS BED_RULES=1 BED_SPAN=1 BED_RULES_LOG=$OUT/rules-my.log \
  bash /src/wp/bed/serve.sh start > /dev/null
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --clients $WORKERS --rounds 2 \
  --mix read,contend --rows a,b --out $OUT/mysql.csv --label mysql 2>&1 | sed 's/^/  /'
python3 /src/wp/s8/concurrent.py --base http://127.0.0.1:8080 --deadlock --pairs 10 --rows a,b --hold 400 \
  --out $OUT/mysql-deadlock.csv --label mysql-deadlock 2>&1 | sed 's/^/  /'
