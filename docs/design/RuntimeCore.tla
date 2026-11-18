---- MODULE RuntimeCore ----
\* Phase 1 of docs/design/parametric-proof.md: the runtime's guarantees over a symbolic definition.
\*
\* The definition is a value drawn by Gen under the axioms the compiler enforces, held in variables
\* that Next leaves unchanged. The alphabets are fixed and small; the tables over them are symbolic,
\* so a step check covers every definition the axioms admit within these sizes. The invariant is the
\* runtime part of the generated one, without the history rules (phase 2) and the provenance rules
\* (phase 3). The step is the generic one: a transition record matched against the tables, applied
\* as the abstract plan that does everything the record declares.
EXTENDS Integers, Sequences, FiniteSets, TLC, Apalache

\* --- the alphabets: the bounded definition ---
TY == {"T1"}
ST == {"s1", "s2", "s3"}
EV == {"e1", "e2", "e3", "e4"}
SP == {"p1"}
MaxTrans == 3
MaxSpecs == 1
NodeBound == 1
QueueBound == 1
EffectBound == 1

NoId == -1
Dropped == -2
Live == {"CREATED", "DISPATCHED"}
Statuses == {"CREATED", "DISPATCHED", "COMPLETED", "FAILED", "CANCELLED"}

\* @typeAlias: tr = { t: Str, from: Str, on: Str, to: Str, auto: Bool, guarded: Bool, emits: Set(Str), effs: Set(Str), kids: Set(Str), cmds: Set(Str) };
\* @typeAlias: spec = { name: Str, dispatch: Str, completion: Str, failure: Str };
\* @typeAlias: node = { type: Str, state: Str, parent: Int };
\* @typeAlias: queued = { target: Int, evt: Str, eff: Int, auto: Bool, source: Int, sourceType: Str };
\* @typeAlias: effect = { owner: Int, spec: Str, status: Str };
Aliases == TRUE

VARIABLES
  \* the definition
  \* @type: Str -> Set(Str);
  StatesOf,
  \* @type: Str -> Str;
  Initial,
  \* @type: Str -> Set(Str);
  TerminalOf,
  \* @type: Set($tr);
  Trans,
  \* @type: Set($spec);
  Specs,
  \* @type: Str -> Str;
  RouteTo,
  \* @type: Set(<<Str, Str, Str>>);
  Ign,
  \* the reachability closures, drawn as tables and pinned by their equations (phase 1, size)
  \* @type: Str -> (Str -> Set(Str));
  RT,
  \* @type: Str -> (Str -> (Str -> Set(Str)));
  RA,
  \* the process state
  \* @type: Int -> $node;
  nodes,
  \* @type: Seq($queued);
  queue,
  \* @type: Seq($effect);
  effects,
  \* @type: Int;
  nextId,
  \* @type: Bool;
  bad

def == <<StatesOf, Initial, TerminalOf, Trans, Specs, RouteTo, Ign, RT, RA>>

\* --- derived tables: what the generator computes in Clojure, here once over the primitive ones ---
SpecNames == { sp.name : sp \in Specs }
TransOf(t) == { tr \in Trans : tr.t = t }
\* the events a type accepts: handled by a transition, or declared ignored in some state
EventsOf(t) == { tr.on : tr \in TransOf(t) } \cup { i[3] : i \in { x \in Ign : x[1] = t } }
AutoEvents == { tr.on : tr \in { x \in Trans : x.auto } }
AutoEventsOf(t) == { tr.on : tr \in { x \in TransOf(t) : x.auto } }
EffectsOf(t) == UNION { tr.effs : tr \in TransOf(t) }
EmitsOf(t) == UNION { tr.emits \cup tr.cmds : tr \in TransOf(t) }
MayCreate(pt, ct) == \E tr \in TransOf(pt) : ct \in tr.kids
Ignores(t, s, ev) == <<t, s, ev>> \in Ign
Matching(t, s, ev) == { tr \in TransOf(t) : tr.from = s /\ tr.on = ev /\ ~tr.auto }
Matches(t, s, ev) == Matching(t, s, ev) /= {}
Guarded(t, s, ev) == \E tr \in Matching(t, s, ev) : tr.guarded
AutoAt(t, s) == { tr \in TransOf(t) : tr.from = s /\ tr.auto }
\* @type: (Str, Str) => Str;
AutoEventAt(t, s) == LET \* @type: (Str, $tr) => Str;
                         Pick(acc, tr) == tr.on
                     IN ApaFoldSet(Pick, "", AutoAt(t, s))

