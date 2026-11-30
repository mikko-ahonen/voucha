#!/usr/bin/env python3
"""S5: the migration engine. One site, in resumable steps, with a verdict per statement shape.

  migrate.py status                  what has been done and what remains
  migrate.py capture                 record the site's statements through the shim
  migrate.py classify                shapes, parse rate, class per shape
  migrate.py verdict [--sample N] [--fresh]   replay each shape against a PostgreSQL copy and record its
                                     verdict; --fresh reloads the copy first, so the two sides hold the
                                     same data and a difference is the dialect rather than the clock
  migrate.py residue [--accept <kind> --because <reason>]   the shapes with no verdict, and the
                                     operator's decision on each kind, recorded with its reason
  migrate.py coverage                the share of a day's statements that hit a verdicted shape
  migrate.py parity                  rows per table on both sides, which the cut-over refuses to skip
  migrate.py cutover [--confirm]     load the data, install the driver, and check the site serves
  migrate.py rollback                back to MariaDB, which stays available until the host is finished

State lives in one JSON file so a migration can stop and resume; nothing is recomputed that still holds.
The operator's decisions (accepting a residue, confirming the cut-over) are recorded in the same file, so
the record of what was approved travels with the site.
"""
import collections, json, os, subprocess, sys, time
B = '/src/tmp/wpbed'
STATE = os.environ.get('BED_MIGRATION_STATE', f'{B}/run/migration.json')
CAP = f'{B}/run/capture-migrate.log'

def load():
    if os.path.exists(STATE): return json.load(open(STATE))
    return {'site': 'bed', 'started': time.strftime('%Y-%m-%d %H:%M'), 'steps': {}, 'verdicts': {}, 'accepted_residue': [], 'cutover': None}
def save(st): json.dump(st, open(STATE, 'w'), indent=1)
def sh(cmd, env=None):
    return subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                          env={**os.environ, **(env or {})}).stdout

def step_capture(st):
    sh('bash /src/wp/e2/install.sh')
    sh('bash /src/wp/bed/serve.sh stop')
    sh('bash /src/wp/bed/serve.sh start', {'BED_CAPTURE': CAP})
    out = sh('python3 /src/wp/bed/traffic.py --rounds 2 --out /dev/null --label migrate')
    sh('bash /src/wp/bed/serve.sh stop'); sh('bash /src/wp/bed/serve.sh start')
    # the capture holds whatever the plugins wrote, bytes included, so it is counted as bytes
    n = sum(1 for _ in open(CAP, 'rb')) if os.path.exists(CAP) else 0
    st['steps']['capture'] = {'statements': n, 'traffic': out.strip().split('\n')[-1] if out else '', 'at': time.strftime('%H:%M')}
    return f"captured {n} statements"

def step_classify(st):
    shapes_txt = f'{B}/run/migrate-shapes.txt'; parse = f'{B}/run/migrate-parse.txt'; js = f'{B}/run/migrate-shapes.json'
    o1 = sh(f'python3 /src/wp/e3/shapes.py {CAP} --out {shapes_txt}')
    sh(f'/src/tmp/wpbed/php-bulk/php /src/wp/e3/parse-check.php {B}/sqlite-di/sqlite-database-integration < {shapes_txt} > {parse}')
    ok = sum(1 for l in open(parse) if l.startswith('ok')); bad = sum(1 for l in open(parse) if l.startswith('FAIL'))
    sh(f'python3 /src/wp/e6/classify.py {CAP} {parse} {js}')
    shapes = json.load(open(js))
    classes = collections.Counter(c['class'] for c in shapes.values())
    st['steps']['classify'] = {'shapes': len(shapes), 'parse_ok': ok, 'parse_fail': bad, 'classes': dict(classes), 'at': time.strftime('%H:%M')}
    return f"{len(shapes)} shapes, parse {ok} ok / {bad} failed, classes {dict(classes)}"

