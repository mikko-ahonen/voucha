#!/usr/bin/env python3
"""#1 Driver: verify each emulation behaviour's PostgreSQL translation against the loaded bed data.

The driver's content is the set of rules that turn a MySQL statement into a PostgreSQL one with the same
result. E6 found eight behaviours where a naive translation errors or differs. Here each behaviour has a
representative MySQL statement and its proposed PostgreSQL translation; the test runs the MySQL form on
MariaDB and the PostgreSQL form on the embedded PostgreSQL copy of the same site, normalises, and compares.
A behaviour whose translation agrees is verified; a difference is a rule still to find.

This validates the rules independently of the parser integration (the AST-based PHP driver is the follow-on).
"""
import collections, re, subprocess, sys
B = '/src/tmp/wpbed'
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names', '--batch', '--raw', 'wordpress', '-e']
PG = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
def my(sql):
    r = subprocess.run(MC + [sql], capture_output=True, text=True); return (r.returncode, r.stdout, r.stderr.strip())
def pg(sql):
    r = subprocess.run(PG + [sql], capture_output=True, text=True); return (r.returncode, r.stdout, r.stderr.strip())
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

# (behaviour, mysql, postgres). Representative statements against the loaded site (wp_posts, wp_postmeta,
# wp_comments, wp_terms, wp_term_taxonomy, wp_term_relationships, wp_options).
CASES = [
 ("aggregate over text column (SUM)",
  "SELECT SUM(meta_value) FROM wp_postmeta WHERE meta_key='_price'",
  "SELECT SUM(NULLIF(meta_value,'')::numeric) FROM wp_postmeta WHERE meta_key='_price'"),
 ("arithmetic over text column (ORDER BY meta_value+0)",
  "SELECT post_id FROM wp_postmeta WHERE meta_key='_price' AND meta_value<>'' ORDER BY meta_value+0 DESC, post_id ASC LIMIT 5",
  "SELECT post_id FROM wp_postmeta WHERE meta_key='_price' AND meta_value<>'' ORDER BY NULLIF(meta_value,'')::numeric DESC, post_id ASC LIMIT 5"),
 ("date part YEAR/MONTH",
  "SELECT YEAR(post_date) AS y, MONTH(post_date) AS m, COUNT(*) FROM wp_posts WHERE post_type='post' GROUP BY y, m ORDER BY y, m",
  "SELECT EXTRACT(YEAR FROM post_date)::int AS y, EXTRACT(MONTH FROM post_date)::int AS m, COUNT(*) FROM wp_posts WHERE post_type='post' GROUP BY y, m ORDER BY y, m"),
 ("DISTINCT with ORDER BY column outside the select list",
  "SELECT DISTINCT t.term_id FROM wp_terms t INNER JOIN wp_term_taxonomy tt ON t.term_id=tt.term_id WHERE tt.taxonomy='category' ORDER BY t.name ASC",
  "SELECT term_id FROM (SELECT DISTINCT t.term_id, t.name FROM wp_terms t INNER JOIN wp_term_taxonomy tt ON t.term_id=tt.term_id WHERE tt.taxonomy='category') s ORDER BY s.name ASC"),
 ("GROUP BY non-aggregated select list (grouped by PK)",
  "SELECT p.ID, p.post_title, COUNT(c.comment_ID) FROM wp_posts p LEFT JOIN wp_comments c ON c.comment_post_ID=p.ID WHERE p.post_type='post' GROUP BY p.ID ORDER BY p.ID",
  "SELECT p.ID, p.post_title, COUNT(c.comment_ID) FROM wp_posts p LEFT JOIN wp_comments c ON c.comment_post_ID=p.ID WHERE p.post_type='post' GROUP BY p.ID ORDER BY p.ID"),
 ("string column compared to integer literal",
  "SELECT COUNT(*) FROM wp_comments WHERE comment_approved=1",
  "SELECT COUNT(*) FROM wp_comments WHERE comment_approved='1'"),
 ("zero date in a comparison",
  "SELECT COUNT(*) FROM wp_posts WHERE post_date >= '2000-01-01'",
  "SELECT COUNT(*) FROM wp_posts WHERE post_date >= '2000-01-01'"),
 ("LIKE case-insensitive (default MySQL collation)",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title LIKE '%HOODIE%'",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title ILIKE '%HOODIE%'"),
 ("backticks and offset-comma LIMIT",
  "SELECT `ID` FROM `wp_posts` WHERE `post_type`='post' ORDER BY `ID` LIMIT 2,3",
  'SELECT "id" FROM "wp_posts" WHERE "post_type"=\'post\' ORDER BY "id" LIMIT 3 OFFSET 2'),
]

print(f"{'behaviour':<52}{'MariaDB':>9}{'Postgres':>10}  verdict")
ok = fail = 0
for name, m_sql, p_sql in CASES:
    rc_m, out_m, err_m = my(m_sql)
    rc_p, out_p, err_p = pg(p_sql)
    if rc_m:
        print(f"{name:<52}{'ERR':>9}{'':>10}  mysql error: {err_m[:40]}"); fail += 1; continue
    if rc_p:
        print(f"{name:<52}{'ok':>9}{'ERR':>10}  pg error: {err_p.splitlines()[0][:50] if err_p else '?'}"); fail += 1; continue
    rm, rp = norm(out_m), norm(out_p)
    same = sorted(map(str, rm)) == sorted(map(str, rp))
    print(f"{name:<52}{len(rm):>9}{len(rp):>10}  {'verified' if same else 'DIFFERS'}")
    ok += same; fail += (not same)
print(f"\n{ok} verified, {fail} to fix, of {len(CASES)}")
sys.exit(0 if fail == 0 else 1)
