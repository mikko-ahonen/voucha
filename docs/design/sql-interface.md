# The SQL interface: voucha as a database-resident runtime

Design, 2026-10-31. Status: built, see §9; reference in `docs/reference/sql-interface.md`.

## 1. Purpose

An application built on voucha has to submit events, read trees, intervene, and carry out the
effects the trees request. Any interface that is not the database makes two of those two
transactions: an application that writes its own rows and then submits an event over HTTP
has committed the rows before the event exists, and a participant that does its work and then
reports the outcome over HTTP has done the work before the report exists. The outbox pattern
on the application side closes each gap at a cost the application pays every time.

voucha is a database-resident transactional state runtime; a database's interface is SQL.
This design makes the database the only interface an application needs: a schema `voucha` of
functions and views over the tables that already exist. Submitting an event and writing the
application's rows is one transaction. Claiming an effect, doing its work, and reporting its
outcome is one transaction. Every language with a PostgreSQL driver integrates, and
PostgreSQL's roles are the authorisation. The kernel and the dispatcher stay a worker process
beside the database, claiming work through tables as they do now; the application never
addresses it.

## 2. What the application does, and how

| Need | Function | In a transaction with |
|---|---|---|
| Start a tree | `voucha.create_tree(tree_id, artifact_id, root_node_id, root_node_type)` | the application's own row for the thing the tree is about |
| Submit an event | `voucha.submit_event(tree_id, target_node_id, event_type, payload, event_id, operator_id, operator_reason, actor, claims, correlation_key)` | the rows the event is about |
| Intervene | `voucha.intervene(tree_id, node_id, event_type, payload, operator_id, reason)`, `submit_event` with the operator named | the operator's own record |
| See a tree | the views `voucha.trees`, `voucha.nodes`, `voucha.events`, `voucha.effects`, `voucha.transitions` | anything |
| Take an effect | `voucha.claim_effects(effect_name, participant, n)` | nothing yet |
| Report it | `voucha.report_outcome(effect_instance_id, participant, outcome, payload, external_request_id)` | the rows the work produced |

`submit_event` validates the event type against the tree's artifact and inserts the event
as received; the worker processes it. `event_id` is optional: absent, it is derived from the
content, so the same submission twice is one event, which is the kernel's own rule. The
function returns the event id. `create_tree` writes the tree and its root in its initial
state, from the artifact's catalog (§5). Both raise on an unknown tree, artifact, node type or event type,
which is where an application finds out, inside its own transaction, before it commits.

## 3. The participant protocol

An effect whose specification declares `:participant :sql` is not dispatched by the worker's
adapters. It waits in `CREATED` for a participant:

1. `claim_effects(name, participant, n)` takes up to `n` of them, oldest first, `FOR UPDATE
   SKIP LOCKED` like the dispatcher's own claims, moves them to `DISPATCHING` with the
   participant's name as the lease holder and `now()` as the lease time, and returns the
   effect instance id, the tree and owner, the request payload, the idempotency key, the
   uncertainty policy and the attempt number.
2. The participant does the work, under that idempotency key, and in the same transaction
   writes its rows and calls `report_outcome` with `completed` or `failed` and the payload the
   definition's completion or failure event expects. The report is a row in
   `effect_report`, committed with the work: if the transaction commits, both exist; if it
   does not, neither does, and the claim's lease expires.
3. The worker's dispatcher applies pending reports on its next turn, through the same path a
   callback from an external system takes: the effect moves to its outcome status, the owner
   node receives the completion or failure event, the attempt is recorded. A report against an
   effect that has since been cancelled is kept and marked as such; the cancellation already
   flagged the effect.

A participant whose state is in the same database gets an exactly-once effect: the work and
the report are atomic, and a repeated claim after a crash finds the report already there. A
participant that calls out of the database from inside its transaction has the same unknown
outcome the adapters have, and the uncertainty policies apply unchanged: the lease is the
dispatcher's lease, and an effect left in `DISPATCHING` past it is reclaimed and resolved by
its policy, retry-safe, query or manual, as today. A participant that needs longer calls
`voucha.extend_lease(effect_instance_id, participant)` before the lease runs out.

## 4. What stays in the worker

- Processing events: the kernel's transaction, the plans, the locking order, the auto
  decisions. Nothing of it moves into PL/pgSQL.
- Applying outcomes: the dispatcher reads `effect_report`, so the lifecycle has one
  implementation. The SQL function only records.
- Compiling definitions: `voucha compile` inserts the artifact. Registration by SQL would need
  the compiler; a later step, if ever, is a `definition_request` table the worker compiles
  from, with errors written back.
- The rich inspection, `why`, histories, chains: the raw rows are in the views; the reasoning
  is the compiler's and is not duplicated. A read endpoint on the worker for those comes
  later, and is cheaper than a copy.

## 5. The artifact's catalog

The artifact's specs are EDN text the worker reads. The functions need a few facts of it in a
form SQL can read: the event names, each node type's initial state, and for each effect its
participant and its outcome events. `execution_artifact.catalog` holds them as JSONB, written
by the artifact store when the artifact is inserted. An artifact stored before this column
existed has none: `submit_event` then skips the event-type check, and `create_tree`, which
cannot do without the initial state, asks for the artifact to be stored again.

## 6. Roles

The schema is the contract; the grants are the authorisation. Five roles, created outside
the migrations because they are the deployment's: a *reader* with `SELECT` on the views; an
*application* role that may also `create_tree`, `submit_event`; an *operator* role that may
`intervene` and read the metrics functions; a *participant* role per participant that may
`claim_effects`, `report_outcome` and `extend_lease`; and the *worker*, granted its whole
surface by `voucha.grant_worker(role)` (`kernel-procedures.md` §4). Every function is
`SECURITY DEFINER`, owned by the schema's owner, and `EXECUTE` is revoked from `PUBLIC`, so a
role has exactly what it was granted and nothing on the tables: a participant can claim
through the function and nothing else.

## 7. Versioning

The functions are a contract and live in migrations, so the schema version is the interface
version. A function's signature does not change; a new need is a new function or a new
optional parameter with a default. The views are stable names over tables that may change
underneath.

## 8. What it deliberately does not do

- No `LISTEN` and `NOTIFY` yet. The worker polls as it does today and participants poll with
  `claim_effects`; the performance design has the wake-ups as a later item for both.
- No payload validation against the `:payloads` schemas in SQL; the kernel validates what it
  needs when it processes the event.
- No registration of definitions by SQL (§4).

## 9. Built

The migration `20261031130000-sql-interface` creates the schema, the catalog column, the
`participant` and `claimed_by` columns on `effect_instance`, the `effect_report` table and the
functions and views. `create_tree` needs the catalog, since the root's initial state comes
from it; `submit_event` checks the event type only when there is one. `effect-spec` accepts `:participant :sql`; the kernel writes the participant on the
effect instance; the dispatcher's claim leaves such effects for their participant and its
turn applies pending reports. The order example's warehouse can be a SQL participant,
`voucha.example.order-participant`: a loop over `claim_effects`, the example's own reservation
rows, and `report_outcome`, in one transaction per effect, against a variant of the definition
that hands the inventory effects to a participant. The tests drive an order through
it, submit an event in the same transaction as an application row, refuse an unknown event
type inside that transaction, and check the invariant oracle afterwards.
