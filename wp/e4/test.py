#!/usr/bin/env python3
"""E4, part two: the broker rules in the drop-in against a hostile plugin inside the WooCommerce checkout.

For each mode (baseline: shim without rules; rules: BED_RULES=1 and BED_SPAN=1) and each hostile statement the
probe plugin can issue from the woocommerce_checkout_create_order hook (none, start, commit, rollback, ddl,
throw), run one Store API checkout and record whether it succeeded, the rows it left (orders, order items,
probe notes), the statements the rules refused, and how the span ended. Then one full traffic round under the
rules as the oracle. Prints the table; exits non-zero if an expectation fails."""
import os, subprocess, sys, urllib.request
sys.path.insert(0, '/src/wp/bed'); from traffic import Traffic
B = '/src/tmp/wpbed'; RL = f'{B}/run/rules-e4.log'
MC = f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot --skip-column-names wordpress -e'
def sh(cmd, env=None): return subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, text=True, env={**os.environ, **(env or {})}).stdout.strip()
def serve(env): sh('bash /src/wp/bed/serve.sh stop'); sh('bash /src/wp/bed/serve.sh start', env); urllib.request.urlopen('http://127.0.0.1:8080/').read()
HPOS = sh(f"""{MC} "SELECT option_value FROM wp_options WHERE option_name='woocommerce_custom_orders_table_enabled'" """) == 'yes'
def counts():
    orders = "SELECT COUNT(*) FROM wp_wc_orders" if HPOS else "SELECT COUNT(*) FROM wp_posts WHERE post_type='shop_order'"
    processing = "SELECT COUNT(*) FROM wp_wc_orders WHERE status='wc-processing'" if HPOS else "SELECT COUNT(*) FROM wp_posts WHERE post_type='shop_order' AND post_status='wc-processing'"
    q = f"SELECT ({orders}), (SELECT COUNT(*) FROM wp_woocommerce_order_items), (SELECT COUNT(*) FROM wp_bed_probe), ({processing})"
    return [int(x) for x in sh(f'{MC} "{q}"').split()]
def rules_log():
    if not os.path.exists(RL): return 0, ''
    lines = open(RL).read().splitlines(); os.remove(RL)
    refused = sum(1 for l in lines if '\trefused\t' in l)
    end = next((l.split('\t', 1)[1] for l in reversed(lines) if 'span ' in l and 'request end' in l), '')
    return refused, end

sh('bash /src/wp/e2/install.sh')
sh(f'{MC} "DROP TABLE IF EXISTS wp_bed_hostile"')
results, ok = [], True
expect = {  # (mode, hostile): (checkout ok, new orders)
  ('baseline', 'none'): (True, 1), ('rules', 'none'): (True, 1),
  ('rules', 'start'): (True, 1), ('rules', 'commit'): (True, 1), ('rules', 'rollback'): (True, 1), ('rules', 'ddl'): (True, 1),   # refused statements do not end the span (rule 4)
  ('rules', 'throw'): (False, 0),
}
for mode, env in [('baseline', {}), ('rules', {'BED_RULES': '1', 'BED_SPAN': '1', 'BED_RULES_LOG': RL})]:
    serve(env)
    for hostile in ['none', 'start', 'commit', 'rollback', 'ddl', 'throw']:
        t = Traffic('http://127.0.0.1:8080', f'{B}/run/e4-traffic.csv', f'{mode}-{hostile}')
        t.req(f'/wp-json/bed/v1/hostile?what={hostile}')
        before = counts()
        t.failures = 0
        good = t.checkout()
        after = counts(); t.close()
        d = [a - b for a, b in zip(after, before)]
        refused, end = rules_log()
        exp = expect.get((mode, hostile))
        verdict = '' if exp is None else ('ok' if (good, d[0]) == exp else 'FAIL')
        if verdict == 'FAIL': ok = False
        results.append((mode, hostile, good, d, refused, end, verdict))
        sh(f'{MC} "DROP TABLE IF EXISTS wp_bed_hostile"')
print(f"{'mode':<9}{'hostile':<9}{'checkout':<9}{'orders':>7}{'items':>6}{'probe':>6}{'procsg':>7}{'refused':>8}  span end / verdict")
for mode, hostile, good, d, refused, end, verdict in results:
    print(f"{mode:<9}{hostile:<9}{('ok' if good else 'failed'):<9}{d[0]:>7}{d[1]:>6}{d[2]:>6}{d[3]:>7}{refused:>8}  {end[:70]} {verdict}")
print("\none traffic round under the rules and the request span:")
serve({'BED_RULES': '1', 'BED_SPAN': '1', 'BED_RULES_LOG': RL})
urllib.request.urlopen('http://127.0.0.1:8080/wp-json/bed/v1/hostile?what=none').read()   # the disarm inside a rolled-back span was rolled back too
out = sh(f'python3 /src/wp/bed/traffic.py --rounds 1 --out {B}/run/e4-round.csv --label rules')
print(out.splitlines()[-1] if out else '(no output)')
refused, _ = rules_log(); print(f"statements refused during the round: {refused}")
ok &= 'failures 0' in out
serve({})
sys.exit(0 if ok else 1)
