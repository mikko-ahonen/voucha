#!/usr/bin/env python3
"""Point this at a WordPress installation and it says whether the site can be converted.

Read-only. It opens no socket to the site, writes nothing, and changes nothing. The answer is one of
three, with the reasons and the work list behind it:

  GREEN   every plugin reaches the database through wpdb, the schema carries over, and every MySQL
          construct found in the code is one the driver handles. Convert it.
  YELLOW  the site can be converted after named work: remove a plugin, turn off a database cache,
          re-encrypt a column. The work list says what and why.
  RED     something here cannot be carried at all. The reasons say what, so the answer can be argued
          with rather than taken on trust.

  audit.py <wordpress root> [--db <mysql socket>] [--json <file>]

The rules come from measurement rather than from taste: every blocker below was met on a real site and is
recorded in docs/design/wordpress-feasibility-results.md.
"""
import argparse, collections, json, os, re, subprocess, sys

# --- what the driver handles, taken from the translator's own rules -------------------------------------
HANDLED = {
    'backtick identifiers', 'LIKE as ILIKE', 'LIMIT with an offset comma', 'IFNULL', 'RAND',
    'SQL_CALC_FOUND_ROWS', 'FOUND_ROWS', 'LOCK IN SHARE MODE', 'ON DUPLICATE KEY', 'REPLACE INTO',
    'YEAR MONTH DAY HOUR MINUTE', 'UNIX_TIMESTAMP', 'DATE_ADD and DATE_SUB', 'CONVERT_TZ',
    'system variables', 'HEX and UNHEX', 'CHAR_LENGTH', 'LCASE and UCASE', 'CURDATE', 'FROM_UNIXTIME',
    'UTC_TIMESTAMP', 'SHOW TABLES', 'DESCRIBE', 'SHOW INDEX', 'information_schema.TABLES',
    'an empty IN list', 'a JOIN with no ON', 'loose GROUP BY', 'DISTINCT with an outside ORDER BY',
    'the empty string in a numeric column', 'arithmetic on a text column', 'MySQL column types in DDL',
    'AUTO_INCREMENT', 'inline KEY definitions', 'AES_ENCRYPT and AES_DECRYPT',
}

# What each finding means. "ask" means the static phase cannot answer it and the capture must.
# what to look for in the capture before believing a static finding
CONFIRM = {
    'full-text MATCH AGAINST': r'\bMATCH\s*\([^)]{1,200}\)\s*AGAINST\b',
    'HANDLER': r'\bHANDLER\s+`?\w+`?\s+(OPEN|READ)\b',
    'stored procedure call': r'\bCALL\s+`?\w+`?\s*\(',
    'LOCK TABLES': r'\bLOCK\s+TABLES\b',
}

MEANING = {
    'wpdb connection handle':      ('ask',    "the driver replaces wpdb, not mysqli, so this code gets a PostgreSQL connection; whether that matters depends on whether it runs"),
    'mysqli called directly':      ('ask',    'the same fault seen directly; the capture and the handle log say whether this path is taken'),
    'the removed mysql extension': ('note',   'dead on PHP 7 and later, so it cannot run at all'),
    'its own PDO connection':      ('ask',    'a second connection the broker does not mediate; the question is whether it is opened'),
    'full-text MATCH AGAINST':     ('block',  'PostgreSQL full-text search is a different language and a different index, so the query must be rewritten by hand'),
    'HANDLER':                     ('block',  'a MySQL-only row cursor outside SQL, with nothing to translate it to'),
    'stored procedure call':       ('block',  'the loader carries tables and indexes, not server-side code'),
    'LOCK TABLES':                 ('work',   'PostgreSQL has no equivalent; the request span serialises what needs it'),
    'AES_ENCRYPT':                 ('work',   'pgcrypto cannot read what MySQL encrypted, so the column must be re-encrypted during the move'),
    'GROUP_CONCAT':                ('work',   'string_agg says the same thing with its arguments in a different order; not yet in the driver'),
    'FIND_IN_SET':                 ('work',   'expressible, not yet in the driver'),
    'INSERT IGNORE':               ('work',   'ON CONFLICT DO NOTHING says the same thing; not yet in the driver'),
    'REGEXP':                      ('work',   'PostgreSQL spells it ~ and its character classes differ; not yet in the driver'),
    'STRAIGHT_JOIN':               ('note',   'a MySQL planner hint with no equivalent, and it can be dropped'),
    'SQL_CALC_FOUND_ROWS':         ('note',   'the driver keeps the count itself'),
}


