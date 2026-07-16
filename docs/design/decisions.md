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
`txsm profiles` lists profiles from compiled artifacts.
