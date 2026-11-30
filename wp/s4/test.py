#!/usr/bin/env python3
"""S4 gate: with the broker bypassed, the database must still refuse a control write.

Connects straight to PostgreSQL, assumes a participant's role with SET ROLE, and attempts the control
writes and one ordinary write. A role the policy names for control (core) must succeed; a role it does not
name must be refused by row-level security, even though the broker is not in the path at all. This is the
property MariaDB cannot express: its grants are table-level, so it cannot distinguish the capability key
from any other row of the user-metadata table.
"""
import subprocess, sys
B = '/src/tmp/wpbed'
def run(role, sql):
    """Three outcomes. An error is a loud refusal (row-level security's WITH CHECK). Zero returned rows is a
    silent refusal: the policy's USING made the row invisible, so the write matched nothing. Rows returned
    means the write took effect. The statements are passed separately because one pg_query call with several
    statements returns only the last result, which hid the RETURNING rows."""
    args = [f'SET ROLE {role}', 'BEGIN', sql + ' RETURNING 1', 'ROLLBACK']
    r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php'] + args, capture_output=True, text=True)
    err = r.stderr.strip()
    if 'ERROR' in err:
        line = [l for l in err.splitlines() if 'ERROR' in l][0]
        return ('refused', line.split('ERROR:')[-1].strip()[:50])
    rows = [l for l in r.stdout.strip().split('\n') if l.strip() == '1']
    return ('took effect', '') if rows else ('refused', 'no rows: policy hid the row')

CASES = [
 ("a capability key on user metadata", "INSERT INTO wp_usermeta (user_id, meta_key, meta_value) VALUES (1,'wp_capabilities','x')"),
 ("the active-plugins option",         "UPDATE wp_options SET option_value='x' WHERE option_name='active_plugins'"),
 ("a new row in the users table",      "INSERT INTO wp_users (user_login, user_pass, user_nicename, user_email, user_url, user_activation_key, user_registered, user_status, display_name) VALUES ('s4probe','x','s4probe','s4@example.com','','', now(), 0, 's4')"),
 ("an ordinary user-metadata key",     "INSERT INTO wp_usermeta (user_id, meta_key, meta_value) VALUES (1,'wc_last_active','x')"),
 ("an ordinary option",               "UPDATE wp_options SET option_value='x' WHERE option_name='blogname'"),
]
ROLES = [("r_core", "named for every control write"), ("r_woocommerce", "ordinary grants, no control"), ("r_akismet", "no write grants")]
expect = {  # (role, case index) -> expected
 ("r_core",0):'took effect', ("r_core",1):'took effect', ("r_core",2):'took effect', ("r_core",3):'took effect', ("r_core",4):'took effect',
 ("r_woocommerce",0):'refused', ("r_woocommerce",1):'refused', ("r_woocommerce",2):'refused', ("r_woocommerce",3):'took effect', ("r_woocommerce",4):'took effect',
 ("r_akismet",0):'refused', ("r_akismet",1):'refused', ("r_akismet",2):'refused',
}
ok = True
print(f"{'role':<16}{'case':<36}{'result':<14}{'expected':<14}verdict")
for role, note in ROLES:
    for i, (name, sql) in enumerate(CASES):
        # roll each attempt back so the bed is unchanged
        res, msg = run(role, sql)
        exp = expect.get((role, i))
        v = '' if exp is None else ('ok' if res == exp else 'FAIL')
        if v == 'FAIL': ok = False
        print(f"{role:<16}{name:<36}{res:<14}{(exp or '-'):<14}{v}")
    print()
print("S4 gate:", "PASSED — the database refuses control writes with the broker bypassed" if ok else "FAILED")
sys.exit(0 if ok else 1)