\* the states reachable within a type from a set of states: |ST| unrollings
\* @type: (Str, Set(Str), Set(Str)) => Set(Str);
Step(t, S, avoid) == S \cup { tr.to : tr \in { x \in TransOf(t) : x.from \in S /\ x.on \notin avoid } }
\* @type: (Str, Set(Str), Set(Str)) => Set(Str);
Unrolled(t, S0, avoid) == Step(t, Step(t, Step(t, S0, avoid), avoid), avoid)
\* @type: (Str, Set(Str)) => Set(Str);
Reach(t, S0) == UNION { RT[t][s] : s \in S0 }
\* @type: (Str, Set(Str), Str) => Set(Str);
ReachAvoidingSpec(t, S0, spec) == UNION { RA[t][s][spec] : s \in S0 }

AfterCreating(pt, ct) == Reach(pt, { tr.to : tr \in { x \in TransOf(pt) : ct \in x.kids } })
AfterEmitting(t, ev) == Reach(t, { tr.to : tr \in { x \in TransOf(t) : ev \in x.emits \cup x.cmds } })
AfterEffect(t, spec) == Reach(t, { tr.to : tr \in { x \in TransOf(t) : spec \in x.effs } })
OutcomeEvents(spec) == UNION { {sp.completion, sp.failure} : sp \in { y \in Specs : y.name = spec } }
LiveOwnerStates(t, spec) == ReachAvoidingSpec(t, { tr.to : tr \in { x \in TransOf(t) : spec \in x.effs } }, spec)
\* after consuming `ev`: moved by it, ignored it, or refused it
AfterConsumed(t, ev) == Reach(t, { tr.to : tr \in { x \in TransOf(t) : x.on = ev } }
                                 \cup { s \in ST : Ignores(t, s, ev) }
                                 \cup { tr.from : tr \in { x \in TransOf(t) : x.on = ev /\ x.guarded } })
\* @type: (Str) => Str;
Dispatch(spec) == LET \* @type: (Str, $spec) => Str;
                      Pick(acc, sp) == sp.dispatch
                  IN ApaFoldSet(Pick, "", { sp \in Specs : sp.name = spec })
\* @type: (Str) => Str;
Completion(spec) == LET \* @type: (Str, $spec) => Str;
                        Pick(acc, sp) == sp.completion
                    IN ApaFoldSet(Pick, "", { sp \in Specs : sp.name = spec })
\* @type: (Str) => Str;
Failure(spec) == LET \* @type: (Str, $spec) => Str;
                     Pick(acc, sp) == sp.failure
                 IN ApaFoldSet(Pick, "", { sp \in Specs : sp.name = spec })

\* --- the axioms: what the compiler guarantees of a definition it accepts ---
\* the closure tables equal their unrolling: computed once per type and state, not under every quantifier
TablesOK ==
  /\ \A t \in TY : \A s \in ST : RT[t][s] = Unrolled(t, {s}, {})
  /\ \A t \in TY : \A s \in ST : \A sp \in SP : RA[t][s][sp] = Unrolled(t, {s}, OutcomeEvents(sp))

