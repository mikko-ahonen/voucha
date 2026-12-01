#!/usr/bin/env python3
"""V3: an oracle for a site nobody explained to us.

On our own bed the oracle is written by hand, because we knew the site had a shop, a contact form and a
checkout. A found site cannot be treated that way: we do not know what its pages are for, so the oracle has
to be recorded from the site as it stands and then replayed.

Four steps, each a subcommand.

  crawl   discover the read surface, from the home page and the sitemap, following links inside the site
  learn   find out what changes legitimately between two identical requests, and write a mask for each
  record  store the masked body of every page as the baseline, on the database the site arrived on
  verify  replay against another database, or after a change, and report what differs outside the masks

The masks are the delicate part. A page that embeds a nonce, a timestamp or a session identifier differs
from itself, so a byte comparison of two good runs fails. `learn` fetches each page twice on one database
and derives a mask from the bytes that moved, keeping the literal text on either side of the change as the
anchor. A mask that is too broad would hide a real fault, so `verify` reports how many bytes each page had
masked, and a page whose masked share grows is a page whose comparison has stopped meaning anything.

  oracle.py crawl  --base http://127.0.0.1:8080 --out run/v3/surface.json
  oracle.py learn  --surface run/v3/surface.json --out run/v3/masks.json
  oracle.py record --surface run/v3/surface.json --masks run/v3/masks.json --out run/v3/baseline.json
  oracle.py verify --baseline run/v3/baseline.json --masks run/v3/masks.json
"""
import argparse, hashlib, http.cookiejar, json, os, re, sys, time, urllib.error, urllib.parse, urllib.request

ANCHOR = 24          # bytes of literal text kept on each side of a change, as the mask's anchor
MASK = b'<<bed-masked>>'


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)

    c = sub.add_parser('crawl')
    c.add_argument('--base', default='http://127.0.0.1:8080')
    c.add_argument('--out', required=True)
    c.add_argument('--limit', type=int, default=120, help='most pages to visit')
    c.add_argument('--depth', type=int, default=3)

    l = sub.add_parser('learn')
    l.add_argument('--surface', required=True)
    l.add_argument('--out', required=True)
    l.add_argument('--passes', type=int, default=3, help='how many times to fetch each page')
    l.add_argument('--spacing', type=float, default=2.0,
                   help='seconds between passes; a page that prints the clock only moves if they are apart')

    r = sub.add_parser('record')
    r.add_argument('--surface', required=True)
    r.add_argument('--masks', required=True)
    r.add_argument('--out', required=True)

    v = sub.add_parser('verify')
    v.add_argument('--baseline', required=True)
    v.add_argument('--masks', required=True)
    v.add_argument('--base', default=None, help='a different host, if the site moved')
    v.add_argument('--show', type=int, default=3, help='how many differing pages to print in full')

    k = sub.add_parser('accept')
    k.add_argument('--baseline', required=True)
    k.add_argument('--masks', required=True)
    k.add_argument('--because', required=True, help='why this difference is legitimate; it is recorded')
    k.add_argument('--base', default=None)

    a = ap.parse_args()
    sys.exit({'crawl': crawl, 'learn': learn, 'record': record, 'verify': verify,
              'accept': accept}[a.cmd](a))


# --- fetching -------------------------------------------------------------------------------------------

def opener():
    o = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    o.addheaders = [('User-Agent', 'bed-oracle/1'), ('Accept-Encoding', 'identity')]
    return o


