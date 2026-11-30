#!/bin/bash
# S3 gate: serve WordPress on PostgreSQL through the driver, and put the traffic oracle over it. The gate is
# the oracle's own verdict (the storefront, a checkout that leaves one order, the contact form, the admin
# pages), nothing untranslated, and a four-byte character surviving the round trip.
set -u; source /src/wp/bed/env.sh
LOG=$B/run/s3-pg.log; rm -f $LOG $B/run/s3-rules.log
python3 /src/wp/s1/dump-schema.py $B/run/pg-schema.json > /dev/null
trap 'bash /src/wp/bed/dropin.sh use mysql > /dev/null; bash /src/wp/bed/serve.sh stop > /dev/null; bash /src/wp/bed/serve.sh start > /dev/null' EXIT
bash /src/wp/bed/dropin.sh use pg > /dev/null
bash /src/wp/bed/serve.sh stop > /dev/null
# the protocol and the request span are on: the stage's claim is that the broker's rules hold here too,
# with the one relaxation PostgreSQL allows, so the gate must run with them rather than beside them
BED_PG=1 BED_PG_LOG=$LOG BED_PG_SCHEMA=$B/run/pg-schema.json BED_SDI=$B/sqlite-di/sqlite-database-integration \
  BED_RULES=1 BED_SPAN=1 BED_RULES_LOG=$B/run/s3-rules.log \
  bash /src/wp/bed/serve.sh start > /dev/null
echo "=== pages on PostgreSQL ==="
for u in / /shop/ "/?p=1" /wp-json/ ; do
  code=$(curl -sL -o /tmp/s3out -m 60 -w "%{http_code}" "http://127.0.0.1:8080$u")
  echo "  $u -> $code  $(wc -c < /tmp/s3out)B"
done
echo "=== what the request span costs on PostgreSQL ==="
# the span adds a savepoint round trip per statement, which is the overhead the acceptance criteria ask
# for. Same page, same database, the span on and off, five loads each after one to warm the caches.
measure() {   # $1 = label, $2.. = extra environment
  local label="$1"; shift
  bash /src/wp/bed/serve.sh stop > /dev/null
  env "$@" BED_PG=1 BED_PG_SCHEMA=$B/run/pg-schema.json BED_SDI=$B/sqlite-di/sqlite-database-integration \
    bash /src/wp/bed/serve.sh start > /dev/null
  curl -s -o /dev/null "http://127.0.0.1:8080/" || true
  local times=()
  for i in 1 2 3 4 5; do
    times+=("$(curl -s -o /dev/null -m 60 -w '%{time_total}' http://127.0.0.1:8080/)")
  done
  printf '  %-22s %s\n' "$label" "$(printf '%s\n' "${times[@]}" | sort -n | awk 'NR==3{printf "median %.3fs", $1} END{}')"
}
measure "span off" BED_X=1
measure "span and rules on" BED_RULES=1 BED_SPAN=1
bash /src/wp/bed/serve.sh stop > /dev/null
BED_PG=1 BED_PG_LOG=$LOG BED_PG_SCHEMA=$B/run/pg-schema.json BED_SDI=$B/sqlite-di/sqlite-database-integration \
  BED_RULES=1 BED_SPAN=1 BED_RULES_LOG=$B/run/s3-rules.log \
  bash /src/wp/bed/serve.sh start > /dev/null
echo "=== the traffic oracle over PostgreSQL ==="
python3 /src/wp/bed/traffic.py --base http://127.0.0.1:8080 --rounds 1 --out $B/run/s3-traffic.csv --label s3 \
  2>&1 | tail -4 | sed 's/^/  /'
echo "=== four-byte characters end to end ==="
BED_PG=1 BED_PG_SCHEMA=$B/run/pg-schema.json BED_SDI=$B/sqlite-di/sqlite-database-integration \
  $WP eval-file /src/wp/s3/utf8.php 2>/dev/null | sed 's/^/  /'
echo "=== the transaction protocol, on PostgreSQL ==="
grep -c "span opened" $B/run/s3-rules.log 2>/dev/null | sed 's/^/  request spans opened:  /'
grep -c "span committed" $B/run/s3-rules.log 2>/dev/null | sed 's/^/  committed:             /'
grep -c "span rolled back" $B/run/s3-rules.log 2>/dev/null | sed 's/^/  rolled back:           /'
grep -c $'\trefused\t' $B/run/s3-rules.log 2>/dev/null | sed 's/^/  statements refused:    /'
grep $'\trefused\t' $B/run/s3-rules.log 2>/dev/null | awk -F'\t' '{print $3}' | sort | uniq -c | sort -rn | head -5 | sed 's/^/    /'
echo "=== what could not be translated or ran as an error ==="
grep -c UNTRANSLATED $LOG 2>/dev/null | sed 's/^/  untranslated statements: /'
grep -c PGERROR $LOG 2>/dev/null | sed 's/^/  PostgreSQL errors:       /'
echo "  top error kinds:"; grep PGERROR $LOG 2>/dev/null | awk -F'\t' '{print $2}' | sed 's/ERROR:  //' | cut -c1-60 | sort | uniq -c | sort -rn | head -8 | sed 's/^/    /'
# the drop-in slot goes back to MySQL, and the trap repeats it if anything above exited early
bash /src/wp/bed/dropin.sh use mysql > /dev/null
bash /src/wp/bed/serve.sh stop > /dev/null; bash /src/wp/bed/serve.sh start > /dev/null
echo "=== the drop-in now installed: $(bash /src/wp/bed/dropin.sh which) ==="
