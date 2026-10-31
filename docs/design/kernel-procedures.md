# Kernel procedures: the kernel's writes as a database contract

Design, 2026-10-31. Status: built (§6). The worker's whole access to the tables is the
function surface, and the worker's own submit and create call the application's functions.

## 1. Purpose

The SQL interface (`sql-interface.md`) made the database the application's interface. This
design does the same on the kernel's side of the tables: the writes whose correctness depends
on ordering, locking or idempotency become functions in the `voucha` schema, so the protocol
lives in the database and any kernel, this one or a later one in another language, gets it
by calling. It is future-proofing, not a second implementation: there is one kernel, and this
is the contract it would have to be replaced against.

What goes in: everything the worker does to the tables, reads included. The first cut put in
only the writes that pin protocol, on the argument that a plain read gains nothing from a
function. The argument that won is the permission system: when every access is a function,
the worker's role is granted `EXECUTE` on the schema and nothing on the tables, the tables are
private to the schema, and the surface is enumerable, which is what a second kernel, or an
audit, needs. A read as a PL/pgSQL function costs what the query did, since its plan is
cached. The cost is a migration when a read changes, accepted.

## 2. The functions

The two that pin the kernel's protocol:

| Function | Pins |
|---|---|
| `voucha.claim_event(except text[])` | the receipt-order claim: the oldest received event whose node has no older received event, locked for the transaction, skipping what another worker holds, with the tree's artifact and the transaction's clock reading |
| `voucha.commit_transition(...)` | the persist step as one call: the node under its lock version, the children, the disarmed timeouts, the cancelled effects of a terminal node with their attempt rows, the effect intents with their idempotent insert and outbox rows, the armed timeout, the emitted events, the parent's counters, the checkpoints, and the event marked processed |

And the rest of the worker's surface, one function per repository operation, named by noun
and verb: `event_lock`, `event_insert`, `event_mark`, `event_record_failure`, `event_parked`,
`event_pending_auto`, `claim_events`; `tree_insert`, `tree_get`, `tree_set_status`,
`tree_nodes`; `node_insert`, `node_get`, `node_lock(mode)`, `node_children`,
`node_ancestors`, `node_child_state_counts`, `node_update`; `artifact_put`, `artifact_get`,
`artifact_list`; `transition_append`, `transition_history`; `record_put`, `record_get`;
`effect_insert`, `effect_get`, `effect_by_external_request_id`, `effect_by_correlation_key`,
`effect_by_owner`, `effect_outstanding_count(subtree)`, `claim_effects_for_dispatch(mode)` for
the dispatcher's four claims, `effect_set_status`, `effect_defer(how)` for retry, reconcile
and park, `effect_record_attempt`, `effect_attempts`, `effect_write_logged`, `effect_writes`,
`report_claim`, `report_settle`; `outbox_enqueue`, `outbox_claim`, `outbox_mark_dispatched`;
`timeout_schedule`, `timeout_claim_due`, `timeout_mark_fired`, `timeout_cancel_for_node`; and
the operator reads `metrics_effect_backlog`, `metrics_operator_effects(which)`,
`metrics_parked_events`, `metrics_counts`, `metrics_stalled_nodes`.

Where the same operation came in variants, the variants are one function with a mode: the
dispatcher's dispatchable, reconcilable, stranded and timed-out claims; retry, reconcile and
park; the row lock in share or update mode. A function that would have changed the row count
of a single write returns it, so a terminal effect's refusal of a late outcome is still a
zero. Whole-row reads return `SETOF <table>`, which needs no column list and follows the
table.

Everything that computes stays in the kernel: the handler, the constraints, the counters, the
patches, the auto decisions. The repository namespaces are thin callers; the row-to-map
conversion stays in Clojure; the test suite is unchanged because it tests through the kernel.

Deliberately not through the functions: the invariant oracle, which verifies what the kernel
wrote and must not read through the kernel's own surface; the test fixtures and seeds; and
the examples' own tables, which are the application's.

## 3. The shape of `commit_transition`

One parameter per table, each a JSON array of flat records, unpacked with
`jsonb_to_recordset` into an `INSERT ... SELECT`. The column list on the recordset is the type
declaration and the table's constraints sit behind it; there are no loops. A field added to a
record does not change the signature. Payload columns are JSONB already, so payloads travel
without a second encoding. A kernel in another language would produce exactly this, records
in, records out of `claim_event`.

The writes happen in the kernel's order: the node first, so a stale lock version fails before
anything else is written; the cancellations of a terminal node before the plan's own effects,
so a plan cannot cancel what it just decided; the checkpoints last. A stale node raises with
SQLSTATE `VC001`, which the Clojure side turns into the `::stale-node` error the kernel already
handles.

What the function does not do: the auto decision after the transition. It reads the context
the transaction just wrote, child state counts and the parent, so it stays a read and a
conditional insert after the call.

## 4. Rights and versioning

Every function is `SECURITY DEFINER`, owned by the migrating role, and `EXECUTE` is revoked
from `PUBLIC` on the schema, including by default for functions added later. A role therefore
has exactly what it was granted. `voucha.grant_worker(role)` grants the worker's surface,
every function but the application's and the participant's, and `USAGE` on the schema; the
application, operator and participant grants are the SQL interface's (`sql-interface.md`
§6). A worker role so granted has no privilege on any table, and
`tests/voucha/worker_role_test.clj` runs the whole order example as one: any direct table
access left in the worker fails there with permission denied.

The functions live in migrations, replaced with `CREATE OR REPLACE` in a later migration when
they change; the schema version is the contract version. PL/pgSQL throughout: a `SECURITY
DEFINER` function is never inlined, and a SQL-language function that is not inlined is
planned on every call.

## 5. Measurement

The performance harness's S1 scenario counts statements per event: 7.3 after the fold, from
12.1, with latency p50 40 ms and p99 61 ms from 48 and 78 on the small file. The commit call
costs about what the six statements it replaced cost together, so the saving is the round
trips. The claim function has to be PL/pgSQL: a SQL-language function with `FOR UPDATE`
cannot be inlined and is planned on every call, which doubled its cost until it was changed.
The findings are in `performance.md` §8 and the ledger has the row.

## 6. Built

The migration `20261031140000-kernel-procedures` adds `claim_event` and `commit_transition`;
`20261031150000-internal-api` adds the rest of the surface, the revocation from `PUBLIC` and
`grant_worker`, and makes the kernel functions `SECURITY DEFINER`. `event/claim-one!` calls
the first; the kernel's `persist-plan!` assembles the records and `repo.commit/commit!` calls
the second; every other repository function is a one-line call. `20261031160000-submit-functions`
widens `submit_event` with the actor, the claims and the correlation key and `create_tree`
with the profile, so the kernel's `submit-event!` and `create-tree!` call them: one
implementation of the application contract, one event-id derivation (the function's, over
the JSON text of the payload), and an undeclared event type or unknown node refused at
submit, in the caller's transaction, rather than recorded and rejected at processing. The
worker's grant covers the application's functions, since the admin API runs in the worker. Statement accounting reports a function call as
`[:call "voucha.<name>"]`. The kernel draws its deterministic ids in a fixed order that the
reference model mirrors, and an emitted event's id decides its place among its siblings, so
the assembly keeps the order the separate writes had; the conformance test is what catches a
change to it.
