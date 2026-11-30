#!/usr/bin/env python3
"""E1: compare request times direct against through the proxy. Reads the traffic CSV (label,path,status,ms)."""
import csv, statistics, sys, collections
rows = list(csv.reader(open(sys.argv[1])))
def group(path):
    if path.startswith('/wp-json/wc/store'): return 'store api'
    if path.startswith('/wp-json/'): return 'rest'
    if path.startswith('/wp-admin') or path.startswith('/wp-login'): return 'admin'
    return 'storefront'
by = collections.defaultdict(list)
for label, path, status, ms in rows:
    by[(label, group(path))].append(float(ms)); by[(label, 'all')].append(float(ms))
def q(xs, p): xs = sorted(xs); return xs[min(len(xs) - 1, int(round(p * (len(xs) - 1))))]
print(f"{'group':<11}{'n':>6}{'direct p50':>12}{'proxy p50':>11}{'over%':>8}{'direct p95':>12}{'proxy p95':>11}{'over%':>8}")
for g in ['all', 'storefront', 'store api', 'rest', 'admin']:
    d, p = by.get(('direct', g)), by.get(('proxy', g))
    if not d or not p: continue
    d50, p50, d95, p95 = q(d, .5), q(p, .5), q(d, .95), q(p, .95)
    print(f"{g:<11}{len(d):>6}{d50:>12.1f}{p50:>11.1f}{(p50/d50-1)*100:>8.1f}{d95:>12.1f}{p95:>11.1f}{(p95/d95-1)*100:>8.1f}")
