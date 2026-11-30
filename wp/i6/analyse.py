#!/usr/bin/env python3
"""I6: what share of each participant's code runs only out of band.

Reads the shim's capture, whose request field now carries the execution context (render, admin, rest, ajax,
cron, cli, login). For every participant on the stack of a statement, counts the statements and the distinct
statement shapes per context, and reports the shapes that appear in no render request. Those are the code
paths a boundary drawn around out-of-band execution would move, at a cost the render path never pays.

Out of band means cron, rest, ajax and cli: each enters with a narrow interface, a request or a scheduled
argument in and a response or a side effect out. The admin is reported beside them but not counted as out of
band, because an administrator's page is interactive and its latency is visible.
"""
import argparse, collections, os, statistics, sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'e3'))
from shapes import shape

OUT_OF_BAND = {'cron', 'rest', 'ajax', 'cli'}
RENDER = {'render', 'login'}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('capture')
    ap.add_argument('--bootstrap', help='file of seconds per fresh-process WordPress bootstrap')
    ap.add_argument('--traffic', help='the traffic oracle csv, for request times')
    ap.add_argument('--min-shapes', type=int, default=3, help='participants with fewer shapes are summarised')
    a = ap.parse_args()

    # participant -> context -> set of shapes ; and statement counts
    shapes = collections.defaultdict(lambda: collections.defaultdict(set))
    stmts = collections.defaultdict(collections.Counter)
    ctx_requests = collections.defaultdict(set)
    ctx_stmts = collections.Counter()
    for line in open(a.capture, errors='replace'):
        parts = line.rstrip('\n').split('\t', 3)
        if len(parts) < 4:
            continue
        req, stack, _ms, sql = parts
        ctx = req.split('/', 1)[1] if '/' in req else 'unknown'
        ctx_requests[ctx].add(req)
        ctx_stmts[ctx] += 1
        sh = shape(sql)
        for p in stack.split(',') or ['-']:
            if not p:
                continue
            shapes[p][ctx].add(sh)
            stmts[p][ctx] += 1

    print('contexts captured (requests, statements):')
    for c in sorted(ctx_requests, key=lambda c: -ctx_stmts[c]):
        print(f'  {c:<10}{len(ctx_requests[c]):>5} requests {ctx_stmts[c]:>8} statements')
    if not (set(ctx_requests) & OUT_OF_BAND):
        print('\nno out-of-band context was captured; the run did not exercise cron, rest, ajax or cli')
        return 1

    rows = []
    for p, per_ctx in shapes.items():
        all_shapes = set().union(*per_ctx.values())
        render_shapes = set().union(*[per_ctx[c] for c in RENDER if c in per_ctx]) if any(c in per_ctx for c in RENDER) else set()
        oob_shapes = set().union(*[per_ctx[c] for c in OUT_OF_BAND if c in per_ctx]) if any(c in per_ctx for c in OUT_OF_BAND) else set()
        admin_shapes = per_ctx.get('admin', set())
        only_oob = oob_shapes - render_shapes - admin_shapes
        only_oob_or_admin = (oob_shapes | admin_shapes) - render_shapes
        total_stmts = sum(stmts[p].values())
        oob_stmts = sum(stmts[p][c] for c in OUT_OF_BAND)
        rows.append({
            'p': p, 'shapes': len(all_shapes), 'stmts': total_stmts,
            'only_oob': len(only_oob), 'only_oob_or_admin': len(only_oob_or_admin),
            'oob_stmts': oob_stmts,
            'share_shapes': len(only_oob) / len(all_shapes) if all_shapes else 0.0,
            'share_shapes_admin': len(only_oob_or_admin) / len(all_shapes) if all_shapes else 0.0,
            'share_stmts': oob_stmts / total_stmts if total_stmts else 0.0,
        })
    rows.sort(key=lambda r: -r['shapes'])

    print('\nper participant: shapes that appear in no render request, and statements run out of band')
    print(f"  {'participant':<26}{'shapes':>7}{'only oob':>10}{'share':>8}{'+admin':>9}{'share':>8}{'stmts':>8}{'oob':>7}{'share':>8}")
    shown = [r for r in rows if r['shapes'] >= a.min_shapes]
    for r in shown:
        print(f"  {r['p']:<26}{r['shapes']:>7}{r['only_oob']:>10}{r['share_shapes']:>7.0%}"
              f"{r['only_oob_or_admin']:>9}{r['share_shapes_admin']:>7.0%}"
              f"{r['stmts']:>8}{r['oob_stmts']:>7}{r['share_stmts']:>7.0%}")
    rest = [r for r in rows if r['shapes'] < a.min_shapes]
    if rest:
        print(f"  ({len(rest)} participants with fewer than {a.min_shapes} shapes omitted)")

    tot_shapes = sum(r['shapes'] for r in shown)
    tot_only = sum(r['only_oob'] for r in shown)
    tot_only_admin = sum(r['only_oob_or_admin'] for r in shown)
    print(f"\nacross the participants shown: {tot_only} of {tot_shapes} shapes ({tot_only/tot_shapes:.0%}) appear only "
          f"out of band, {tot_only_admin} ({tot_only_admin/tot_shapes:.0%}) only out of band or in the admin")
    movable = [r for r in shown if r['share_shapes'] >= 0.5]
    print(f"participants with at least half their shapes only out of band: {len(movable)} of {len(shown)}"
          + (': ' + ', '.join(r['p'] for r in movable) if movable else ''))

    if a.bootstrap and os.path.exists(a.bootstrap):
        vals = [float(x) for x in open(a.bootstrap).read().split() if x.replace('.', '', 1).isdigit()]
        if vals:
            print(f"\nthe boundary cost for an out-of-band path, one fresh process loading WordPress: "
                  f"median {statistics.median(vals)*1000:.0f} ms over {len(vals)} runs "
                  f"(min {min(vals)*1000:.0f}, max {max(vals)*1000:.0f})")
            print("the render path pays none of it: the boundary is crossed once per out-of-band request, not "
                  "once per hook call.")
    return 0


if __name__ == '__main__':
    sys.exit(main())
