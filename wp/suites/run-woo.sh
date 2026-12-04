#!/bin/bash
# Run WooCommerce's own PHPUnit suite against both databases, one unit at a time, and record what differs.
#
# The same method as run-core.sh, for the same reason: WooCommerce's suite is an oracle nobody here wrote.
# It is also the larger one -- 1,222 test files against core's 30,482 tests -- and it exercises SQL core
# never writes, because WooCommerce keeps its own tables, its own lookup tables and Action Scheduler.
#
# Four things differ from the core runner and each cost a run to learn:
#
#   * The bootstrap is WooCommerce's, and it needs WP_TESTS_DIR pointing at core's suite, a Jetpack
#     autoloader (composer install WITHOUT --no-plugins) and includes/react-admin/feature-config.php,
#     which only the build generates -- bin/generate-feature-config.php writes it from client/admin/config.
#   * The schema map is woo-schema.json, not wptests-schema.json. WooCommerce's tables are not in core's
#     map, so ON DUPLICATE KEY on wc_product_meta_lookup had no conflict target and the statement arrived
#     at PostgreSQL as MySQL. See wp/s1/dump-schema.py.
#   * A directory needs --test-suffix .php, as core's does: WooCommerce names its files class-wc-*-test.php
#     and PHPUnit looks for *Test.php, so a directory passed on its own reports "No tests executed!".
#   * tests/php/helpers is support code that phpunit.xml excludes from the suite. An explicit path argument
#     does not honour that exclusion, so the unit list leaves it out instead.
#   * The bootstrap is wp/suites/woo-bootstrap.php and not WooCommerce's own. One test file's base class is
#     declared in a directory nothing requires, so tests/php/src/Internal -- 7,168 tests, the largest unit
#     in the suite -- died at load time on both engines until the class was loaded for it.
#
#   run-woo.sh [--only <substring>] [--timeout 900]
#
# Writes a tab-separated row per unit per engine to $S/woo-results.tsv, which wp/suites/report.py reads.
set -u
source /src/wp/bed/env.sh
S=/src/tmp/suites
W=$S/wpdev
WOO=/src/tmp/woo-src/woocommerce/plugins/woocommerce
OUT=${OUT:-$S/woo-results.tsv}
LOGS=${LOGS:-$S/woologs}
PGDB=${PGDB:-wcwoo}
SCHEMA=${SCHEMA:-$S/woo-schema.json}
ONLY=""
TIMEOUT=3600

while [ $# -gt 0 ]; do
  case "$1" in
    --only)    ONLY="$2"; shift 2 ;;
    --timeout) TIMEOUT="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

