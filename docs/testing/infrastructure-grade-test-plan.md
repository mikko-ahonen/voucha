# Infrastructure-grade test plan

How voucha gets tested to the level expected of a database or TP monitor: a component other
systems trust without testing it themselves. This is the plan; results go in
`docs/testing/results/` as they are produced. The thesis it serves is in
[`concept-review.md`](../concept-review.md): correctness has moved into the runtime, so the
runtime must earn trust the way infrastructure does — by exhaustive, adversarial, continuous
testing against a fixed set of invariants, over a long time, with every result recorded.

## 1. What "infrastructure grade" means here

Not a coverage number. A set of claims, each with a test that can falsify it and a cadence at
which it is re-falsified:

| Claim | Falsified by |
|---|---|
| No committed state is ever lost or duplicated by a crash of any process at any instant | kill-everywhere drills (T2), DB crash (T3) |
| No external call is sent twice unless its effect is declared `retry-safe` | duplicate-delivery and crash-after-send tests (T2, T4) |
| No node makes progress on an outcome that was not recorded | crash-between-call-and-record at every effect (T2) |
| The hierarchy's rules hold under any interleaving of any number of workers | contention stress (T4), simulation (T8) |
| The system never deadlocks | T4 with PostgreSQL deadlock detection asserted silent |
| Every tree is replayable to the identical log, always | replay-as-oracle, run in every tier |
| No work is ever stranded (live effect under a terminal node, node stuck without a cause) | the invariant checker, run continuously (T5) |
| Throughput and tail latency stay within budget as scale grows | T6 budgets with a trend ledger |
| Upgrades — schema, worker, artifact — never violate any of the above | T7 |

The bar for declaring the grade is in §10.

## 2. Where we stand

181 tests / 673 assertions, strong exactly where the prototype's bugs were: single-interleaving
races made deterministic by block/signal, crash at named seams, one subprocess hard-kill drill,
the effect lifecycle including uncertainty policies and cancellation, the compiler's structural
checks. Known gaps against §1:

- One kill point (`:transition/before-commit`) is drilled; every other seam and both dispatcher
  stages are not.
- No database-level faults at all: connection loss mid-transaction, statement timeouts,
  serialization failures, pool exhaustion, slow or crashing PostgreSQL.
- No soak: the longest run is one test. Nothing has run for an hour, let alone a day.
- One interleaving per race test; no exploration of interleavings.
- No performance budgets; one scale print-out (150 children) with no assertion.
- No upgrade tests beyond artifact coexistence; no schema migration against in-flight trees.
- Invariants are checked in individual tests, not continuously by an oracle.
- ~~An open correctness gap: a `DISPATCHING` effect whose dispatcher died is never re-claimed.~~
  Closed under T0: `updated_at` is the dispatcher lease, and `reclaim-stranded!` resolves an aged
  DISPATCHING effect by its uncertainty policy (`stranded_effect_test`).

## 3. The oracle: the invariant set

