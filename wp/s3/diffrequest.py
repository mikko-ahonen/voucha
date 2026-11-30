#!/usr/bin/env python3
"""S3: which statement of a request answered differently on PostgreSQL than on MariaDB.

A statement that fails is easy to find; a statement that succeeds and returns the wrong answer is not. The
driver's trace records, for every statement of a request, the MySQL form, the PostgreSQL form and how many
rows PostgreSQL returned. This replays each of those statements against MariaDB and reports the ones whose
row count differs. The first difference is usually the cause and the rest are its consequences.

  diffrequest.py <trace.log> [--request <id>] [--limit N]

Writes nothing. Reads only, so it is safe against the running bed.
"""
import argparse, collections, re, subprocess
B = '/src/tmp/wpbed'
PG_CMD = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names',
      '--batch', '--raw', '--default-character-set=utf8mb4', 'wordpress', '-e']


def count(cmd, sql):
    """How many rows the statement returns, counted by the database rather than by lines of output: a
    post's content holds newlines, and counting lines turns one row into seventy-three."""
    body = sql.strip().rstrip(';').strip()
    wrapped = 'SELECT COUNT(*) FROM (' + body + ') AS bed_cnt'
    r = subprocess.run(cmd + [wrapped], capture_output=True, text=True)
    if r.returncode:
        first = next((l for l in (r.stderr or '').splitlines() if l.strip() and not l.startswith('--')), '')
        return None, first[:90]
    out = r.stdout.strip().split('\n')[0].strip()
    return (int(out) if out.isdigit() else None), None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('trace')
    ap.add_argument('--request', help='only this request id, as the tag records it')
    ap.add_argument('--limit', type=int, default=0, help='stop after this many differences')
    a = ap.parse_args()

    seen = collections.Counter()
    diffs = 0
    for line in open(a.trace, errors='replace'):
        parts = line.rstrip('\n').split('\t')
        if len(parts) < 4:
            continue
        affected, pg_rows, mysql_sql, pg_sql = parts[0], parts[1], parts[2], parts[3]
        if not re.match(r'\s*(SELECT|SHOW|DESC)', mysql_sql, re.I):
            continue
        tag = re.search(r'/\*\s*bed\s.*?r=(\S+)', mysql_sql)
        req = tag.group(1) if tag else '-'
        if a.request and req != a.request:
            continue
        clean = re.sub(r'\s*/\*\s*bed\s.*?\*/\s*$', '', mysql_sql)
        key = clean[:200]
        if seen[key]:
            continue
        seen[key] += 1
        my_rows, err = count(MC, clean)
        if err is not None:
            print(f'  mariadb refused: {err}\n    {clean[:150]}')
            continue
        if my_rows is None:
            continue
        pg_count, pg_err = count(PG_CMD, re.sub(r'\s*/\*\s*bed\s.*?\*/\s*$', '', pg_sql))
        if pg_count is None:
            print(f'  postgresql refused: {pg_err}\n    {clean[:150]}')
            continue
        if my_rows != pg_count:
            diffs += 1
            print(f'DIFFERENT  mariadb {my_rows} rows, postgresql {pg_count}  [{req}]')
            print(f'  mysql: {clean[:220]}')
            pg_clean = re.sub(r'/\*.*?\*/', '', pg_sql)
            print(f'  pg:    {pg_clean[:220]}')
            if a.limit and diffs >= a.limit:
                break
    print(f'\n{len(seen)} distinct statements compared, {diffs} answered differently')


if __name__ == '__main__':
    main()
