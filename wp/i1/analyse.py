#!/usr/bin/env python3
"""I1 + I2 gates from the hook census.

The census appends one block per request, one line per hook: hook, fires, receivers, firers(json),
argtypes(json). Firers and argtypes are sampled one fire in twenty, so they give shares, not counts.

I1's gate: cross-participant hook calls per request, and the share carrying objects.
I2's gate: of the cross-participant calls, the share whose arguments can cross a runtime boundary with
their meaning intact. A resource and a closure cannot cross at all. An object can cross only by value, so
it preserves meaning only where the receiver does not mutate it in place; WordPress's by-reference hooks
are a minority but the census cannot see the reference, so objects are counted separately and the figure
is given as a range.
"""
import collections, json, sys
census, n_requests = sys.argv[1], int(sys.argv[2])
fires = collections.Counter(); recv = collections.defaultdict(set)
firers = collections.defaultdict(collections.Counter); argt = collections.defaultdict(collections.Counter)
for line in open(census):
    parts = line.rstrip('\n').split('\t')
    if len(parts) < 5: continue
    h, n, r, f, a = parts[0], int(parts[1]), parts[2], parts[3], parts[4]
    fires[h] += n
    if r: recv[h] |= set(x for x in r.split(',') if x)
    try:
        for k, v in json.loads(f).items(): firers[h][k] += v
        for k, v in json.loads(a).items(): argt[h][k] += v
    except Exception: pass

total = sum(fires.values())
# a hook fire is cross-participant when some receiver is not the (dominant) firer
cross = same = norecv = 0
cross_hooks = []
for h, n in fires.items():
    rs = recv.get(h, set())
    if not rs: norecv += n; continue
    fr = firers[h].most_common(1)[0][0] if firers[h] else 'core'
    others = rs - {fr}
    if others: cross += n; cross_hooks.append((n, h, fr, sorted(others)[:3]))
    else: same += n

def argshare(hooks):
    c = collections.Counter()
    for _, h, _, _ in hooks:
        for t, v in argt[h].items(): c[t] += v
    return c

ac = argshare(cross_hooks); tot_args = sum(ac.values()) or 1
objs = sum(v for t, v in ac.items() if t.startswith('object:'))
res = sum(v for t, v in ac.items() if t == 'resource')
clos = sum(v for t, v in ac.items() if t == 'closure')
scal = tot_args - objs - res - clos

print(f"requests measured: {n_requests}")
print(f"=== I1: boundary traffic ===")
print(f"  hook fires total          {total:>9}   per request {total/n_requests:>8.0f}")
print(f"  with no registered callback {norecv:>7}   per request {norecv/n_requests:>8.0f}  (no boundary crossed)")
print(f"  same-participant only     {same:>9}   per request {same/n_requests:>8.0f}")
print(f"  CROSS-PARTICIPANT         {cross:>9}   per request {cross/n_requests:>8.0f}   <- the boundary's traffic")
print(f"  distinct cross hooks      {len(cross_hooks):>9}")
print(f"=== I2: can it cross? (sampled argument types on cross-participant hooks) ===")
print(f"  sampled arguments         {tot_args:>9}")
print(f"  scalars and arrays        {scal:>9}  {100*scal/tot_args:>5.1f}%  cross by value")
print(f"  objects                   {objs:>9}  {100*objs/tot_args:>5.1f}%  cross by value only; meaning kept unless mutated in place")
print(f"  resources                 {res:>9}  {100*res/tot_args:>5.1f}%  CANNOT cross")
print(f"  closures                  {clos:>9}  {100*clos/tot_args:>5.1f}%  CANNOT cross")
print(f"  proxyable, lower bound    {100*scal/tot_args:>5.1f}%  (scalars/arrays only)")
print(f"  proxyable, upper bound    {100*(scal+objs)/tot_args:>5.1f}%  (objects by value, no in-place mutation)")
print(f"=== heaviest cross-participant hooks (fires, firer -> receivers) ===")
for n, h, fr, others in sorted(cross_hooks, reverse=True)[:12]:
    print(f"  {n:>7}  {h[:42]:<42} {fr} -> {','.join(others)}")