def step_verdict(st, sample, fresh=False):
    js = f'{B}/run/migrate-shapes.json'
    # A verdict is a comparison, so the two sides must hold the same data. The MariaDB copy keeps serving
    # while the PostgreSQL copy ages, and a shape over a table the traffic writes then differs by time
    # rather than by dialect. A real cut-over quiesces the site; here the copy is reloaded first.
    if fresh:
        st.setdefault('steps', {})['reload'] = {'out': sh('python3 /src/wp/e6/load-pg.py').strip().split('\n')[-1],
                                                'at': time.strftime('%H:%M')}
    out = sh(f'python3 /src/wp/s1/dump-schema.py {B}/run/pg-schema.json')
    out = sh(f'python3 /src/wp/s1/replay.py {js} {sample}')
    # the replay prints agreement and the residue by reason; record both
    agree = next((l for l in out.split('\n') if 'agreement:' in l), '').strip()
    reasons = {}
    seen = False
    for l in out.split('\n'):
        if l.startswith('residue by reason'): seen = True; continue
        if seen and l.strip():
            parts = l.strip().split('  ', 1)
            if len(parts) == 2 and parts[0].strip().isdigit():
                # the replay prints the reason and then an example; the kind is the reason alone
                kind = parts[1].split('   e.g. ')[0].strip()
                reasons[kind] = int(parts[0])
    st['verdicts'] = {'agreement': agree, 'residue': reasons, 'sample': sample, 'at': time.strftime('%H:%M')}
    return (agree or 'no agreement line') + f"; residue kinds {len(reasons)}"

def step_residue(st):
    r = st.get('verdicts', {}).get('residue', {})
    if not r: return "no verdict recorded yet; run verdict first"
    lines = [f"  {n:>4}  {k}" + ("   [accepted: " + (st.get('accepted_because', {}).get(k) or 'no reason given') + "]"
             if k in st['accepted_residue'] else "") for k, n in sorted(r.items(), key=lambda x: -x[1])]
    return "residue:\n" + "\n".join(lines)

def step_coverage(st):
    js = f'{B}/run/migrate-shapes.json'
    if not os.path.exists(js): return "classify first"
    shapes = json.load(open(js))
    total = sum(c['statements'] for c in shapes.values())
    verdicted = sum(c['statements'] for c in shapes.values() if c['class'] in ('unchanged', 'translatable', 'check'))
    st['steps']['coverage'] = {'share': round(100 * verdicted / total, 1) if total else 0, 'statements': total}
    return f"{verdicted} of {total} statements hit a shape with a verdict: {100*verdicted/total:.1f}%"

WWW = f'{B}/www'
PGDROPIN = '/src/wp/s3/db-pg.php'
MYDROPIN = '/src/wp/e2/db.php'
PG_ENV = {'BED_PG': '1', 'BED_PG_SCHEMA': f'{B}/run/pg-schema.json',
          'BED_SDI': f'{B}/sqlite-di/sqlite-database-integration'}


def serves(env=None):
    """Does the site answer on its three pages? The check a cut-over is allowed to pass."""
    sh('bash /src/wp/bed/serve.sh stop')
    sh('bash /src/wp/bed/serve.sh start', env)
    out = []
    for u in ['/', '/shop/', '/wp-json/']:
        code = sh(f'curl -sL -o /dev/null -m 60 -w "%{{http_code}}" http://127.0.0.1:8080{u}').strip()
        out.append(f'{u} {code}')
    return all(o.endswith('200') for o in out), ', '.join(out)


def row_parity():
    """Rows per table on both sides. A table that fails to copy is silent: the site reads it as empty
    rather than as an error, so the counts have to be compared before a cut-over rather than after."""
    my_rows = {}
    out = sh(f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot -N -B wordpress -e '
             '"SELECT table_name, table_rows FROM information_schema.tables '
             'WHERE table_schema=\'wordpress\'"')
    tables = [l.split('\t')[0] for l in out.splitlines() if '\t' in l]
    mismatch = []
    for t in tables:
        a = sh(f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot -N -B wordpress '
               f'-e "SELECT COUNT(*) FROM `{t}`"').strip()
        b = sh(f'{B}/php-bulk/php /src/wp/bed/pgsql.php "SELECT COUNT(*) FROM \\"{t}\\""').strip()
        if not a.isdigit():
            continue
        if not b.isdigit() or int(a) != int(b):
            mismatch.append((t, int(a), b if b.isdigit() else 'missing'))
    return len(tables), mismatch


def step_parity(st):
    n, mismatch = row_parity()
    st['parity'] = {'tables': n, 'mismatched': [[t, a, b] for t, a, b in mismatch], 'at': time.strftime('%H:%M')}
    if not mismatch:
        return f"{n} tables, every one with the same number of rows on both sides"
    lines = [f"  {t:<36}{a:>8} on mariadb, {b:>8} on postgresql" for t, a, b in mismatch[:20]]
    return f"{n} tables, {len(mismatch)} with a different number of rows:\n" + "\n".join(lines)