def tokenise(content_dir, php, scanner):
    """PHP reads the plugins with its own tokeniser. A question about code is asked of code, and a
    question about SQL is asked only of strings that look like statements. Grep cannot tell the
    difference: the first version of this audit reported a MySQL HANDLER in three plugins, and every
    match was the English word handler in a sentence."""
    r = subprocess.run([php, scanner, content_dir], capture_output=True, text=True)
    if r.returncode != 0 or not r.stdout.strip():
        print('the scanner failed:', (r.stderr or '')[:200]); return None
    return json.loads(r.stdout)


def schema_facts(socket, db):
    """Features of the schema the loader would have to carry. Read from the catalogue, not guessed."""
    def q(sql):
        r = subprocess.run(['/src/tmp/wpbed/mariadb/bin/mariadb', f'--socket={socket}', '-uroot', '-N', '-B',
                            'information_schema', '-e', sql], capture_output=True, text=True)
        return [l for l in r.stdout.strip().split('\n') if l.strip()] if r.returncode == 0 else None
    out = {}
    out['triggers'] = q(f"SELECT trigger_name FROM triggers WHERE trigger_schema='{db}'") or []
    out['routines'] = q(f"SELECT routine_name FROM routines WHERE routine_schema='{db}'") or []
    out['events'] = q(f"SELECT event_name FROM events WHERE event_schema='{db}'") or []
    out['generated'] = q(f"SELECT CONCAT(table_name,'.',column_name) FROM columns "
                         f"WHERE table_schema='{db}' AND extra LIKE '%GENERATED%'") or []
    out['fulltext'] = q(f"SELECT DISTINCT CONCAT(table_name,'.',index_name) FROM statistics "
                        f"WHERE table_schema='{db}' AND index_type='FULLTEXT'") or []
    out['spatial'] = q(f"SELECT CONCAT(table_name,'.',column_name) FROM columns WHERE table_schema='{db}' "
                       f"AND data_type IN ('geometry','point','linestring','polygon')") or []
    out['tables'] = q(f"SELECT COUNT(*) FROM tables WHERE table_schema='{db}'") or ['?']
    return out


# A page cache serves a stored copy of a page instead of building it. More than one of them active makes
# the same URL answer differently from one request to the next, because which stored copy replies depends
# on which cache got there first. The bed showed this: three identical requests for one category archive
# returned two different orderings of its post list while the database returned the same rows in the same
# order every time. Nothing can be verified against a site that does that.
#
# Each entry names the file that does the caching, so the finding carries its evidence rather than resting
# on the plugin's name. The name is matched anywhere in the plugin, not at a fixed path, because a vendor
# moving its own tree should not silently turn the evidence off. Asset optimisers are absent: autoptimize
# combines scripts and styles and never answers a page from store.
#
# The five verified against an installation are w3-total-cache, litespeed-cache, wp-super-cache,
# wp-fastest-cache and wp-optimize, which is what the bed carries. The rest are from each plugin's
# published source and are unconfirmed here, so a site that has one will report the plugin as active with
# its file unfound, which understates the evidence rather than inventing it.
PAGE_CACHES = {
    'w3-total-cache': 'PgCache_ContentGrabber.php',
    'litespeed-cache': 'file.cls.php',
    'wp-super-cache': 'wp-cache-phase2.php',
    'wp-fastest-cache': 'cache.php',
    'wp-optimize': 'class-wpo-page-cache.php',
    'cache-enabler': 'cache_enabler_engine.class.php',
    'hyper-cache': 'advanced-cache.php',
    'comet-cache': 'AdvancedCache.php',
    'breeze': 'execute-cache.php',
    'swift-performance-lite': 'class-swift-performance-cache.php',
    'nitropack': 'nitropack.php',
    'wp-rocket': 'cache.php',
}


def page_caches(content_dir, active):
    """Which active plugins answer a page from store, with the file that does it."""
    out = []
    for slug in sorted(active):
        want = PAGE_CACHES.get(slug)
        if not want:
            continue
        root = os.path.join(content_dir, 'plugins', slug)
        found = None
        for here, dirs, files in os.walk(root):
            if want in files:
                found = os.path.relpath(os.path.join(here, want), root)
                break
        out.append((slug, found or 'active, but the file that does its caching was not found'))
    return out


