# Voucha Implementation Plan

Implementation plan for the transactional hierarchical state machine execution platform, derived from
[docs/design/voucha-design.md](../design/voucha-design.md). Ordering follows the MVP build plan (design §66),
grouped into phases with explicit exit criteria. Each phase produces something runnable and testable.

## Guiding constraints

- The kernel is generic: no `File`/`Batch`/`Transaction` concepts in kernel code or kernel tables (§9, §12, §65).
- All side effects are durable effect intents dispatched after commit; no external I/O inside the kernel transaction (§26, §52).
- Every committed transition is a checkpoint written to `node_transition_log` (§20, §65).
- Execution is version-pinned to a content-addressed artifact (§33–34).
- Core invariants in §65 are the acceptance test list for the kernel — each gets an automated test.

## Implementation language

**Clojure** (decided). The kernel, compiler, profiles, and tooling are implemented in Clojure, with data-driven
(EDN/maps) machine definitions as the primary authoring model. The Java SDK described in the design spec
(annotations + plan builder, §36–42) is a Java-facing interop layer over the Clojure core, built in Phase 6.

All open questions from design §68 are resolved — see [docs/design/decisions.md](../design/decisions.md) (D1–D12).
Key consequences woven into the phases below: declarative-only constraints (D2), EDN s-exp state patches (D3),
hash + read-set transition logs (D4), unified effect table (D5), event-driven parent counters (D6),
park-on-poison (D7), per-effect uncertainty policies (D8), pinned artifacts with no MVP migration (D10).

---

## Phase 1 — Foundations & Persistence

Goal: project skeleton plus the runtime-owned storage model (§43–51).

- [x] Project scaffolding: `deps.edn`, source/test layout, `tests/` at repo root, version.txt, CHANGES.md
- [x] PostgreSQL for dev/test; connection pooling (HikariCP) and config loading.
      *Uses Zonky embedded-postgres in-process rather than docker-compose — no Docker dependency, and §61's
      `txsm dev` local database can reuse it.*
- [x] Migration tooling (migratus) and baseline migration set for the generic tables:
      `execution_artifact`, `execution_tree`, `state_node`, `node_transition_log`, `event_log`,
      `effect_instance`, `effect_attempt`, `outbox`, `timeout_schedule`, `runtime_record`, `effect_write_log` (§44–51)
- [x] Repository layer for `execution_tree` and `state_node`: create tree, create node, load node, load children, ancestors
- [x] Optimistic locking on `state_node` via `lock_version` compare-and-swap update (§54), with a concurrency test proving lost updates are rejected
- [x] `node_transition_log` append (checkpoint record with from/to state, event id, patch, artifact id) (§20, §47);
      `state_patch` stored as canonical EDN text (D3), `local_data` stays JSONB with one canonical EDN↔JSON encoding
- [x] `runtime_record` repository (generic profile/domain extension records, §50)
- [x] CI: run migrations + tests against a real Postgres

Exit criteria: can create a tree with nodes, mutate a node under optimistic locking, and see the transition log row — all under one DB transaction.

## Phase 2 — Artifact Model, Profile API & Compiler

Goal: compiled, immutable, content-addressed execution artifacts (§10, §33–35, §37).

- [x] Artifact data model: `ArtifactManifest`, `NodeTypeSpec`, `LocalStateSpec`, `TransitionSpec`, `HierarchySpec`,
      `ContextConstraintSpec`, `AggregationRuleSpec`, `OperationSpec`, `EffectSpec`, `StoreEffectSpec`,
      `EventRoutingSpec`, `ChainViewSpec` (§34) — as validated Clojure specs/schemas
- [x] Profile definition API: node type hierarchy (`mayContain`), default states, terminal states, transition templates,
      chain view steps (§10, §37)
- [x] Compiler skeleton: profile + domain definitions → artifact; `artifact_id = sha256(compiled specs)` (§34)
- [x] Artifact persistence and load-by-id (`execution_artifact` table); trees pin their artifact id (§33)
- [x] Compiler validation pass 1: unknown node types/states, duplicate transitions, unreachable states,
      ambiguous event routes, missing versions/idempotency/correlation keys (§35)
- [x] Compiler validation pass 2 (hierarchical): invalid parent-child state combinations, parent terminal state with
      non-terminal mandatory children, missing aggregation rules, missing failure propagation policy (§35)
- [x] Actionable compiler error format (multi-line explanation + suggested fixes, per §35 example)
- [x] Profile packaging as versioned Clojure libraries; compiler snapshots profile specs into the artifact so it is
      fully self-contained (D12)
- [x] Standard `FileBatchTransaction` profile v1: 5-level hierarchy, default lifecycles from §11, chain view steps (§37)
- [x] Unit tests: compile the standard profile; each validation rule has a failing-definition test

Exit criteria: `FileBatchTransaction` profile compiles to a stable content-addressed artifact; bad definitions fail with specific errors.

## Phase 3 — Transactional Kernel & Hierarchical Validation

