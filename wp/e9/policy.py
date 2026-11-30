#!/usr/bin/env python3
"""E9: build a site's policy file from the shim's capture log.

For each participant the capture shows writing, the tables it wrote and, on the shared tables, the row
scopes it named (post types, option name prefixes, meta key prefixes). Control writes are NOT proposed:
every control grant goes to core and to nobody else, and an operator who wants a plugin named adds it by
hand. A participant the capture never shows writing gets an empty write grant, which is the fail-closed
default of design 8.3.

  policy.py <capture.log> --prefix wp_ --out policy.json
"""
import argparse, collections, json, re, sys
sys.path.insert(0, '/src/wp/e5')
from grants import scope_of, prefix as scope_prefix, split_values, unq   # the same extraction as E5

ap = argparse.ArgumentParser(); ap.add_argument('log'); ap.add_argument('--prefix', default='wp_'); ap.add_argument('--out', required=True)
a = ap.parse_args()
P = re.escape(a.prefix)
TABLE = r"`?(" + P + r"[a-z0-9_]+)`?"
write_re = re.compile(r"^\s*(?:INSERT\s+(?:IGNORE\s+)?INTO|REPLACE\s+INTO|UPDATE(?:\s+IGNORE)?|DELETE\s+FROM|DELETE\s+\w+\s+FROM)\s+" + TABLE, re.I)
update_re = re.compile(r"^\s*UPDATE\s+" + TABLE, re.I)

tables = collections.defaultdict(set)      # participant -> tables written
scopes = collections.defaultdict(lambda: collections.defaultdict(set))   # participant -> (table, col) -> prefixes
seen = set()
for line in open(a.log, errors='replace'):
    parts = line.rstrip('\n').split('\t', 3)
    if len(parts) < 4: continue
    stack = parts[1].split(','); sql = parts[3]
    seen.update(stack)
    m = write_re.match(sql) or update_re.match(sql)
    if not m: continue
    t = m.group(1).lower()
    sc = scope_of(t, sql)
    for p in stack:                         # the stack rule: every participant on it needs the grant
        tables[p].add(t)
        if sc:
            # a write whose rows the capture could not read leaves the scope at 'any': the grant is then
            # table-level for that participant, and the control check of 8.1 still applies to every row
            scopes[p][(t, sc[0])].add('any' if sc[1] in ('(unparsed)', '(not constrained)') else scope_prefix(sc[1]))

# The control writes of design 8.1, less the cron option: WordPress keeps every schedule in one option row
# that any plugin calling wp_schedule_event writes, so the row is not protectable at row granularity. The
# capture shows core and the membership plugin writing it in ordinary use (E9).
CONTROL = {
  f'{a.prefix}users': ['*'],
  f'{a.prefix}usermeta': ['wp_capabilities', 'wp_user_level'],
  f'{a.prefix}options': ['active_plugins', 'stylesheet', 'template', 'siteurl', 'home',
                         'users_can_register', 'default_role'],
}
# Rows any participant may write: the transient options and the cron option. A transient is a cache entry whose name carries a
# hash or an id, so the set is unbounded and no capture enumerates it; none of the control names is a
# transient, so sharing them gives nothing away. The cron option is shared for a different reason: WordPress
# keeps every schedule in one row, which any plugin calling wp_schedule_event writes, so scheduled code is
# not protectable at row granularity and the design says so (8.1). These are decisions of the policy's
# shape, not observations.
SHARED = { f'{a.prefix}options': { 'option_name': [ '_transient_', '_site_transient_', 'cron' ] } }
policy = {'prefix': a.prefix, 'control': CONTROL, 'shared_scope': SHARED, 'participants': {}}
for p in sorted(seen):
    ent = {'write': sorted(tables.get(p, ())), 'scope': {}, 'control': []}
    for (t, col), vals in sorted(scopes.get(p, {}).items()):
        ent['scope'].setdefault(t, {})[col] = sorted(vals)
    policy['participants'][p] = ent
policy['participants'].setdefault('core', {'write': [], 'scope': {}, 'control': []})
policy['participants']['core']['control'] = ['*']        # core holds every control grant; no plugin does
json.dump(policy, open(a.out, 'w'), indent=1, sort_keys=True)
print(f"participants {len(policy['participants'])}, with write grants "
      f"{sum(1 for e in policy['participants'].values() if e['write'])}, control grants: "
      + ', '.join(p for p, e in policy['participants'].items() if e['control']))
for p, e in sorted(policy['participants'].items(), key=lambda x: -len(x[1]['write'])):
    print(f"  {p:<22}{len(e['write']):>3} tables, scopes on {len(e['scope'])} of them")