def step_cutover(st, confirm):
    r = st.get('verdicts', {}).get('residue', {})
    unaccepted = [k for k in r if k not in st['accepted_residue']]
    if unaccepted and not confirm:
        return "refused: residue not accepted:\n" + "\n".join("  " + u for u in unaccepted) + "\n(accept with --accept '<reason>' or force with --confirm)"
    # the site's data is reloaded, the driver is installed, and the site must serve. If it does not, the
    # cut-over undoes itself: a migration that cannot be rolled back is not a migration a host would run.
    load_out = sh('python3 /src/wp/e6/load-pg.py').strip().split('\n')[-1]
    n, mismatch = row_parity()
    st['parity'] = {'tables': n, 'mismatched': [[t, a, b] for t, a, b in mismatch], 'at': time.strftime('%H:%M')}
    if mismatch and not confirm:
        return ("refused: the two sides do not hold the same rows, so the site would read a table as empty:\n"
                + "\n".join(f"  {t}: {a} on mariadb, {b} on postgresql" for t, a, b in mismatch[:20])
                + "\n  loader: " + load_out)
    sh(f'python3 /src/wp/s1/dump-schema.py {B}/run/pg-schema.json')
    sh('bash /src/wp/bed/dropin.sh use pg')
    ok, pages = serves(PG_ENV)
    if not ok:
        sh('bash /src/wp/bed/dropin.sh use mysql')
        serves()
        st['cutover'] = None
        return f"cut-over rolled back: the site did not serve on PostgreSQL ({pages})\n  loader: {load_out}"
    st['cutover'] = {'at': time.strftime('%Y-%m-%d %H:%M'), 'forced': bool(unaccepted and confirm),
                     'pages': pages, 'loader': load_out}
    return f"cut over to PostgreSQL: {pages}\n  loader: {load_out}" + (
        "\n  (forced over an unaccepted residue)" if unaccepted else "")


def step_rollback(st):
    """Back to MariaDB. Available until the host says the migration is finished."""
    sh('bash /src/wp/bed/dropin.sh use mysql')
    ok, pages = serves()
    st['cutover'] = None
    return f"rolled back to MariaDB: {pages}" + ('' if ok else '  (the site does not serve: look at the drop-in)')

cmd = sys.argv[1] if len(sys.argv) > 1 else 'status'
st = load()
if cmd == 'capture':   print(step_capture(st))
elif cmd == 'classify': print(step_classify(st))
elif cmd == 'verdict':
    n = int(sys.argv[sys.argv.index('--sample') + 1]) if '--sample' in sys.argv else 200
    print(step_verdict(st, n, '--fresh' in sys.argv))
elif cmd == 'residue':
    if '--accept' in sys.argv:
        kind = sys.argv[sys.argv.index('--accept') + 1]
        why = sys.argv[sys.argv.index('--because') + 1] if '--because' in sys.argv else ''
        known = list(st.get('verdicts', {}).get('residue', {}))
        match = [k for k in known if k == kind] or [k for k in known if kind.lower() in k.lower()]
        if not match:
            print(f"no residue kind matches {kind!r}; the kinds are:")
            for k in known: print('  ' + k)
            sys.exit(1)
        st['accepted_residue'] = sorted(set(st['accepted_residue'] + match))
        st.setdefault('accepted_because', {})[match[0]] = why
        print(f"accepted: {match[0]}" + (f" -- {why}" if why else ''))
    else: print(step_residue(st))
elif cmd == 'coverage': print(step_coverage(st))
elif cmd == 'parity':   print(step_parity(st))
elif cmd == 'cutover':  print(step_cutover(st, '--confirm' in sys.argv))
elif cmd == 'rollback': print(step_rollback(st))
else:
    print(f"migration of {st['site']}, started {st['started']}")
    for k, v in st['steps'].items(): print(f"  {k:<10}{json.dumps(v)[:120]}")
    if st['verdicts']: print(f"  verdict   {st['verdicts'].get('agreement','')}, {len(st['verdicts'].get('residue',{}))} residue kinds")
    print(f"  accepted  {len(st['accepted_residue'])} residue kinds")
    print(f"  cutover   {st['cutover'] or 'not done'}")
save(st)
