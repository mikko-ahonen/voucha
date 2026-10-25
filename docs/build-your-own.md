# Building a multi-level state engine

How to build hierarchical state machines that call external systems and write databases, with 
data integrity guarantees? This document lists lessons learned from building such a platform.

The single organizing idea: **the database is the engine**. Every guarantee below is a claim
about rows and transactions in one ACID database (we used PostgreSQL). Worker processes are
disposable; if a hard kill (Runtime.halt`, not an exception) of any worker can lose or corrupt
state, the design is wrong. Test that literally, with a subprocess — it is the cheapest way to
find out whether correctness secretly lives in process memory.

## 1. The shape

- A **tree of nodes** (e.g. File → Batch → Transaction → Action → Attempt). Each node has a
  node type, a local state, and a small JSON document of node data. Parent/child links form the
  hierarchy that constraints and aggregation run over.
- A **declared machine**: node types, states, transitions (from-state, event, to-state,
  handler, constraints, effects), compiled into an immutable artifact. Compile-time validation
  catches most modelling errors (unreachable states, undeclared events, ambiguous routes,
  effects a node type may not emit) before anything runs.
- **Events** drive everything. External input, timer firings, effect outcomes, child
  completions — all become event rows. There is no other way in.
- **Handlers are pure**: `(context, event) → plan`. A plan is *data* — target state, patches,
  events to emit, effect intents, timeouts. Handlers never touch a clock, a database, or a
  network. Restricting patches to a closed vocabulary of data operations (no functions) is what
  makes replay possible later.
- **Effects** are the only path to the outside world (external calls and store writes alike),
  and they run strictly after the transaction that created them commits.

## 2. The kernel transaction: one event, one transaction, one checkpoint

Processing an event is a single database transaction that:

1. Locks the event row (`SELECT ... FOR UPDATE`) and re-checks its status.
2. Loads the target node and *exactly* the ancestor context the transition declares — and
   locks those ancestor rows (see §3).
3. Evaluates the transition's constraints. Evaluate **all** of them even after the first
   failure, and record the values read (the read-set): "why is this stuck?" must list every
   blocking rule, and the answer must be reconstructible later without re-running anything.
4. Runs the handler, then **validates the returned plan against the declared machine** — even
   though the machine was validated at compile time. A handler is code; it can return a plan
   targeting the wrong state, emitting an undeclared event, or requesting an effect this node
   type may not emit. Reject all of it at runtime.
5. Persists everything the plan decided: node state + data, child rows, effect-intent rows,
   outbox rows, timeout rows, emitted event rows, and an append-only **checkpoint** (from/to
   state, handler name, patch, read-set, ids of everything created).
6. Marks the event processed.

All or nothing. If the handler throws, nothing moved. Take one clock reading per transaction,
from the database, and pass it to anything that needs "now".

Two claiming lessons that cost us real bugs:

- Workers claim pending events with `FOR UPDATE SKIP LOCKED` in a *short* transaction, so the
  claim's lock is released before processing begins. That means two workers **can** hand the
  same event to the processor. Step 1's row-lock-and-recheck is what serializes them: the
  loser wakes to find the event already processed and does nothing. Without the recheck it
  re-evaluates against a node that has since moved and records a spurious rejection.
- Event inserts are idempotent on event id (`ON CONFLICT DO NOTHING`), and ids for
  effects/events *created by* a transition are derived deterministically from the triggering
  event id. A crashed-and-retried processor then mints the same ids and collides harmlessly
  instead of duplicating work.
- **Events addressed to one node must be claimed in receipt order.** `SKIP LOCKED` happily steps
  over the row another worker is processing and hands the *next* event for the same node to a
  second worker. We found this under contention: a rail's response was processed before the send
  it answered, found no transition from the pre-send state, and was rejected -- consumed -- so
  the node waited forever for an answer that had already been thrown away, with every invariant
  intact. The claim must exclude an event while an older pending event targets the same node.
  Untargeted aggregation events are order-independent by design and need no such rule.

## 3. Hierarchy: locks, constraints, counters

The value of the hierarchy is rules like "a action attempt may run only while its parent
action is attempting that rail". Those rules are worthless if the parent can move between
being read and the child committing — so **lock what you validate against**:

- Lock every ancestor row a constraint reads. Reading a parent's state without a lock is the
  race, formalized.
- Global lock order: **shallowest first** (root-most ancestor first), and a transition never
  locks a descendant. We first tried child-then-ancestor; it deadlocks. With a single global
  order along root-to-leaf paths, the kernel is deadlock-free by construction.
- If the transition will write the parent (counter updates), take `FOR UPDATE` on the parent
  *from the start*. We first took `FOR SHARE` and upgraded at write time; two siblings
  upgrading the same share lock deadlock each other. Two siblings queueing on `FOR UPDATE`
  merely serialize — which the parent's version counter forces anyway.
- The lock mode is chosen from the transition's *declared* target state, before the handler
  runs. This is only sound because step 4 above rejects plans that land anywhere else. These
  two rules are load-bearing together; drop one and the other silently breaks.

**Aggregation.** Parents track children with counters ("N children in state X") maintained by
the kernel in the same transaction as the child's move — never by handler convention, because a
handler author who forgets produces a parent that can never complete. Counters count **current
membership, not cumulative visits**: a child that leaves a counted state decrements. An
increment-only counter double-counts a child that reached ENRICHED and later FAILED, and the
parent's completion rule ("all N children accounted for") is satisfied by a lie. Guard the
node's own row with an optimistic version counter so racing siblings' parent updates serialize.

**Bubbling.** A child milestone emits an event routed to the nearest ancestor of a declared
type. Crucially: an aggregation event that does not *yet* satisfy the parent's constraint is
**progress, not an error**. Mark such routes ignore-on-unsatisfied — the parent simply waits,
and the counters still advanced. If you treat it as a rejection, every batch of N children
generates N−1 spurious errors.

**Concurrent siblings.** Nothing above serializes a batch: claiming is per event, so many
workers process children of one parent in parallel. The actual concurrency boundary is the
parent row, and the lock mode decides which side of it a transition falls on. Read-only
transitions take `FOR SHARE`, and share locks do not block each other — those children overlap
freely. Transitions that change membership of a counted state take `FOR UPDATE` and queue,
each holding the parent until its commit — so batch throughput is bounded by the parent-lock
hold time of counter-writing hops. Three rules follow:

- **Count milestones, not every hop.** Every counted state adds a serialization point to every
  child transition entering or leaving it. Let counters watch only the states the parent
  genuinely aggregates over (usually terminal ones), and the hot path stays share-locked and
  parallel.
- **Order-independence becomes a rule, not a preference.** Sibling events process in arbitrary
  order, and the event that finally satisfies the parent's aggregate is whichever bubble
  happens to arrive after the counters line up. The parent's transition must derive everything
  from its own counters and state — never from the payload of "the last child's" event,
  because under concurrency there is no meaningful last child.
- **Contention shows up as lock timeouts, and that is fine.** Set a short lock timeout so a
  child blocked on a busy parent fails fast, and pair it with leave-for-the-next-pass retry
  (§6): a sibling's held lock is transient, and a tight-loop retry burns the whole attempt
  budget against it.

Note what concurrency does *not* add: deadlocks. Siblings never lock each other (a transition
locks only ancestors), so more workers means more queueing on the parent, never a cycle —
provided the ordering rules stay universal. When the last two children complete together, the
parent lock plus the event-row recheck already guarantee the aggregate transition fires exactly
once; the loser's bubble becomes an ignore. And if this is more machinery than the workload
deserves, the honest alternative is to partition the queue so one worker owns each family —
serial and simple, sufficient for small batches; the rules above are for when it isn't.

## 4. Effects: intents, dispatchers, and honest uncertainty

Never perform I/O inside the kernel transaction. A transition that wants an external call or a
store write creates an **effect-intent row** (status `CREATED`), atomically with its
checkpoint. Dispatcher processes claim intents after commit (`FOR UPDATE SKIP LOCKED` again)
and call adapters. Adapters report an outcome; they never touch node state. The outcome becomes
an event addressed at the effect's owner node, and the kernel decides what it means.

Lifecycle: `CREATED → DISPATCHING → DISPATCHED → ACKNOWLEDGED → COMPLETED` (or
`FAILED`/`TIMED_OUT`/`CANCELLED`). The ordering rule that matters: mark `DISPATCHING` *before*
the call, record the outcome *after*. If the process dies between the call and the recording,
the effect rests in `DISPATCHING` — the honest state for "we may have sent it". Do not
"recover" this by re-dispatching.

**Uncertainty is a first-class outcome.** An adapter that throws has produced an *unknown*
result, which is not a failure. Every effect declares how unknowns resolve:

- `retry-safe` — the endpoint is idempotent under the effect's idempotency key; sending again
  is safe. Bounded retries with backoff, then failure.
- `query` — the system can be *asked* (by the request id it returned, or the idempotency key).
  Resolve by querying, never by resending: a blind resend of a payment double-debits.
- `manual` — neither; park it flagged for an operator.

Every effect carries an **idempotency key** (derived from tree + node + effect name + version,
plus any request fields the effect names) and a **correlation key**. The request fields matter
for retries: a node that legitimately re-issues an effect after a transient failure needs a *new*
intent, so the key carries the cycle number -- while a replayed transition, which repeats the same
request, still collides with the intent it already created. We found this out when a retry
silently re-created the already-failed row and the node waited forever. The correlation key is how an answer arriving hours later on a
different channel (queue consumer, webhook) finds its effect when no request id exists.
Store writes get the same treatment: log each write under a unique
(effect, target, record-key) so repeating it is a no-op — that is what makes store effects
retry-safe.

Two integrity rules we only got right after finding the holes:

- **Terminal is terminal.** Every status write on an effect is guarded by
  `AND status NOT IN (<terminal>)`, and checks the update count. An adapter is out during
  cancellation by design, so its late answer *will* arrive after the effect is closed —
  applying it would resurrect a terminal effect under a terminal node. Refuse it; the answer
  is still recorded in the attempt history for the operator.
- **A terminal node owes nothing.** When a node reaches a terminal state, cancel its
  outstanding effects in the same transaction — nothing remains to consume their outcomes, so
  leaving them open strands them in the operator's backlog forever. Cancelling does not undo:
  an effect that may already have reached the external system is closed but flagged
  `requires-operator`, because the work may still exist out there.

Design the lease up front: nothing in the basic lifecycle otherwise re-claims a `DISPATCHING`
effect whose dispatcher died mid-call. The node makes no false progress (the guarantee that
matters), but the work is lost until someone looks. The cheap, correct answer: treat the row's
`updated_at` as a lease renewed on claim; a DISPATCHING row older than the lease belongs to a dead
dispatcher. Reclaim it by recording the lost call and handing it to the *same* uncertainty-policy
resolution an adapter throw gets -- never by re-dispatching. Size the lease above any legitimate
call; a live call reclaimed past it is still safe under retry-safe and query, only a manual effect
would be parked needlessly. And put the stranded condition in your invariant checker, so the gap can
never silently reopen.

## 5. Timeouts are two different things

- **Transition timeouts** belong to a *state*: armed on entry, disarmed the moment the node
  leaves it. Firing produces an event the machine may or may not have a transition for — a
  timeout is not intrinsically a failure.
- **Effect completion timeouts** belong to the *effect*: "acknowledged and then silent" must
  outlive the acknowledgement, which is precisely the moment that disarms the transition
  timeout. Conflate the two and the acknowledged-but-never-completed path has no timeout at
  all. Derive the timeout event's id from the effect so a crashed timer cannot fire it twice.

Timers are rows scanned by a scheduler process; firing inserts an event. Nothing sleeps in
memory.

## 6. Failure handling

- **Poison events**: bounded retries across passes (not within one pass — an immediate retry
  burns the budget on what may be a sibling's transient lock), then park. The node keeps its
  state. An operator resolves with an explicit new event carrying operator id and reason —
  attributed, auditable, no side-channel state surgery.
- **Business outcome ≠ process status.** A declined funding request is a *completion* (the
  effect's failure event drives a normal transition to a completed-without-paying state), not
  a node failure. Encoding verdicts in failure states poisons every aggregate built on them.
- **Pin execution.** A tree runs against the artifact (machine version) it started with —
  content-address the compiled artifact and stamp its id on every checkpoint. Deploying a new
  version must not change the rules for in-flight trees, and "why was this allowed in March?"
  needs the March rules.

## 7. Explainability and replay come from the checkpoint

Because every state change writes a checkpoint carrying the triggering event, the handler, the
patch, the read-set, and the artifact id:

- "Why is this node stuck?" is answered by running the *same* constraint evaluator the kernel
  uses over current state — one evaluator, so the explanation can never drift from the rule
  that actually runs.
- Replay is reconstruction: deterministic handlers + recorded events + pinned artifact +
  derived ids reproduce the computation. This is the audit story; you cannot retrofit it onto
  handlers that read clocks or do I/O.

## 8. Test the guarantees, not the happy path

The features above are exactly the ones that only break under crash and concurrency, so build
the harness alongside the engine:

- **Named seams** at the interesting points (context loaded and locks held; constraints
  checked; before/after handler; before commit; before/after each adapter call), where a test
  can crash, pause, or block-until-signalled. Block/signal turns every race into a
  deterministic test — no sleeps, no hand-rolled latches. Crash-at-seam proves atomicity
  (everything before commit rolls back together).
- **Scripted fake adapters**, including misbehavior: throw after send, acknowledge and go
  silent, answer "unknown" to status queries, stay out while the world changes.
- The specific tests that caught real bugs for us, in rough order of value: crash between
  adapter call and outcome recording (effect stays `DISPATCHING`, node unmoved); hard-kill a
  worker subprocess mid-transaction and restart (committed work survives, in-flight rolls
  back, nothing re-executes); concurrent parent write during a child transition (blocks on the
  row lock — assert the *blocking* with a lock timeout, not just the end state); two workers
  claiming one event (exactly one checkpoint); late outcome against a cancelled effect
  (refused); child re-entering/leaving counted states (counters stay truthful).
- If siblings run concurrently, two more: the last N children completing together (the parent's
  aggregate transition fires exactly once, counters sum to N, the losing bubbles become
  ignores); and two share-locking siblings *genuinely overlapping* — hold one open at a seam
  and drive the other through — because otherwise your "parallel" path may silently be serial
  and you will discover it as a throughput incident, not a test failure.

## 9. Build order

1. Schema + migrations: nodes, events, effect instances + attempts, checkpoint log, outbox,
   timeout schedule, artifacts.
2. Kernel: event claiming, the single-transaction processing loop, plan validation,
   checkpointing. Prove atomic rollback and double-claim safety first.
3. Hierarchy: ancestor locking (shallowest-first, `FOR UPDATE` for counter-writers),
   constraint evaluation with read-sets, kernel-owned counters, bubbling with
   ignore-on-unsatisfied.
4. Effects + dispatcher: intents, claiming, adapter protocol, uncertainty policies,
   terminal-status guards, cancellation on node terminality.
5. Timeouts, both kinds.
6. Poison handling, operator events, artifact pinning.
7. The test seams and the crash/race suite — then the kill drill.

Resist the reverse order. Every piece of I/O convenience added before the transactional core is
solid becomes a place where an outcome can be lost, and you will not find it until production.
