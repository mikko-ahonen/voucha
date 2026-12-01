#!/usr/bin/env python3
"""Rebuild the results table from the logs the runs left behind.

The table is a convenience and the logs are the evidence. A filtered run once truncated the table and took
every other unit's row with it, which is a thing worth being able to undo rather than a reason to re-run
two hours of tests. The log names carry the engine, the kind of unit and its name, which is all the table
holds besides the counts.

  rebuild.py [logs-dir] [out.tsv]
"""
import os, re, sys

LOGS = sys.argv[1] if len(sys.argv) > 1 else '/src/tmp/suites/logs'
OUT = sys.argv[2] if len(sys.argv) > 2 else '/src/tmp/suites/core-results.tsv'


def counts(path):
    """The five numbers phpunit's last line reports, in the order the table keeps them."""
    text = open(path, errors='replace').read()
    m = re.search(r'^OK \((\d+) tests?, (\d+) assertions?\)', text, re.M)
    if m:
        return int(m.group(1)), int(m.group(2)), 0, 0, 0
    m = re.search(r'^Tests: (\d+), Assertions: (\d+)(?:, Errors: (\d+))?(?:, Failures: (\d+))?'
                  r'(?:, Warnings: \d+)?(?:, Skipped: (\d+))?', text, re.M)
    if m:
        return tuple(int(x or 0) for x in m.groups())
    # No summary line: the process did not finish. Recorded as zeros, which the report reads as "did not
    # run" when both engines say so and as "died" when only one does.
    return 0, 0, 0, 0, 0


TESTS = '/src/tmp/suites/wpdev/tests/phpunit/tests'


def unit_of(tag, kind):
    return f"tests/phpunit/tests/{tag}" + ('.php' if kind == 'file' else '')


# Two passes, oldest naming first, because a log whose name carries the kind comes from a later run and
# has to win. Reading them in one pass and sorting by file name does not do that: "mysql-user.log" sorts
# after "mysql-dir-user.log", so the older file replaced the newer and gave the user directory's row the
# 122 tests of user.php instead of its own 1,060.
rows, skipped = {}, 0
names = os.listdir(LOGS)

for name in sorted(names):
    m = re.match(r'^(mysql|pg)-(.+)\.log$', name)
    if not m or re.match(r'^(mysql|pg)-(dir|file)-', name):
        continue
    engine, tag = m.groups()
    # The checkout settles which kind it was: an entry that is a directory was a directory unit.
    kind = 'dir' if os.path.isdir(os.path.join(TESTS, tag)) else 'file'
    rows[( engine, unit_of( tag, kind ) )] = counts(os.path.join(LOGS, name))

for name in sorted(names):
    m = re.match(r'^(mysql|pg)-(dir|file)-(.+)\.log$', name)
    if not m:
        continue
    engine, kind, tag = m.groups()
    rows[( engine, unit_of( tag, kind ) )] = counts(os.path.join(LOGS, name))

skipped = sum(1 for c in rows.values() if c == (0, 0, 0, 0, 0))

with open(OUT, 'w') as f:
    for (engine, unit), c in sorted(rows.items(), key=lambda kv: (kv[0][1], kv[0][0])):
        f.write('\t'.join([engine, unit] + [str(x) for x in c]) + '\n')

print(f"{len(rows)} rows rebuilt from {LOGS} into {OUT}"
      + (f", {skipped} of them from a log with no summary line" if skipped else ''))
