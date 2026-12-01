#!/usr/bin/env python3
"""Compare what WordPress core's suite says on MariaDB against what it says on PostgreSQL.

The number that matters is not how many tests fail on PostgreSQL. Core's suite does not pass cleanly on
every machine, and a test that fails on both engines is telling us about the suite or the host rather than
about the translation. The number that matters is the difference: a unit that passes on MariaDB and fails
on PostgreSQL is a translation fault or a stated limit, and nothing else is.

  report.py [results.tsv]
"""
import collections, sys

PATH = sys.argv[1] if len(sys.argv) > 1 else '/src/tmp/suites/core-results.tsv'

rows = {}
for line in open(PATH):
    f = line.rstrip('\n').split('\t')
    if len(f) != 7:
        continue
    engine, unit = f[0], f[1]
    tests, asserts, errors, failures, skipped = (int(x) for x in f[2:7])
    rows[(engine, unit)] = dict(tests=tests, asserts=asserts, errors=errors,
                               failures=failures, skipped=skipped)

units = sorted({u for _, u in rows})
worse, same, died, absent = [], [], [], []
for u in units:
    a, b = rows.get(('mysql', u)), rows.get(('pg', u))
    if not a or not b:
        absent.append(u)
        continue
    # Zero tests on both engines means the unit has not run, not that it ran and found nothing. A stale
    # row from an earlier attempt looks exactly like this, and counting it as a pass would inflate the
    # number of units that are no worse on PostgreSQL.
    if a['tests'] == 0 and b['tests'] == 0:
        absent.append(u)
        continue
    # A unit with no summary line did not finish. Zero tests on one side and not the other is the loudest
    # signal in the file, because it means the process died rather than the assertions failed.
    if b['tests'] == 0 and a['tests'] > 0:
        died.append((u, a))
        continue
    extra = (b['errors'] + b['failures']) - (a['errors'] + a['failures'])
    if extra > 0:
        worse.append((u, a, b, extra))
    else:
        same.append(u)

tot = lambda key: sum(rows[(e, u)][key] for e, u in rows if e == key[0:0] or True) if False else 0
my_tests = sum(v['tests'] for (e, _), v in rows.items() if e == 'mysql')
pg_tests = sum(v['tests'] for (e, _), v in rows.items() if e == 'pg')
my_bad = sum(v['errors'] + v['failures'] for (e, _), v in rows.items() if e == 'mysql')
pg_bad = sum(v['errors'] + v['failures'] for (e, _), v in rows.items() if e == 'pg')

print(f"{len(units)} units run on both engines")
print(f"  MariaDB:    {my_tests:6d} tests, {my_bad:5d} errors and failures")
print(f"  PostgreSQL: {pg_tests:6d} tests, {pg_bad:5d} errors and failures")
print()

if died:
    print(f"{len(died)} units did not finish on PostgreSQL, which is worse than failing:")
    for u, a in died:
        print(f"  {u:<52} {a['tests']} tests on MariaDB")
    print()

print(f"{len(worse)} units are worse on PostgreSQL, most first:")
for u, a, b, extra in sorted(worse, key=lambda r: -r[3]):
    print(f"  +{extra:<5d} {u:<50} MariaDB {a['errors']}e {a['failures']}f  "
          f"PostgreSQL {b['errors']}e {b['failures']}f  of {b['tests']} tests")
print()
print(f"{len(same)} units are no worse on PostgreSQL")
if absent:
    print(f"{len(absent)} units ran on only one engine: {', '.join(absent[:6])}")
