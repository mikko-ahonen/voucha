# Running somebody else's test suite against both engines

Two suites here, neither written for this project: WordPress core's and WooCommerce's. That is what makes
them worth running. A test this project wrote can only find what was thought of; these find what was not.

Both runners work the same way and the shape is deliberate:

- **One unit, one process, two legs.** A unit is a directory of tests. It runs once against MariaDB and
  once against PostgreSQL, and the two counts are compared. The number that matters is the *difference* —
  core's suite does not pass cleanly on every machine, and a test that fails on both engines is telling us
  about the suite or the host, not about the translation.
- **The MariaDB leg removes `wp-content/db.php` altogether.** A PostgreSQL drop-in with no DSN connects to
  its default database and installs the suite's tables into whatever is there.
- **The PostgreSQL leg drops and recreates its database.** `is_blog_installed()` runs DESCRIBE over each
  core table and dies if any exists while the options table does not, so one unit that fails halfway
  through creating its schema leaves every later install aborting before it starts.
- **One path argument per process.** PHPUnit takes one and silently ignores the rest, which once turned a
  six-file run into a one-file run that looked like six.
- **A directory needs `--test-suffix .php`.** WordPress and WooCommerce both name their test files without
  the `Test.php` suffix PHPUnit looks for, so a directory passed on its own reports "No tests executed!"
  and looks like a unit with nothing in it. Seventy-two of core's units were read that way once.

## Prerequisites

`source wp/bed/env.sh` for `$B`. MariaDB and PostgreSQL both running (the bed's `run/` sockets). The
develop checkout of WordPress at `/src/tmp/suites/wpdev`, with `wp-tests-config.php` naming database
`wptests` and prefix `wptests_`.

## Core

```bash
bash wp/suites/run-core.sh                  # all of it, ~2 h
bash wp/suites/run-core.sh --only option    # one unit, after a fix
python3 wp/suites/report.py                 # what differs
python3 wp/suites/rebuild.py                # rebuild the table from the logs
```

## WooCommerce

WooCommerce needs three build steps first, and each one fails with an error that names something else.
`run-woo.sh` checks for all three and refuses to start without them.

```bash
cd /src/tmp/woo-src/woocommerce && git sparse-checkout set plugins/woocommerce packages/php
cd plugins/woocommerce

# 1. Composer WITH its plugins. The Jetpack autoloader is a Composer plugin and it writes
#    vendor/autoload_packages.php; without that file WooCommerce dies on an undefined function.
$B/php-bulk/php /src/tmp/suites/composer.phar install --no-scripts --prefer-dist --no-interaction

# 2. The admin feature config, which only the build generates.
$B/php-bulk/php bin/generate-feature-config.php

# 3. A schema map that knows WooCommerce's tables. Run it after one install has happened, against the
#    database the PostgreSQL leg will use: the ON DUPLICATE KEY conflict targets come from here.
python3 /src/wp/s1/dump-schema.py /src/tmp/suites/woo-schema.json wptests wcwoo
```

Then:

```bash
bash wp/suites/run-woo.sh                             # 57 units
bash wp/suites/run-woo.sh --only unit-tests/coupon    # one unit, after a fix
python3 wp/suites/report.py /src/tmp/suites/woo-results.tsv
```

## Copy the previous measurement aside *before* launching

A full run truncates `$OUT` and removes each unit's log as it reaches it, so the previous measurement is
gone the moment the run starts. `cp core-results.tsv core-results-before.tsv` after launching copies the
new run's first few rows and nothing else -- which is what happened once, and the earlier table was not
reconstructable because `rebuild.py` reads logs the run had already deleted. Copy the table and the log
directory first:

```bash
cp /src/tmp/suites/core-results.tsv /src/tmp/suites/core-results-<tag>.tsv
cp -r /src/tmp/suites/logs /src/tmp/suites/logs-<tag>
```

## Stopping a run, and why it matters

Launch the script directly so the recorded pid is the script's:

```bash
nohup bash wp/suites/run-core.sh > /src/tmp/suites/core-run.log 2>&1 &
echo $! > /src/tmp/suites/core-run.pid
```

Wrapping it in `bash -c '...; echo done > ...'` records the *wrapper's* pid, and killing that leaves the
script running. That happened: a run killed an hour earlier was still going when the next one started, so
two suites shared one checkout and two databases and both sets of numbers were worthless. Kill the pid in
the file, then check with `ps -eo pid,args | grep run-core.sh` before launching another -- and kill the
`phpunit.xml.dist` children too, because the script waits on them.

## Reading a PostgreSQL leg's log

Each leg writes two files: `$LOGS/pg-<tag>.log` is PHPUnit's output and `$LOGS/pg-<tag>.pgerr` is every
statement PostgreSQL refused, as `PGERROR<tab>error<tab>original<tab>translated`. The second is where a
fault is actually diagnosed, and the first ~55 lines of every one of them are
`relation "wptests_options" does not exist` — WordPress reading options before the install creates the
table. That is not a fault; it happens identically on a MariaDB install.

```bash
cd /src/tmp/suites/woologs
grep '^PGERROR' pg-*.pgerr | sed 's/^PGERROR\tERROR:  //; s/ LINE .*//' | sort | uniq -c | sort -rn
```

## Before changing the translator: the corpus check

The translator is loaded live from `/src/wp/s1`, so **editing it while a run is in flight mixes two
translators into one measurement.** Edit a copy instead, and before the change goes in, diff the two
translators over a corpus of real statements:

```bash
cut -f4- /src/tmp/wpbed/run/capture-e2b.log > corpus.txt      # 56,089 statements, 32 plugins
python3 /src/wp/s1/dump-schema.py bed-schema.json wordpress wordpress
$B/php-bulk/php /src/wp/s1/translate.php $B/sqlite-di/sqlite-database-integration \
    --schema bed-schema.json < corpus.txt > out-live.txt
$B/php-bulk/php <copy>/translate.php  $B/sqlite-di/sqlite-database-integration \
    --schema bed-schema.json < corpus.txt > out-new.txt
diff <(sort -u out-live.txt) <(sort -u out-new.txt)
```

Compare as sets, not line by line: a translated statement can contain a newline and the files stop
aligning. This check has already caught a rule that corrupted 48 statements the suite would not have
reached for another hour.
