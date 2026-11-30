#!/usr/bin/env python3
"""E7: the cache rules. With the persistent object cache drop-in installed, a checkout that the span rolls back
(the probe's hostile exception) must leave no value from its writes in the persistent cache.

Two modes: write-through (every cache write goes to the store at once, as a Redis cache does today) and
write-behind (the shim's rule: the queue is written at request end only if the span committed). The measure is
the number of persistent entries in the posts and post_meta groups that name a post the database does not
have, after the rolled-back checkout. Then one traffic round with the drop-in, the span and the rules on, as
the oracle. Exits non-zero if write-behind leaves a stale entry or the round fails."""
import os, shutil, subprocess, sys, urllib.request
sys.path.insert(0, '/src/wp/bed'); from traffic import Traffic
B = '/src/tmp/wpbed'; CD = f'{B}/run/bed-cache'; CL = f'{B}/run/cache-e7.log'; RL = f'{B}/run/rules-e7.log'
MC = f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot --skip-column-names wordpress -e'
def sh(cmd, env=None): return subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, text=True, env={**os.environ, **(env or {})}).stdout.strip()
def serve(env): sh('bash /src/wp/bed/serve.sh stop'); sh('bash /src/wp/bed/serve.sh start', env); urllib.request.urlopen('http://127.0.0.1:8080/').read()
def post_ids(): return set(int(x) for x in sh(f'{MC} "SELECT ID FROM wp_posts"').split())
def stale():
    out = []
    for group in ('posts', 'post_meta'):
        d = f'{CD}/{group}'
        if not os.path.isdir(d): continue
        ids = post_ids()
        for k in os.listdir(d):
            try: pid = int(k)
            except ValueError: continue
            if pid not in ids: out.append((group, pid))
    return out
def cache_log():
    if not os.path.exists(CL): return ''
    s = open(CL).read().strip().splitlines(); os.remove(CL); return s[-1] if s else ''

sh('bash /src/wp/e2/install.sh')
shutil.copy('/src/wp/e7/object-cache.php', f'{B}/www/wp-content/object-cache.php')
base = {'BED_RULES': '1', 'BED_SPAN': '1', 'BED_RULES_LOG': RL, 'BED_CACHE_DIR': CD, 'BED_CACHE_LOG': CL}
results, ok = [], True
for mode, extra in [('write-through', {'BED_CACHE_WRITE_THROUGH': '1'}), ('write-behind', {})]:
    shutil.rmtree(CD, ignore_errors=True)
    serve({**base, **extra})
    t = Traffic('http://127.0.0.1:8080', f'{B}/run/e7-traffic.csv', mode)
    t.req('/shop/'); t.req('/product/hoodie/')                       # warm the persistent cache
    t.req('/wp-json/bed/v1/hostile?what=throw')
    before = post_ids(); t.failures = 0
    good = t.checkout(); t.close()
    s = stale(); last = cache_log()
    entries = sum(len(files) for _, _, files in os.walk(CD))
    results.append((mode, good, len(post_ids() - before), entries, len(s), s[:3], last))
    if mode == 'write-behind' and s: ok = False
print(f"{'mode':<14}{'checkout':<9}{'new posts':>10}{'cache entries':>14}{'stale':>6}  examples / last queue action")
for mode, good, newp, entries, n, ex, last in results:
    print(f"{mode:<14}{('ok' if good else 'failed'):<9}{newp:>10}{entries:>14}{n:>6}  {ex} {last}")
print("\none traffic round with the drop-in, the span and the rules:")
shutil.rmtree(CD, ignore_errors=True); serve(base)
urllib.request.urlopen('http://127.0.0.1:8080/wp-json/bed/v1/hostile?what=none').read()   # the disarm inside the rolled-back span was rolled back too
out = sh(f'python3 /src/wp/bed/traffic.py --rounds 1 --out {B}/run/e7-round.csv --label cache')
print(out.splitlines()[-1] if out else '(no output)'); ok &= 'failures 0' in out
os.remove(f'{B}/www/wp-content/object-cache.php'); serve({})
sys.exit(0 if ok else 1)
