# Operator Guide

How to see what a running system is doing, and how to intervene when it needs you.

The guiding rule: **you never edit `state_node` by hand.** Every intervention is an event, validated
against the artifact, recorded with your identity and your reason. If a change cannot be expressed as
an event the artifact accepts, that is a modelling gap, not a reason to reach for SQL.

## Why is this node stuck?

```bash
txsm why FILE-2026-07-09 TX1
```

```
TX1 is in ENRICHED
cannot advance on any event
  blocked: TransactionReadyForPosting -> POSTING
    - parent is VALIDATING, must be one of ENRICHMENT_STORED, SUBMISSION_PENDING, SUBMITTED
```

The reason comes from the same constraint evaluator the kernel runs, so it can never drift from the
rule that actually executes. Every blocking rule is listed, not just the first — a node waiting on
both an unposted child and an outstanding effect tells you both.

Related:

```bash
txsm inspect <tree-id> [node-id]   # full node or tree state
txsm history <tree-id> <node-id>   # transition log, with patches and read-sets
txsm chain   <tree-id> BatchChain <node-id>
```

## Health

`voucha.metrics/snapshot` is one query an operator dashboard or health check can poll:

| Field | Rising means |
|---|---|
| `event-backlog` | the kernel is behind, or a worker died |
| `parked-events` | events that failed repeatedly and now need you |
| `due-timeouts` | the timeout scheduler is behind |
| `effect-backlog` | grouped by name and status — see below |
| `uncertain-effects` | outcomes nobody can determine; each needs a decision |
| `unresolved-external-work` | effects the runtime closed while the outside world may still hold them |
| `stalled-nodes` | active nodes idle beyond a threshold |

Within `effect-backlog`, a rising `DISPATCH_FAILED` count means an external system is down. A rising
`ACKNOWLEDGED` count means it accepted work it has not finished — which may be normal, or may mean
its callback is not reaching you.

## Parked events

An event that fails to process is retried once per drain pass. Once its attempts are exhausted, it is
`PARKED`: recorded with its error, its node untouched. No dead-letter queue, no cascading failure into
the tree.

To resolve, fix the cause and submit a fresh event carrying who you are and why:

```bash
txsm send-event FILE-2026-07-09 F1 FileParseRequested \
  --operator ops@bank.example \
  --reason "reprocessed after parser hotfix"
```

Both fields land in `event_log` and stay there.

## Uncertain effects

An effect in `DISPATCH_FAILED` with `requires-operator` set is one whose outcome nobody knows and whose
policy forbids both blind retry and status query. The external system may hold the request. Resubmitting
could double-post; abandoning it could lose the work.

Determine what actually happened, then deliver the answer:

```clojure
(dispatcher/deliver-callback! ds {:external-request-id "MF-REQ-77"
                                  :outcome :completed
                                  :payload {:external-batch-id "EXT-9"}})
```

The callback becomes the effect's completion event and drives the node like any other. Delivering an
outcome to an already-terminal effect is refused.

## Unresolved external work

When a node reaches a terminal state, the effects it still owes are cancelled: no transition remains that
could consume their outcomes, so leaving them outstanding would strand them in the backlog forever.

Cancelling an effect settles the runtime's side of it and nothing else. If the request may already have
reached the external system — the effect was `DISPATCHING`, `DISPATCHED` or `ACKNOWLEDGED` — it is
cancelled *and* flagged `requires-operator`, and it appears in `metrics/unresolved-external-work` with
the status it was cancelled out of. The mainframe may still be holding that batch. Somebody has to look.

An effect cancelled from `CREATED` or `DISPATCH_FAILED` never left the runtime, so nothing needs
reconciling and nothing is flagged.

Every cancellation is written to `effect_attempt`, so `txsm inspect` on the owner node explains why the
effect stopped where it did.

## Effects that are acknowledged and then silent

An effect may declare `:completion-timeout-ms` and a `:timeout-event`. This is not the transition-level
timeout: that one is disarmed the moment the node leaves the state that armed it, and acknowledgement
does exactly that. An effect the external system accepted and then never finished becomes `TIMED_OUT`
once its own deadline passes, and its timeout event drives the owner node like any other event.

A rising `TIMED_OUT` count for one effect name means an integration is accepting work it does not
complete.

## Dev mode

`txsm dev <ns/app-var>` runs the kernel, the dispatchers, an embedded PostgreSQL and an admin API in one
process, faking any effect that has no adapter. It prints a `VOUCHA_DB_URL` to export, after which
`txsm inspect`, `txsm why`, `txsm history` and `txsm chain` all address the running instance.

The admin API binds to loopback and has no authentication — authorization is the deployment's concern
(decision D11), and this is a development tool.

```bash
curl -XPOST localhost:8710/tree  -d '{"tree-id":"t1","root-node-id":"F1","root-node-type":"File"}'
curl -XPOST localhost:8710/event -d '{"tree-id":"t1","node-id":"F1","event-type":"FileParseRequested"}'
curl localhost:8710/why/t1/F1
curl -XPOST localhost:8710/simulate/callback -d '{"external-request-id":"MF-1","outcome":"completed"}'
curl -XPOST localhost:8710/simulate/timeouts -d '{}'
curl localhost:8710/health
```

## Restart

Restart is not rerunning the chain. It is resuming from the latest committed checkpoint. A restarted
runtime:

- does not re-validate work that already committed
- does not resubmit an acknowledged request — it resumes on the external request id
- does not rewrite a completed store effect
- does not rerun a completed child

Just start the workers. There is no recovery step.

## Reprocessing

Reprocessing is modelled, not manual. The artifact declares which events are valid in which states, so
a reprocess request that does not make sense is rejected with a reason rather than corrupting the tree.
If your process needs a reprocess path the artifact does not have, add the transition and compile a new
artifact. Existing trees keep running the artifact they were pinned to (D10).

## Replay

```bash
txsm replay <tree-id> [node-id]        # reconstruct history from the log
txsm verify <tree-id> <handlers-var>   # re-run handlers, compare outputs
```

Replay never dispatches an effect. `verify` is how you prove a handler is still deterministic after a
refactor: if it now reads a clock or a random number, its patch differs and the divergence is reported.
