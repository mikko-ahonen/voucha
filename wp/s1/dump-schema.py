#!/usr/bin/env python3
"""S1: dump PostgreSQL column types for the translator's casts.

Writes {"table.column": type, "column": type-if-unambiguous}. The translator uses it to decide when an
aggregate or arithmetic is applied to a text column, which MySQL coerces and PostgreSQL does not.
"""
import collections, json, subprocess, sys
B = '/src/tmp/wpbed'
# Which MySQL database the column cases come from. The bed's site is "wordpress"; a test suite or a found
# site has its own name, and the map is useless if it describes a different database's tables.
MYDB = sys.argv[2] if len(sys.argv) > 2 else 'wordpress'
# And which PostgreSQL database the types and the unique indexes come from. These have to be the same
# database the driver will run against: the conflict target for ON DUPLICATE KEY is read from here, and a
# map of another database's indexes leaves the statement untranslated rather than wrong, which then
# arrives at PostgreSQL as a syntax error.
PGDB = sys.argv[3] if len(sys.argv) > 3 else MYDB
q = ("SELECT table_name || '.' || column_name, data_type FROM information_schema.columns "
     "WHERE table_schema='public'")
r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', '-d', PGDB, q], capture_output=True, text=True)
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
r2 = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', '-d', PGDB, qk], capture_output=True, text=True)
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
                        f"SELECT TABLE_NAME, COLUMN_NAME FROM COLUMNS WHERE TABLE_SCHEMA='{MYDB}'"],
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