DefOK ==
  /\ TablesOK
  /\ \A t \in TY : StatesOf[t] \subseteq ST /\ Initial[t] \in StatesOf[t] /\ TerminalOf[t] \subseteq StatesOf[t] /\ Initial[t] \notin TerminalOf[t]
  /\ \A t1, t2 \in TY : t1 /= t2 => StatesOf[t1] \cap StatesOf[t2] = {}
  /\ \A tr \in Trans :
       /\ tr.t \in TY /\ tr.from \in StatesOf[tr.t] /\ tr.to \in StatesOf[tr.t] /\ tr.on \in EV
       /\ tr.from \notin TerminalOf[tr.t]
       /\ tr.emits \subseteq EV /\ tr.cmds \subseteq EV /\ tr.effs \subseteq SpecNames /\ tr.kids \subseteq TY
       \* a command goes to a child the transition creates, and every such child handles it from its
       \* initial state (phase 1 finding: handled from some state is not enough, the fresh child rejects it)
       /\ (tr.cmds /= {} => tr.kids /= {})
       \* one creation command per transition: the first event the fresh child sees, as the generated rule has it
       /\ Cardinality(tr.cmds) <= 1
       /\ \A c \in tr.cmds, ct \in tr.kids : Matches(ct, Initial[ct], c) /\ c \notin AutoEvents
       \* an emit to the node itself is handled or ignored from the transition's target state; a routed emit
       \* is handled or ignored from every state of the ancestor type (phase 1: no ignorable routes yet)
       /\ \A e \in tr.emits : e \notin AutoEvents
            \* from every state reachable after the emitting transition, not only its target: an earlier
            \* queued event may move the node first (the queue-bound-two counterexample; a compiler-check candidate)
            /\ ((RouteTo[e] = "" /\ \A s \in Reach(tr.t, {tr.to}) : Matches(tr.t, s, e) \/ Ignores(tr.t, s, e))
                \/ (RouteTo[e] /= "" /\ RouteTo[e] \in TY /\ \A s \in StatesOf[RouteTo[e]] : Matches(RouteTo[e], s, e) \/ Ignores(RouteTo[e], s, e)))
  \* one transition per state and event; one auto transition per state; auto events are nobody's emits or outcomes
  /\ \A a, b \in Trans : (a.t = b.t /\ a.from = b.from /\ a.on = b.on /\ ~a.auto /\ ~b.auto) => a = b
  /\ \A a, b \in Trans : (a.t = b.t /\ a.from = b.from /\ a.auto /\ b.auto) => a = b
  /\ \A a, b \in Trans : a.auto => a.on /= b.on \/ b.auto
  /\ \A sp \in Specs :
       /\ sp.name \in SP /\ sp.completion \in EV /\ sp.failure \in EV \cup {""} /\ sp.dispatch \in EV \cup {""}
       /\ sp.completion /= sp.failure /\ sp.completion /= sp.dispatch /\ (sp.failure = "" \/ sp.failure /= sp.dispatch)
       /\ sp.completion \notin AutoEvents /\ sp.failure \notin AutoEvents /\ sp.dispatch \notin AutoEvents
       \* outcome events are produced by their effect alone, and every type that requests the effect handles them
       /\ \A tr \in Trans : sp.completion \notin tr.emits \cup tr.cmds /\ sp.failure \notin tr.emits \cup tr.cmds /\ (sp.dispatch = "" \/ sp.dispatch \notin tr.emits \cup tr.cmds)
       \* every outcome event is handled or ignored from every state the owner may be in while the effect
       \* is live (the compiler's liveness check, stated as an axiom); handled somewhere is not enough
       /\ \A tr \in Trans : sp.name \in tr.effs =>
            \A s \in LiveOwnerStates(tr.t, sp.name) :
              /\ Matches(tr.t, s, sp.completion) \/ Ignores(tr.t, s, sp.completion)
              /\ (sp.failure = "" \/ Matches(tr.t, s, sp.failure) \/ Ignores(tr.t, s, sp.failure))
              /\ (sp.dispatch = "" \/ Matches(tr.t, s, sp.dispatch) \/ Ignores(tr.t, s, sp.dispatch))
  /\ \A a, b \in Specs : a /= b => a.name /= b.name /\ a.completion /= b.completion /\ a.completion /= b.failure /\ a.completion /= b.dispatch
  /\ \A e \in EV : RouteTo[e] \in TY \cup {""}
  \* phase 1 finding: not a runtime guarantee but a property of the definition the generator must check.
  \* The kernel admits a second request of a specification while one is live (the idempotency key may
  \* merge or mint); the rule "only the last requested effect is pending" holds only when no transition
  \* from a state where the effect may be live requests it again
  /\ \A tr \in Trans : \A sp \in tr.effs : tr.from \notin LiveOwnerStates(tr.t, sp)
  /\ \A i \in Ign : i[1] \in TY /\ i[2] \in StatesOf[i[1]] /\ i[3] \in EV /\ ~Matches(i[1], i[2], i[3])

\* --- the tree ---
\* @type: (Int -> $node, Int) => Set(Int);
ChildrenIn(ns, n) == { c \in DOMAIN ns : ns[c].parent = n }
\* @type: (Int -> $node, Int, Str) => Int;
AncestorIn(ns, n, t) == LET p2 == ns[n].parent IN
                        IF p2 = NoId THEN NoId ELSE IF ns[p2].type = t THEN p2
                        ELSE LET p1 == ns[p2].parent IN IF p1 = NoId THEN NoId ELSE IF ns[p1].type = t THEN p1 ELSE NoId
\* @type: (Int -> $node, Int, Int) => Bool;
DescendsIn(ns, n, a) == LET p2 == ns[n].parent IN
                        IF p2 = NoId THEN FALSE ELSE IF p2 = a THEN TRUE
                        ELSE LET p1 == ns[p2].parent IN IF p1 = NoId THEN FALSE ELSE p1 = a
\* @type: (Int -> $node, Int, Str) => Int;
EmitTarget(ns, node, ev) == IF RouteTo[ev] = "" THEN node
                            ELSE LET a == AncestorIn(ns, node, RouteTo[ev]) IN IF a /= NoId THEN a ELSE Dropped

\* --- the generic step ---
Eligible(i) == \A j \in DOMAIN queue : j < i => queue[j].target /= queue[i].target

\* @type: (Int -> $node, Seq($queued), Set(Int)) => Seq($queued);
Pokes(ns, q0, ids) ==
  LET \* @type: (Seq($queued), Int) => Seq($queued);
      Poke(q, n) == LET ev == AutoEventAt(ns[n].type, ns[n].state)
                        pending == \E j \in DOMAIN q : q[j].target = n /\ q[j].auto
                    IN IF ev = "" \/ pending THEN q
                       ELSE Append(q, [target |-> n, evt |-> ev, eff |-> NoId, auto |-> TRUE, source |-> n, sourceType |-> ns[n].type])
  IN ApaFoldSet(Poke, q0, ids)

\* the transition `tr` fires on the event at `i`: the node moves, one child per declared child type is
\* created, the live effects are cancelled when the destination is terminal, one effect per declared
\* specification is created, the emits are routed and the commands sent to the new children, and the
\* auto requests added
\* @type: (Int, $tr, Str) => Bool;
Commit(i, tr, ev1) ==
  LET q == queue[i]
      id == q.target
      n == nodes[id]
      rest == SubSeq(queue, 1, i - 1) \o SubSeq(queue, i + 1, Len(queue))
      terminal == tr.to \in TerminalOf[tr.t]
      nodes1 == [nodes EXCEPT ![id] = [@ EXCEPT !.state = tr.to]]
      \* @type: (<<Int -> $node, Int>>, Str) => <<Int -> $node, Int>>;
      AddKid(acc, ct) == <<acc[1] @@ (acc[2] :> [type |-> ct, state |-> Initial[ct], parent |-> id]), acc[2] + 1>>
      created == ApaFoldSet(AddKid, <<nodes1, nextId>>, tr.kids)
      nodes2 == created[1]
      kids == { c \in DOMAIN nodes2 : c >= nextId }
      \* @type: ($effect) => $effect;
      Cancel(e) == IF e.owner = id /\ e.status \in Live THEN [e EXCEPT !.status = "CANCELLED"] ELSE e
      \* @type: (Seq($effect), $effect) => Seq($effect);
      Cancelled(acc, e) == Append(acc, Cancel(e))
      effects1 == IF terminal THEN ApaFoldSeqLeft(Cancelled, <<>>, effects) ELSE effects
      \* @type: (Seq($effect), Str) => Seq($effect);
      Created(acc, s) == Append(acc, [owner |-> id, spec |-> s, status |-> "CREATED"])
      effects2 == ApaFoldSet(Created, effects1, tr.effs)
      \* @type: (Seq($queued), Str) => Seq($queued);
      Emit(acc, e) == LET tg == EmitTarget(nodes2, id, e) IN
                      IF tg = Dropped THEN acc
                      ELSE Append(acc, [target |-> tg, evt |-> e, eff |-> NoId, auto |-> FALSE, source |-> id, sourceType |-> n.type])
      \* @type: (Seq($queued), Str) => Seq($queued);
      Cmd(acc, c) == LET \* @type: (Seq($queued), Int) => Seq($queued);
                         To(acc2, k) == Append(acc2, [target |-> k, evt |-> c, eff |-> NoId, auto |-> FALSE, source |-> id, sourceType |-> n.type])
                     IN ApaFoldSet(To, acc, kids)
      \* a plan emits at most one of the events its transition declares (a decision), as the generated
      \* abstraction of a code handler does; every declared command and effect is sent
      emitted == ApaFoldSet(Cmd, IF ev1 = "" THEN <<>> ELSE Emit(<<>>, ev1), tr.cmds)
  IN /\ nodes' = nodes2
     /\ queue' = Pokes(nodes2, rest \o emitted, {id} \cup kids)
     /\ effects' = effects2
     /\ nextId' = created[2]
     /\ UNCHANGED bad

Fire(i) == LET q == queue[i] n == nodes[q.target] IN
  \/ ~q.auto /\ \E tr \in Matching(n.type, n.state, q.evt) : \E e \in tr.emits \cup {""} : Commit(i, tr, e)
  \/ q.auto /\ \E tr \in AutoAt(n.type, n.state) : tr.on = q.evt /\ \E e \in tr.emits \cup {""} : Commit(i, tr, e)

Remove(i) == queue' = SubSeq(queue, 1, i - 1) \o SubSeq(queue, i + 1, Len(queue))

\* an event no transition takes: dropped, a rejection unless ignored
Drop(i) == LET q == queue[i] n == nodes[q.target] IN
  /\ IF q.auto THEN AutoEventAt(n.type, n.state) /= q.evt ELSE ~Matches(n.type, n.state, q.evt)
  /\ Remove(i)
  /\ bad' = (bad \/ ~(q.auto \/ Ignores(n.type, n.state, q.evt)))
  /\ UNCHANGED <<nodes, effects, nextId>>

\* an event whose transition is guarded: the guard may fail and the event is refused
Refuse(i) == LET q == queue[i] n == nodes[q.target] IN
  /\ ~q.auto /\ Guarded(n.type, n.state, q.evt)
  /\ Remove(i)
  /\ bad' = TRUE
  /\ UNCHANGED <<nodes, effects, nextId>>

\* @type: (Int, Str, Str) => Bool;
Outcome(i, status, ev) ==
  /\ effects' = [effects EXCEPT ![i].status = status]
  /\ queue' = (IF ev = "" THEN queue
               ELSE Append(queue, [target |-> effects[i].owner, evt |-> ev, eff |-> i, auto |-> FALSE, source |-> NoId, sourceType |-> ""]))
  /\ UNCHANGED <<nodes, bad, nextId>>