Goal: the core execution loop — event in, validated transition, atomic commit (§14–17, §30–31, §52–55).

- [x] Transition plan / command model: `state`, `patch`, `emit`, `call`, `store`, `await`, `timeoutAfter` as data (§42);
      patches are path-based EDN s-exps (assoc-in/dissoc-in style), applied under CAS and logged verbatim (D3)
- [x] Deterministic facts context: `transaction-time`, sequential id generation supplied by kernel (§58)
- [x] Event ingestion: persist to `event_log` with status, correlation key, causation id (§30, §48)
- [x] Event routing: resolve target node via tree id / node id / correlation key per artifact routing rules;
      hierarchical scopes (local, upward bubble, downward command) (§30–31)
- [x] Local transition validation: state + event → transition spec lookup against pinned artifact (§15)
- [x] Hierarchical context loading: ancestors, child aggregates, outstanding effects — only what the transition's
      spec declares it needs (§53)
- [x] Hierarchical context validation: declarative constraint vocabulary only (D2) — parent-state allows
      child-states/transitions, child aggregate conditions, outstanding-effect checks; propagation rules (§15–16)
- [x] Aggregation rules: event-driven parent counters (D6). *Refined during implementation: the kernel folds a
      child's state change into its parent's counters inside the child's own transaction, rather than relying on a
      handler to emit a bubbling event. Counters are runtime-owned state; a domain author who forgot to emit would
      otherwise produce a parent that can never reconcile. The parent row's `lock_version` still serialises siblings.
      Counters track current membership (decrement on leaving a counted state), not cumulative visits.* (§17, §55)
- [x] Kernel transaction: load → validate → execute deterministic handler → apply patch → write transition log,
      internal events, effect intents, timeouts, outbox — commit atomically (§52); transition log carries
      context hash + read-set snapshot of the constraint-checked fields (D4)
- [x] Rejected-transition handling: recorded, inspectable reason ("Parent Batch is not ENRICHED") (§63)
- [x] Internal event loop: committed emitted events feed back through routing (bubbling `ChildCompleted` → parent)
- [x] Poison event handling: bounded retries with backoff → PARKED status in `event_log` with error detail;
      operator resolves via explicit retry/skip events (D7)
- [x] Invariant test suite covering the §65 list (no transition without event/artifact/local/hierarchical validation, etc.)

Exit criteria: a multi-level tree advances through parent-child constrained transitions purely via events, atomically, with full transition logs; invalid transitions are rejected with explicit reasons.

## Phase 4 — Effects, Store Effects & Timeouts

Goal: durable external I/O lifecycle (§23–29, §51).

- [x] `effect_instance` creation from transition plans: idempotency key, correlation key, request payload + hash (§49)
- [x] Effect lifecycle state machine: CREATED → DISPATCHING → DISPATCHED → ACKNOWLEDGED → COMPLETED, plus
      DISPATCH_FAILED / FAILED / TIMED_OUT / CANCELLED (§27)
- [x] Outbox writer inside kernel transaction; outbox dispatcher process (poll → claim → hand to adapter) (§26, §51)
- [x] Effect dispatcher worker: claim via DB, invoke adapter, record `effect_attempt`, emit
      `EffectDispatched`/`EffectAcknowledged`/`EffectCompleted`/`EffectFailed` as events into the kernel (§30)
- [x] Adapter SPI: sync-ack adapters and async completion (callback/queue response correlated via
      `external_request_id` / correlation key) (§28)
- [x] Durable external identifiers captured on ack/completion into effect metadata; business ids enter node state via transitions (§28)
- [x] Retry semantics by effect state: same idempotency key before ack; resume/poll via external request id after ack;
      never re-execute COMPLETED (§29)
- [x] Per-effect uncertainty policy in effect declarations (D8): `retry-safe` (re-dispatch, same idempotency key),
      `query` (status-check adapter op keyed by external_request_id, scheduled reconciliation), `manual` (park for operator).
      *An uncertain `query`-policy effect moves to DISPATCHED — the honest state for "we may have sent it" — and is
      claimed only by the reconciliation path, which calls `query-status` and never `dispatch`.*
- [x] Store effects: same `effect_instance` table with `effect_kind` discriminator (D5), separate dispatcher
      performing DB writes + `effect_write_log`, completion event resumes the node (§25)
- [x] Timeout scheduler: `timeout_schedule` polling → timeout events (effect completion timeout, await timeout) (§27, §42)
- [x] Manual intervention events: reprocess/retry/manual-completion as ordinary artifact-validated events carrying
      operator identity + reason into `event_log`; authz left to the deployment (§21, D11)
- [x] Tests: idempotent re-dispatch, duplicate-ack tolerance, timeout → retry path, store-effect completion resumes transition

Exit criteria: a node can `call` a fake external system, commit, get acknowledged and completed asynchronously, and advance — with correct behavior under dispatcher crash/retry.

## Phase 5 — Developer Experience: Harness, Local Runtime, CLI

