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

## D6. Aggregation: event-driven parent counters

Child terminal transitions emit events that bubble to the parent; the parent's own transitions update
aggregate counters in its `local_data`. The parent is the single writer of its aggregates, serialized by
its `lock_version` — strong consistency without cross-node locking, and no COUNT(*) over large child
sets on the hot path. (§55 event-driven parent update.)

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
