#!/usr/bin/env python3
"""E6: sort every statement shape by what it needs on PostgreSQL.

Classes: 'unchanged' (no MySQL-only construct found), 'translatable' (constructs with a one-to-one rewrite:
backticks, the offset-comma LIMIT, RAND, IFNULL, REGEXP, lock clauses), 'check' (constructs whose result may
differ by collation, coercion or GROUP BY rules, which only the replay settles), 'emulation' (constructs that
need behaviour MySQL has and PostgreSQL does not, named), 'rejected' (the parser failed). Statement counts come
from the capture so that the share of traffic in each class is known. Writes shapes.json for the replay."""
import collections, json, re, sys
sys.path.insert(0, '/src/wp/e3'); from shapes import shape
capture, parse_out, out = sys.argv[1], sys.argv[2], sys.argv[3]
TRANSLATABLE = [('backticks', r'`'), ('limit offset-comma', r'\bLIMIT\s+0\s*,\s*0'), ('RAND()', r'\bRAND\s*\('), ('IFNULL', r'\bIFNULL\s*\('),
                ('REGEXP', r'\b(REGEXP|RLIKE)\b'), ('lock clause', r'\b(FOR UPDATE|LOCK IN SHARE MODE)\b'), ('NOW()', r'\bNOW\s*\(')]
EMULATION = [('SQL_CALC_FOUND_ROWS', r'\bSQL_CALC_FOUND_ROWS\b|\bFOUND_ROWS\s*\('), ('INSERT ON DUPLICATE KEY', r'\bON DUPLICATE KEY\b'),
             ('REPLACE INTO', r'^\s*REPLACE\s+INTO\b'), ('INSERT IGNORE', r'^\s*INSERT\s+IGNORE\b'), ('SHOW/DESCRIBE', r'^\s*(SHOW|DESCRIBE|DESC|EXPLAIN)\b'),
             ('date functions', r'\b(DATE_FORMAT|DATE_SUB|DATE_ADD|UNIX_TIMESTAMP|FROM_UNIXTIME|TIMESTAMPDIFF|STR_TO_DATE|DAYOFMONTH|YEARWEEK|LAST_DAY)\s*\(|\bINTERVAL\b'),
             ('GROUP_CONCAT', r'\bGROUP_CONCAT\s*\('), ('IF()', r'\bIF\s*\('), ('CAST AS SIGNED/UNSIGNED/CHAR', r'\bCAST\s*\(.*\bAS\s+(SIGNED|UNSIGNED|CHAR|BINARY)\b'),
             ('BINARY compare', r'\bBINARY\b'), ('session statements', r'^\s*SET\s+(NAMES|SESSION|sql_mode|@)'), ('table maintenance', r'^\s*(OPTIMIZE|ANALYZE|CHECK|REPAIR)\s+TABLE\b'),
             ('zero date', r"'0000-00-00")]
# constructs that may or may not differ, which only the replay can settle
CHECK = [('GROUP BY (select list may be non-aggregated)', r'\bGROUP BY\b'), ('string literal compared (collation, coercion)', r"=\s*'\?'"), ('LIKE (case folding)', r'\bLIKE\b')]
parse = {}
for line in open(parse_out):
    verdict, _, rest = line.rstrip('\n').partition('\t'); parse[rest.split('\t')[0]] = verdict
stmts = collections.Counter(); first = {}
for line in open(capture, errors='replace'):
    parts = line.rstrip('\n').split('\t', 3)
    if len(parts) < 4: continue
    sh = shape(parts[3]); stmts[sh] += 1; first.setdefault(sh, parts[3])
classes, by_class = {}, collections.defaultdict(list)
for sh in stmts:
    if parse.get(sh) == 'FAIL': cls, feats = 'rejected', []
    else:
        em = [n for n, rx in EMULATION if re.search(rx, sh, re.I)]
        ck = [n for n, rx in CHECK if re.search(rx, sh, re.I)]
        tr = [n for n, rx in TRANSLATABLE if re.search(rx, sh, re.I)]
        cls = 'emulation' if em else ('check' if ck else ('translatable' if tr else 'unchanged')); feats = em + ck + tr
    classes[sh] = {'class': cls, 'features': feats, 'statements': stmts[sh], 'example': first[sh]}
    by_class[cls].append(sh)
total_sh, total_st = len(stmts), sum(stmts.values())
print(f"{'class':<14}{'shapes':>8}{'share':>8}{'statements':>12}{'share':>8}")
for cls in ('unchanged', 'translatable', 'check', 'emulation', 'rejected'):
    shs = by_class.get(cls, []); st = sum(stmts[s] for s in shs)
    print(f"{cls:<14}{len(shs):>8}{100*len(shs)/total_sh:>7.1f}%{st:>12}{100*st/total_st:>7.1f}%")
feat = collections.Counter(); feat_st = collections.Counter()
for sh, c in classes.items():
    for f in c['features']: feat[f] += 1; feat_st[f] += c['statements']
print("\nconstructs (a shape may have several):")
for f, n in feat.most_common(): print(f"  {f:<40}{n:>5} shapes {feat_st[f]:>8} statements")
json.dump(classes, open(out, 'w'), indent=1)
