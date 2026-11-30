#!/usr/bin/env python3
"""#2 collation: do sorting and case-folding of Finnish and emoji text agree between MariaDB and PostgreSQL?

The harder bed has post titles with ä, ö, å and four-byte emoji. MySQL's default utf8mb4 collation is
case-insensitive and orders by Unicode with Finnish-ish rules; PostgreSQL's default depends on the
database's LC_COLLATE and may be C (byte order) or an ICU locale. This runs ordering, case-insensitive
LIKE, and emoji equality on both and compares, to show which PostgreSQL collation the driver must request
to match MySQL. Requires PostgreSQL loaded with the harder bed's data (reload first).
"""
import subprocess, sys
B = '/src/tmp/wpbed'
MC = [f'{B}/mariadb/bin/mariadb', f'--socket={B}/run/mariadb.sock', '-uroot', '--skip-column-names', '--batch', '--raw', '--default-character-set=utf8mb4', 'wordpress', '-e']
PG = [f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php']
def my(s): r = subprocess.run(MC + [s], capture_output=True, text=True); return r.stdout.strip()
def pg(s): r = subprocess.run(PG + [s], capture_output=True, text=True); return (r.stdout.strip(), r.stderr.strip())
CASES = [
 ("order by Finnish title (first 8)",
  "SELECT post_title FROM wp_posts WHERE post_title REGEXP '[^ -~]' ORDER BY post_title LIMIT 8",
  "SELECT post_title FROM wp_posts WHERE post_title ~ '[^ -~]' ORDER BY post_title LIMIT 8"),
 ("order by title, PostgreSQL asked for an ICU/locale collation",
  "SELECT post_title FROM wp_posts WHERE post_title REGEXP '[^ -~]' ORDER BY post_title LIMIT 8",
  "SELECT post_title FROM wp_posts WHERE post_title ~ '[^ -~]' ORDER BY post_title COLLATE \"und-x-icu\" LIMIT 8"),
 ("case-insensitive LIKE on a Finnish word (ä)",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title LIKE '%ÄÄNEKOSKI%'",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title ILIKE '%ÄÄNEKOSKI%'"),
 ("four-byte emoji equality survives the round trip",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title LIKE '%🇫🇮%'",
  "SELECT COUNT(*) FROM wp_posts WHERE post_title LIKE '%🇫🇮%'"),
]
print(f"{'case':<55}{'agree?'}")
for name, m_sql, p_sql in CASES:
    m = my(m_sql); p, err = pg(p_sql)
    if err and 'ERROR' in err:
        print(f"{name:<55}pg error: {err.splitlines()[-1][:50]}"); continue
    agree = sorted(m.split('\n')) == sorted(p.split('\n'))
    print(f"{name:<55}{'yes' if agree else 'NO'}")
    if not agree:
        print(f"    maria: {m[:70]!r}")
        print(f"    pg   : {p[:70]!r}")
