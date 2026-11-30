#!/usr/bin/env python3
"""S1 gate: the corpus through the lexer-driven translator, differentially against MariaDB.

Takes the shapes file produced by the classifier, translates each shape's captured example with the PHP
translator (one process for the whole batch), runs the MySQL form on MariaDB and the PostgreSQL form on the
embedded PostgreSQL, and compares. Reports agreement and the residue by reason, so the number is comparable
with the regex path's.
"""
import collections, json, re, subprocess, sys
B = '/src/tmp/wpbed'
SDI = f'{B}/sqlite-di/sqlite-database-integration'
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names', '--batch', '--raw',
      '--default-character-set=utf8mb4', 'wordpress', '-e']
PG = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
shapes = json.load(open(sys.argv[1]))
limit = int(sys.argv[2]) if len(sys.argv) > 2 else 250
cands = [(sh, c) for sh, c in shapes.items() if re.match(r'\s*SELECT\b', c['example'], re.I)]
cands.sort(key=lambda x: -x[1]['statements'])
cands = cands[:limit]
# translate the whole batch in one PHP process
src = "\n".join(c['example'].replace('\n', ' ') for _, c in cands) + "\n"
import os
args = [f'{B}/php-bulk/php', '/src/wp/s1/translate.php', SDI]
schema = f'{B}/run/pg-schema.json'
if os.path.exists(schema): args += ['--schema', schema]
r = subprocess.run(args, input=src, capture_output=True, text=True)
translated = r.stdout.rstrip('\n').split('\n')
if len(translated) != len(cands):
    print(f"translator returned {len(translated)} lines for {len(cands)} inputs; aborting"); sys.exit(2)

def norm(text):
    rows = []
    for line in text.split('\n'):
        if line == '': continue
        cells = []
        for c in line.split('\t'):
            if c in ('NULL', '\\N'): cells.append(None); continue
            if re.fullmatch(r'-?\d+\.\d+', c): c = str(float(c))
            if re.fullmatch(r'\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(\.\d+)?', c): c = c[:19]
            cells.append(c)
        rows.append(tuple(cells))
    return rows

v = collections.Counter(); reasons = collections.Counter(); examples = {}
for (sh, c), pg_sql in zip(cands, translated):
    if pg_sql.startswith('-- UNTRANSLATED'):
        v['untranslated'] += 1; reasons['translator could not lex/parse'] += 1; continue
    rm = subprocess.run(MC + [c['example']], capture_output=True, text=True)
    if rm.returncode: v['mariadb error'] += 1; continue
    rp = subprocess.run(PG + [pg_sql], capture_output=True, text=True)
    if rp.returncode or 'ERROR' in rp.stderr:
        msg = (rp.stderr or '').split('\n')[0]
        k = ('needs the column type (cast)' if 'does not exist' in msg and ('function' in msg or 'operator' in msg)
             else 'GROUP BY not on a key' if 'GROUP BY' in msg
             else 'DISTINCT/ORDER BY' if 'SELECT DISTINCT' in msg
             else 'missing relation' if 'relation' in msg
             else 'other: ' + msg.split('ERROR:')[-1].strip()[:44])
        v['pg error'] += 1; reasons[k] += 1; examples.setdefault(k, sh[:80]); continue
    a, b = norm(rm.stdout), norm(rp.stdout)
    if sorted(map(str, a)) == sorted(map(str, b)):
        v['same'] += 1
        continue
    # A shape can differ because the translation is wrong, or because the answer moved. The MariaDB copy
    # keeps serving traffic while the PostgreSQL copy is a snapshot, so a query about scheduled actions or
    # recent orders differs by time. Ask MariaDB the same question again: if its own answer has changed,
    # the comparison is not about the translation.
    again = subprocess.run(MC + [c['example']], capture_output=True, text=True)
    if not again.returncode and norm(again.stdout) != a:
        v['answer moved'] += 1
        reasons["the site's own answer changed between the two runs"] += 1
        examples.setdefault("the site's own answer changed between the two runs", sh[:80])
        continue
    v['different rows'] += 1
    reasons['different rows'] += 1
    examples.setdefault('different rows', sh[:80])
tot = sum(v.values())
print(f"S1 gate: {tot} SELECT shapes through the lexer-driven translator")
for k, n in v.most_common(): print(f"  {k:<18}{n:>5}  {100*n/tot:>5.1f}%")
comparable = tot - v['answer moved']
print(f"  agreement: {100*v['same']/tot:.1f}% of all shapes, "
      f"{100*v['same']/comparable:.1f}% of the {comparable} whose answer held still")
print("residue by reason:")
for k, n in reasons.most_common(): print(f"  {n:>4}  {k}" + (f"   e.g. {examples[k][:60]}" if k in examples else ''))
