# Design Decisions

Resolutions of the open questions in [voucha-design.md §68](voucha-design.md), decided 2026-07-09.
Each entry: the decision, and the rationale. Implementation phases reference these as D1–D11.

## D1. Implementation language: Clojure

Kernel, compiler, profiles, and tooling are Clojure with data-driven (EDN) machine definitions as the
primary authoring model. The Java SDK (§36–42) is an interop layer over the Clojure core.

## D2. Hierarchical constraints: declarative core only (v1)

Constraints use a fixed, compiler-validatable vocabulary compiled into the artifact:

- parent-state allows child-states / child-transitions
- child aggregate conditions (all / any / count / threshold over child states)
- outstanding-effect checks (none / count for node or subtree)

This covers every example in §14–17, keeps compiler validation (§35) complete, and makes investigation
replay explainable ("which rule blocked this"). Arbitrary predicate guards are deferred; if the vocabulary
proves insufficient, add named, versioned deterministic guard fns as a v2 extension.

## D3. State patches: custom s-expression (EDN) patch format

Handlers return path-based patches as Clojure data (assoc-in / dissoc-in style s-exps), not JSON Patch.
The kernel applies the patch to `local_data` under the `lock_version` CAS and logs the patch verbatim.
Consequence: `node_transition_log.state_patch` stores canonical EDN (text), not JSONB; `local_data`
remains JSONB for queryability, with a canonical EDN↔JSON encoding defined in one place.

## D4. Transition-log context: hash + read-set snapshot

Each transition log row records `hierarchical_context_hash` plus a compact snapshot of exactly the
context fields the transition's declared constraints read (ancestor states, aggregate counters,
outstanding-effect counts). Enables investigation replay without snapshotting subtrees.

## D5. Effect storage: one table with kind discriminator

External effects and store effects share `effect_instance` with an `effect_kind` column; store effects
additionally write `effect_write_log`. Lifecycle, idempotency, retry, timeout, and dispatcher-claiming
machinery are built once; "outstanding effects for node" stays one query.

## D6. Aggregation: kernel-maintained parent counters, folded in the child's transaction

Aggregate counters live in the parent's `local_data` and count *current membership*: the number of
children presently in a counted set of states. When a child transitions, the kernel folds the resulting
deltas into its parent inside the child's own transaction — a decrement for each counted state the child
leaves, an increment for each it enters. The parent row's `lock_version` still serialises the siblings
that write it, so there is no COUNT(*) over large child sets on the hot path.

Counters are runtime-owned state, maintained by the kernel, and the update is checkpointed like any other
state change. Handlers never touch them. Bubbled events (`TransactionEnriched` → its Batch) still exist,
but they trigger the parent's *transitions*; they do not maintain its counters.

**Superseded wording.** This decision originally read: "child terminal transitions emit events that
bubble to the parent; the parent's own transitions update aggregate counters." Implementation showed two
faults. A domain author who forgot to emit — or who emitted an event the parent had no transition for —
left the parent with counters that could never reconcile, and the failure was silent. And increment-only
counting double-counted a child that entered a counted state and later left it (`ENRICHED`, then
`FAILED`), so a batch could be "reconciled" by more children than it had. Membership counting maintained
by the kernel fixes both: the counter cannot drift from the tree, because nothing but the tree writes it.

`lock_version` covers only the rows a transition *writes*. The ancestors it *reads* — the parent state a
constraint validated against — are covered by the row locks described in §54 and taken in
`kernel/load-context`. The two are halves of one guarantee: nothing a transition depended on can change
between its validation and its commit. See the audit's F1 finding and the Phase 9 remediation.

## D7. Poison events: bounded retry, then park

Event-processing failures retry with backoff up to policy, then the event is marked `PARKED` in
`event_log` with the error detail. Node state is untouched. Operators inspect via CLI and resolve with
explicit retry/skip events. No separate dead-letter infrastructure in MVP.

## D8. Uncertain external outcomes: per-effect uncertainty policy

Each effect declaration states its uncertainty policy:

- `retry-safe` — re-dispatch with the same idempotency key
- `query` — adapter provides a status-check operation keyed by `external_request_id`; kernel schedules reconciliation
- `manual` — park for operator resolution

(§29: retry is not simply "call the same endpoint again".)

## D9. Determinism: restricted SDK + replay tests

Determinism is enforced structurally — handlers receive only `ctx` (facts, plan builder) and cannot reach
I/O through the SDK — verified by deterministic-replay comparison tests. Static linting of forbidden
dependencies (`Instant.now`, `Random`, JDBC, HTTP clients…) is best-effort tooling, not a compile gate, in MVP.

## D10. Artifact migration: pin forever (MVP)

Existing trees run their pinned artifact to completion; new trees start on the new artifact; multiple
artifact versions coexist in one runtime. Migration tooling is post-MVP (§6). Escape hatch: operator-driven
cancel + reprocess as a new tree.