def get(op, url, timeout=180):
    try:
        with op.open(url, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except Exception as e:
        return 0, str(e).encode()


# --- crawl ----------------------------------------------------------------------------------------------

HREF = re.compile(rb'''\shref=["']([^"'#]+)["']''', re.I)
LOC = re.compile(rb'<loc>\s*([^<\s]+)\s*</loc>', re.I)
# What a read-surface oracle has no business in. Files under wp-content and wp-includes are on disk, so
# they say nothing about the database, and the autoptimize cache alone would fill the sample. Anything that
# changes state on a GET is skipped too, because a crawl that empties the cart measures its own footprints.
SKIP_PATH = re.compile(r'(^/wp-admin/|^/wp-login|^/wp-json/|^/wp-includes/|^/wp-content/|/xmlrpc\.php'
                       r'|\.(?:css|js|png|jpe?g|gif|svg|webp|ico|woff2?|ttf|eot|zip|gz|pdf|mp4|txt|xml)$)', re.I)
SKIP_QUERY = re.compile(r'(^|&)(add-to-cart|remove_item|undo_item|logout|action|_wpnonce|do_wp_cron)=', re.I)


def skip(url):
    u = urllib.parse.urlparse(url)
    return bool(SKIP_PATH.search(u.path)) or bool(SKIP_QUERY.search(u.query))


def crawl(a):
    """Walk the site from its home page and its sitemap, staying inside it.

    Only pages a visitor can reach without logging in are taken, and anything that changes state on a GET
    is skipped: a crawl that empties the cart is measuring its own footprints.
    """
    base = a.base.rstrip('/')
    host = urllib.parse.urlparse(base).netloc
    op = opener()
    seen, queue, pages = set(), [(base + '/', 0)], []
    pool = []

    # The sitemap names pages no link reaches, so it is read, but it is drained last. A WordPress sitemap
    # lists posts in order, and taking it from the front gives twenty copies of the same template. The
    # links on the site come first, because a menu is the site saying which pages it thinks matter.
    for sm in ('/wp-sitemap.xml', '/sitemap.xml', '/sitemap_index.xml'):
        st, body = get(op, base + sm)
        if st == 200 and b'<loc>' in body:
            for u in LOC.findall(body):
                u = u.decode('utf-8', 'replace')
                if u.endswith('.xml'):
                    st2, b2 = get(op, u)
                    if st2 == 200:
                        pool += [x.decode('utf-8', 'replace') for x in LOC.findall(b2)]
                else:
                    pool.append(u)
            print(f"  sitemap {sm}: {len(pool)} urls")
            break
    # Spread the sample across the whole sitemap instead of taking its first entries, so a site with one
    # page template and three thousand posts still contributes its other templates.
    if len(pool) > a.limit:
        stride = len(pool) // a.limit
        pool = pool[::stride][:a.limit]

    while (queue or pool) and len(pages) < a.limit:
        url, depth = queue.pop(0) if queue else (pool.pop(0), 1)
        key = url.split('#')[0].rstrip('/') or url
        if key in seen or urllib.parse.urlparse(url).netloc != host or skip(url):
            continue
        seen.add(key)
        st, body = get(op, url)
        pages.append({'url': url, 'status': st, 'bytes': len(body)})
        print(f"  {st} {len(body):8d}B {url[:96]}")
        if depth < a.depth and st == 200 and b'<html' in body[:2000].lower():
            for h in HREF.findall(body):
                nxt = urllib.parse.urljoin(url, h.decode('utf-8', 'replace'))
                queue.append((nxt, depth + 1))

    served = [p for p in pages if p['status'] == 200]
    write(a.out, {'base': base, 'pages': pages})
    print(f"\n{len(pages)} pages visited, {len(served)} answered 200, "
          f"{sum(p['bytes'] for p in served) // 1024} KB in all")
    print(f"written to {a.out}")
    return 0 if served else 1


# --- learn ----------------------------------------------------------------------------------------------

def learn(a):
    """Derive one mask for every place a page differs from itself.

    The same request on the same database should give the same bytes. Where it does not, the page carries
    something that moves on its own: a nonce, a time, a session identifier, a cache key. Each of those is
    found by fetching the page several times, as a different visitor each time, and is recorded as the
    literal text on either side of the change so that the mask applies only where that text appears.
    """
    surface = read(a.surface)
    masks, moved = {}, 0
    for p in surface['pages']:
        if p['status'] != 200:
            continue
        url = url_for(surface['base'], p['url'], None)
        # A fresh session for every pass. Anything tied to the visitor rather than to the page moves
        # between sessions and has to be masked, because the comparison this oracle exists for arrives as
        # a different visitor each time: one run on MySQL, another on PostgreSQL.
        bodies = []
        for i in range(a.passes):
            if i and a.spacing:
                time.sleep(a.spacing)
            st, body = get(opener(), url)
            if st == 200:
                bodies.append(body)
        if len(bodies) < 2:
            continue
        pats = []
        for other in bodies[1:]:
            pats += patterns(bodies[0], other)
        pats = dedupe(pats)
        if pats:
            masks[p['url']] = [{'pattern': pat.decode('latin-1'), 'why': 'derived: the page differs from itself'}
                               for pat in pats]
            moved += 1
            print(f"  {len(pats):3d} masks  {p['url'][:92]}")
    write(a.out, {'anchor': ANCHOR, 'masks': masks})
    print(f"\n{moved} of {len([p for p in surface['pages'] if p['status'] == 200])} pages differ from "
          f"themselves, {sum(len(v) for v in masks.values())} masks in all")
    print(f"written to {a.out}")
    return 0


def patterns(a_body, b_body):
    """One pattern per differing line, anchored on the text that did not change around it."""
    out = []
    a_lines, b_lines = a_body.split(b'\n'), b_body.split(b'\n')
    if len(a_lines) != len(b_lines):
        # A page whose line count moves cannot be lined up this way. Anchor on the whole-body difference
        # instead, which gives one coarse mask rather than several precise ones.
        pre, suf = common_ends(a_body, b_body)
        if pre or suf:
            out.append(anchor_pattern(a_body, pre, suf))
        return [p for p in out if p]
    for la, lb in zip(a_lines, b_lines):
        if la == lb:
            continue
        pre, suf = common_ends(la, lb)
        p = anchor_pattern(la, pre, suf)
        if p:
            out.append(p)
    return out


def common_ends(x, y):
    """How many bytes the two share at the start and at the end."""
    n = min(len(x), len(y))
    pre = 0
    while pre < n and x[pre] == y[pre]:
        pre += 1
    suf = 0
    while suf < n - pre and x[len(x) - 1 - suf] == y[len(y) - 1 - suf]:
        suf += 1
    return pre, suf


def anchor_pattern(line, pre, suf):
    """A regular expression that matches the moving part and only where its neighbours appear.

    The anchors are literal text, so a mask built from one page's nonce does not match a different page's
    content. Without an anchor on at least one side the pattern is dropped: a mask that matches anywhere
    would hide the fault it is supposed to let through.
    """
    left = re.escape(line[max(0, pre - ANCHOR):pre])
    right = re.escape(line[len(line) - suf:len(line) - suf + ANCHOR])
    if not left and not right:
        return None
    return left + rb'.{0,4096}?' + right


def dedupe(pats):
    seen, out = set(), []
    for p in pats:
        if p not in seen:
            seen.add(p)
            out.append(p)
    return out


# --- record and verify ----------------------------------------------------------------------------------

def apply_masks(body, pats):
    """Mask every moving part, and say how many bytes went under the mask."""
    hidden = 0
    for p in pats:
        def sub(m):
            nonlocal hidden
            hidden += len(m.group(0))
            return MASK
        body, n = p.subn(sub, body)
    return body, hidden


def compiled(masks, url):
    out = []
    for m in masks.get('masks', {}).get(url, []):
        pat = m['pattern'] if isinstance(m, dict) else m
        out.append(re.compile(pat.encode('latin-1'), re.S))
    return out


def differences(baseline, masks, base):
    """Every page whose masked bytes no longer match what was recorded."""
    op_base = base or baseline['base']
    out = []
    for url, want in baseline['pages'].items():
        st, body = get(opener(), url_for(op_base, url, baseline['base']))
        masked, hidden = apply_masks(body, compiled(masks, url))
        out.append((url, want, st, masked, hidden))
    return out


def accept(a):
    """Record a difference as legitimate, with the reason, and mask it from now on.

    Some moving parts cannot be found by fetching a page twice. A page that prints the hour and the minute
    is stable for a minute, and one that prints a cache's age is stable until the cache turns over. The
    honest handling is the one the migration already uses for residue: the difference is shown, a person
    says why it is allowed, and the reason is stored beside the mask.
    """
    baseline, masks = read(a.baseline), read(a.masks)
    added = 0
    for url, want, st, masked, hidden in differences(baseline, masks, a.base):
        if st != want['status']:
            print(f"  STATUS  {want['status']} -> {st}  {url}  (not accepted: a status change is not a mask)")
            continue
        recorded = want['body'].encode('latin-1')
        if hashlib.sha256(masked).hexdigest() == want['sha']:
            continue
        pats = dedupe(patterns(recorded, masked))
        if not pats:
            print(f"  no anchor  {url}  (the whole page moved; accepting it would mask everything)")
            continue
        masks.setdefault('masks', {}).setdefault(url, [])
        for pat in pats:
            masks['masks'][url].append({'pattern': pat.decode('latin-1'), 'why': f'accepted: {a.because}'})
            added += 1
        print(f"  +{len(pats)} masks  {url[:88]}")
    write(a.masks, masks)
    print(f"\n{added} masks added, each recorded with the reason given")
    return 0


def record(a):
    surface, masks = read(a.surface), read(a.masks)
    op = opener()
    base = surface['base']
    out = {}
    for p in surface['pages']:
        if p['status'] != 200:
            continue
        st, body = get(op, url_for(base, p['url'], None))
        masked, hidden = apply_masks(body, compiled(masks, p['url']))
        out[p['url']] = {'status': st, 'bytes': len(body), 'hidden': hidden,
                         'sha': hashlib.sha256(masked).hexdigest(),
                         'body': masked.decode('latin-1')}
        print(f"  {st} {len(body):8d}B  {hidden:6d}B masked  {p['url'][:80]}")
    write(a.out, {'base': base, 'pages': out})
    total = sum(v['bytes'] for v in out.values()) or 1
    print(f"\n{len(out)} pages recorded, {sum(v['hidden'] for v in out.values()) * 100.0 / total:.2f}% "
          f"of all bytes under a mask")
    print(f"written to {a.out}")
    return 0


def verify(a):
    baseline, masks = read(a.baseline), read(a.masks)
    base = a.base.rstrip('/') if a.base else baseline['base']
    same = differ = gone = 0
    shown = 0
    growth = []
    for url, want, st, masked, hidden in differences(baseline, masks, base):
        if st != want['status']:
            gone += 1
            print(f"  STATUS  {want['status']} -> {st}  {url}")
            continue
        if hidden > want['hidden'] + 64:
            growth.append((url, want['hidden'], hidden))
        if hashlib.sha256(masked).hexdigest() == want['sha']:
            same += 1
            continue
        differ += 1
        a_body = want['body'].encode('latin-1')
        pre, suf = common_ends(a_body, masked)
        print(f"  DIFFERS {url}")
        print(f"            {len(a_body)}B recorded, {len(masked)}B now, "
              f"first difference at byte {pre}, {len(a_body) - pre - suf} bytes apart")
        if shown < a.show:
            shown += 1
            print(f"            recorded: {a_body[pre:pre + 120]!r}")
            print(f"            now:      {masked[pre:pre + 120]!r}")

    print(f"\n{same} identical, {differ} different, {gone} answered a different status")
    if growth:
        print(f"{len(growth)} pages had more bytes masked than when recorded, so their comparison is "
              f"weaker than it was:")
        for url, was, now in growth[:8]:
            print(f"  {was:7d}B -> {now:7d}B  {url}")
    return 0 if differ == 0 and gone == 0 else 1


# --- small helpers --------------------------------------------------------------------------------------

def url_for(base, url, recorded_base):
    """The recorded URL, moved onto whichever host is being measured now."""
    if recorded_base and base != recorded_base and url.startswith(recorded_base):
        return base + url[len(recorded_base):]
    if url.startswith('http'):
        return url
    return base + url


def read(path):
    with open(path) as f:
        return json.load(f)


def write(path, obj):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, 'w') as f:
        json.dump(obj, f)


if __name__ == '__main__':
    main()
