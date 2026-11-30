#!/usr/bin/env python3
"""E3: statement shapes from the shim's capture log (request\tstack\tms\tsql).

A shape is the statement with every literal replaced by ?, IN lists collapsed, whitespace collapsed, and the
stack's innermost participant kept beside it. Prints the count of shapes, the growth curve by request (how
many requests until the last new shape), the shapes per participant, and writes the distinct shapes to
--out for parse-check.php. Also lists shapes with table names that vary (the normalisation's weak point)."""
import argparse, collections, re, sys
def shape(sql):
    s = sql.strip()
    s = re.sub(r"\\'", "", s)                                  # escaped quotes inside strings
    s = re.sub(r"'(?:[^'\\]|\\.)*'", "'?'", s)                 # string literals keep their quotes, so the shape still parses
    s = re.sub(r'"(?:[^"\\]|\\.)*"', "'?'", s)
    s = re.sub(r"\b0x[0-9a-fA-F]+\b", "0", s)
    s = re.sub(r"(?<![\w`'?])-?\d+(?:\.\d+)?\b", "0", s)         # numbers not inside identifiers become 0
    s = re.sub(r"\(\s*(?:'\?'|0)(?:\s*,\s*(?:'\?'|0))*\s*\)", "(?)", s)   # IN ('?', '?') and VALUES (0, '?')
    s = re.sub(r"(\(\?\)\s*,\s*)+\(\?\)", "(?)", s)             # VALUES (?),(?),(?)
    s = re.sub(r"\s+", " ", s)
    return s


def main():
    ap = argparse.ArgumentParser(); ap.add_argument('log'); ap.add_argument('--out', required=True); ap.add_argument('--curve', type=int, default=50)
    a = ap.parse_args()

    rows = []
    for line in open(a.log, errors='replace'):
        parts = line.rstrip('\n').split('\t', 3)
        if len(parts) < 4: continue
        rows.append((parts[0], parts[1].split(',')[0], parts[3]))
    seen, first_seen, per_part, per_part_stmts, requests = {}, [], collections.defaultdict(set), collections.Counter(), []
    req_index = {}
    for req, part, sql in rows:
        if req not in req_index: req_index[req] = len(req_index)
        sh = shape(sql)
        per_part_stmts[part] += 1
        if sh not in seen:
            seen[sh] = part; first_seen.append(req_index[req])
        per_part[part].add(sh)
    n_req = len(req_index)
    print(f"statements {len(rows)}, requests {n_req}, distinct shapes {len(seen)}")
    print(f"last new shape appeared in request {max(first_seen)+1} of {n_req}")
    curve = [sum(1 for f in first_seen if f < k) for k in range(1, n_req + 1)]
    step = max(1, n_req // a.curve)
    print("growth (requests: shapes): " + ", ".join(f"{k}: {curve[k-1]}" for k in list(range(step, n_req + 1, step)) + ([n_req] if n_req % step else [])))
    print("\nshapes and statements per innermost participant:")
    for p, s in sorted(per_part.items(), key=lambda x: -len(x[1])):
        print(f"  {p:<22}{len(s):>6} shapes {per_part_stmts[p]:>8} statements")
    dyn = [s for s in seen if re.search(r"\b\w+_0\b|\b0\w+", s)]
    print(f"\nshapes with a table or column name that carried a number (normalised away, a possible false merge): {len(dyn)}")
    for s in dyn[:8]: print("  " + s[:140])
    with open(a.out, 'w') as f:
        for s in seen: f.write(s + "\n")

if __name__ == '__main__':
    main()
