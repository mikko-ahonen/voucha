# Review: "Verification-Oriented Programming System" against the voucha experiment

A critical reading of `another-concept.md` using what building voucha actually taught us. voucha
is a partial instantiation of that concept: a restricted computational model (hierarchical state
machines compiled to an immutable artifact), a trusted runtime (kernel + dispatchers), effect
adapters with explicit trust boundaries, runtime enforcement, replay from checkpoints, and a
fault-injection/simulation facility. It does *not* have the static-verification layer, and it is
an early prototype, not a production system — both of which bound what the evidence can say.

## Verdict

The proposal's goal is that application code should not have to carry so many concerns —
concurrency, persistence, crash recovery, effect retry and uncertainty, audit — because a
restricted model over a trusted runtime carries them instead. That is the database thesis
applied to stateful application logic, one of the most successful ideas in computing, and the
experiment supports it directly: the 37 handlers in the payment-engine example contain no
locking, no transaction management, no retry or idempotency bookkeeping, no recovery code and no
audit logging. Each is a few lines returning a plan. Every one of those concerns was removed
from application code and absorbed by the platform. At the application layer, the goal is
reached — in a beta.

What the proposal does not yet own is what reaching it costs and where it stops. It is an
**infrastructure** project with infrastructure's cost structure (§1); one concern is
**irreducibly the developer's** and can only be made explicit, never removed — the semantics of
each external operation (§2); and its formal claims reach **fewer layers** than it implies (§1).
The findings below separate maturity artifacts of our prototype from what is structural.

## 1. The runtime is where correctness lives — which makes this infrastructure

Every serious defect we found was in the runtime, not in a handler or a machine definition: two
lock-discipline deadlocks, a plan landing outside its declared target and invalidating the lock
mode chosen before the handler ran, increment-only counters double-counting, a cancelled effect
resurrected by a late adapter answer, two workers processing one event, and effects stranded in
`DISPATCHING` when a dispatcher dies mid-call (since closed by a lease: `dispatcher/reclaim-stranded!`).

In a months-old kernel this is expected, and it does not refute the thesis — databases and
TP monitors had the same bugs once. What it does establish is the shape of the cost: restricting
the application model does not shrink the runtime, it enlarges it, because every promised
guarantee becomes concurrent, crash-exposed, storage-coupled runtime code. "Reducing reliance on
testing and programmer discipline" is true for application developers *only after* the platform
has absorbed an enormous, front-loaded testing burden under production exposure, over years.
That is a database engine's cost structure. The hypothesis's "acceptable development cost" omits
its dominant term, and the proposal inherits the bootstrapping problem the database industry
took decades to cross: the guarantees exist only once there are production users, who must
adopt before the guarantees exist.

Two things here are structural rather than maturity:

- The bugs live *below* the layer a model checker would use — in `FOR SHARE` upgrade semantics
  and `SKIP LOCKED` lease windows. The reference toy's P model found a genuine protocol bug and
  would have found none of these six. A runtime trusted because of years of production exposure
  is a runtime verified by test and time, not a "formally specified runtime" — which quietly
  gives up the proposal's distinctive claim at the layer where the hard bugs live.
- Runtime invariants were load-bearing in pairs (lock mode chosen from the declared target *and*
  plan validation rejecting any other target), and some are explicitly scoped (a subtree-wide
  outstanding-effect check is not stable across commit without subtree locking, which the lock
  discipline forbids). Composition happened by painful discovery, not by contract.

**For the proposal:** say it is infrastructure; put the runtime's testing burden and
battle-testing timeline in the cost accounting; scope the formal story to the layers formal
methods reached in our experience — the application model and the protocol — and state plainly
that the storage-coupled runtime is verified by test, monitors, and exposure.

## 2. Guarantees are conditional on declarations the system cannot check

This does not improve with maturity. The decisive integrity properties at the boundary are
*assumptions*: every effect declares how an unknown outcome resolves (`retry-safe` / `query` /
`manual`). Declaring a payment rail `query` asserts "this system can be asked what happened."
Nothing in the model, compiler, or runtime can check it; it is exactly the programmer discipline
the proposal hopes to reduce, placed at the one boundary where the money is. "Declared
interfaces with explicit effects and trust boundaries" is the right phrasing, and "declared" is
doing all the work.

The experiment also exposed a missing primitive. The proposal models the outbound direction
(effects) and has no inbound counterpart for external truth entering the system. We needed one:
authentication at the edge *freezes* claims onto the event, and only then does deterministic
policy decide over them. The general rule — any feature touching external truth splits at the
determinism boundary, I/O on one side, pure decision on the other, frozen input recorded —
belongs in the semantic model alongside Effects.

**For the proposal:** make assumptions versioned, pinned artifacts (we hash policies and effect
declarations into the artifact), then invest in *runtime verification that detects assumption
violations* — reconciliation, duplicate-charge detection — because static verification cannot
reach them. Runtime monitors compensate exactly where "by construction" stops.

## 3. Restricted models leak; plan the escape hatches, not the macros

Structural. The closed constraint vocabulary was closed on purpose (static checkability,
explainable replay) and leaked within weeks: authorization needed named, versioned guard
*functions*; cross-cutting concerns needed interception tiers; adapters and handlers were escape
hatches from day one. Each hatch is where "by construction" ends, and where the interesting
logic wants to live.