Goal: make the platform testable and inspectable (§56, §59–63).

- [x] Test harness: `givenTree` (declarative tree/state setup) → `whenEvent` → `expectState` / `expectRejectedTransition` /
      `expectEffect` / `expectAwait` (§62)
- [x] Fake effect dispatcher and fake store dispatcher with scripted ack/completion/failure/timeout (§61)
- [x] Local dev runtime: kernel + Postgres + in-memory queue + fakes + admin API in one process (`dev` mode) (§61)
- [x] Simulation controls: inject acknowledgement, completion, failure, timeout, manual intervention (§61)
- [x] Inspection/query API: tree state, node states, allowed next events, blocked transitions with failing constraint,
      outstanding effects, external request ids, transition/event/effect history (§63)
- [x] Chain view projection: profile-defined chain steps derived from node/effect states and aggregation rules,
      with per-step progress counts (§19, §56)
- [x] CLI: `init`, `compile`, `dev`, `send-event`, `inspect`, `history`, `graph`, `chain`, `profiles` (§60)
- [x] Graph export of the compiled machine (DOT or similar) (§60)

Exit criteria: from the CLI you can compile the standard profile, start dev mode, send events, watch the chain view advance, and answer "why is this node stuck?" (§63).

## Phase 6 — Java SDK Surface

Goal: the Java-first authoring model from the spec (§36–42), on top of the data-driven core.

- [x] Java plan builder: `ctx.plan().state(...).patch(...).emit(...).call(...).store(...).await(...).timeoutAfter(...).build()` (§36, §42)
- [x] `@Transition(from, on)` annotation scanning → transition specs at compile step (§38)
- [x] Typed node context interfaces (e.g. `BatchContext`) backed by `local_data` (§38–41)
- [x] Java `ProcessProfile` / `ProfileBuilder` API mirroring the Clojure profile API (§37)
- [x] Effect/store-effect declaration factories (`Mainframe.submitBatch(...)`, `EnrichmentStore.write(...)`) producing intents, never I/O (§38, §41)
- [x] Java-facing test harness API (§62). *Java handlers are tested through the Clojure harness: `jsdk/scan`
      yields the same handler map, so one harness covers both languages rather than two that can drift.*
- [x] Interop tests: profile + transitions authored in Java compile to the same artifact model and run on the kernel

Exit criteria: the §38–41 code samples work essentially verbatim against the real kernel.

## Phase 7 — Reference Application, Replay & Determinism

Goal: prove the platform end-to-end and close the audit loop (§57–58, §67).

- [x] Reference batch app on `FileBatchTransaction`: file received → parse → batches → transactions → validation →
      enrichment (store effect) → mainframe submit (effect) → ack with external request id → completion with external
      batch id → aggregation up to file completion (§67)
- [x] Failure scenarios in the reference app: partial completion, retryable dispatch failure, timeout, manual reprocess (§67)
- [x] Replay v1 — audit replay: reconstruct execution from transition logs and events (§57)
- [x] Replay v1 — deterministic replay: re-run operations from recorded inputs, compare output hashes; never re-execute effects (§57)
- [x] Investigation replay: explain why a transition was or was not valid from recorded hierarchical context (§57)
- [x] Determinism enforcement (D9): restricted SDK (handlers receive only ctx) verified by replay-comparison tests;
      static lint for forbidden dependencies (`Instant.now`, `Random`, HTTP clients, threads, env reads, direct JDBC)
      as best-effort tooling, not a compile gate (§58)
- [x] Record operation input/output hashes and hierarchical context hash in transition log to power replay comparison (§47, §57)

Exit criteria: the full §67 scenario list runs in dev mode, is inspectable via CLI, and deterministic replay of a completed tree matches recorded outputs.

## Phase 8 — Hardening & Integration Testing

Goal: multi-node correctness and operational readiness (§64, testing phase per `docs/claude/testing.md`).

- [x] Integration test suite: crash/restart mid-transition, dispatcher crash after external send (uncertain outcome),
      concurrent siblings under one parent, parent/child race on aggregation thresholds
- [x] Horizontal scaling: two runtime nodes + shared Postgres, DB-backed claiming; no double-dispatch, no double-transition (§64)
- [x] Restartability drills: resume from latest checkpoint, no revalidation/resubmission of completed work (§20)
- [x] Performance sanity: large child sets (aggregation counter strategy from §68), context-loading cost
- [ ] Observability polish: metrics/structured logs for stuck nodes, effect backlogs, timeout queues (§63)
- [x] Multi-version coexistence test: old trees complete on their pinned artifact while new trees run a newer one;
      no migration mechanism in MVP (D10)
- [ ] Documentation in `docs/`: architecture overview, operator guide (restart/reprocess), SDK guide

Exit criteria: kill-and-restart chaos tests pass; two-node deployment processes the reference workload correctly.

---

## Resolved design decisions

All §68 open questions are decided and recorded in [docs/design/decisions.md](../design/decisions.md) (D1–D12).
