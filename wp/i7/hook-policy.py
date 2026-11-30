#!/usr/bin/env python3
"""I7: build the hook half of a site's policy.

A hook belongs to the participant that fires it. A registration by anyone else changes that participant's
behaviour, and that is the act the policy governs. Ownership is read from the code, so every path counts,
not only the paths one run took. The grants come from what the site was observed to do, the same way the
table grants do, and a hook nobody but its owner touches gets an empty grant list.

  hook-policy.py --out policy-hooks.json [--learn <hook log>] [--root <wp-content>]
"""
import argparse, collections, json, os, re

FIRE = re.compile(rb"""\b(?:apply_filters|apply_filters_ref_array|do_action|do_action_ref_array)\s*\(\s*(['"])([A-Za-z0-9_\-/.:]+)\1""")
REG = re.compile(rb"""\b(?:add_filter|add_action)\s*\(\s*(['"])([A-Za-z0-9_\-/.:]+)\1""")


def participant(path, root):
    parts = os.path.relpath(path, root).split(os.sep)
    if parts[0] == 'plugins' and len(parts) > 1:
        return parts[1]
    if parts[0] == 'themes' and len(parts) > 1:
        return 'theme:' + parts[1]
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True)
    ap.add_argument('--learn', help='a hook log from learning mode, to fill the grants')
    ap.add_argument('--root', default='/src/tmp/wpbed/www/wp-content')
    ap.add_argument('--core', default='/src/tmp/wpbed/www',
                    help='WordPress itself, so a hook core fires is never governed')
    a = ap.parse_args()

    fires = collections.defaultdict(set)
    regs = collections.defaultdict(set)
    for base, dirs, names in os.walk(a.root):
        dirs[:] = [d for d in dirs if d not in ('node_modules', '.git')]
        who = participant(base, a.root)
        if who is None:
            continue
        for n in names:
            if not n.endswith('.php'):
                continue
            try:
                src = open(os.path.join(base, n), 'rb').read()
            except OSError:
                continue
            for _, hook in FIRE.findall(src):
                fires[hook.decode()].add(who)
            for _, hook in REG.findall(src):
                regs[hook.decode()].add(who)

    # A hook WordPress itself fires belongs to core, whatever a plugin does with the same name. Without
    # this, one plugin firing do_action('wp_loaded') in a compatibility shim makes it the owner of a core
    # hook, and the guard then removes every other plugin's registration on it, including the site's own
    # work. The first policy generated here did exactly that, and alpha stopped running.
    core_hooks = set()
    core_files = [os.path.join(a.core, n) for n in os.listdir(a.core) if n.endswith('.php')]
    for sub in ('wp-includes', 'wp-admin'):
        for base, dirs, names in os.walk(os.path.join(a.core, sub)):
            core_files += [os.path.join(base, n) for n in names if n.endswith('.php')]
    for f in core_files:
        try:
            src = open(f, 'rb').read()
        except OSError:
            continue
        for _, hook in FIRE.findall(src):
            core_hooks.add(hook.decode())
    fires = {h: ws for h, ws in fires.items() if h not in core_hooks}

    # a hook with one owner is governable; a hook several participants fire is shared and is left alone
    owned = {h: next(iter(ws)) for h, ws in fires.items() if len(ws) == 1}
    shared = {h for h, ws in fires.items() if len(ws) > 1}

    allow = collections.defaultdict(set)
    if a.learn and os.path.exists(a.learn):
        pat = re.compile(r"would refuse\t(\S+)\ton (\S+) owned by")
        for line in open(a.learn, errors='replace'):
            m = pat.search(line)
            if m:
                allow[m.group(2)].add(m.group(1))

    # Only a hook another participant actually registers on needs a guard. A hook its owner alone touches
    # is governed by nobody being able to reach it, which costs nothing to enforce.
    contested = {h for h, ws in regs.items() if any(w != owned.get(h) for w in ws)}
    hooks = {h: {'owner': o, 'allow': sorted(allow.get(h, ()))}
             for h, o in owned.items() if h in contested}
    json.dump({'hooks': hooks, 'shared_hooks': sorted(shared)}, open(a.out, 'w'), indent=1)
    granted = sum(1 for v in hooks.values() if v['allow'])
    print(f"{len(core_hooks)} hooks are fired by WordPress itself and are never governed")
    print(f"{len(owned)} hooks have a single owner, {len(shared)} are fired by more than one participant")
    print(f"  {len(hooks)} of the owned hooks are registered on by another participant, so they get a guard")
    print(f"  {granted} of them carry a grant for another participant, {len(hooks)-granted} are the owner's alone")
    if a.learn:
        print(f"  grants came from {a.learn}")


if __name__ == '__main__':
    main()