Everything below checks against one shared set of invariants, implemented once as queries
(`voucha.invariants`, the first deliverable of T0 and the seed of D13's monitors), runnable
against any database at any moment — mid-chaos, after recovery, in CI.

- **I1** Every `state_node` state is a declared state of its node type in the tree's artifact.
- **I2** No non-terminal child under a terminal parent, where the parent's `child-states-allowed`
  declares otherwise.
- **I3** Every parent counter equals the live `COUNT` of children in the counted states.
- **I4** No live (non-terminal) effect owned by a terminal node.
- **I5** Every effect in `DISPATCHING` is younger than the lease/timeout bound (after T0 fixes
  the gap) — none older.
- **I6** Every `PROCESSED` event has exactly one transition-log row citing it (or an explicit
  ignore/reject record); no transition-log row cites an unprocessed event.
- **I7** For every `retry-safe` effect, the adapter was called at most once per *distinct*
  attempt; for `query` and `manual` effects, `dispatch` was called at most once ever.
  (Observed via the fake adapters' call logs in tests; via attempt rows in production.)
- **I8** Every effect's idempotency key is unique within its (name, version).
- **I9** No event `RECEIVED` longer than the processing bound while workers are alive; no node
  with pending events and no live worker lease.
- **I10** Replay of every tree from its events reproduces its transition log exactly
  (states, patches, created ids, read-sets).
- **I11** No dead tree: a tree whose root is not terminal has something that can still produce
  an event -- a pending or parked event, a live effect, a scheduled timeout -- or it has changed
  within the quiescence bound. (Added after T3 found a node waiting forever on a response that
  had been consumed out of order, with I1-I10 all intact: the oracle needed liveness, and at
  the tree level, because a node legitimately waits on its parent's command while siblings
  move.)

The checker returns violations as data; tests assert the list is empty, soak asserts it stays
empty, production monitors (D13) raise it as events.

## 4. Tiers

Each tier lists what it needs, what it tests, and its exit criterion. Cadences are in §9.

### T0 — Prerequisites

Without these, later tiers either cannot run or produce noise.

- **Fix the `DISPATCHING` gap** — *done*: `updated_at` is the lease (renewed on claim, so two
  reclaimers cannot take one effect), `dispatcher/reclaim-stranded!` records the lost call as an
  ERROR attempt and resolves by the effect's uncertainty policy, and `run-once!` reports
  `:reclaimed`. The lease (`:dispatcher {:lease-ms ..}`, default 5 min) must exceed any legitimate
  adapter call; a live call reclaimed past it is still resolved safely for `retry-safe` and `query`,
  but a `manual` effect would be parked needlessly.
  Soak testing against a system with a known stranding bug measures the bug, not the system.
- **`voucha.invariants`** (§3) — *done*, I11 added during T3 — as a library + `voucha check` CLI, with a test proving each
  invariant *fails* on a hand-corrupted database (a checker that cannot fail is not a checker).
- **Workload generator** — *done* (`dev/voucha/workload.clj`): seeded trees from the reference
  profile (file/batch/transaction counts, rail mix, scripted batch-rejection / invalid-amount /
  transient-screening / rail-rejects-once / rail-permanent ratios), scripted adapters that follow
  the script, a `drive!` loop delivering instant-rail callbacks per script, and an
  **expected-state oracle**: the terminal state of every node the workload implies, plus the node
  ids a rejected batch must
  never create. `verify` checks expected states and the invariants together; `run!` does it all.
  Designing it surfaced a real profile defect (retried effects reused their failed intent —
  fixed by letting idempotency keys name request fields, `retry_paths_test`).
- **Chaos harness** — *done* (`dev/voucha/chaos.clj`, `dev/voucha/chaos_worker.clj`): kernel,
  dispatcher and *rail* (the simulated outside world answering IP callbacks) workers run as
  separate JVM processes against one PostgreSQL. The controller submits the seeded workload,
  kills workers either deterministically (a worker armed with `--kill-at <seam>`, i.e. a
  Fault-tier `Runtime.halt`) or by seeded random plan (`destroyForcibly`), respawns them, runs
  the invariant oracle every few steps, and ends with `workload/verify`. Every kill, death and
  respawn is recorded with its step; a result is the seed plus that schedule. Fault injection
  (§T3) is the next deliverable. Note: the seed fixes the workload and the kill plan, not the OS
  interleaving.

Exit — *met* (`chaos_test`): seed 101, 2 kernels + 2 dispatchers + 1 rail, no kills, settled
with zero invariant violations and every expected state reached. Also proven: a dispatcher
process halted at `:effect/after-call` and replaced, with the stranded effect reclaimed across
processes; and seeded random kills with respawn.

### T1 — Kernel conformance (model-based)

- An **in-memory reference model** of the kernel semantics: one event → one transition over a
  plain data tree, same compiled artifact, same handlers, no persistence or locking. Property
  test: for random event sequences, the real kernel (serial) and the model reach identical
  states and identical outcome classifications (transitioned / rejected with reason / ignored).
- **Plan-validation fuzzing**: generated plans (wrong target, undeclared event, forbidden
  effect, child of wrong type, patch outside the vocabulary) must all be rejected, and the
  rejection must roll back everything. Generated *valid* plans must all commit.
- **Patch vocabulary fuzzing**: random patch programs over random data round-trip through
  encode/decode and apply identically.
- **Compiler fuzzing**: random mutations of the reference definition — every mutation that
  breaks a D14 liveness or structural rule must fail to compile with an error naming it.

Exit: 10⁵ generated sequences with zero divergences; CI runs 10³ per PR.

*Progress (2026-10-25):* `dev/voucha/model.clj` is the reference model — same artifact, same
handlers, same constraint evaluator and patch vocabulary; no database, no locks, no dispatcher.
It mirrors target resolution and bubbling, ignore-vs-reject, plan validation, the order
identifiers are minted (cascade order depends on it), counter folding, cancellation on
terminality, retry-then-park, duplicate node ids, and the D19 receipt-order guard.
`conformance_test` drives seeded random event sequences through both and compares every node
and every outcome after each event; a second property installs a handler returning seeded
random plans (right ones and each kind of wrong one) so plan validation is fuzzed on both sides.
`patch_fuzz_test` round-trips 200 seeded patch programs and refuses everything outside the
vocabulary; `compiler_mutation_test` is a 20-row table of breaking mutations, each named by the
compiler. The exit volume (10⁵ sequences) is a nightly job; per-PR runs are smaller.

### T2 — Crash everywhere

The kill drill, parametrized across all crash points instead of one.

- Kill matrix: `Runtime.halt` at **every interception seam** (context-loaded, constraints-checked,
  before/after-handler, before-commit, event-claimed, effect before-dispatch/after-call/
  before-apply, timeout before-fire, outbox before-drain) × every transition *kind* in the
  reference profile (plain, counter-writing, effect-emitting, child-creating, aggregate,
  terminal-with-outstanding-effects). Restart; assert I1–I10; assert completed work is not
  re-executed (fake adapters' call logs); assert the workload then completes.
- **Crash-after-send per effect**: for every declared effect, kill between the adapter call and
  outcome recording; assert the effect rests `DISPATCHING`, the node is unmoved, and resolution
  follows the declared policy (resend only if `retry-safe`; query once if `query`; parked if
  `manual`).
- **PostgreSQL crash**: `kill -9` the server mid-workload (and mid-transaction, via a seam
  pause); restart; the system resumes with I1–I10 intact. Also: server restart with workers
  alive — pool recovery, no wedged workers.
- **Partial-commit impossibility**: the checkpoint and its side effects (event rows, effect
  rows, outbox, timeouts, counters) are all present or all absent after every kill, by query.

Exit: the full matrix green; it stays in CI as a nightly job (it is slow — each cell is a JVM).

### T3 — Database-fault injection

Faults the real deployment will see that no unit test produces. Injected by a proxy
(Toxiproxy or equivalent) between workers and PostgreSQL, and by server-side knobs
(`pg_terminate_backend`, `statement_timeout`, `lock_timeout`, a near-full tablespace).

- Connection reset mid-transaction, at every seam. Expectation: transaction gone, nothing
  partial, event retried next pass, I1–I10 hold.
- Latency injection (100 ms–5 s) on every statement. Expectation: correctness unchanged;
  throughput degrades gracefully; lock-timeout failures surface as next-pass retries, never as
  parked events for transient causes within budget.
- Forced serialization/deadlock errors (`pg_terminate_backend` on the lock holder; artificial
  `lock_timeout`). Expectation: retried, never double-applied.
- Connection-pool exhaustion (pool size < workers). Expectation: workers wait or fail fast and
  retry; no deadlock between pool waits and held transactions (a classic self-inflicted hang).
- Disk full during commit. Expectation: clean failure, nothing partial, recovery when space
  returns.

Exit: every fault class, injected continuously for 10 minutes against the reference workload,
ends with zero invariant violations and the workload complete.

*Progress (2026-10-25):* faults are injected server-side without a proxy — workers connect as
`voucha-<role>-<id>` so one role's backends can be `pg_terminate_backend`-ed, and worker flags
hold a transaction at a seam, set session `lock_timeout`/`statement_timeout`, or starve the pool
(`chaos_worker`, `chaos/terminate-backends!`, `:faults` schedule). `db_fault_test` covers
terminations landing mid-commit, a lock-timeout storm, and pool exhaustion as short runs; the
10-minute sustained runs belong to the nightly tier. Disk-full needs an external server. The
first T3 run found a real kernel liveness bug — a response processed, and rejected, before the
send it answered (D19) — and showed the oracle needed I11.

### T4 — Concurrency and contention

- **Worker scaling**: 1, 2, 4, 8, 16 kernel workers and dispatchers over the same database.
  Assert: identical final states for identical seeds; I1–I10; `pg_stat_database.deadlocks`
  and the PostgreSQL log's deadlock detector *both silent* for the entire run — a design that is
  "deadlock-free by construction" must produce zero detections, not zero failures.
- **Hot parents**: one batch with 10³–10⁴ children all completing concurrently; the aggregate
  fires exactly once; counters sum correctly; measure parent-lock hold time distribution and the
  share-lock vs update-lock split (the §3 concurrency rules in `build-your-own.md`).
- **Duplicate delivery of every input kind**: every external event submitted twice; every
  callback delivered twice and late; every timeout fired twice (two schedulers); every outbox
  row drained twice. Expectation: exactly-once observable behaviour everywhere (I6, I7).
- **Cancel-vs-in-flight**: for every effect, race node terminality against the adapter's answer
  (block at after-call, terminalize, release). Expectation: refused, flagged, never resurrected.
- **Lock-timeout storms**: deliberately short `lock_timeout` under heavy sibling contention;
  expectation: next-pass retry absorbs it, nothing parks for a transient cause, throughput
  recovers when contention ends.

Exit: zero deadlock detections and zero invariant violations across the scaling series; the
hot-parent run has a recorded lock-hold profile that T6 budgets against.

### T5 — Soak and chaos

The tier that databases are actually judged by: time.

- The chaos harness runs the generated workload continuously while a controller, from a seed,
  randomly kills processes (any role, any instant), injects T3 faults, restarts PostgreSQL,
  and varies worker counts — with the invariant checker running every N seconds against the
  live database and replay (I10) running against every completed tree.
- Also observed, as leading indicators: heap and connection counts flat over time; outbox,
  event and timeout tables bounded (drained, not growing); parked-event count attributable only
  to injected *permanent* faults; no effect older than its bound in any non-terminal status.
- Any violation stops the run and preserves the database and the seed; the reproduction is the
  seed plus the kill schedule, which the harness records.

Exit: nightly 1-hour run with zero violations for 30 consecutive nights; weekly 24-hour run with
zero violations for 8 consecutive weeks before the grade is claimed (§10).

### T6 — Scale and performance budgets

Correctness tiers first; this one makes sure correctness does not quietly cost what it did not
yesterday.

- Scale series: trees of 10², 10³, 10⁴, 10⁵ nodes; batches of 10, 10², 10³, 10⁴ children; depth
  3 to 6. Measure: events/s per worker, p50/p99 transition latency, context-loading cost vs
  depth, parent-lock hold time (from T4), outbox drain rate, invariant-checker runtime.
- Budgets committed to the repo as data; CI fails on regression beyond a tolerance; every run
  appends to a trend ledger in `docs/testing/results/`.
- Backlog recovery: inject 10⁵ events while workers are stopped; start them; measure time to
  drain and confirm no starvation of old trees.

Exit: budgets exist for every metric above, CI enforces them, and three releases have passed
without an unexplained regression.

*Progress (2026-10-25):* `dev/voucha/bench.clj` measures five robust metrics in-process —
kernel throughput on a seeded file, hot-parent fan-out (200 children folding counters into one
row), event-pipeline overhead draining a 1,500-event backlog, the invariant checker's cost, and
replay's cost. Budgets are data in `docs/testing/budgets.edn`; `budget_test` gates the suite
(and so CI) with a deliberately generous tolerance (run-to-run noise on one machine is about
±30%); `clojure -X:test voucha.bench/record!` appends precise numbers to
`docs/testing/results/bench-ledger.md` with the commit measured. The first run paid for the
tier at once: backlog drain was 17 events/s — the kernel transferred and re-parsed the whole
profile's EDN artifact on every event. Artifacts are content-addressed, so decoded artifacts
are now cached by id with no round trip; every metric improved. The D19 receipt-order probe
also gained a composite index for large backlogs. The same first runs taught a lesson about the
gate itself: the backlog figure swings from ~15 events/s cold in-suite to ~50 in a JVM that had
already drained a few hundred events, so budgets are baselined under the gate's own (cold,
in-suite) conditions and the warm number is not what is enforced. Still ahead for T6 proper:
profile the cold per-event cost (JIT vs. database round trips -- an isolated rejected event
costs ~10 ms, a claim ~11 ms, yet the loop runs at ~70 ms/event cold), and the scale series
(10⁵ nodes, depth cost, lock-hold profiles) as a nightly job on the chaos harness.

### T7 — Upgrades and operations

- **Schema migration with in-flight trees**: a workload mid-flight, migrate (every migration in
  the repo, forward and back where a down exists), resume; I1–I10 hold, replay identical.
- **Rolling worker upgrade**: old and new worker versions against one database simultaneously
  (the horizontal-scaling setup with mixed builds); I1–I10 hold; the protocol between workers
  is the database, so this is the real compatibility test.
- **Artifact coexistence at scale**: hundreds of trees across several pinned artifacts; a new
  compile mid-run; old trees finish on their artifact.
- **Operator interventions under load**: park, retry, skip, manual completion during chaos;
  every intervention attributed in the log; none violates I1–I10.
- **Backup and restore**: `pg_dump` mid-chaos, restore to a fresh server, resume from it; replay
  of every tree identical to the original.

Exit: all five under chaos, green, repeatable from seed.

### T8 — Formal and simulation (D14–D16)

- D14 liveness checks in the compiler, with a mutation corpus proving each check fires.
- D15 model export; the P (then TLA+) model checked for the protocol-level safety and liveness
  properties derived from §3; the model regenerated and rechecked on every artifact change.
- D16 simulation executor exploring interleavings and injected outcomes for the reference
  profile; properties I1–I7 and I10 checked per step; run nightly from random seeds and on every
  profile change.

Exit: model checking and simulation both clean; any bug they find gets a reproducing DB-backed
test added to T1–T4 — the layers must corroborate each other, since each sees what the others
cannot.

*Progress (2026-10-25):* D14 and D16 implemented, D15 as a generated skeleton (see
`decisions.md`). The simulator's first adversarial run (every effect may fail, any order) found a
profile liveness bug invisible to the compiler and to I1–I10 — a batch entering its paying phase
with nothing left to pay waited forever — and a kernel-level regression test now reproduces it,
exactly the corroboration this tier's exit demands. Model checking with the P toolchain remains
external to the suite.

## 5. Replay as the universal oracle

I10 is run in *every* tier, not only T1: after any run, every completed tree is replayed from its
events on a fresh kernel and the logs compared field by field. Replay is the cheapest
high-sensitivity detector of non-determinism, lost writes and misordered effects, and it costs
nothing to add to a run that already has the data. A replay divergence is a release blocker
regardless of which tier produced it.

## 6. Test infrastructure deliverables

In build order (each enables the next):

1. ~~`voucha.invariants` + `voucha check` + the corruption tests that prove it detects.~~ Done.
2. ~~The `DISPATCHING` lease and reclaim (correctness prerequisite).~~ Done.
3. ~~Workload generator (seeded).~~ Done.
4. ~~Chaos harness: multi-process orchestration, kill controller, invariant loop, seed and
   schedule recording.~~ Done (fault injection and DB preservation against an external server
   are next).
5. ~~Fault proxy integration (Toxiproxy) and server-side fault helpers.~~ Done server-side
   (terminate-backends, session timeouts, pool starvation); no proxy needed for four of five
   fault classes.
6. ~~Reference model for T1; property-test generators for plans, patches, definitions.~~ Done.
7. ~~Budget ledger and CI gating for T6.~~ Done (the nightly scale series remains).
8. ~~D14–D16 (tracked as design decisions; the formal layer lands last).~~ D14, D16 done; D15 skeleton.

## 7. What is deliberately out of scope here

Security testing of the admin API (D11 defers authn/authz to the deployment — revisit if that
changes); multi-region or multi-database topologies (the design is one database); performance of
adapters themselves (they are the deployment's code).

## 8. Results and reproduction

Every run writes `docs/testing/results/<date>-<tier>-<seed>.md`: configuration, seed, kill and
fault schedule, invariant results, replay results, metrics, and for failures the preserved
database's location. A result without a seed is not a result. The trend ledger for T6 is a
single appended table.

## 9. Cadence

| Tier | Per PR | Nightly | Weekly | Release |
|---|---|---|---|---|
| Existing suite + T1 (10³ sequences) | ✓ | | | ✓ |
| T2 kill matrix | | ✓ | | ✓ |
| T3 fault classes (10 min each) | | ✓ | | ✓ |
| T4 scaling series + duplicates | | ✓ | | ✓ |
| T5 soak | | 1 h | 24 h | 24 h, fresh seed |
| T6 budgets | ✓ (gating) | | trend review | ✓ |
| T7 upgrades | | | ✓ | ✓ |
| T8 formal + simulation | on artifact change | ✓ | | ✓ |

## 10. Declaring the grade

voucha is called infrastructure-grade when, simultaneously: T0–T4 and T6–T7 are green on the
release candidate; T5 has 30 consecutive clean nightly hours and 8 consecutive clean weekly
24-hour runs; T8 is clean for the current artifacts; every invariant in §3 has a test proving
it detects its violation; and every known correctness gap has either a fix with a test or a
declared, monitored property (D13) that fires. Databases earned trust by surviving years of this;
the plan compresses what it can and is honest that time is one of the inputs.
