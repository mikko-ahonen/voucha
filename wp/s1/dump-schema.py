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
# conflict targets: the primary key and the unique indexes, so ON DUPLICATE KEY can become ON CONFLICT
qk = ("SELECT t.relname, i.relname, array_to_string(array_agg(a.attname ORDER BY k.ord), ',') "
      "FROM pg_class t JOIN pg_index ix ON ix.indrelid=t.oid JOIN pg_class i ON i.oid=ix.indexrelid "
      "JOIN LATERAL unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) ON true "
      "JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=k.attnum "
      "WHERE ix.indisunique AND t.relkind='r' GROUP BY t.relname, i.relname, ix.indisprimary "
      "ORDER BY ix.indisprimary DESC")
r2 = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', qk], capture_output=True, text=True)
uniq = {}
for line in r2.stdout.strip().split('\n'):
    if not line.strip(): continue
    parts = line.split('\t')
    if len(parts) < 3: continue
    tbl, _idx, colstr = parts[0].lower(), parts[1], parts[2].lower()
    uniq.setdefault('@unique:' + tbl, []).append(colstr)   # every unique index, primary key first
out.update({k: '|'.join(v) for k, v in uniq.items()})

# The case of every MySQL column, so the driver can hand a caller back the key it asked for. MySQL
# matches an identifier without regard to case and returns the column named as the table declares it;
# PostgreSQL folds an unquoted identifier to lower case. A plugin reading $row->comment_ID finds nothing
# if the key is comment_id, so the driver restores the case from this map.
mysql = subprocess.run([f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '-N', '-B',
                        'information_schema', '-e',
                        "SELECT TABLE_NAME, COLUMN_NAME FROM COLUMNS WHERE TABLE_SCHEMA='wordpress'"],
                       capture_output=True, text=True)
cases = 0
for line in mysql.stdout.strip().split('\n'):
    if '\t' not in line: continue
    tbl, col = line.split('\t')[:2]
    if col != col.lower():
        out['@case:' + tbl.lower() + '.' + col.lower()] = col
        cases += 1
json.dump(out, open(sys.argv[1], 'w'))
print(f"{cases} columns whose MySQL name is not lower case")
print(f"{len(qual)} qualified columns, {sum(1 for c,ts in bycol.items() if len(ts)==1)} unambiguous bare names")