def active_plugins(socket, db):
    """The plugins WordPress loads, read from the option it loads them from."""
    r = subprocess.run(['/src/tmp/wpbed/mariadb/bin/mariadb', f'--socket={socket}', '-uroot', '-N', '-B',
                        db, '-e', "SELECT option_value FROM wp_options WHERE option_name='active_plugins'"],
                       capture_output=True, text=True)
    if r.returncode != 0:
        return []
    return sorted(set(re.findall(r'"([a-z0-9][a-z0-9._-]*)/', r.stdout)))


def capture_breadth(seen):
    """How much of the site the capture actually saw.

    Every verdict that leans on a capture leans on this. A capture of one crawl says what that crawl did,
    and reporting its size next to the verdict is what lets a reader decide whether absence means anything.
    """
    rows = [l.split('\t', 1)[0] for l in seen.split('\n') if l]
    requests = {r for r in rows if r}
    ctx = collections.Counter(r.rsplit('/', 1)[-1] for r in requests)
    return {'statements': len(rows), 'requests': len(requests),
            'contexts': sorted(ctx.items(), key=lambda kv: -kv[1])}


def dropins(content_dir):
    out = {}
    for name in ('db.php', 'object-cache.php', 'advanced-cache.php'):
        p = os.path.join(content_dir, name)
        if os.path.exists(p):
            head = open(p, 'rb').read(4000)
            ours = b'Bed_Attribution_DB' in head or b'Bed_PG_DB' in head
            out[name] = 'ours' if ours else 'another plugin owns this slot'
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('root')
    ap.add_argument('--db-socket', default='/src/tmp/wpbed/run/mariadb.sock')
    ap.add_argument('--db-name', default='wordpress')
    ap.add_argument('--php', default='/src/tmp/wpbed/php-bulk/php')
    ap.add_argument('--scanner', default='/src/wp/audit/scan.php')
    ap.add_argument('--capture', help='a capture from learning mode; without it the colour stays unknown')
    ap.add_argument('--baseline', help="a V3 oracle baseline; pages it marks unstable are nondeterminism "
                                       "the site was seen to produce, not inferred from the plugin list")
    ap.add_argument('--json')
    a = ap.parse_args()
    content = os.path.join(a.root, 'wp-content')
    if not os.path.isdir(content):
        print(f'no wp-content under {a.root}'); return 2

    scanned = tokenise(content, a.php, a.scanner)
    if scanned is None:
        return 2
    sch = schema_facts(a.db_socket, a.db_name)
    drop = dropins(content)

    blocks, work, asks, notes = [], [], [], []
    for who, kinds in sorted(scanned['findings'].items()):
        for kind in ('code', 'sql'):
            for label, files in sorted(kinds.get(kind, {}).items()):
                verdict, why = MEANING.get(label, ('ask', 'not classified'))
                where = f"{len(files)} file{'s' if len(files) != 1 else ''}, e.g. {sorted(files)[0]}"
                item = (who, f'{label}: {where}', why)
                {'block': blocks, 'work': work, 'ask': asks, 'note': notes}[verdict].append(item)

    # facts about the data, which no code path can avoid
    for kind, names in (('trigger', sch['triggers']), ('stored routine', sch['routines']),
                        ('scheduled event', sch['events'])):
        if names:
            blocks.append(('the database', f"{len(names)} {kind}(s): {', '.join(names[:4])}",
                           'the loader carries tables, columns and unique indexes, not server-side code'))
    if sch['spatial']:
        blocks.append(('the database', f"{len(sch['spatial'])} spatial column(s)",
                       'PostGIS is a separate decision, not part of this move'))
    if sch['generated']:
        work.append(('the database', f"{len(sch['generated'])} generated column(s)",
                     'PostgreSQL has them with different syntax; the loader does not emit them yet'))
    if sch['fulltext']:
        work.append(('the database', f"{len(sch['fulltext'])} full-text index(es)",
                     'PostgreSQL needs a different index and a different query'))
    for name, state in sorted(drop.items()):
        if state != 'ours':
            work.append(('the installation', f'{name} is taken: {state}',
                         "WordPress serves one drop-in per slot, and the broker needs db.php, so that plugin's database cache must be off"))

    # Page caching. One is a condition on how the site is measured. Two or more is work, because the site
    # answers the same URL differently depending on which cache replies, and a migration cannot be
    # verified against output that is not repeatable.
    caches = page_caches(content, active_plugins(a.db_socket, a.db_name))
    if len(caches) > 1:
        named = ', '.join(f'{slug} ({marker})' for slug, marker in caches)
        work.append(('the installation', f'{len(caches)} page caches are active: {named}',
                     'each answers the same URL from its own store, so the site returns different bytes '
                     'for identical requests and no comparison before and after the move can be trusted; '
                     'leave one on'))
    elif len(caches) == 1:
        slug, marker = caches[0]
        notes.append(('the installation', f'one page cache is active: {slug} ({marker})',
                      'the pages recorded before the move must be the cached ones, because those are what '
                      'visitors are served; warm the cache before recording and again before comparing'))

    # What the site was seen to do, which beats what its plugin list implies.
    if a.baseline and os.path.exists(a.baseline):
        pages = json.load(open(a.baseline)).get('pages', {})
        unstable = [u for u, v in pages.items() if not v.get('stable', True)]
        if unstable:
            work.append(('the installation',
                         f'{len(unstable)} of {len(pages)} recorded pages answered inconsistently, '
                         f'e.g. {unstable[0]}',
                         'the site returned different bytes for identical requests, so these pages cannot '
                         'show whether the move preserved them; find what varies and turn it off'))

    # A static finding cannot be a verdict. Wordfence carries SQL fragments as test data in its own
    # injection parser, so a full-text MATCH AGAINST in its files is not a statement the site runs. The
    # capture settles it: every statement in the capture went to the database, so it is SQL by definition.
    observed = bool(a.capture) and os.path.exists(a.capture)
    breadth, unseen = None, []
    if observed:
        seen = open(a.capture, errors='replace').read()
        breadth = capture_breadth(seen)
        confirmed = []
        for who, what, why in blocks:
            label = what.split(':')[0]
            pat = CONFIRM.get(label)
            if pat is None or re.search(pat, seen, re.I):
                confirmed.append((who, what, why))
            else:
                # A capture confirms; it cannot acquit. The statement is absent either because the site
                # never runs it or because nothing the site was asked to do would have run it, and the
                # capture cannot tell those apart. Our own traffic covered 83 requests and searched for
                # nothing, so WooCommerce's order search never ran and its full-text query was absent for
                # a reason that says nothing about the site. Such a finding waits rather than passing.
                unseen.append((who, what + f' (absent from {breadth["requests"]} captured requests)',
                               why + '; whether the site ever runs it is still open, because a capture '
                                     'shows what ran and not what would have'))
        blocks = confirmed

    if blocks:
        colour, verdict = ('RED', 'do not convert this site') if observed else (
            'UNKNOWN', 'a blocker is in the code and the site has not been watched: run the broker in '
                       'learning mode, then ask again')
    elif unseen:
        colour, verdict = 'UNKNOWN', (
            f"{len(unseen)} blocker(s) are in the code and did not appear in {breadth['requests']} "
            f"captured requests, which is not the same as not being there: exercise the pages that would "
            f"run them, or read those {len(unseen)} by hand")
    elif not observed:
        colour, verdict = 'UNKNOWN', ('run the broker in learning mode for a week and ask again: '
                                      f'{len(asks)} finding(s) can only be settled by watching the site')
    elif work:
        colour, verdict = 'YELLOW', 'convert it after the work below'
    else:
        colour, verdict = 'GREEN', 'convert it'

    print(f'WordPress at {a.root}')
    print(f"{len(scanned['findings'])} participants, {scanned['files']} PHP files, {sch['tables'][0]} tables")
    if breadth:
        print(f"capture: {breadth['statements']} statements over {breadth['requests']} requests "
              f"({', '.join(f'{n} {c}' for c, n in breadth['contexts'])})")
    print(f'\n  {colour}: {verdict}\n')
    for title, items in (('cannot be carried, and no observation will change that', blocks),
                         ('in the code, and the capture did not settle it', unseen),
                         ('work to do before the move', work),
                         ('questions only the capture can answer', asks),
                         ('handled, listed so the report is complete', notes)):
        if not items:
            continue
        print(f'{title}:')
        for who, what, why in items:
            print(f'  {who:<24}{what}')
            print(f"  {'':<24}{why}")
        print()
    if a.json:
        json.dump({'colour': colour, 'blocks': blocks, 'unsettled': unseen, 'work': work, 'asks': asks,
                   'notes': notes, 'capture': breadth,
                   'schema': {k: (v if k != 'tables' else v[0]) for k, v in sch.items()},
                   'dropins': drop, 'files': scanned['files']}, open(a.json, 'w'), indent=1)
    return 0


if __name__ == '__main__':
    sys.exit(main())