\* an effect moves once its previous outcome event, if any, has been consumed (phase 1 simplification)
EffectMove(i) ==
  LET e == effects[i] d == Dispatch(e.spec) f == Failure(e.spec) IN
  /\ ~(\E j \in DOMAIN queue : queue[j].eff = i)
  /\ \/ e.status = "CREATED" /\ d /= "" /\ Outcome(i, "DISPATCHED", d)
     \/ /\ e.status \in Live /\ ~(e.status = "CREATED" /\ d /= "")
        /\ \/ Outcome(i, "COMPLETED", Completion(e.spec))
           \/ f /= "" /\ Outcome(i, "FAILED", f)

Next ==
  /\ ~bad
  /\ UNCHANGED def
  /\ \/ \E i \in DOMAIN queue : Eligible(i) /\ Drop(i)
     \/ \E i \in DOMAIN queue : Eligible(i) /\ Refuse(i)
     \/ \E i \in DOMAIN queue : Eligible(i) /\ Fire(i)
     \/ \E i \in DOMAIN effects : EffectMove(i)

\* --- the runtime part of the invariant, without history ---
\* @type: ($effect, Str) => Bool;
EffectEvent(e, evt) ==
  \* a queued dispatch event means the effect is dispatched and not yet beyond: an effect moves only once
  \* its previous outcome event is consumed (the phase 1 simplification in EffectMove)
  \/ e.status \in {"DISPATCHED", "CANCELLED"} /\ Dispatch(e.spec) /= "" /\ Dispatch(e.spec) = evt
  \/ e.status = "COMPLETED" /\ Completion(e.spec) = evt
  \/ e.status = "FAILED" /\ Failure(e.spec) /= "" /\ Failure(e.spec) = evt
