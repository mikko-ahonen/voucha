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
- [ ] Local dev runtime: kernel + Postgres + fakes + admin API in one process (`dev` mode) (§61).
      *Corrected by the 2026-07-09 audit (F4): the components exist as libraries
      (`runtime/start-workers!`, embedded Postgres, fake adapters) but no `dev` command assembles them
      and there is no admin API. Remediation in Phase 9.*
- [x] Simulation controls: inject acknowledgement, completion, failure, timeout, manual intervention (§61)
- [x] Inspection/query API: tree state, node states, allowed next events, blocked transitions with failing constraint,
      outstanding effects, external request ids, transition/event/effect history (§63)
- [x] Chain view projection: profile-defined chain steps derived from node/effect states and aggregation rules,
      with per-step progress counts (§19, §56)
- [x] CLI: `compile`, `send-event`, `inspect`, `why`, `history`, `graph`, `chain`, `profiles`, `replay`, `verify` (§60)
- [ ] CLI: `init` and `dev` (§60).
      *Corrected by the 2026-07-09 audit (F4): these two commands were claimed but never built.
      Remediation in Phase 9.*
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
- [x] Observability polish: metrics/structured logs for stuck nodes, effect backlogs, timeout queues (§63)
- [x] Multi-version coexistence test: old trees complete on their pinned artifact while new trees run a newer one;
      no migration mechanism in MVP (D10)
- [x] Documentation in `docs/`: architecture overview, operator guide (restart/reprocess), SDK guide

Exit criteria: kill-and-restart chaos tests pass; two-node deployment processes the reference workload correctly.

---

## Resolved design decisions

All §68 open questions are decided and recorded in [docs/design/decisions.md](../design/decisions.md) (D1–D12).

---

## Phase 9 — Audit Remediation

Goal: close the findings of the design audit ([tmp/design-audit-2026-07-09.md](../../tmp/design-audit-2026-07-09.md)),
in the audit's recommended order. F1 and F2 have runtime consequences; F5 is a validation hole;
F4 restores the claimed CLI surface; F7 is documentation; F3/F6/F8 become tickets, not code.

### F1 — Lock hierarchical constraint reads (§54) — correctness

A transition validated against a parent's state can commit after that parent has concurrently moved,
because ancestor reads take no lock and nothing re-validates their versions at commit. The incidental
protection from counter CAS only covers transitions whose from/to states are counted.

- [ ] Reproduce the race as a failing test first: hold a kernel transaction open after constraint
      evaluation (Attempt `CREATED→DISPATCHING` under Operation not-CANCELLED), commit a concurrent
      `OperationCancelled`, and assert the attempt must NOT end up DISPATCHING under a CANCELLED
      operation. Use two real connections and a latch, as the optimistic-lock tests do.
- [ ] Lock ancestors read by constraints: in `load-context`, when a transition's constraints read
      ancestor state, load those rows with `SELECT ... FOR SHARE` so a concurrent parent transition
      (which updates the row under CAS) blocks until the child commits, and vice versa.
      *Preferred over CAS-bumping the parent's `lock_version`: a bump would serialise sibling
      transitions that merely read the same parent, destroying the parallel-siblings property
      (§54); FOR SHARE lets concurrent readers proceed and only conflicts reader-vs-writer.*
- [ ] Extend the same guarantee to `parent-state-allows-child?`: the parent row it consults must be
      the FOR SHARE-loaded one from context, never a separate unlocked read.
