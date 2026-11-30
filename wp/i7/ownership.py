#!/usr/bin/env python3
"""I7: who owns what, read from the code rather than from a run.

Three questions the broker already knows how to ask about the database, asked about PHP instead.
  1. Which participant declares each hook? A hook is declared by whoever fires it: the file holding the
     apply_filters or do_action call for that name.
  2. Which global function names does each participant declare, and do two participants declare the same
     name? That is the shadowing surface, and whoever loads first wins it.
  3. How many of those declarations sit behind a function_exists guard, which is the idiom that makes load
     order decide?
Static, so it reads every path rather than the paths one run happened to take.
"""
import collections, os, re, sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else '/src/tmp/wpbed/www/wp-content'
FIRE = re.compile(rb"""\b(?:apply_filters|apply_filters_ref_array|do_action|do_action_ref_array)\s*\(\s*(['"])([A-Za-z0-9_\-/.:]+)\1""")
REG = re.compile(rb"""\b(?:add_filter|add_action)\s*\(\s*(['"])([A-Za-z0-9_\-/.:]+)\1""")
FUNC = re.compile(rb"^\s*function\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(", re.M)
GUARD = re.compile(rb"""function_exists\s*\(\s*(['"])([A-Za-z_][A-Za-z0-9_]*)\1""")


def participant(path):
    rel = os.path.relpath(path, ROOT)
    parts = rel.split(os.sep)
    if parts[0] == 'plugins' and len(parts) > 1:
        return parts[1]
    if parts[0] == 'themes' and len(parts) > 1:
        return 'theme:' + parts[1]
    if parts[0] == 'mu-plugins':
        return 'mu:' + (parts[1] if len(parts) > 1 else 'root')
    return None


def main():
    fires = collections.defaultdict(set)      # hook -> participants that fire it
    regs = collections.defaultdict(set)       # hook -> participants that register on it
    funcs = collections.defaultdict(set)      # function name -> participants declaring it
    guarded = collections.Counter()           # participant -> guarded declarations
    files = 0
    for base, dirs, names in os.walk(ROOT):
        dirs[:] = [d for d in dirs if d not in ('node_modules', '.git', 'vendor-prefixed')]
        who = participant(base)
        if who is None:
            continue
        for n in names:
            if not n.endswith('.php'):
                continue
            p = os.path.join(base, n)
            try:
                src = open(p, 'rb').read()
            except OSError:
                continue
            files += 1
            for _, hook in FIRE.findall(src):
                fires[hook.decode()].add(who)
            for _, hook in REG.findall(src):
                regs[hook.decode()].add(who)
            for fn in FUNC.findall(src):
                funcs[fn.decode()].add(who)
            for _, fn in GUARD.findall(src):
                guarded[who] += 1

    # core's hooks are those nobody under wp-content fires
    cross = collections.Counter()
    pairs = set()
    for hook, listeners in regs.items():
        owners = fires.get(hook, set())
        for l in listeners:
            if owners and l not in owners:
                cross[l] += 1
                for o in owners:
                    pairs.add((l, o, hook))
    print(f"{files} PHP files under {ROOT}")
    print(f"hooks fired by a participant: {len(fires)}   hooks registered on: {len(regs)}")
    print(f"\nregistrations by one participant on a hook another participant declares:")
    print(f"  {sum(cross.values())} such registrations, {len(pairs)} distinct participant-to-participant-hook triples")
    for who, n in cross.most_common(10):
        print(f"    {who:<26}{n:>5}")
    shared = {f: ws for f, ws in funcs.items() if len(ws) > 1}
    print(f"\nglobal function names declared by more than one participant: {len(shared)} of {len(funcs)}")
    for f, ws in sorted(shared.items(), key=lambda x: -len(x[1]))[:10]:
        print(f"    {f:<34}{', '.join(sorted(ws))[:70]}")
    print(f"\nfunction_exists guards, the idiom that lets load order decide: {sum(guarded.values())}")
    for who, n in guarded.most_common(8):
        print(f"    {who:<26}{n:>5}")


if __name__ == '__main__':
    main()
