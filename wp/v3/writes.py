#!/usr/bin/env python3
"""V3, the other half: the writes a site performs, replayed on both databases.

The read oracle in `oracle.py` compares pages. It says nothing about what a request changed, and a
migration that serves identical pages while writing to the wrong rows has still lost. A found site does not
come with a test for its own forms, so the writes are recorded once as a session and then replayed.

A session is a list of steps a person drove through the site once: add to the cart, check out, post a
comment, submit the contact form. Replaying it needs more than the recorded bytes, because WordPress ties a
nonce to the visitor who asked for the page. A step may therefore capture a value from the response, by
header or by a pattern in the body, and a later step may put that value in its path, its headers or its
body. Without that, a replayed session fails on the second step every time.

Two values come from the runner rather than from the site. `{{run_id}}` is fresh on every run and `{{now}}`
is the clock, and a form that refuses a repeat needs one of them: WordPress answers 409 to a comment whose
text it has already had from that author, so a session with a fixed comment in it passes once and fails
from then on.

The measurement is the row delta: the count of rows in every table before the session and after it. The
same session on PostgreSQL has to produce the same delta. Comparing deltas rather than rows lets a site
whose tables already differ in size still be checked, and it catches the write that went to the wrong
table, which identical pages would hide.

  writes.py run     --session wp/v3/session-bed.json --label mysql --out run/v3/writes-mysql.json
  writes.py compare --a run/v3/writes-mysql.json --b run/v3/writes-pg.json
"""
import argparse, http.cookiejar, json, os, re, secrets, subprocess, sys, time, urllib.error, urllib.parse, urllib.request