- [ ] Deadlock note in `kernel.clj`: locks are always taken child-then-ancestor, upward; document why
      the ordering is consistent (a transition never locks another node's descendants).
- [ ] Concurrency test: N sibling transitions under one parent proceed in parallel (FOR SHARE does
      not serialise readers) — guard against the fix quietly reintroducing a bottleneck.

Exit criteria: the race test fails on the old kernel, passes on the new one; the parallel-siblings
test shows no serialisation; full suite green.

### F2 — Complete the effect lifecycle (§27, §16)

`COMPLETION_TIMED_OUT`/`CANCELLED` have no writers, `effect_instance.timeout_at` is never populated or
scanned, and a node that fails leaves its outstanding effects stranded forever.

- [ ] Cancel outstanding effects on owner terminality: when `persist-plan!` moves a node to a terminal
      state, resolve the node's non-terminal effects — `CREATED`/`DISPATCH_FAILED` → `CANCELLED`
      (nothing external happened, or the failure is known); `DISPATCHED`/`ACKNOWLEDGED` → `CANCELLED`
      with `failure_payload` recording prior status and `requires-operator` when the external system
      may hold work (the external side is NOT assumed undone). Record each cancellation in
      `effect_attempt` so the history says why.
- [ ] Effect-level completion timeout: add optional `:completion-timeout-ms` (+ `:timeout-event`) to
      effect declarations; compiler validates the event is declared. `persist-plan!` populates
      `timeout_at`; a dispatcher scan moves `DISPATCHED`/`ACKNOWLEDGED` effects past `timeout_at` to
      `TIMED_OUT` and emits the timeout event (§27: acknowledged-but-never-completed is its own path,
      distinct from the transition-level `timeout_schedule`).
- [ ] Cancelled/timed-out effects leave the metrics backlog (they are terminal) but surface in a new
      `metrics/unresolved-external-work` list when `requires-operator` is set — an operator must still
      reconcile work the external system may hold.
- [ ] Declare `:completion-timeout-ms` on `mainframe.submitBatch` in the standard profile as the
      reference use.
- [ ] Tests: batch timeout → FAILED cancels its DISPATCHED submit effect with operator flag;
      acknowledged effect past `timeout_at` → `TIMED_OUT` + event drives the node; `deliver-callback!`
      to a cancelled effect is refused as already-terminal.

Exit criteria: no test scenario leaves a non-terminal effect owned by a terminal node; full suite green.

### F5 — Validate plan emissions against the artifact (§31, §65)

- [ ] `validate-plan-against-artifact!` rejects a plan whose `:emit` contains an event type not in the
      artifact's `:events` (undeclared events currently flow straight into `event_log`).
- [ ] Validate `emit-to`: the target node must exist in the tree, and the event type must be declared;
      reject otherwise. Downward commands to a child created *in the same plan* must pass (validate
      against plan `:child` entries as well as persisted nodes).
- [ ] Compiler: warn-level check that a transition's runtime-observable emissions (`:emit` on the
      spec) name events some route or transition can consume — an emitted event nothing listens to is
      almost always a typo. (Warning, not error: fire-and-forget audit events are legitimate.)
- [ ] Tests: handler emitting an undeclared event aborts the transition atomically; `emit-to` to a
      nonexistent node aborts; `emit-to` to a same-plan child succeeds (regression: `tx-post` does
      exactly this).

Exit criteria: a plan cannot introduce an event type the artifact never declared; full suite green.

### F4 — `txsm init` and `txsm dev` (§60, §61)

- [ ] `txsm dev`: start embedded Postgres (promote the Zonky dependency into a `:dev` alias), run
      migrations, compile a definition var given on the command line, register its handlers, start
      kernel + dispatcher workers with fake adapters for any effect lacking a real one, and print the
      JDBC URL so `txsm inspect`/`send-event`/`chain` work against the running instance.
- [ ] Minimal admin API in dev mode (§61): HTTP GET tree/node/why/chain + POST event, as a thin JSON
      wrapper over `voucha.inspect`/`kernel/submit-event!`. No auth (D11: deployment's concern);
      binds to localhost.
- [ ] Simulation controls in dev mode: expose `deliver-callback!` and `fire-due-timeouts!` through the
      admin API so acknowledgement/completion/failure/timeout can be injected without a REPL (§61's
      simulation list).
- [ ] `txsm init`: scaffold a project — `deps.edn` depending on voucha, a definition stub extending
      the standard profile, a handlers namespace stub, and a smoke test using the harness.
- [ ] E2E test: `txsm dev` boots, accepts an event over the admin API, advances a node, answers `why`.

Exit criteria: the §61 checklist is demonstrable end-to-end from a fresh `txsm init` project.

### F7 — Update decisions.md D6 (documentation)

- [ ] Rewrite D6 to describe the implemented mechanism: the kernel folds a child's state change into
      its parent's counters inside the child's own transaction (membership-based, decrement on exit);
      bubbled events trigger parent *transitions*, never counter maintenance. Record the original
      event-driven wording as superseded, with the reason (a handler that emits nothing left counters
      stale forever).
- [ ] Cross-link D6 to the F1 fix once landed (counter CAS and FOR SHARE are the two halves of §54).

### F3 / F6 / F8 — file as tickets (scope decisions, not defects)

- [ ] Ticket (enhancement, prio-medium): first-class versioned Operations — `OperationSpec` in the
      artifact, handler implementation hashing, populate `operation_inputs_hash`/`operation_outputs`,
      compiler check "missing operation version" (§8, §22, §33–35, §63; audit F3).
- [ ] Ticket (enhancement, prio-low): per-effect retry policy — declared dispatch retry count/backoff
      and completion retry on the effect, superseding global dispatcher config (§29; audit F6).
- [ ] Ticket (enhancement, prio-low): F8 leftovers — populate or drop the three unused
      `external_*_id` columns; correlation-key routing for general inbound events; per-step chain
      restart policy; profile packaging as versioned libraries (D12 nuance).

Exit criteria: three tickets exist via `.claude/skills/create-enhancement`, each carrying the audit
section it traces to.

Phase exit criteria: F1/F2/F5 landed with the failing-test-first discipline (each fix preceded by a
red test), F4 demonstrable, decisions.md current, tickets filed, full suite green, CHANGES.md updated.
