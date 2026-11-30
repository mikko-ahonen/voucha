#!/usr/bin/env python3
"""E6: replay a sample of statements against MariaDB and the PostgreSQL copy and compare the results.

Takes shapes.json from classify.py, picks every SELECT shape in the unchanged, translatable and check classes
(up to --sample, with the original literals of one captured statement each), applies the one-to-one
translations (backticks to double quotes, LIMIT a, b to LIMIT b OFFSET a, RAND to random, IFNULL to COALESCE,
REGEXP to ~), runs both, and compares the rows as sorted multisets and in order. A shape that agrees is
'same'; a difference is a finding with the statement in hand; an error on PostgreSQL is 'error', classified
by its message. Writes the verdicts to --out and prints the counts."""
import argparse, collections, json, re, subprocess
B = '/src/tmp/wpbed'
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names', '--batch', '--raw', 'wordpress', '-e']
PG = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
ap = argparse.ArgumentParser(); ap.add_argument('shapes'); ap.add_argument('--sample', type=int, default=200); ap.add_argument('--out', required=True)
a = ap.parse_args()

def translate(sql):
    s = sql
    s = re.sub(r'`([^`]*)`', lambda m: '"' + m.group(1).lower() + '"', s)     # identifier case: MySQL folds, PostgreSQL does not
    s = re.sub(r'\bLIMIT\s+(\d+)\s*,\s*(\d+)', r'LIMIT \2 OFFSET \1', s, flags=re.I)
    s = re.sub(r'\bRAND\s*\(\s*\)', 'random()', s, flags=re.I)
    s = re.sub(r'\bIFNULL\s*\(', 'COALESCE(', s, flags=re.I)
    s = re.sub(r'\bREGEXP\b', '~', s, flags=re.I)
    s = re.sub(r'\bSQL_CALC_FOUND_ROWS\b', '', s, flags=re.I)
    s = re.sub(r'\s+(FOR UPDATE|LOCK IN SHARE MODE)\s*$', '', s, flags=re.I)
    # emulation rules verified in driver increment 1 (wp/driver/emulations.py)
    s = re.sub(r'\bLIKE\b', 'ILIKE', s, flags=re.I)                              # default MySQL collation is case-insensitive
    s = re.sub(r'\bYEAR\s*\(([^()]+)\)', r'EXTRACT(YEAR FROM \1)::int', s, flags=re.I)
    s = re.sub(r'\bMONTH\s*\(([^()]+)\)', r'EXTRACT(MONTH FROM \1)::int', s, flags=re.I)
    s = re.sub(r'\bDAYOFMONTH\s*\(([^()]+)\)', r'EXTRACT(DAY FROM \1)::int', s, flags=re.I)
    s = re.sub(r'\bDAY\s*\(([^()]+)\)', r'EXTRACT(DAY FROM \1)::int', s, flags=re.I)
    s = re.sub(r'\bHOUR\s*\(([^()]+)\)', r'EXTRACT(HOUR FROM \1)::int', s, flags=re.I)
    return s
def run_my(sql):
    r = subprocess.run(MC + [sql], capture_output=True, text=True); return (r.returncode, r.stdout, r.stderr.strip())
def run_pg(sql):
    r = subprocess.run(PG + [sql], capture_output=True, text=True); return (r.returncode, r.stdout, r.stderr.strip())
def norm_rows(text, mysql):
    rows = []
    for line in text.split('\n'):
        if line == '': continue
        cells = []
        for c in line.split('\t'):
            if c == 'NULL': cells.append(None); continue
            if re.fullmatch(r'-?\d+\.\d+', c): c = str(float(c))            # 5.00 and 5.0 agree
            if re.fullmatch(r'\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(\.\d+)?', c): c = c[:19]
            cells.append(c)
        rows.append(tuple(cells))
    return rows
def classify_error(msg):
    m = msg.lower()
    for k, v in [('does not exist', 'missing column or function'), ('operator does not exist', 'type mismatch (coercion)'), ('invalid input syntax', 'type mismatch (coercion)'),
                 ('must appear in the group by', 'GROUP BY rule'), ('syntax error', 'syntax'), ('relation', 'missing table')]:
        if k in m: return v
    return 'other: ' + msg[:60]

shapes = json.load(open(a.shapes))
cands = [(sh, c) for sh, c in shapes.items() if c['class'] in ('unchanged', 'translatable', 'check') and re.match(r'\s*SELECT\b', c['example'], re.I)]
cands.sort(key=lambda x: -x[1]['statements'])
cands = cands[:a.sample]
verdicts = collections.Counter(); errors = collections.Counter(); out = []
for sh, c in cands:
    sql = c['example']; rc_m, out_m, err_m = run_my(sql)
    if rc_m: verdicts['mariadb error'] += 1; out.append({'shape': sh, 'verdict': 'mariadb error', 'error': err_m}); continue
    rc_p, out_p, err_p = run_pg(translate(sql))
    if rc_p: k = classify_error(err_p); verdicts['error'] += 1; errors[k] += 1; out.append({'shape': sh, 'verdict': 'error', 'kind': k, 'error': err_p[:200], 'sql': translate(sql)[:300]}); continue
    rm, rp = norm_rows(out_m, True), norm_rows(out_p, False)
    if sorted(map(str, rm)) == sorted(map(str, rp)):
        v = 'same' if rm == rp or not re.search(r'\bORDER BY\b', sql, re.I) else 'same rows, different order'
    else:
        v = 'different rows'
    verdicts[v] += 1
    out.append({'shape': sh, 'verdict': v, 'class': c['class'], 'features': c['features'], 'statements': c['statements'],
                'rows_mariadb': len(rm), 'rows_postgresql': len(rp), 'example': sql[:300], 'translated': translate(sql)[:300]} if v != 'same' else {'shape': sh, 'verdict': v, 'class': c['class']})
print(f"replayed {len(cands)} SELECT shapes (of {sum(1 for _, c in shapes.items() if c['class'] in ('unchanged','translatable','check'))} eligible)")
for v, n in verdicts.most_common(): print(f"  {v:<28}{n:>5}")
if errors:
    print("errors by kind:")
    for k, n in errors.most_common(): print(f"  {k:<40}{n:>5}")
print("\nfindings (different rows, different order, errors), by statements in the capture:")
for o in sorted([o for o in out if o['verdict'] not in ('same',)], key=lambda o: -shapes[o['shape']]['statements'])[:12]:
    print(f"  [{o['verdict']}] {shapes[o['shape']]['statements']} statements: {o['shape'][:150]}")
    if 'error' in o: print(f"      {o['error'][:160]}")
json.dump(out, open(a.out, 'w'), indent=1)
