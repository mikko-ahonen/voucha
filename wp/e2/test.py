#!/usr/bin/env python3
"""E2: attribution. Installs the shim and the probe plugin, drives four flows, and checks the participants
the shim put on each statement. Then measures the stack walk's cost per query and the shim's overhead on
page time. Prints a table; exits non-zero if an expectation fails."""
import csv, os, re, subprocess, statistics, sys, time, urllib.request
sys.path.insert(0, '/src/wp/bed'); from traffic import Traffic
B = '/src/tmp/wpbed'; CAP = f'{B}/run/capture-e2.log'; COST = f'{B}/run/cost-e2.log'
def sh(cmd, env=None): return subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, text=True, env={**os.environ, **(env or {})}).stdout.strip()
def serve(env): sh('bash /src/wp/bed/serve.sh stop'); sh('bash /src/wp/bed/serve.sh start', env); urllib.request.urlopen('http://127.0.0.1:8080/').read()

sh('bash /src/wp/e2/install.sh')
for f in (CAP, COST):
    if os.path.exists(f): os.remove(f)
serve({'BED_CAPTURE': CAP, 'BED_COST_LOG': COST})
t = Traffic('http://127.0.0.1:8080', f'{B}/run/e2-traffic.csv', 'e2')
t.req('/wp-json/bed/v1/own-write'); t.req('/wp-json/bed/v1/core-user'); t.req('/wp-json/bed/v1/option')
t.req('/bed-probe-page/'); t.checkout(); t.req('/')
t.close()

rows = [l.rstrip('\n').split('\t', 3) for l in open(CAP)]
def find(pattern):
    return [r for r in rows if re.search(pattern, r[3], re.I)]
checks = [
  ('own SQL write (plugin table)',          r'INSERT INTO `?wp_bed_probe`? .*own-write',  lambda s: s == 'bed-probe'),
  ('core user function (users table)',      r'INSERT INTO `?wp_users`?',                   lambda s: s == 'bed-probe'),
  ('core option function (options table)',  r'bed_probe_opt',                              lambda s: s == 'bed-probe'),
  ('hook inside WooCommerce checkout',      r'INSERT INTO `?wp_bed_probe`? .*wc-hook',     lambda s: s.split(',')[0] == 'bed-probe' and 'woocommerce' in s.split(',')),
  ('shortcode rendered by the theme',       r'INSERT INTO `?wp_bed_probe`? .*shortcode',   lambda s: s.split(',')[0] == 'bed-probe' and 'theme:storefront' in s.split(',')),
  ("core's own statements on a page view",  r'^SELECT option_name, option_value FROM `?wp_options`? WHERE autoload', lambda s: s == 'core'),
]
ok = True
print(f"{'flow':<40}{'stack':<36}{'verdict'}")
for name, pat, pred in checks:
    hits = find(pat)
    stacks = sorted({h[1] for h in hits})
    good = bool(hits) and all(pred(s) for s in stacks)
    ok &= good
    print(f"{name:<40}{(', '.join(stacks) or '(no statement matched)'):<36}{'ok' if good else 'FAIL'}")

# cost of the stack walk
cost = [l.split('\t') for l in open(COST)]
q = sum(int(c[1]) for c in cost); us = sum(float(c[2]) for c in cost)
print(f"\nstack walk: {q} queries over {len(cost)} requests, {us/q:.1f} us per query, {us/len(cost)/1000:.2f} ms per request")
per_req = [int(c[1]) for c in cost]
print(f"queries per request: median {statistics.median(per_req):.0f}, max {max(per_req)}")

# overhead on page time: with the shim (no capture) against without, storefront and store api, alternating
def run(label, env):
    serve(env); out = f'{B}/run/e2-overhead.csv'
    sh(f'python3 /src/wp/bed/traffic.py --rounds 2 --no-admin --out {out} --label {label}')
    return out
os.path.exists(f'{B}/run/e2-overhead.csv') and os.remove(f'{B}/run/e2-overhead.csv')
for i in range(2):
    sh('bash /src/wp/e2/uninstall.sh'); out = run('direct', {})
    sh(f'cp /src/wp/e2/db.php {B}/www/wp-content/db.php'); out = run('proxy', {})   # "proxy" label = with shim, for analyze.py
print("\nshim overhead (label proxy = with shim):")
print(sh(f'python3 /src/wp/e1/analyze.py {out}'))
sys.exit(0 if ok else 1)
