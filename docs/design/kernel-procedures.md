# Kernel procedures: the kernel's writes as a database contract

Design, 2026-10-31. Status: the kernel transaction is built (§6); the dispatcher's claims and
the application functions' rerouting follow.

## 1. Purpose

The SQL interface (`sql-interface.md`) made the database the application's interface. This
design does the same on the kernel's side of the tables: the writes whose correctness depends
on ordering, locking or idempotency become functions in the `voucha` schema, so the protocol
lives in the database and any kernel, this one or a later one in another language, gets it
by calling. It is future-proofing, not a second implementation: there is one kernel, and this
is the contract it would have to be replaced against.

The rule for what goes in: a function pins protocol. A plain read or a single-row update
gains nothing from a function and would cost a migration every time it changes.

## 2. The functions

| Function | Pins |
|---|---|
| `voucha.claim_event(except text[])` | the receipt-order claim: the oldest received event whose node has no older received event, locked for the transaction, skipping what another worker holds, with the tree's artifact and the transaction's clock reading |
| `voucha.commit_transition(...)` | the persist step as one call: the node under its lock version, the children, the disarmed timeouts, the cancelled effects of a terminal node with their attempt rows, the effect intents with their idempotent insert and outbox rows, the armed timeout, the emitted events, the parent's counters, the checkpoints, and the event marked processed |
| `voucha.claim_effects(...)` (next) | one claim for the dispatcher's dispatchable, reconcilable and stranded effects and the participant's, by mode |
| `voucha.record_outcome(...)` (next) | the status move that refuses a terminal effect, the outcome event and the attempt row, for the dispatcher, the callback and the report pass |
| `voucha.submit_event`, `voucha.create_tree` (next) | the application contract, called by the Clojure side too once they carry actor and claims |

Everything that computes stays in the kernel: the handler, the constraints, the counters, the
patches, the auto decisions, and every read. The repository namespaces become thin callers,
and the test suite is unchanged because it tests through the kernel.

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

The kernel's functions run with the caller's rights: the worker owns the tables. The
application's functions are `SECURITY DEFINER` because their callers do not. Both live in
migrations, replaced with `CREATE OR REPLACE` in a later migration when they change; the
schema version is the contract version.

## 5. Measurement

The performance harness's S1 scenario counts statements per event: 7.3 after the fold, from
12.1, with latency p50 40 ms and p99 61 ms from 48 and 78 on the small file. The commit call
costs about what the six statements it replaced cost together, so the saving is the round
trips. The claim function has to be PL/pgSQL: a SQL-language function with `FOR UPDATE`
cannot be inlined and is planned on every call, which doubled its cost until it was changed.
The findings are in `performance.md` §8 and the ledger has the row.

## 6. Built

The migration `20261031140000-kernel-procedures` adds `claim_event` and `commit_transition`.
`event/claim-one!` calls the first; the kernel's `persist-plan!` assembles the records and
`repo.commit/commit!` calls the second. Statement accounting reports a function call as
`[:call "voucha.<name>"]`. The kernel draws its deterministic ids in a fixed order that the
reference model mirrors, and an emitted event's id decides its place among its siblings, so
the assembly keeps the order the separate writes had; the conformance test is what catches a
change to it.