[ -d "$W" ] || { echo "the develop checkout is missing: see wp/suites/README.md" >&2; exit 1; }
[ -f "$WOO/vendor/autoload_packages.php" ] || { echo "WooCommerce's Jetpack autoloader is missing: composer install without --no-plugins" >&2; exit 1; }
[ -f "$WOO/includes/react-admin/feature-config.php" ] || { echo "run bin/generate-feature-config.php in $WOO first" >&2; exit 1; }
export PATH=$S/bin:$PATH
mkdir -p $LOGS
# As in run-core.sh: a file left behind by an interrupted run fails a later attachment test on whichever
# engine runs second, and that looks exactly like a translation fault.
rm -rf $W/src/wp-content/uploads/* 2>/dev/null

# The code this run measures, copied aside before the first unit. The drop-in loads the translator live,
# so an edit made while a run is in flight otherwise splits the measurement between two translators --
# which happened, and the first units of that run were not comparable with the rest. The snapshot is also
# the evidence: the log directory now holds exactly the code that produced it.
SNAP=$LOGS/code
mkdir -p $SNAP
cp /src/wp/s1/class-bed-pg-translator.php /src/wp/s3/db-pg.php /src/wp/e2/class-bed-attribution-db.php $SNAP/
export BED_PG_TRANSLATOR=$SNAP/class-bed-pg-translator.php

# The units. A directory runs in one process with one install, which is what makes the suite affordable:
# every process installs WordPress and then WooCommerce, and that is most of the time a small unit takes.
units() {
  ( cd $WOO && for e in tests/legacy/unit-tests/*; do
      [ -d "$e" ] && echo "dir:$e"
      [ -f "$e" ] && case "$e" in *.php) echo "file:$e" ;; esac
    done
    for e in tests/php/src/*; do
      [ -d "$e" ] && echo "dir:$e"
      [ -f "$e" ] && case "$e" in *.php) echo "file:$e" ;; esac
    done
    # includes/ is one unit rather than 240: its files sit at the top level, so a per-file run would pay
    # for 240 installs to measure the same statements.
    echo "dir:tests/php/includes"
    echo "dir:tests/php/templates"
    echo "dir:tests/php/framework" )
}

counts() {
  local log="$1"
  python3 - "$log" <<'PY'
import re, sys
text = open(sys.argv[1], errors='replace').read()
m = re.search(r'^OK \((\d+) tests?, (\d+) assertions?\)', text, re.M)
if m:
    print(f"{m.group(1)}\t{m.group(2)}\t0\t0\t0")
    raise SystemExit
m = re.search(r'^Tests: (\d+), Assertions: (\d+)(?:, Errors: (\d+))?(?:, Failures: (\d+))?'
              r'(?:, Warnings: \d+)?(?:, Skipped: (\d+))?', text, re.M)
if m:
    g = [int(x or 0) for x in m.groups()]
    print('\t'.join(str(x) for x in g))
    raise SystemExit
# No summary line at all: the process died. That is a result, and a worse one than a failure.
print("0\t0\t0\t0\t0")
PY
}

run_one() {   # $1 = engine, $2 = "dir:path" or "file:path"
  local engine="$1" kind="${2%%:*}" unit="${2#*:}"
  local tag=$kind-$(echo "$unit" | sed 's|^tests/legacy/unit-tests/|L_|; s|^tests/php/|P_|; s|/|_|g; s|\.php$||')
  local args=""
  [ "$kind" = dir ] && args="--test-suffix .php"
  local log=$LOGS/$engine-$tag.log
  rm -f "$log" $LOGS/$engine-$tag.pgerr
  cd $WOO
  if [ "$engine" = mysql ]; then
    # The MariaDB leg removes the drop-in altogether. A PostgreSQL drop-in with no DSN connects to its
    # default database and installs the suite's tables into whatever is there.
    rm -f $W/src/wp-content/db.php
    timeout $TIMEOUT env WP_TESTS_DIR=$W/tests/phpunit \
      php -d memory_limit=1G vendor/bin/phpunit -c phpunit.xml \
      --bootstrap /src/wp/suites/woo-bootstrap.php --no-coverage $args "$unit" > "$log" 2>&1
  else
    # A clean database for every PostgreSQL leg, for the reason the core runner gives: one unit that fails
    # halfway through creating its schema leaves every later install aborting before it starts.
    $B/php-bulk/php /src/wp/bed/pgsql.php -d postgres "DROP DATABASE IF EXISTS $PGDB" > /dev/null 2>&1
    $B/php-bulk/php /src/wp/bed/pgsql.php -d postgres "CREATE DATABASE $PGDB" > /dev/null 2>&1
    cp $SNAP/db-pg.php $W/src/wp-content/db.php
    cp $SNAP/class-bed-attribution-db.php $W/src/wp-content/
    timeout $TIMEOUT env WP_TESTS_DIR=$W/tests/phpunit BED_PG=1 \
      BED_PG_DSN="host=127.0.0.1 port=5433 dbname=$PGDB user=postgres" \
      BED_PG_SCHEMA=$SCHEMA BED_SDI=$B/sqlite-di/sqlite-database-integration \
      BED_PG_LOG=$LOGS/$engine-$tag.pgerr \
      php -d memory_limit=1G vendor/bin/phpunit -c phpunit.xml \
      --bootstrap /src/wp/suites/woo-bootstrap.php --no-coverage $args "$unit" > "$log" 2>&1
  fi
  printf '%s\t%s\t%s\n' "$engine" "$unit" "$(counts "$log")" >> $OUT
}

# Only a run of everything may truncate the results: --only is how a single unit is re-measured after a
# fix, and a filtered run that truncated would throw away every other unit's row.
if [ -z "$ONLY" ]; then : > $OUT; fi
n=0
for unit in $(units); do
  [ -n "$ONLY" ] && case "$unit" in *"$ONLY"*) ;; *) continue ;; esac
  n=$((n + 1))
  printf '%3d %s\n' "$n" "${unit#*:}"
  run_one mysql "$unit"
  run_one pg    "$unit"
done
rm -f $W/src/wp-content/db.php
echo "done: $n units, results in $OUT"