Pending(e) == effects[e].status \in Live \/ \E j \in DOMAIN queue : queue[j].eff = e

WellFormed ==
  /\ 0 \in DOMAIN nodes /\ nodes[0].parent = NoId
  /\ \A n \in DOMAIN nodes : n >= 0 /\ n < nextId /\ nodes[n].type \in TY /\ nodes[n].state \in StatesOf[nodes[n].type]
  /\ \A n \in DOMAIN nodes : n /= 0 => nodes[n].parent \in DOMAIN nodes /\ nodes[n].parent < n
  /\ \A j \in DOMAIN queue : queue[j].target \in DOMAIN nodes /\ queue[j].evt \in EV
  /\ \A j \in DOMAIN effects : effects[j].owner \in DOMAIN nodes /\ effects[j].spec \in SpecNames /\ effects[j].status \in Statuses
  \* children of the types their parent creates, events the target handles, auto requests for auto transitions and one per node, effects of the owner's type
  /\ \A n \in DOMAIN nodes : n /= 0 => MayCreate(nodes[nodes[n].parent].type, nodes[n].type)
  /\ \A j \in DOMAIN queue : queue[j].evt \in EventsOf(nodes[queue[j].target].type)
                             /\ (queue[j].auto => queue[j].evt \in AutoEventsOf(nodes[queue[j].target].type))
                             /\ (~queue[j].auto => queue[j].evt \notin AutoEvents)
                             /\ queue[j].sourceType \in TY \cup {""}
  /\ \A j, l \in DOMAIN queue : (j /= l /\ queue[j].auto /\ queue[l].auto) => queue[j].target /= queue[l].target
  \* an event's source: nothing (an effect's outcome), the target itself (an emit, an auto request), its parent (a command), or a descendant (a routed emit)
  /\ \A j \in DOMAIN queue :
       LET q == queue[j] IN
       \/ /\ q.source = NoId /\ q.sourceType = "" /\ ~q.auto
          /\ q.eff \in DOMAIN effects /\ effects[q.eff].owner = q.target /\ EffectEvent(effects[q.eff], q.evt)
       \/ /\ q.source \in DOMAIN nodes /\ q.sourceType = nodes[q.source].type /\ q.eff = NoId
          /\ (q.auto \/ q.evt \in EmitsOf(q.sourceType))
          /\ (q.auto \/ nodes[q.source].state \in AfterEmitting(q.sourceType, q.evt))
          /\ (q.source = q.target \/ q.source = nodes[q.target].parent \/ DescendsIn(nodes, q.source, q.target))
  /\ \A n \in DOMAIN nodes : n /= 0 => nodes[nodes[n].parent].state \in AfterCreating(nodes[nodes[n].parent].type, nodes[n].type)
  /\ \A j \in DOMAIN effects : nodes[effects[j].owner].state \in AfterEffect(nodes[effects[j].owner].type, effects[j].spec)
  /\ \A j \in DOMAIN effects : effects[j].spec \in EffectsOf(nodes[effects[j].owner].type)
  \* a pending effect's owner is where it awaits it
  /\ \A j \in DOMAIN effects : Pending(j) => nodes[effects[j].owner].state \in LiveOwnerStates(nodes[effects[j].owner].type, effects[j].spec)
  \* an effect's outcome is queued at most once; a consumed outcome put its owner after the transition that took it; cancelled only under a terminal owner
  /\ \A j, l \in DOMAIN queue : (j /= l /\ queue[j].eff /= NoId) => queue[j].eff /= queue[l].eff
  /\ \A e \in DOMAIN effects :
       LET ev == IF effects[e].status = "COMPLETED" THEN Completion(effects[e].spec)
                 ELSE IF effects[e].status = "FAILED" THEN Failure(effects[e].spec) ELSE ""
       IN (ev /= "" /\ ~(\E j \in DOMAIN queue : queue[j].eff = e)) => nodes[effects[e].owner].state \in AfterConsumed(nodes[effects[e].owner].type, ev)
  /\ \A e \in DOMAIN effects : effects[e].status = "CANCELLED" => nodes[effects[e].owner].state \in TerminalOf[nodes[effects[e].owner].type]
  \* only the last effect of a specification a node requested can be pending
  /\ \A e1, e2 \in DOMAIN effects : (e1 < e2 /\ effects[e1].owner = effects[e2].owner /\ effects[e1].spec = effects[e2].spec) => ~Pending(e1)
  /\ \A j \in DOMAIN queue : queue[j].eff = NoId \/ queue[j].eff \in DOMAIN effects
  /\ \A j \in DOMAIN queue : queue[j].auto => queue[j].source = queue[j].target