B = os.environ.get('B', '/src/tmp/wpbed')


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """Hand the redirect back instead of following it."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

TEMPLATE = re.compile(r'\{\{([a-z_][a-z0-9_]*)\}\}', re.I)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)

    r = sub.add_parser('run')
    r.add_argument('--session', required=True)
    r.add_argument('--base', default='http://127.0.0.1:8080')
    r.add_argument('--label', required=True, help='which database this run is against, for the report')
    r.add_argument('--out', required=True)

    c = sub.add_parser('compare')
    c.add_argument('--a', required=True)
    c.add_argument('--b', required=True)

    t = sub.add_parser('tables')

    a = ap.parse_args()
    sys.exit({'run': run, 'compare': compare, 'tables': tables_cmd}[a.cmd](a))


# --- reading the row counts -----------------------------------------------------------------------------

def sh(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    return p.stdout


def driver():
    """Which database the site is serving from, read from the drop-in slot rather than assumed."""
    return sh('bash /src/wp/bed/dropin.sh which').strip()


def counts():
    """Rows in every table, from whichever database the drop-in points at.

    A count is read from the database and not through WordPress, because the question is what reached the
    database. Reading it through the site would ask the layer under test to report on itself.
    """
    which = driver()
    if which == 'pg':
        out = sh(f'{B}/php-bulk/php /src/wp/bed/pgsql.php '
                 '"SELECT table_name FROM information_schema.tables WHERE table_schema = \'public\'"')
        tables = [t.strip() for t in out.splitlines() if t.strip()]
        rows = {}
        for t in tables:
            n = sh(f'{B}/php-bulk/php /src/wp/bed/pgsql.php "SELECT COUNT(*) FROM \\"{t}\\""').strip()
            rows[t] = int(n) if n.isdigit() else None
        return which, rows
    my = f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot -N -B wordpress -e'
    out = sh(f'{my} "SELECT table_name FROM information_schema.tables WHERE table_schema=\'wordpress\'"')
    tables = [t.strip() for t in out.splitlines() if t.strip()]
    rows = {}
    for t in tables:
        n = sh(f'{my} "SELECT COUNT(*) FROM \\`{t}\\`"').strip()
        rows[t] = int(n) if n.isdigit() else None
    return which, rows


def tables_cmd(a):
    which, rows = counts()
    live = {t: n for t, n in rows.items() if n}
    print(f"drop-in {which}: {len(rows)} tables, {len(live)} with rows, {sum(live.values())} rows in all")
    return 0


# --- replaying the session ------------------------------------------------------------------------------

def fill(text, bag):
    """Put the captured values into a template, and say which name is missing if one is."""
    if text is None:
        return None
    missing = [m.group(1) for m in TEMPLATE.finditer(text) if m.group(1) not in bag]
    if missing:
        raise KeyError(', '.join(missing))
    return TEMPLATE.sub(lambda m: str(bag[m.group(1)]), text)


def run(a):
    session = json.load(open(a.session))
    which, before = counts()
    # Two openers over one cookie jar. A form that redirects on success and re-renders with an error on
    # failure answers 200 either way once redirects are followed, so a step may ask not to follow one and
    # see the redirect itself. The jar is shared, because the session is one visitor throughout.
    jar = http.cookiejar.CookieJar()
    cookies = urllib.request.HTTPCookieProcessor(jar)
    op = urllib.request.build_opener(cookies)
    op.addheaders = [('User-Agent', 'bed-writes/1'), ('Accept-Encoding', 'identity')]
    stay = urllib.request.build_opener(cookies, NoRedirect)
    stay.addheaders = list(op.addheaders)
    # Two values the session did not capture but may need. A form that refuses a repeat needs something
    # fresh in it: WordPress answers 409 to a comment whose text it has already seen from that author, so
    # a session with a fixed comment passes once and fails from then on.
    bag = {'run_id': secrets.token_hex(4), 'now': str(int(time.time()))}
    steps, ok = [], True

    for i, step in enumerate(session['steps']):
        name = step.get('name') or step.get('path', '')
        try:
            path = fill(step['path'], bag)
            body = fill(step.get('body'), bag)
            headers = {k: fill(v, bag) for k, v in (step.get('headers') or {}).items()}
        except KeyError as e:
            print(f"  step {i} {name}: nothing captured for {e}")
            steps.append({'name': name, 'status': None, 'error': f'uncaptured: {e}'})
            ok = False
            break
        if body is not None and 'content_type' in step:
            headers['Content-Type'] = step['content_type']
        rq = urllib.request.Request(a.base + path, data=body.encode() if body else None,
                                    headers=headers, method=step.get('method', 'GET'))
        client = op if step.get('follow', True) else stay
        try:
            with client.open(rq, timeout=180) as r:
                status, payload, hdrs = r.status, r.read(), r.headers
        except urllib.error.HTTPError as e:
            status, payload, hdrs = e.code, e.read(), e.headers
        except Exception as e:
            status, payload, hdrs = 0, str(e).encode(), {}

        got = {}
        for key, how in (step.get('capture') or {}).items():
            if 'header' in how:
                v = hdrs.get(how['header']) if hdrs else None
            else:
                m = re.search(how['body'].encode(), payload, re.S)
                v = m.group(1).decode('utf-8', 'replace') if m else None
            if v is None:
                print(f"  step {i} {name}: captured nothing for {key}")
                ok = False
            else:
                bag[key] = v
                got[key] = v

        expect = step.get('expect', 200)
        good = status == expect
        ok &= good
        steps.append({'name': name, 'status': status, 'expect': expect, 'captured': list(got),
                      'bytes': len(payload)})
        print(f"  step {i} {'ok  ' if good else 'FAIL'} {status} (want {expect})  {name[:70]}"
              + (f"  captured {', '.join(got)}" if got else ''))
        if not good:
            print(f"         {payload[:200]!r}")
            break

    which2, after = counts()
    delta = {t: after.get(t, 0) - n for t, n in before.items() if after.get(t, 0) != n}
    for t in set(after) - set(before):
        delta[t] = after[t]
    write(a.out, {'label': a.label, 'driver': which, 'session': session.get('name', a.session),
                  'steps': steps, 'delta': delta, 'tables_before': len(before), 'tables_after': len(after)})
    print(f"\ndrop-in {which}, {len(steps)} steps, {'all as expected' if ok else 'a step did not do what the session says'}")
    print(f"{len(delta)} tables changed:")
    for t, d in sorted(delta.items(), key=lambda kv: -abs(kv[1])):
        print(f"  {d:+6d}  {t}")
    print(f"written to {a.out}")
    return 0 if ok else 1


def compare(a):
    x, y = json.load(open(a.a)), json.load(open(a.b))
    print(f"{x['label']} ({x['driver']}) against {y['label']} ({y['driver']})")

    bad = 0
    for i, (sx, sy) in enumerate(zip(x['steps'], y['steps'])):
        if sx.get('status') != sy.get('status'):
            print(f"  step {i} answered {sx.get('status')} on {x['label']} and {sy.get('status')} "
                  f"on {y['label']}: {sx['name'][:60]}")
            bad += 1
    if len(x['steps']) != len(y['steps']):
        print(f"  {x['label']} ran {len(x['steps'])} steps and {y['label']} ran {len(y['steps'])}")
        bad += 1

    dx, dy = x['delta'], y['delta']
    for t in sorted(set(dx) | set(dy)):
        if dx.get(t, 0) != dy.get(t, 0):
            print(f"  {t}: {dx.get(t, 0):+d} on {x['label']}, {dy.get(t, 0):+d} on {y['label']}")
            bad += 1
    shared = {t for t in set(dx) & set(dy) if dx[t] == dy[t]}
    print(f"\n{len(shared)} tables changed by the same amount on both, {bad} disagreements")
    return 0 if bad == 0 else 1


def write(path, obj):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, 'w') as f:
        json.dump(obj, f, indent=1)


if __name__ == '__main__':
    main()
