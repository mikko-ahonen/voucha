#!/usr/bin/env python3
"""S4: compile the policy file into PostgreSQL roles and row-level security.

The same policy the broker enforces in PHP becomes a second enforcer in the database:
  - a role per participant, with the table privileges its write grant names;
  - row-level security on the three control tables, so a control row can be written only by a role the
    policy names for it;
  - FORCE ROW LEVEL SECURITY, so the table owner obeys the policies too.
The broker then issues SET LOCAL ROLE for each participant's statements inside the one shared transaction.
A connection that the broker did not make still cannot write a control row, which is the property MariaDB
cannot express at all (it has no row-level security).

  compile-policy.py <policy.json> --out policy.sql [--apply]
"""
import argparse, json, subprocess, sys
B = '/src/tmp/wpbed'
ap = argparse.ArgumentParser(); ap.add_argument('policy'); ap.add_argument('--out', required=True); ap.add_argument('--apply', action='store_true')
a = ap.parse_args()
P = json.load(open(a.policy))
prefix = P.get('prefix', 'wp_')
control = P.get('control', {})
parts = P.get('participants', {})

def role(p): return 'r_' + p.replace('-', '_').replace(':', '_').replace('.', '_')
ctl_tables = list(control.keys())
sql = ["-- generated from the policy by wp/s4/compile-policy.py; the broker's policy as database enforcement",
       "SET client_min_messages = warning;"]

# the role the application connects as: no table privileges of its own, only the right to become participants
sql += [f"DO $$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='wp_site') THEN CREATE ROLE wp_site NOLOGIN; END IF; END$$;"]
for p in parts:
    r = role(p)
    sql += [f"DO $$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='{r}') THEN CREATE ROLE {r} NOLOGIN; END IF; END$$;",
            f"GRANT {r} TO wp_site;"]

# every participant may read everything (the policy confines writes and deletes only)
sql += ["GRANT USAGE ON SCHEMA public TO wp_site;"]
for p in parts:
    sql += [f"GRANT USAGE ON SCHEMA public TO {role(p)};",
            f"GRANT SELECT ON ALL TABLES IN SCHEMA public TO {role(p)};"]

# table write privileges per the policy's write grant
for p, e in parts.items():
    r = role(p)
    for t in e.get('write', []):
        sql += [f"GRANT INSERT, UPDATE, DELETE ON {t} TO {r};"]
    # a participant named for a control write needs the privilege on that table too
    for c in e.get('control', []):
        for t in (ctl_tables if c == '*' else [c]):
            sql += [f"GRANT INSERT, UPDATE, DELETE ON {t} TO {r};"]

# row-level security on the control tables
def ctl_role_list(table):
    out = []
    for p, e in parts.items():
        cs = e.get('control', [])
        if '*' in cs or table in cs: out.append(role(p))
    return out

for table, keys in control.items():
    named = ctl_role_list(table)
    sql += [f"ALTER TABLE {table} ENABLE ROW LEVEL SECURITY;",
            f"ALTER TABLE {table} FORCE ROW LEVEL SECURITY;",
            f"DROP POLICY IF EXISTS p_read ON {table};",
            f"CREATE POLICY p_read ON {table} FOR SELECT USING (true);"]
    if keys == ['*']:
        # the whole table is control: only the named roles may write it
        cond = " OR ".join([f"pg_has_role(current_user, '{r}', 'MEMBER')" for r in named]) or "false"
        sql += [f"DROP POLICY IF EXISTS p_write ON {table};",
                f"CREATE POLICY p_write ON {table} FOR ALL USING ({cond}) WITH CHECK ({cond});"]
    else:
        col = 'option_name' if table == prefix + 'options' else 'meta_key'
        keylist = ", ".join("'" + k.replace("'", "''") + "'" for k in keys)
        named_cond = " OR ".join([f"pg_has_role(current_user, '{r}', 'MEMBER')" for r in named]) or "false"
        # a row whose key is a control key may be written only by a named role; other rows are free
        cond = f"({col} NOT IN ({keylist}) OR {named_cond})"
        sql += [f"DROP POLICY IF EXISTS p_write ON {table};",
                f"CREATE POLICY p_write ON {table} FOR ALL USING ({cond}) WITH CHECK ({cond});"]

open(a.out, 'w').write("\n".join(sql) + "\n")
print(f"wrote {a.out}: {len(sql)} statements, {len(parts)} roles, RLS on {len(control)} control tables")
if a.apply:
    r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php'] + sql, capture_output=True, text=True)
    errs = [l for l in r.stderr.splitlines() if 'ERROR' in l]
    print(f"applied; errors: {len(errs)}")
    for e in errs[:8]: print("  " + e[:140])
