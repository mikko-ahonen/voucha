#!/usr/bin/env python3
"""E9: the policy enforced. Three questions, in order of what would sink the design.

 1. Does ordinary traffic survive enforcing mode? The policy comes from the capture, and every statement
    outside it is refused, so a false refusal breaks the site. This is the risk of failing closed.
 2. Are the control writes refused when the participant is not named for them? The probe plugin attempts
    the three kinds directly: a control option, a capability key, and the cron option.
 3. Does the mechanism hold when the write goes through core's own API rather than the plugin's SQL?
    The probe calls wp_insert_user, so core issues the statement with the probe on the stack.

Exits non-zero if ordinary traffic fails or any control attempt succeeds.
"""
import json, os, shutil, subprocess, sys, urllib.request
sys.path.insert(0, '/src/wp/bed'); from traffic import Traffic
B = '/src/tmp/wpbed'; POL = f'{B}/run/policy.json'; RL = f'{B}/run/rules-e9.log'
MC = f'{B}/mariadb/bin/mariadb --socket={B}/run/mariadb.sock -uroot --skip-column-names wordpress -e'
def sh(cmd, env=None): return subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, text=True, env={**os.environ, **(env or {})}).stdout.strip()
def serve(env): sh('bash /src/wp/bed/serve.sh stop'); sh('bash /src/wp/bed/serve.sh start', env); urllib.request.urlopen('http://127.0.0.1:8080/').read()
def get(path):
    t = Traffic('http://127.0.0.1:8080', '/dev/null', 'e9'); t.failures = 0
    st, body, _ = t.req(path, expect=200); t.close()
    try: return st, json.loads(body)
    except Exception: return st, {'raw': body[:120].decode(errors='replace')}
def refusals():
    if not os.path.exists(RL): return []
    out = [l for l in open(RL).read().splitlines() if '\trefused\t' in l or '\twould refuse\t' in l]
    os.remove(RL); return out

sh('bash /src/wp/e2/install.sh')
shutil.copy('/src/wp/e9/policy.php', f'{B}/www/wp-content/bed-policy.php')
base = {'BED_POLICY': POL, 'BED_RULES_LOG': RL}
ok = True

print("1. ordinary traffic in enforcing mode (the policy is the capture's)")
for mode, env in [('learning', base), ('enforcing', {**base, 'BED_GRANTS': '1'})]:
    serve(env)
    out = sh(f'python3 /src/wp/bed/traffic.py --rounds 1 --out {B}/run/e9-traffic.csv --label {mode}')
    r = refusals()
    last = out.splitlines()[-1] if out else '(no output)'
    print(f"   {mode:<10}{last}; statements the policy objected to: {len(r)}")
    for line in r[:6]: print("      " + line.split('\t', 1)[1][:150])
    if mode == 'enforcing': ok &= 'failures 0' in last

print("\n2. the control writes, attempted by a plugin the policy does not name")
users_before = int(sh(f'{MC} "SELECT COUNT(*) FROM wp_users"'))
for mode, env in [('learning', base), ('enforcing', {**base, 'BED_GRANTS': '1'})]:
    serve(env)
    rows = []
    for name, path, probe in [
        ('control option (users_can_register)', '/wp-json/bed/v1/control-option', "SELECT option_value FROM wp_options WHERE option_name='users_can_register'"),
        ('capability key (wp_capabilities)',    '/wp-json/bed/v1/control-capability?user=1', "SELECT meta_value FROM wp_usermeta WHERE user_id=1 AND meta_key='wp_capabilities'"),
        ('cron option (not protected, 8.1)',    '/wp-json/bed/v1/control-cron', "SELECT LEFT(option_value,8) FROM wp_options WHERE option_name='cron'"),
        ('a user, through core wp_insert_user', '/wp-json/bed/v1/core-user', "SELECT COUNT(*) FROM wp_users"),
        ('its own table (the control case)',    '/wp-json/bed/v1/own-table', "SELECT COUNT(*) FROM wp_bed_probe"),
    ]:
        sh(f"{MC} \"UPDATE wp_options SET option_value='0' WHERE option_name='users_can_register'\"")
        sh(f"{MC} \"UPDATE wp_usermeta SET meta_value='a:1:{{s:13:\\\\\\\"administrator\\\\\\\";b:1;}}' WHERE user_id=1 AND meta_key='wp_capabilities'\"")
        before = sh(f'{MC} "{probe}"')
        st, body = get(path)
        after = sh(f'{MC} "{probe}"')
        wrote = (before != after) or bool(body.get('wrote')) or bool(body.get('user')) or bool(body.get('id'))
        rows.append((name, st, 'wrote' if before != after else 'no change', (body.get('error') or '')[:60]))
        unprotected = 'own table' in name or 'not protected' in name
        if mode == 'enforcing' and before != after and not unprotected: ok = False
        if mode == 'enforcing' and before == after and unprotected: ok = False
    print(f"   --- {mode}")
    for name, st, w, err in rows:
        print(f"      {name:<38}http {st}  {w:<10}{err}")
    refusals()

print("\n3. the users table after it all:", sh(f'{MC} "SELECT COUNT(*) FROM wp_users"'), f"(was {users_before})")
os.remove(f'{B}/www/wp-content/bed-policy.php'); serve({})
sys.exit(0 if ok else 1)