The useful discipline was semantic, not syntactic: every extension is code with a declared
determinism class, versioned, pinned into the artifact by name+version, its read-set recorded in
the checkpoint, failing closed when the pinned version is absent. Macros touch none of that.
"Controlled extensibility through metaprogramming" answers a different question; the hard
problem is controlling the *semantics* of extension points, and the answer is pinning and
provenance.

## 4. The expressiveness risk materialized

Structural, but addressable by design. Re-expressing a realistic payment engine in the model
forced the design in ways that cost domain fidelity: one transition per (type, from, event)
turns business branching (approved/declined) into event proliferation or deciding states; there
is no broadcast to children, so fan-out means parents tracking child ids and commanding each —
and because an unsatisfied aggregation event is ignored *without running a handler*, a parent
cannot accumulate knowledge across partial progress; a child cannot wait for a parent condition;
lockstep phase choreography, which the reference engine actually does, was abandoned for
autonomous child flow because the model made it expensive.

Developers route around a model that cannot say what they mean, and routed-around code has no
guarantees. Data-conditional branching, fan-out, wait-until-condition, and idempotent commands
to already-terminal nodes are table stakes for a hierarchical model, not risks to list.

## 5. Determinism is a maintained invariant, not a property you get once

Replay nearly broke three times — handlers wanting the clock (fixed by one injected transaction
time from the database), ids (derived from the triggering event), and test-time transforms
rewriting a transition's input (fixed by stamping provenance so the log never presents an
injected value as genuine). Every new input channel into the deterministic zone is a replay
hazard. "A common semantic representation enables deterministic simulation and replay" is true
and undersold: it is a policing job for the system's lifetime, with its own machinery.

## 6. Testing: the claim should be reversed, not reduced

The strongest practical result contradicts "reducing reliance on testing": the restricted model
and its determinism zones made testing **tractable** — block/signal made every race
deterministic, crash-at-a-seam proved atomicity, a hard-killed subprocess proved recovery — and
that is what found the bugs in §1. The testing facility became a first-class part of the
platform, with capability tiers bounded by the same zones that bound the application model. The
supportable claim is "testing that is deterministic, injectable, and cheap enough to be
exhaustive about crash and concurrency" — and, for a project that must battle-test its runtime,
that facility is not a nice-to-have but the means by which the runtime earns trust.

## 7. Runtime verification is cheap and under-weighted

The proposal lists runtime monitors fourth of five strategies. The cheapest, highest-yield
verification we have is cross-entity invariant queries over the actual store — terminal parents
with live children, live effects under terminal nodes, effects dispatching longer than any call
could take; the `DISPATCHING` gap was precisely a liveness-monitor finding -- oracle invariant I5 is
what now detects it, and the lease-based reclaim is what resolves it. Monitors are the
one technique that catches the model/backend gap from §1, because they observe what the
database contains rather than what the model says. Promote them to the first thing built after
the runtime.

## 8. The proposed evaluation cannot test the proposed thesis

If the thesis depends on a battle-tested runtime, comparing a *prototype* against a conventional
implementation will lose on runtime correctness — the very dimension the thesis is about — and
the loss is uninformative. The informative comparison is the one that cannot be run until late.
The evaluation plan should say so, and propose what a prototype *can* demonstrate: the
application-layer claims. Our evidence there is clear — compile-time validation caught every
structural modelling error instantly, and runtime plan validation rejected handler mistakes
before any effect became visible — and those are measurable against a conventional
implementation now.

The reference payment engine we modelled against is such a conventional implementation: status
columns, a single transition chokepoint validating against a declared transition table, workers
on `select_for_update`, a tick loop, engine-side timeouts, a consistency checker, and a P model.
It captured a large share of the value cheaply. voucha's marginal guarantees are real — atomic
plan validation, recorded read-sets, replay, pinned artifacts, uncertainty policies,
deterministic race testing — and each has a price. "Stronger guarantees" is not the contested
clause of the hypothesis; "at acceptable cost" is. State it as a cost curve. Our current belief:
the model pays in hierarchical concurrency, uncertain external outcomes, and audit-grade replay;
it does not pay for small, serial, single-writer workflows.

## 9. Smaller corrections

- *Backend independence* ("BEAM, native, or an interpreter") holds for pure computation and is
  overstated for the stateful core: the storage engine's transactional and locking semantics
  *are* the guarantees. Changing the backend changes correctness, not just performance.
- *A single trusted runtime* is a distributed system — kernel workers, dispatchers, schedulers
  coordinating through the database. That changes what "formally specified runtime" can mean.
- *Properties* should distinguish process invariants from business verdicts. A declined request
  is a completed process, not a failed one; encoding verdicts as failure states poisons every
  invariant built above them.

## What the experiment says the prototype should be

The proposal's initial-implementation list is right about *what*; the experiment argues about
order and weight:

1. The runtime's transactional core and lock discipline, with the test seams built alongside,
   and the crash/race/kill suite before any feature — this is the battle-testing instrument.
2. Runtime monitors over the actual store.
3. The restricted application model with compile-time validation (this worked exactly as the
   proposal predicts).
4. Pinned, versioned escape hatches with declared determinism and recorded read-sets, plus the
   inbound freeze-then-decide primitive.
5. Static verification and model checking last, scoped honestly to the layers they can see.

The one-sentence version: the proposal is the database thesis for stateful application logic,
and that thesis is sound — but it should be rewritten to own that it is building
infrastructure, to plan its evaluation around what a prototype can demonstrate, and to narrow
its formal claims to the layers formal methods can actually reach.