\* every node accepts its queued events in order from its state now
Accepted ==
  \A n \in DOMAIN nodes :
    LET t == nodes[n].type
        \* @type: ({ states: Set(Str), ok: Bool }, $queued) => { states: Set(Str), ok: Bool };
        Sim(acc, q) ==
          IF q.target /= n THEN acc
          ELSE IF q.auto THEN [states |-> acc.states \cup { tr.to : tr \in { x \in TransOf(t) : x.auto /\ x.on = q.evt /\ x.from \in acc.states } },
                               \* an auto request that finds no enabled transition is dropped without a rejection
                               ok |-> acc.ok]
          ELSE [states |-> { tr.to : tr \in { x \in TransOf(t) : ~x.auto /\ x.on = q.evt /\ x.from \in acc.states } }
                              \cup { s \in acc.states : ~Matches(t, s, q.evt) \/ Guarded(t, s, q.evt) },
                ok |-> acc.ok /\ \A s \in acc.states : Matches(t, s, q.evt) \/ Ignores(t, s, q.evt)]
    IN ApaFoldSeqLeft(Sim, [states |-> {nodes[n].state}, ok |-> TRUE], queue).ok

IndInv == DefOK /\ WellFormed /\ Accepted

TypeOK ==
  \* the tables are functions over the whole alphabet: an application outside a function's domain is
  \* unspecified in Apalache, and two encodings of the same term may then differ
  \* a set-valued entry needs Gen sized to its alphabet: Gen(1) is a set of at most one element, and
  \* with one state per type every transition was a self-loop and no effect could be requested
  /\ StatesOf = [t \in TY |-> Gen(3)] /\ Initial = [t \in TY |-> Gen(1)] /\ TerminalOf = [t \in TY |-> Gen(3)]
  /\ Trans = Gen(MaxTrans) /\ Specs = Gen(MaxSpecs) /\ RouteTo = [e \in EV |-> Gen(1)] /\ Ign = Gen(3)
  /\ RT = [t \in TY |-> [s \in ST |-> Gen(3)]] /\ RA = [t \in TY |-> [s \in ST |-> [sp \in SP |-> Gen(3)]]]
  /\ nodes = Gen(NodeBound) /\ queue = Gen(QueueBound) /\ effects = Gen(EffectBound)
  /\ bad \in BOOLEAN /\ nextId \in 1..(NodeBound + 1)

IndInit == TypeOK /\ IndInv
====
