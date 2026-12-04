#!/bin/bash
# Run WordPress core's own test suite against both databases, one unit at a time, and record what differs.
#
# Core's suite is the only oracle in this project that nobody here wrote. One file of it, tests/db.php,
# found the reason WordPress could not install itself on PostgreSQL, so the rest is worth running.
#
# Two mistakes are designed out rather than remembered. The MariaDB leg removes wp-content/db.php
# altogether, because a PostgreSQL drop-in with no DSN connects to its default database and installs the
# suite's tables into whatever is there. And each unit is one path argument to one phpunit process,
# because phpunit takes one and silently ignores the rest, which turned a six-file run into a one-file run
# that looked like six.
#
#   run-core.sh [--only <substring>] [--dirs] [--files] [--timeout 600]
#
# Writes a tab-separated row per unit per engine to $S/core-results.tsv, which wp/suites/report.py reads.
set -u
source /src/wp/bed/env.sh
S=/src/tmp/suites
W=$S/wpdev
# Both overridable, so a run under a different setting can be compared against another instead of
# replacing it. The ordering and comparison rules needed that: their measurement is only meaningful beside
# a run without them. They are on by default now, so the comparison run is the one that sets them to 0.
OUT=${OUT:-$S/core-results.tsv}
LOGS=${LOGS:-$S/logs}
PGDB=${PGDB:-wptests}
ONLY=""
TIMEOUT=600
WHICH=all

while [ $# -gt 0 ]; do
  case "$1" in
    --only)    ONLY="$2"; shift 2 ;;
    --dirs)    WHICH=dirs; shift ;;
    --files)   WHICH=files; shift ;;
    --timeout) TIMEOUT="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

[ -d "$W" ] || { echo "the develop checkout is missing: see wp/suites/README.md" >&2; exit 1; }
export PATH=$S/bin:$PATH
mkdir -p $LOGS
# The suite's attachment tests upload files and delete them again, and a file left behind by an
# interrupted run makes a later one fail with "trying to delete a file that doesn't exist" -- five of
# core's post tests, on whichever engine happened to run second. 392 MB of leftovers once looked like a
# translation regression. The directory is the suite's to fill, so it starts empty.
rm -rf $W/src/wp-content/uploads/* 2>/dev/null

# The code this run measures, copied aside before the first unit. The drop-in loads the translator live,
# so an edit made while a run is in flight otherwise splits the measurement between two translators --
# which happened, and the first units of that run were not comparable with the rest. The snapshot is also
# the evidence: the log directory now holds exactly the code that produced it.
SNAP=$LOGS/code
mkdir -p $SNAP
cp /src/wp/s1/class-bed-pg-translator.php /src/wp/s3/db-pg.php /src/wp/e2/class-bed-attribution-db.php $SNAP/
export BED_PG_TRANSLATOR=$SNAP/class-bed-pg-translator.php

# The units are the entries under tests/phpunit/tests: a directory runs in one process with one install,
# which is what makes running all of core affordable. A file that sits at the top level is its own unit.
units() {
  ( cd $W/tests/phpunit/tests && for e in *; do
      [ -d "$e" ] && [ "$WHICH" != files ] && echo "dir:tests/phpunit/tests/$e"
      [ -f "$e" ] && [ "$WHICH" != dirs ] && case "$e" in *.php) echo "file:tests/phpunit/tests/$e" ;; esac
    done )
}

# phpunit's last line: "Tests: 508, Assertions: 671, Errors: 17, Failures: 38, Skipped: 3." or "OK (n tests,
# m assertions)". Both are parsed into the same five numbers so the two engines can be compared.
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
  # The kind is part of the name. Without it the directory "post" and the file "post.php" reduce to the
  # same tag and share one log, so the second run overwrites the first's evidence.
  local tag=$kind-$(echo "$unit" | sed 's|tests/phpunit/tests/||; s|/|_|g; s|\.php$||')
  # A directory needs the suffix spelled out. PHPUnit looks for *Test.php by default and WordPress names
  # its files without that, so a directory passed on its own reports "No tests executed!" and looks like a
  # unit with nothing in it. Seventy-two of core's units were read that way in the first run.
  local args=""
  [ "$kind" = dir ] && args="--test-suffix .php"
  local log=$LOGS/$engine-$tag.log
  # The driver appends to its error log, so a log left from a previous run is read as this run's errors.
  # That made a fix look like it had changed nothing: the duplicate key it removed was still in the file.
  rm -f "$log" $LOGS/$engine-$tag.pgerr
  cd $W
  if [ "$engine" = mysql ]; then
    rm -f $W/src/wp-content/db.php
    timeout $TIMEOUT php -d memory_limit=1G vendor/phpunit/phpunit/phpunit \
      -c phpunit.xml.dist $args "$unit" > "$log" 2>&1
  else
    # A clean database for every PostgreSQL leg. WordPress's is_blog_installed() runs DESCRIBE over each
    # core table and dies if any of them exists while the options table does not, so one unit that fails
    # halfway through creating its schema leaves every later install aborting before it starts. That cost
    # an hour: post and comment reported zero tests and looked like a parity I had not earned.
    $B/php-bulk/php /src/wp/bed/pgsql.php -d postgres "DROP DATABASE IF EXISTS $PGDB" > /dev/null 2>&1
    $B/php-bulk/php /src/wp/bed/pgsql.php -d postgres "CREATE DATABASE $PGDB" > /dev/null 2>&1
    cp $SNAP/db-pg.php $W/src/wp-content/db.php
    cp $SNAP/class-bed-attribution-db.php $W/src/wp-content/
    timeout $TIMEOUT env BED_PG=1 BED_PG_DSN="host=127.0.0.1 port=5433 dbname=$PGDB user=postgres" \
      BED_PG_SCHEMA=$S/wptests-schema.json BED_SDI=$B/sqlite-di/sqlite-database-integration \
      BED_PG_LOG=$LOGS/$engine-$tag.pgerr \
      php -d memory_limit=1G vendor/phpunit/phpunit/phpunit \
      -c phpunit.xml.dist $args "$unit" > "$log" 2>&1
  fi
  printf '%s\t%s\t%s\n' "$engine" "$unit" "$(counts "$log")" >> $OUT
}

# Only a run of everything may truncate the results. A filtered run adds to them, because --only is how a
# single unit is re-measured after a fix and a filtered run that truncates throws away every other unit's
# row. One did, and the table had to be rebuilt from the logs.
if [ "$WHICH" = all ] && [ -z "$ONLY" ]; then : > $OUT; fi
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
