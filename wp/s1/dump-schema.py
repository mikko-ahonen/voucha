#!/usr/bin/env python3
"""S1: dump PostgreSQL column types for the translator's casts.

Writes {"table.column": type, "column": type-if-unambiguous}. The translator uses it to decide when an
aggregate or arithmetic is applied to a text column, which MySQL coerces and PostgreSQL does not.
"""
import collections, json, subprocess, sys
B = '/src/tmp/wpbed'
q = ("SELECT table_name || '.' || column_name, data_type FROM information_schema.columns "
     "WHERE table_schema='public'")
r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', q], capture_output=True, text=True)
qual = {}; bycol = collections.defaultdict(set)
for line in r.stdout.strip().split('\n'):
    if not line.strip(): continue
    k, t = line.split('\t')
    qual[k.lower()] = t
    bycol[k.split('.', 1)[1].lower()].add(t)
out = dict(qual)
for c, ts in bycol.items():
    if len(ts) == 1: out[c] = next(iter(ts))
json.dump(out, open(sys.argv[1], 'w'))
print(f"{len(qual)} qualified columns, {sum(1 for c,ts in bycol.items() if len(ts)==1)} unambiguous bare names")