## D11. Manual interventions: audited, authz deferred

Intervention events (retry, reprocess, manual completion, skip) are ordinary artifact-validated events that
must carry operator identity and reason, recorded in `event_log`. Authentication/authorization is the
deployment's responsibility (admin API behind the operator's gateway); RBAC is post-MVP.

## D12. Profiles: versioned libraries, snapshotted into artifacts

Profiles are versioned Clojure libraries (git deps/jars) providing definition data. The compiler copies the
profile's specs into the domain artifact, so artifacts are fully self-contained and content-addressed —
a profile upgrade is a domain recompile producing a new `artifact_id`. The runtime never resolves profiles;
`voucha profiles` lists profiles from compiled artifacts.

---

Decisions D13–D18 were taken 2026-10-25 from the review of the verification-oriented programming
concept against this system ([concept-review.md](../concept-review.md)). They are additive on the
verification side; none changes the kernel's transactional core, lock discipline, effect lifecycle,
or determinism zones, which the review found aligned with the concept. All are post-MVP.

## D13. Declared properties, checked by runtime monitors

The artifact gains a `:properties` section: invariants over the store ("no live effect under a
terminal node", "no non-terminal child under a terminal parent") and temporal properties over
histories ("a debit whose payment was rejected is eventually reversed or flagged", "an effect in `DISPATCHING`
longer than T is stuck"). The compiler validates them against the declared machine; a monitor
process evaluates them as queries over `state_node`, `effect_instance` and `node_transition_log`,
on a schedule and on demand. A violation is recorded as an event addressed at the offending node
(and surfaced by `why-stuck`/metrics), never silently logged.

Rationale: monitors are the one verification technique that observes what the database actually
contains, so they catch the model/backend gap that static checks cannot (concept-review §1, §7).
Today's consistency checks are ad hoc; declaring them with the profile versions them with it. The
former `DISPATCHING` recovery gap (closed by the dispatcher lease, test plan T0) is the model: oracle
invariant I5 detects it, and under D13 it becomes a declared liveness property that fires, not a note in a
document. Properties are declarative only (same vocabulary stance as D2); arbitrary predicate
monitors are deferred.

## D14. Liveness checks in the compiler — *implemented 2026-10-25*

Implemented as `validate-liveness`: `:dead-end-state` (a non-terminal state from which no
terminal state is reachable) and `:unrouted-effect-outcome` (an outcome an effect can report —
dispatch, ack, completion, failure, timeout — that no transition from the creating transition's
target state, or a state reachable from it, consumes). `compiler_mutation_test` proves both fire.
The "awaited event has a producer" check was deliberately not made an error: a transition may
legitimately await an event the outside world submits. Original decision text follows.

Beyond reachability from the initial state (§35), the compiler rejects a definition in which: a
non-terminal state cannot reach any terminal state; an awaited event has no producer (no effect
declares it as a dispatch/ack/completion/failure/timeout event and no transition emits it); or an
effect's failure or timeout event is routed to no transition from any state that can hold that
effect. Stuck-by-construction is a compile error.

Rationale: two modelling mistakes made while building the SEPA instant payment example were caught by
the runtime (rejected events) rather than the compiler; both are detectable statically. This is the
cheapest realization of the concept's "by construction" strategy, at the layer where it applies.

## D15. Formal-model export from the artifact — *implemented 2026-10-27 as `voucha model`*

`voucha model` (`voucha.model-p`) generates the complete model: the kernel's semantics with the
definition's tables, a driver and the specs, and `--check` runs the P checker. Handlers are
abstracted to what the definition declares; making them exact is the plan in
[handler-ir.md](handler-ir.md). Earlier status text follows.

`voucha export-model` (`voucha.export-p`) generates, correct by construction from the artifact: one
P machine per node type with its states and `on/goto` transitions (unhandled events `ignore`d, as
the kernel rejects them), every event, and a safety-monitor skeleton, stamped with the artifact
id. Not yet generated — and required before the model says anything about the protocol — are
child creation, upward routing, aggregation constraints, and the environment answering effects.
Checking needs the P toolchain, which the test suite does not assume; `export_p_test` checks the
export structurally. Original decision text follows.

`voucha export-model` generates a protocol-level model (states, transitions, bubbling routes,
aggregation constraints, effect outcome events) from a compiled artifact for an external model
checker — P first, TLA+ as a second target — together with a template of safety properties derived
from D13. The model is generated, never hand-maintained, and stamped with the `artifact_id` it was
derived from.

Rationale: the reference engine's hand-written P model found a real protocol bug but was kept in
sync only by discipline. The artifact is already a canonical, content-addressed semantic
representation; generating the model from it removes drift. Scope is explicitly the application
and protocol layers — the storage-coupled runtime is verified by test, monitors and exposure
(concept-review §1), and the export must not imply otherwise.

## D16. In-memory simulation executor — *implemented 2026-10-25*

`voucha.simulate` over `voucha.model` (which conformance keeps equal to the kernel): exhaustive
exploration of interleavings of eligible events and effect outcomes to a bound with world
de-duplication, or seeded random walks; checks the in-memory invariants (I2, I3, I4) on every
world and, at quiescence, liveness (the root must be terminal) and the workload's expected states.
Its first adversarial run found a real profile liveness bug the compiler cannot see: a batch
entering its paying phase with every transaction already failed waited forever for a settle event
that could not come (every invariant intact). Fixed with explicit no-pending-work transitions.
Original decision text follows.

A second executor runs a compiled artifact plus its handlers without a database: an in-memory node
tree, an event queue with a controllable scheduler, and scripted fake adapters. It explores event
interleavings and injected effect outcomes (including unknowns) exhaustively or by random search,
checking D13 properties and plan validity on every step. Handler purity (D9) is what makes this
sound: the same handler code runs in simulation and in the kernel.

Rationale: the interception facility makes one interleaving deterministic per test; a simulator
explores many. This is model checking of the application model as authored, complementary to
(not a replacement for) the database-backed runtime tests, which remain the only evidence about the
runtime itself.

## D17. Declarative handler tier — *implemented 2026-10-27 as the plan IR, see [handler-ir.md](handler-ir.md)*

Simple handlers may be authored as data rather than code: a plan template with payload/data
bindings and a single branching construct (match on a bound value → alternative plans). The
compiler checks each alternative lands in the declared target state, emits only declared events,
and requests only permitted effects — moving those checks from runtime plan validation (§31, §65)
to compile time. Code handlers remain for algorithmic logic and stay the pinned, versioned escape
hatch (as D2's guard functions and the Level-2 policies already are).

Rationale: most of the SEPA instant payment example's 37 handlers patch a few fields, branch on one
value, and emit an event or effect. Expressing those as data moves them inside the verified
artifact, shrinking the unverified surface more per unit of work than any other item here.
Expressiveness pressure (concept-review §4) is addressed by keeping code handlers available, not
by growing the data form into a language.

## D19. Events addressed to a node are processed in receipt order

`claim-pending` never claims an event addressed to a node while an older event addressed to
that node is still `RECEIVED` -- including one another worker is processing at that moment,
whose row `SKIP LOCKED` would otherwise step over. Receipt order per target node is a guarantee,
as it is for a queue. Bubbled (untargeted) aggregation events are order-independent by design
(§31, D6) and are not ordered.

Rationale: found by the chaos harness under contention (test plan T3, seed 505) and reproduced
deterministically in `event_ordering_test`. A rail's response was processed before the send it
answered, found no transition from the pre-send state, and was rejected -- consumed -- leaving
the Attempt waiting forever with every invariant intact. The same shape exists for ack vs.
completion and timeout vs. response. Ordering at the claim closes the whole class; the
processing-side row-lock-and-recheck (§2 of the build guide) remains as the double-claim guard.
A consequence worth knowing: a failing, retrying event blocks younger events for its node until
it parks, which is the honest reading of "in order".

## D18. Inbound facts as a first-class primitive

Generalize the Level-1 edge mechanism (claims frozen onto the event at `:event/before-submit`)
into **facts**: external truth that enters the system is recorded on the event, before and
independent of any deterministic decision that reads it, and is the only form in which the kernel
sees the outside world's current state. Facts are I/O-zone products (ingress, callbacks, timers)
with a declared source; the deterministic zone reads them from the event, never from the world.

Rationale: effects give the model an explicit outbound boundary; it had no explicit inbound one,
and the determinism split that fell out of authorization — I/O at the edge, pure decision inside,
frozen input recorded — is general (concept-review §2). Making it a primitive lets the compiler
check that no transition reads external state it was not handed, and lets replay reproduce
decisions from recorded facts alone.

## D20. The runtime's guarantees proven once, over a symbolic definition — *designed 2026-11-18, ticket #9*

The generated inductive invariant splits into a runtime part, which names no state, event or effect of a
definition and is written over table operators, and a definition part. The runtime part is proven once per
runtime version: the definition's tables become parameters drawn under the compiler's well-formedness
axioms, the graph tables are derived operators over the primitive ones, and one generic step over the tables
replaces the per-transition step. A definition's induction then assumes the runtime part and checks its
own rules and business properties. Bounded in the definition's size under Apalache first, TLAPS later.
Design in [parametric-proof.md](parametric-proof.md).

Rationale: every counterexample to induction so far was a process state the runtime cannot produce, and
the solver pays for the rules that exclude them in every per-definition check; the two open travel
transitions and the four-node SEPA shapes are blocked by that cost alone (verification-notes.md,
17 November).
