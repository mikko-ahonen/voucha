# Architecture

Voucha executes business processes as compiled, version-pinned, hierarchical state machines.
It is a database-backed transactional interpreter for execution artifacts — not a workflow engine,
and not a database.

See [design/voucha-design.md](design/voucha-design.md) for the full specification and
[design/decisions.md](design/decisions.md) for the resolved open questions (D1–D12).

## The shape of the system

```
        events in
            │
            ▼
   ┌─────────────────┐        artifact (immutable, content-addressed)
   │     kernel      │◀───────────────────────────────────────────────
   │  one event =    │
   │  one tx =       │──▶ state_node, node_transition_log, event_log,
   │  one checkpoint │    effect_instance, timeout_schedule, outbox
   └─────────────────┘
            │ commits
            ▼
   ┌─────────────────┐
   │   dispatchers   │──▶ external systems, databases
   │  (after commit) │◀── acknowledgements, completions, callbacks
   └─────────────────┘
            │
            └──▶ events back into the kernel
```

The kernel performs no external I/O. The dispatchers perform no state transitions. Everything
crosses between them as durable rows.

## Layers

| Layer | Namespace | Knows about |
|---|---|---|
| Kernel | `voucha.kernel` | trees, nodes, transitions, effects, events |
| Artifact & compiler | `voucha.compiler`, `voucha.constraint` | node types as opaque strings |
| Profiles | `voucha.profiles.*` | `File`, `Batch`, `Transaction`, … |
| Domain | `voucha.example.batch` | the business |

The kernel never special-cases a profile concept. A test asserts this directly: no kernel namespace
compares against the strings `File`, `Batch`, `Transaction`, `Operation` or `Attempt`.

## The kernel transaction

One event, one database transaction, one checkpoint:

1. load the event, its tree, and the tree's **pinned** artifact
2. resolve the target node — named directly, or by bubbling upward from a child
3. look up the transition claiming `(node-type, from-state, event-type)`
4. load only the hierarchical context that transition's constraints declare they read
5. evaluate the constraints; a failure is a recorded rejection, not an exception
6. run the deterministic handler, which returns a plan
7. validate the plan against the artifact — target state, effect permissions, containment
8. apply the state patch under `lock_version` compare-and-swap
9. create children, effect intents, timeouts, outbox rows, internal events
10. fold the child's move into its parent's aggregate counters
11. append the checkpoint, and commit

Nothing in this list calls an external system.

## Key mechanisms

**State patches** (D3) are s-expressions over a closed vocabulary — `assoc-in`, `dissoc-in`,
`inc-in`, `conj-in` — with literal arguments only. They are stored as canonical EDN, so a patch can
be replayed, hashed, and read by a human.

**Aggregate counters** (D6) live on the parent and are maintained by the kernel inside the child's
transaction. They track *current membership*: a child leaving a counted state decrements. A parent
therefore never counts its children on the hot path, and a wide batch reads one row, not ten thousand.

**Constraints** (D2) come from a closed vocabulary, which is what lets the compiler reject a
hierarchical mistake before it runs, and lets an operator be told exactly which rule blocked a node.

**Effects** are decisions, not calls. A transition creates an intent; a dispatcher executes it after
commit. `ACKNOWLEDGED` is a distinct state from `COMPLETED`, because a system that returns a request
id has not yet done the work.

**Uncertainty** (D8) is not failure. An adapter that throws may or may not have been received. The
effect's declared policy decides: `retry-safe` re-dispatches under the idempotency key, `query` asks
the external system, `manual` parks for an operator. A `query` effect that cannot be resolved rests
in `DISPATCHED` — the honest state for "we may have sent it" — where only the reconciliation path can
claim it. It is never re-dispatched.

## Integration shapes

One adapter protocol covers every external system. What differs is the outcome an adapter reports,
and therefore how far the effect travels through its lifecycle.

| Shape | Reference effect | Outcome path | Correlated by |
|---|---|---|---|
| Synchronous REST | `screening.check` | `:completed` / `:failed` in one round trip | nothing — the answer is immediate |
| Store write | `enrichment.store` | `:completed`, with an idempotent write log | nothing |
| Acknowledge-then-callback | `mainframe.submitBatch` | `:acknowledged` → later `:completed` | `external_request_id` |
| Queue send | `ledger.postInstruction` | `:dispatched` → later `:acknowledged` → `:completed` | `correlation_key` |

The queue case is the one that constrains the design. A broker returns nothing but the fact that the
message left, so there is no request id to correlate on; the consumer knows only the key that
travelled with the message. `deliver-callback!` therefore accepts either handle, and refuses rather
than guesses when a correlation key matches more than one live effect.

An adapter that *throws* has produced an unknown outcome, which is not a failure. A REST 5xx arrives
after the request left our process: whether the service acted on it is unknown, so it is thrown, not
reported as `:failed`. A 4xx is a definite answer and is reported as `:failed`.

**Replay** never executes an effect. It folds the transition log to reconstruct state, re-runs
handlers against recorded inputs, and compares. A handler that read the wall clock produces a
different patch the second time, and replay says so.

## Concurrency

A transition is guarded on two sides: the rows it *writes*, and the rows it *reads*.

Node-level optimistic locking guards the writes. Each `state_node` carries a `lock_version`, compared and
swapped on every update, so siblings advance in parallel inside one logical tree while a stale writer is
rejected rather than allowed to lose an update.

Row locks guard the reads. A transition validated against its parent's state has validated nothing at all
if that parent can move before the child commits, so `kernel/load-context` locks the ancestors a
transition's constraints consult: `FOR SHARE` for a row it only reads, which admits concurrent sibling
readers and blocks only writers, and `FOR UPDATE` for the parent whose aggregate counters this transition
will fold into — taken up front, because upgrading a shared lock later would deadlock two siblings against
each other.

Locks run shallowest-first, and a transition locks only its ancestors and writes only itself. Two
transactions on one root-to-leaf path therefore acquire rows in the same order, and no transaction ever
holds a row another is waiting for. That is the whole deadlock argument.

When two children do fold into the same parent's counters, they serialise on that parent row. An event
that loses a race is left for the next drain pass rather than retried in a tight loop, so transient
contention never exhausts an event's attempt budget.

Kernel and dispatcher workers claim through the database with `FOR UPDATE SKIP LOCKED`, so runtime
nodes scale horizontally against one PostgreSQL.

## Persistence

Eleven tables, none of which assume a process profile:

`execution_artifact`, `execution_tree`, `state_node`, `node_transition_log`, `event_log`,
`effect_instance`, `effect_attempt`, `outbox`, `timeout_schedule`, `runtime_record`, `effect_write_log`

Profile- and domain-specific records go in the generic `runtime_record` table, keyed by `record_type`
— never in a `batch_validation_result` table the kernel would have to know about.
