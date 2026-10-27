(ns voucha.model-p
  "A complete P model of a compiled definition, for the P model checker
  (https://p-org.github.io/P/).

  The model is the reference model `voucha.model` written in P: one `Kernel`
  machine holding the tree, the event queue and the effects, which at every
  step chooses nondeterministically among everything the real kernel could do
  next -- any eligible event, in per-node receipt order, or any outcome of any
  live effect -- so that the checker explores the interleavings. The
  definition's tables are generated into it: node types and states, the
  transitions with their guards, counters, `:child-states-allowed`, `:ignores`,
  routing and effect specs.

  Handlers are code and are not in the artifact, so the model takes what the
  definition declares a handler may do, and lets the checker try every way of
  doing it: a transition moves to its `:to`, creates every effect it declares,
  creates the children its `:creates` names (as many as the run's
  `--children` says), sends its `:commands` to those children (or to every
  child, when it creates none), and emits one of its `:emit` events, routed
  upward when a routing rule says so and to the node itself otherwise. A
  transition fired more than `max-repeat` times on one node emits only the last
  of its alternatives, which bounds retry loops; declare the give-up event last.

  What the checker reports as bugs: an event the kernel would reject (no
  transition, a hierarchy rule that fails and is not declared ignorable, a child
  state the parent forbids); a node that moves after reaching a terminal state;
  a tree in which nothing can move while the root is not terminal. With
  `allow-drop`, an effect may also be lost, which an effect or transition
  timeout recovers from and anything else does not."
  (:require [clojure.string :as str]))

;; --- identifiers ----------------------------------------------------------------

(defn- ident [s] (str/replace (str s) #"[^A-Za-z0-9_]" "_"))
(defn- type-id [nt] (str "NT_" (ident nt)))
(defn- state-id [nt s] (str "S_" (ident nt) "_" (ident s)))
(defn- event-id [e] (str "E_" (ident e)))
(defn- p-str [s] (str "\"" (str/replace (str s) "\"" "'") "\""))
(defn- p-bool [b] (if b "true" "false"))

(defn- seq-lines
  "Lines that build the P sequence `v` of `elem-type` from `elems` (P has no
  sequence literals)."
  [v elem-type elems]
  (into [(format "%s = default(seq[%s]);" v elem-type)]
        (map-indexed (fn [i e] (format "%s += (%d, %s);" v i e)) elems)))

;; --- the tables -------------------------------------------------------------------

(defn- effect-index [specs] (into {} (map-indexed (fn [i n] [n i])) (sort (keys (:effects specs)))))

(defn- constraint-kind [c]
  (case (:constraint c)
    :parent-state "CK_PARENT_STATE"
    :ancestor-state "CK_ANCESTOR_STATE"
    :counter "CK_COUNTER"
    :counters-cover-children "CK_COUNTERS_COVER"
    :no-outstanding-effects "CK_NO_EFFECTS"
    (throw (ex-info (str "constraint not modelled: " (:constraint c)) {:constraint c}))))

(defn- guard-lines
  "Lines appending one guard record to `gl`, using the temporaries sl, fl, cl."
  [specs nt c]
  (let [state-of (fn [s] (if-let [t (:node-type c)] (state-id t s) (state-id nt s)))
        ;; a parent-state rule names the parent type's states: find it by the state name
        parent-types (for [[pt spec] (:node-types specs) :when (some #{nt} (:may-contain spec))] pt)
        parent-state (fn [s] (or (some (fn [pt] (when (contains? (set (:states (get-in specs [:node-types pt]))) s)
                                                   (state-id pt s)))
                                       parent-types)
                                 (state-id nt s)))
        sid (case (:constraint c) :parent-state parent-state :ancestor-state state-of (fn [s] (state-id nt s)))]
    (concat (seq-lines "sl" "tState" (map sid (:allowed c)))
            (seq-lines "fl" "tState" (map sid (:forbidden c)))
            (seq-lines "cl" "string" (map (comp p-str name) (:counters c)))
            [(format "gl += (sizeof(gl), (ckind = %s, ntype = %s, allowed = sl, forbidden = fl, cname = %s, cop = %s, cvalue = %d, cnames = cl, subtree = %s));"
                     (constraint-kind c)
                     (if-let [t (:node-type c)] (type-id t) "NT_NONE")
                     (p-str (some-> (:counter c) name))
                     (p-str (some-> (:op c) name))
                     (long (or (:value c) 0))
                     (p-bool (= :subtree (:scope c))))])))

(defn- transition-lines [specs eidx {:keys [node-type from on to auto effects emit creates commands requires timeout]}]
  (concat (seq-lines "el" "int" (map eidx effects))
          (seq-lines "em" "tEvent" (map event-id emit))
          (seq-lines "sp" "tNodeType" (map type-id creates))
          (seq-lines "cm" "tEvent" (map event-id commands))
          ["gl = default(seq[tGuard]);"]
          (mapcat #(guard-lines specs node-type %) requires)
          [(format "trs += (sizeof(trs), (ntype = %s, src = %s, evt = %s, dst = %s, isAuto = %s, effects = el, emits = em, spawns = sp, cmds = cm, guards = gl, timeoutEvt = %s));"
                   (type-id node-type) (state-id node-type from) (event-id on) (state-id node-type to)
                   (p-bool auto) (if-let [e (:event timeout)] (event-id e) "E_NONE"))]))

(defn- load-tables [specs]
  (let [eidx (effect-index specs)
        nts (sort-by key (:node-types specs))]
    (concat
     (for [[nt {:keys [initial-state]}] nts] (format "initialOf[%s] = %s;" (type-id nt) (state-id nt initial-state)))
     (for [[nt {:keys [terminal-states]}] nts, s terminal-states] (format "terminal[%s] = true;" (state-id nt s)))
     (for [[nt {:keys [counters]}] nts, [cname {:keys [child-type when-child-enters]}] (sort-by key counters)
           line (concat (seq-lines "sl" "tState" (map #(state-id child-type %) when-child-enters))
                        [(format "counters += (sizeof(counters), (ntype = %s, cname = %s, childType = %s, states = sl));"
                                 (type-id nt) (p-str (name cname)) (type-id child-type))])]
       line)
     (for [[nt {:keys [child-states-allowed]}] nts, [ps by-child] (sort-by key child-states-allowed), [ct states] (sort-by key by-child)
           line (concat (seq-lines "sl" "tState" (map #(state-id ct %) states))
                        [(format "allowed += (sizeof(allowed), (ntype = %s, pstate = %s, childType = %s, states = sl));"
                                 (type-id nt) (state-id nt ps) (type-id ct))])]
       line)
     (for [[nt {:keys [ignores]}] nts, [s evs] (sort-by key ignores), e evs]
       (format "ignores += (sizeof(ignores), (ntype = %s, nstate = %s, evt = %s));" (type-id nt) (state-id nt s) (event-id e)))
     (for [{:keys [event from-node-type to-node-type on-unsatisfied]} (:routing specs)]
       (format "routes += (sizeof(routes), (evt = %s, fromType = %s, toType = %s, ignoreUnsat = %s));"
               (event-id event) (type-id from-node-type) (type-id to-node-type) (p-bool (= :ignore on-unsatisfied))))
     (for [[n _] (sort-by val eidx) :let [e (get-in specs [:effects n])]]
       (format "especs += (sizeof(especs), (ename = %s, dispatchEvent = %s, completionEvent = %s, failureEvent = %s, timeoutEvt = %s));"
               (p-str n)
               (if-let [x (:dispatch-event e)] (event-id x) "E_NONE")
               (if-let [x (:completion-event e)] (event-id x) "E_NONE")
               (if-let [x (:failure-event e)] (event-id x) "E_NONE")
               (if-let [x (:timeout-event e)] (event-id x) "E_NONE")))
     (mapcat #(transition-lines specs eidx %) (:transitions specs)))))

(defn- name-fun [fname typ pairs]
  (str "fun " fname "(x: " typ "): string {\n"
       (str/join (map (fn [[id s]] (format "  if (x == %s) return %s;\n" id (p-str s))) pairs))
       "  return \"?\";\n}\n"))

(defn- enums-and-names [specs]
  (let [nts (sort (keys (:node-types specs)))
        states (for [nt nts, s (get-in specs [:node-types nt :states])] [(state-id nt s) s])
        events (sort (:events specs))]
    (str "enum tNodeType { " (str/join ", " (concat (map type-id nts) ["NT_NONE"])) " }\n"
         "enum tState { " (str/join ", " (concat (map first states) ["S_NONE"])) " }\n"
         "enum tEvent { " (str/join ", " (concat (map event-id events) ["E_NONE"])) " }\n\n"
         (name-fun "TypeName" "tNodeType" (map (fn [nt] [(type-id nt) nt]) nts))
         (name-fun "StateName" "tState" states)
         (name-fun "EventName" "tEvent" (map (fn [e] [(event-id e) e]) events)))))

;; --- the runtime: the reference model, in P -------------------------------------------

(def ^:private preamble "
enum tConstraintKind { CK_PARENT_STATE, CK_ANCESTOR_STATE, CK_COUNTER, CK_COUNTERS_COVER, CK_NO_EFFECTS }
enum tEffectStatus { ES_CREATED, ES_DISPATCHED, ES_COMPLETED, ES_FAILED, ES_CANCELLED, ES_LOST }

type tGuard = (ckind: tConstraintKind, ntype: tNodeType, allowed: seq[tState], forbidden: seq[tState],
               cname: string, cop: string, cvalue: int, cnames: seq[string], subtree: bool);
type tTransition = (ntype: tNodeType, src: tState, evt: tEvent, dst: tState, isAuto: bool,
                    effects: seq[int], emits: seq[tEvent], spawns: seq[tNodeType], cmds: seq[tEvent],
                    guards: seq[tGuard], timeoutEvt: tEvent);
type tCounter = (ntype: tNodeType, cname: string, childType: tNodeType, states: seq[tState]);
type tAllowed = (ntype: tNodeType, pstate: tState, childType: tNodeType, states: seq[tState]);
type tIgnore = (ntype: tNodeType, nstate: tState, evt: tEvent);
type tRoute = (evt: tEvent, fromType: tNodeType, toType: tNodeType, ignoreUnsat: bool);
type tEffectSpec = (ename: string, dispatchEvent: tEvent, completionEvent: tEvent, failureEvent: tEvent, timeoutEvt: tEvent);
type tQueued = (qid: int, target: int, evt: tEvent, isAuto: bool, source: int, sourceType: tNodeType);
type tEffect = (eid: int, owner: int, especRef: int, status: tEffectStatus, timeoutEvt: tEvent);
type tConfig = (rootType: tNodeType, firstEvent: tEvent, childCount: map[tNodeType, int], maxRepeat: int, allowDrop: bool);

event eStep;
event eAllDone;
event eTransitioned: (node: int, nstate: tState, isTerminal: bool);
")

(def ^:private kernel-head "
machine Kernel {
  var cfg: tConfig;
  var trs: seq[tTransition];
  var counters: seq[tCounter];
  var allowed: seq[tAllowed];
  var ignores: seq[tIgnore];
  var routes: seq[tRoute];
  var especs: seq[tEffectSpec];
  var initialOf: map[tNodeType, tState];
  var terminal: map[tState, bool];

  var nodeType: map[int, tNodeType];
  var nodeState: map[int, tState];
  var nodeParent: map[int, int];
  var nodeIds: seq[int];
  var nextNode: int;
  var queue: seq[tQueued];
  var nextQ: int;
  var effects: seq[tEffect];
  var fired: map[int, int];
  var root: int;

  start state Init {
    entry (c: tConfig) {
      cfg = c;
      LoadTables();
      nextNode = 1;
      nextQ = 1;
      root = NewNode(cfg.rootType, -1);
      Enqueue(root, cfg.firstEvent, false, -1, NT_NONE);
      send this, eStep;
      goto Running;
    }
  }

  state Running {
    on eStep do { Step(); }
  }

  // --- one step: everything the kernel could do next, one of them chosen ---

  fun Step() {
    var moves: seq[int];
    var i: int;
    var e: tEffect;
    var es: tEffectSpec;
    var m: int;
    i = 0;
    while (i < sizeof(queue)) {
      if (Eligible(i)) { moves += (sizeof(moves), i); }
      i = i + 1;
    }
    i = 0;
    while (i < sizeof(effects)) {
      e = effects[i];
      es = especs[e.especRef];
      if (e.status == ES_CREATED && es.dispatchEvent != E_NONE) {
        moves += (sizeof(moves), 100000 + i * 8 + 0);
      } else if (e.status == ES_CREATED || e.status == ES_DISPATCHED) {
        moves += (sizeof(moves), 100000 + i * 8 + 1);
        if (es.failureEvent != E_NONE) { moves += (sizeof(moves), 100000 + i * 8 + 2); }
        if (cfg.allowDrop) { moves += (sizeof(moves), 100000 + i * 8 + 3); }
      }
      i = i + 1;
    }
    if (sizeof(moves) == 0) {
      assert nodeState[root] in terminal,
        format(\"dead tree: nothing can move, but the root is {0}\", StateName(nodeState[root]));
      announce eAllDone;
      return;
    }
    m = choose(moves);
    if (m < 100000) { ProcessEvent(m); }
    else { ApplyEffect((m - 100000) / 8, (m - 100000) % 8); }
    CheckInvariants();
    send this, eStep;
  }

  // An event is eligible when no older event waits for the same node (D19).
  fun Eligible(i: int): bool {
    var j: int;
    j = 0;
    while (j < sizeof(queue)) {
      if (j != i && queue[j].target == queue[i].target && queue[j].qid < queue[i].qid) { return false; }
      j = j + 1;
    }
    return true;
  }

  // --- events ---

  fun ProcessEvent(i: int) {
    var q: tQueued;
    var nt: tNodeType;
    var st: tState;
    var ti: int;
    q = queue[i];
    queue -= (i);
    nt = nodeType[q.target];
    st = nodeState[q.target];
    if (q.isAuto) {
      ti = DecideAuto(q.target);
      if (ti < 0) { return; }          // the decision went stale while queued
    } else {
      ti = TransitionFor(nt, st, q.evt);
      if (ti < 0) {
        if (IgnoresDeclared(nt, st, q.evt) || RouteIgnorable(q)) { return; }
        assert false, format(\"rejected: {0} {1} has no transition from {2} on {3}\",
                             TypeName(nt), q.target, StateName(st), EventName(q.evt));
      }
      if (!GuardsHold(ti, q.target)) {
        if (RouteIgnorable(q)) { return; }
        assert false, format(\"rejected: {0} {1} in {2} on {3}: a hierarchy rule fails\",
                             TypeName(nt), q.target, StateName(st), EventName(q.evt));
      }
    }
    Apply(q.target, ti);
  }

  fun Apply(node: int, ti: int) {
    var t: tTransition;
    var parent: int;
    var created: seq[int];
    var cmdTargets: seq[int];
    var i: int;
    var j: int;
    var k: int;
    var n: int;
    var c: int;
    var ev: tEvent;
    var isTerm: bool;
    var key: int;
    var e: tEffect;
    t = trs[ti];
    parent = nodeParent[node];
    key = node * 1000 + ti;
    if (!(key in fired)) { fired[key] = 0; }
    fired[key] = fired[key] + 1;
    assert ParentAllows(parent, nodeType[node], t.dst),
      format(\"{0} {1} may not enter {2} under its parent in {3}\",
             TypeName(nodeType[node]), node, StateName(t.dst), StateName(nodeState[parent]));
    nodeState[node] = t.dst;
    isTerm = t.dst in terminal;
    announce eTransitioned, (node = node, nstate = t.dst, isTerminal = isTerm);
    if (isTerm) {
      i = 0;
      while (i < sizeof(effects)) {
        e = effects[i];
        if (e.owner == node && (e.status == ES_CREATED || e.status == ES_DISPATCHED)) {
          e.status = ES_CANCELLED;
          effects[i] = e;
        }
        i = i + 1;
      }
    }
    // children the handler creates: as many of each type as the run says
    i = 0;
    while (i < sizeof(t.spawns)) {
      n = 1;
      if (t.spawns[i] in cfg.childCount) { n = cfg.childCount[t.spawns[i]]; }
      j = 0;
      while (j < n) {
        c = NewNode(t.spawns[i], node);
        created += (sizeof(created), c);
        j = j + 1;
      }
      i = i + 1;
    }
    // commands: to the children just created, or else to every child
    if (sizeof(created) > 0) { cmdTargets = created; } else { cmdTargets = ChildrenOf(node); }
    i = 0;
    while (i < sizeof(t.cmds)) {
      j = 0;
      while (j < sizeof(cmdTargets)) {
        Enqueue(cmdTargets[j], t.cmds[i], false, node, nodeType[node]);
        j = j + 1;
      }
      i = i + 1;
    }
    // effects the transition creates
    i = 0;
    while (i < sizeof(t.effects)) {
      ev = especs[t.effects[i]].timeoutEvt;
      if (ev == E_NONE) { ev = t.timeoutEvt; }
      effects += (sizeof(effects), (eid = sizeof(effects), owner = node, especRef = t.effects[i], status = ES_CREATED, timeoutEvt = ev));
      i = i + 1;
    }
    // one of the events the handler may emit; after maxRepeat firings, the last
    if (sizeof(t.emits) > 0) {
      if (fired[key] > cfg.maxRepeat) { ev = t.emits[sizeof(t.emits) - 1]; }
      else { ev = choose(t.emits); }
      Emit(node, ev);
    }
    FireAuto(node);
    i = 0;
    while (i < sizeof(created)) { FireAuto(created[i]); i = i + 1; }
  }

  // An emitted event goes up to the nearest ancestor its routing rule names, or
  // to the node itself when no rule routes it.
  fun Emit(node: int, ev: tEvent) {
    var r: int;
    var target: int;
    r = RouteFor(ev, nodeType[node]);
    if (r < 0) { Enqueue(node, ev, false, node, nodeType[node]); return; }
    target = Ancestor(node, routes[r].toType);
    if (target < 0) {
      assert routes[r].ignoreUnsat, format(\"{0} from {1} {2} has no {3} ancestor to go to\",
                                           EventName(ev), TypeName(nodeType[node]), node, TypeName(routes[r].toType));
      return;
    }
    Enqueue(target, ev, false, node, nodeType[node]);
  }

  fun Enqueue(target: int, ev: tEvent, isAuto: bool, source: int, sourceType: tNodeType) {
    queue += (sizeof(queue), (qid = nextQ, target = target, evt = ev, isAuto = isAuto, source = source, sourceType = sourceType));
    nextQ = nextQ + 1;
  }

  // A state's auto transitions fire on entry: one request to decide, kept
  // pending per node, re-decided when it is processed.
  fun FireAuto(node: int) {
    var ti: int;
    var i: int;
    ti = DecideAuto(node);
    if (ti < 0) { return; }
    i = 0;
    while (i < sizeof(queue)) {
      if (queue[i].target == node && queue[i].isAuto) { return; }
      i = i + 1;
    }
    Enqueue(node, trs[ti].evt, true, node, nodeType[node]);
  }

  fun DecideAuto(node: int): int {
    var i: int;
    i = 0;
    while (i < sizeof(trs)) {
      if (trs[i].ntype == nodeType[node] && trs[i].src == nodeState[node] && trs[i].isAuto && GuardsHold(i, node)) { return i; }
      i = i + 1;
    }
    return -1;
  }

  fun TransitionFor(nt: tNodeType, st: tState, ev: tEvent): int {
    var i: int;
    i = 0;
    while (i < sizeof(trs)) {
      if (trs[i].ntype == nt && trs[i].src == st && trs[i].evt == ev && !trs[i].isAuto) { return i; }
      i = i + 1;
    }
    return -1;
  }

  fun IgnoresDeclared(nt: tNodeType, st: tState, ev: tEvent): bool {
    var i: int;
    i = 0;
    while (i < sizeof(ignores)) {
      if (ignores[i].ntype == nt && ignores[i].nstate == st && ignores[i].evt == ev) { return true; }
      i = i + 1;
    }
    return false;
  }

  fun RouteFor(ev: tEvent, fromType: tNodeType): int {
    var i: int;
    i = 0;
    while (i < sizeof(routes)) {
      if (routes[i].evt == ev && routes[i].fromType == fromType) { return i; }
      i = i + 1;
    }
    return -1;
  }

  fun RouteIgnorable(q: tQueued): bool {
    var r: int;
    if (q.sourceType == NT_NONE) { return false; }
    r = RouteFor(q.evt, q.sourceType);
    return r >= 0 && routes[r].ignoreUnsat;
  }

  // --- hierarchy rules ---

  fun GuardsHold(ti: int, node: int): bool {
    var i: int;
    i = 0;
    while (i < sizeof(trs[ti].guards)) {
      if (!GuardHolds(trs[ti].guards[i], node)) { return false; }
      i = i + 1;
    }
    return true;
  }

  fun GuardHolds(g: tGuard, node: int): bool {
    var other: int;
    var st: tState;
    var v: int;
    var total: int;
    var i: int;
    if (g.ckind == CK_PARENT_STATE || g.ckind == CK_ANCESTOR_STATE) {
      if (g.ckind == CK_PARENT_STATE) { other = nodeParent[node]; } else { other = Ancestor(node, g.ntype); }
      if (other < 0) { return false; }
      st = nodeState[other];
      if (sizeof(g.allowed) > 0 && !(st in g.allowed)) { return false; }
      if (sizeof(g.forbidden) > 0 && (st in g.forbidden)) { return false; }
      return true;
    }
    if (g.ckind == CK_COUNTER) {
      v = CounterValue(node, g.cname);
      if (g.cop == \"<\") return v < g.cvalue;
      if (g.cop == \"<=\") return v <= g.cvalue;
      if (g.cop == \"=\") return v == g.cvalue;
      if (g.cop == \">=\") return v >= g.cvalue;
      if (g.cop == \">\") return v > g.cvalue;
      if (g.cop == \"!=\") return v != g.cvalue;
      assert false, format(\"unknown counter operator {0}\", g.cop);
    }
    if (g.ckind == CK_COUNTERS_COVER) {
      total = 0;
      i = 0;
      while (i < sizeof(g.cnames)) { total = total + CounterValue(node, g.cnames[i]); i = i + 1; }
      return total == sizeof(ChildrenOf(node));
    }
    if (g.ckind == CK_NO_EFFECTS) {
      return LiveEffects(node, g.subtree) == 0;
    }
    return false;
  }

  // Counters are current membership: how many children sit in the counted states.
  fun CounterValue(node: int, cname: string): int {
    var i: int;
    var j: int;
    var v: int;
    var kids: seq[int];
    v = 0;
    i = 0;
    while (i < sizeof(counters)) {
      if (counters[i].ntype == nodeType[node] && counters[i].cname == cname) {
        kids = ChildrenOf(node);
        j = 0;
        while (j < sizeof(kids)) {
          if (nodeType[kids[j]] == counters[i].childType && (nodeState[kids[j]] in counters[i].states)) { v = v + 1; }
          j = j + 1;
        }
      }
      i = i + 1;
    }
    return v;
  }

  fun ParentAllows(parent: int, childType: tNodeType, childState: tState): bool {
    var i: int;
    if (parent < 0) { return true; }
    i = 0;
    while (i < sizeof(allowed)) {
      if (allowed[i].ntype == nodeType[parent] && allowed[i].pstate == nodeState[parent] && allowed[i].childType == childType) {
        return childState in allowed[i].states;
      }
      i = i + 1;
    }
    return true;
  }

  fun LiveEffects(node: int, subtree: bool): int {
    var i: int;
    var n: int;
    n = 0;
    i = 0;
    while (i < sizeof(effects)) {
      if ((effects[i].status == ES_CREATED || effects[i].status == ES_DISPATCHED)
          && (effects[i].owner == node || (subtree && Descends(effects[i].owner, node)))) { n = n + 1; }
      i = i + 1;
    }
    return n;
  }

  // --- the tree ---

  fun NewNode(nt: tNodeType, parent: int): int {
    var id: int;
    id = nextNode;
    nextNode = nextNode + 1;
    nodeType[id] = nt;
    nodeState[id] = initialOf[nt];
    nodeParent[id] = parent;
    nodeIds += (sizeof(nodeIds), id);
    return id;
  }

  fun ChildrenOf(node: int): seq[int] {
    var i: int;
    var kids: seq[int];
    i = 0;
    while (i < sizeof(nodeIds)) {
      if (nodeParent[nodeIds[i]] == node) { kids += (sizeof(kids), nodeIds[i]); }
      i = i + 1;
    }
    return kids;
  }

  fun Ancestor(node: int, nt: tNodeType): int {
    var a: int;
    a = nodeParent[node];
    while (a >= 0) {
      if (nodeType[a] == nt) { return a; }
      a = nodeParent[a];
    }
    return -1;
  }

  fun Descends(node: int, ancestor: int): bool {
    var a: int;
    a = nodeParent[node];
    while (a >= 0) {
      if (a == ancestor) { return true; }
      a = nodeParent[a];
    }
    return false;
  }

  // --- effects: what a dispatcher, a rail or a callback would do ---

  fun ApplyEffect(i: int, outcome: int) {
    var e: tEffect;
    var es: tEffectSpec;
    e = effects[i];
    es = especs[e.especRef];
    if (outcome == 0) {
      e.status = ES_DISPATCHED;
      effects[i] = e;
      Enqueue(e.owner, es.dispatchEvent, false, -1, NT_NONE);
    } else if (outcome == 1) {
      e.status = ES_COMPLETED;
      effects[i] = e;
      if (es.completionEvent != E_NONE) { Enqueue(e.owner, es.completionEvent, false, -1, NT_NONE); }
    } else if (outcome == 2) {
      e.status = ES_FAILED;
      effects[i] = e;
      Enqueue(e.owner, es.failureEvent, false, -1, NT_NONE);
    } else {
      // lost: no answer ever comes; a declared timeout is the only way on
      e.status = ES_LOST;
      effects[i] = e;
      if (e.timeoutEvt != E_NONE) { Enqueue(e.owner, e.timeoutEvt, false, -1, NT_NONE); }
    }
  }

  // --- invariants, after every step ---

  fun CheckInvariants() {
    var i: int;
    var n: int;
    i = 0;
    while (i < sizeof(nodeIds)) {
      n = nodeIds[i];
      assert ParentAllows(nodeParent[n], nodeType[n], nodeState[n]),
        format(\"{0} {1} is in {2}, which its parent in {3} forbids\",
               TypeName(nodeType[n]), n, StateName(nodeState[n]), StateName(nodeState[nodeParent[n]]));
      i = i + 1;
    }
  }
")

(def ^:private specs-source "
// A node that reached a terminal state never moves again.
spec TerminalOnce observes eTransitioned {
  var done: map[int, bool];
  start state Watching {
    on eTransitioned do (m: (node: int, nstate: tState, isTerminal: bool)) {
      assert !(m.node in done), format(\"node {0} moved to {1} after reaching a terminal state\", m.node, StateName(m.nstate));
      if (m.isTerminal) { done[m.node] = true; }
    }
  }
}

// Every run ends with the tree finished: the kernel announces it when nothing
// can move and the root is terminal, and asserts the root is terminal first.
spec Liveness observes eAllDone {
  start hot state Running { on eAllDone goto Done; }
  cold state Done { }
}
")

(defn- driver-source [{:keys [root-type first-event children max-repeat allow-drop]}]
  (str "machine Driver {\n  start state Init {\n    entry {\n      var cc: map[tNodeType, int];\n"
       (str/join (for [[nt n] (sort-by key children)] (format "      cc[%s] = %d;\n" (type-id nt) (long n))))
       (format "      new Kernel((rootType = %s, firstEvent = %s, childCount = cc, maxRepeat = %d, allowDrop = %s));\n"
               (type-id root-type) (event-id first-event) (long (or max-repeat 3)) (p-bool allow-drop))
       "    }\n  }\n}\n\n"
       "test tcVoucha [main=Driver]: assert TerminalOnce, Liveness in { Driver, Kernel };\n"))

;; --- the project ------------------------------------------------------------------

(defn project-name [specs]
  (ident (or (get-in specs [:manifest :profile :name]) "voucha")))

(defn generate
  "The P project for an artifact and a run configuration
  `{:root-type :first-event :children {type n} :max-repeat :allow-drop}`:
  a map of relative file path to contents. Deterministic for its inputs."
  [{:keys [artifact-id specs]} {:keys [root-type first-event] :as config}]
  (when-not (get-in specs [:node-types root-type])
    (throw (ex-info (str "unknown root node type " root-type) {:type ::bad-config})))
  (when-not (contains? (set (:events specs)) first-event)
    (throw (ex-info (str "unknown event " first-event) {:type ::bad-config})))
  (let [name* (project-name specs)
        header (str "// Generated by voucha from artifact " artifact-id "\n"
                    "// Profile: " (get-in specs [:manifest :profile :name]) " "
                    (get-in specs [:manifest :profile :version]) ". Regenerate on every change.\n\n")]
    {(str name* ".pproj")
     (str "<Project>\n  <ProjectName>" name* "</ProjectName>\n  <InputFiles>\n"
          "    <PFile>./PSrc/</PFile>\n    <PFile>./PSpec/</PFile>\n    <PFile>./PTst/</PFile>\n"
          "  </InputFiles>\n  <OutputDir>./PGenerated/</OutputDir>\n  <Target>PChecker</Target>\n</Project>\n")
     "PSrc/Definition.p" (str header (enums-and-names specs) preamble)
     "PSrc/Kernel.p" (str header kernel-head
                          "\n  // --- the definition's tables ---\n  fun LoadTables() {\n"
                          "    var sl: seq[tState];\n    var fl: seq[tState];\n    var cl: seq[string];\n"
                          "    var el: seq[int];\n    var em: seq[tEvent];\n    var sp: seq[tNodeType];\n"
                          "    var cm: seq[tEvent];\n    var gl: seq[tGuard];\n"
                          (str/join (map #(str "    " % "\n") (load-tables specs)))
                          "  }\n}\n")
     "PSpec/Specs.p" (str header specs-source)
     "PTst/Driver.p" (str header (driver-source config))}))

(defn write!
  "Write the project under `dir`; returns the paths written."
  [dir files]
  (doall (for [[rel content] (sort-by key files)
               :let [f (java.io.File. ^String dir ^String rel)]]
           (do (.mkdirs (.getParentFile f))
               (spit f content)
               (.getPath f)))))

;; --- running the checker ---------------------------------------------------------

(defn- run-tool! [dir & cmd]
  (let [pb (doto (ProcessBuilder. ^java.util.List (vec cmd))
             (.directory (java.io.File. ^String dir))
             (.redirectErrorStream true))
        proc (.start pb)
        out (slurp (.getInputStream proc))]
    {:exit (.waitFor proc) :out out}))

(defn check!
  "Compile the project in `dir` with `p compile` and run `p check` over
  `schedules` schedules. Returns {:ok? :bugs :out :trace}, the trace being the
  checker's readable trace of the first bug, when there is one."
  [dir name* {:keys [schedules] :or {schedules 1000}}]
  (let [c (run-tool! dir "p" "compile")]
    (if-not (zero? (:exit c))
      {:ok? false :bugs nil :out (:out c) :error "p compile failed"}
      (let [r (run-tool! dir "p" "check" "-tc" "tcVoucha" "--schedules" (str schedules))
            bugs (some->> (re-find #"Found (\d+) bug" (:out r)) second parse-long)
            trace (java.io.File. ^String dir (str "PCheckerOutput/BugFinding/" name* "_0_0.txt"))]
        {:ok? (and (zero? (:exit r)) (= 0 bugs))
         :bugs bugs
         :out (:out r)
         :trace (when (and bugs (pos? bugs) (.isFile trace)) (slurp trace))}))))
