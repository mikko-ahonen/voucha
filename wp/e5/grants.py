#!/usr/bin/env python3
"""E5: grants observed per participant from the shim's capture log.

For each statement: the tables it reads and writes (from FROM, JOIN, INTO, UPDATE, DELETE FROM), and on the
shared tables the row scope the write names: post_type on wp_posts, option_name on wp_options, meta_key on the
meta tables. Two attributions are reported: the innermost participant, and the stack rule (every participant
on the stack is charged with the statement). Prints the grant table per plugin and which participants write
the users table, the user metadata table or the active-plugins option."""
import collections, re, sys
TABLE = r"`?(wp_[a-z0-9_]+)`?"
reads_re = re.compile(r"\b(?:FROM|JOIN)\s+" + TABLE, re.I)
write_re = re.compile(r"^\s*(?:INSERT\s+(?:IGNORE\s+)?INTO|REPLACE\s+INTO|UPDATE(?:\s+IGNORE)?|DELETE\s+FROM|DELETE\s+\w+\s+FROM)\s+" + TABLE, re.I)
update_tables_re = re.compile(r"^\s*UPDATE\s+" + TABLE + r"(?:\s*,\s*" + TABLE + r")*", re.I)

def split_values(s):
    """Split a VALUES (...) or SET a=b, c=d list at top-level commas, honouring quotes."""
    out, cur, q, i = [], [], None, 0
    while i < len(s):
        c = s[i]
        if q:
            cur.append(c)
            if c == '\\' and i + 1 < len(s): cur.append(s[i+1]); i += 1
            elif c == q: q = None
        elif c in "'\"": q = c; cur.append(c)
        elif c == ',': out.append(''.join(cur).strip()); cur = []
        else: cur.append(c)
        i += 1
    if cur: out.append(''.join(cur).strip())
    return out
def unq(v): v = v.strip(); return v[1:-1] if len(v) >= 2 and v[0] in "'\"" else v

def scope_of(table, sql):
    """The row scope a write names: (kind, value) or None."""
    col = {'wp_posts': 'post_type', 'wp_options': 'option_name', 'wp_postmeta': 'meta_key', 'wp_usermeta': 'meta_key', 'wp_termmeta': 'meta_key'}.get(table)
    if not col: return None
    m = re.match(r"^\s*(?:INSERT\s+(?:IGNORE\s+)?INTO|REPLACE\s+INTO)\s+`?\w+`?\s*\(([^)]*)\)\s*VALUES\s*\((.*?)\)\s*(?:ON DUPLICATE.*|)$", sql, re.I | re.S)
    if m:
        cols = [c.strip().strip('`') for c in m.group(1).split(',')]; vals = split_values(m.group(2))
        if col in cols and len(vals) == len(cols): return (col, unq(vals[cols.index(col)]))
        return (col, '(unparsed)')
    m = re.search(r"`?\b" + col + r"\b`?\s*=\s*('(?:[^'\\]|\\.)*'|\"[^\"]*\"|\d+)", sql, re.I)
    if m: return (col, unq(m.group(1)))
    m = re.search(r"`?\b" + col + r"\b`?\s+IN\s*\(([^)]*)\)", sql, re.I)
    if m: return (col, 'one of ' + ','.join(unq(v) for v in split_values(m.group(1))[:3]))
    return (col, '(not constrained)')

def prefix(v):
    """A readable prefix for an option, meta key or post type: the leading word(s) before a digit or hash."""
    v = re.sub(r"\d.*$", "", v); return v[:40]


def main():
    log = sys.argv[1]
    by = {'innermost': collections.defaultdict(lambda: {'r': set(), 'w': set(), 'scope': collections.defaultdict(set), 'n': 0}),
          'stack': collections.defaultdict(lambda: {'r': set(), 'w': set(), 'scope': collections.defaultdict(set), 'n': 0})}
    users_writers = collections.defaultdict(set)
    for line in open(log, errors='replace'):
        parts = line.rstrip('\n').split('\t', 3)
        if len(parts) < 4: continue
        stack = parts[1].split(','); sql = parts[3]
        reads = set(t.lower() for t in reads_re.findall(sql))
        writes = set()
        m = write_re.match(sql)
        if m: writes.add(m.group(1).lower())
        mu = update_tables_re.match(sql)
        if mu: writes |= set(t.lower() for t in mu.groups() if t)
        reads -= writes
        scopes = [(t, scope_of(t, sql)) for t in writes]
        for mode, parts_ in (('innermost', [stack[0]]), ('stack', stack)):
            for p in parts_:
                g = by[mode][p]; g['r'] |= reads; g['w'] |= writes; g['n'] += 1
                for t, sc in scopes:
                    if sc: g['scope'][(t, sc[0])].add(prefix(sc[1]) if sc[1] not in ('(unparsed)', '(not constrained)') else sc[1])
        for t in writes:
            if t in ('wp_users', 'wp_usermeta'): users_writers[t].add(stack[0])
        if 'wp_options' in writes and re.search(r"'active_plugins'", sql): users_writers['active_plugins option'].add(stack[0])

    for mode in ('innermost', 'stack'):
        print(f"=== grants by the {mode} rule")
        for p, g in sorted(by[mode].items(), key=lambda x: -x[1]['n']):
            own = {t for t in g['r'] | g['w'] if p != 'core' and p.replace('-', '_') in t or (p == 'woocommerce' and ('wc_' in t or 'woocommerce' in t)) or (p == 'wordpress-seo' and 'yoast' in t) or (p == 'paid-memberships-pro' and 'pmpro' in t) or (p == 'wpforms-lite' and 'wpforms' in t) or (p == 'elementor' and 'e_' in t) or (p == 'akismet' and 'akismet' in t)}
            print(f"{p}: {g['n']} statements, reads {len(g['r'])} tables, writes {len(g['w'])} tables ({len(g['w'] & own)} its own)")
            print("  writes: " + ', '.join(sorted(g['w'])))
            for (t, col), vals in sorted(g['scope'].items()):
                print(f"  {t}.{col}: " + ', '.join(sorted(vals))[:300])
    print("=== who writes the users table, the user metadata table, the active-plugins option (innermost participant)")
    for k, v in users_writers.items(): print(f"  {k}: " + ', '.join(sorted(v)))

if __name__ == '__main__':
    main()
