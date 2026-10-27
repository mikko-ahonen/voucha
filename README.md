<p align="center"><img src="docs/voucha-logo.png" alt="voucha" width="320"></p>

# voucha - Transactional State Runtime 

Hierarchical Transactional State Machines For Java and Clojure, on PostgreSQL

## What is it?

Building reliable business processes that span several systems or services is difficult.
Retry mechanisms and error handling are often hand-written, in each service, and they are hard
to get right and thus error-prone. Operations and testing are often an afterthought, and
often limited.

Using transactional queues can solve some issues, but introduces new, complex distributed
failure modes that are hard to diagnose.

voucha is an experiment in taking that burden out of application code. It keeps the
process state, the record of every outbound call and the policy for resolving an unknown
outcome in one transactional log, so that the application is reduced to small pure functions
that decide what should happen next.

voucha provides durable, verifiable execution of hierarchical state machines on PostgreSQL.
It borrows the approach and algorithms from databases and the transaction processing monitors
of the mainframe era, modernized. More details in the [introduction](docs/intro.md).

You declare a process as nested state machines, whatever the nesting is in your domain: an
order and its line items, a claim and its assessments, a payment file and its batches and
transactions. You write a small pure function per transition, in Java or Clojure. voucha runs
it: one event, one database transaction, one checkpoint. Calls to the outside world are recorded as intents inside
that transaction and executed after it commits, and when a call's outcome is unknown, the policy
you declared on the effect decides what happens next. Nothing in your code locks, retries,
recovers, or audits.

The runtime core is under 3K lines of Clojure, with another 3K for supporting code and tooling.
PostgreSQL provides the log, the queue and the locking.

## Benefits

- **You declare only the states and what happens on events.** A transition handler is a few lines
  that return what should happen next. Locking, transactions, retries, idempotency keys, crash recovery and
  audit are provided by the runtime.
- **The "what if the call fails halfway" code is gone.** For every call to another system you
  declare once whether a resend is safe, whether the other side can be asked, or whether an
  operator must decide.
- **Verified, documented state machine.** The process is declared, the compiler checks it, and
  you can draw it with `voucha graph`. Invalid state transitions, unhandled outcomes and broken hierarchical
  dependencies are compile errors instead of incidents.
- **You can inspect the state.** `voucha why` names the rule, the outstanding call or
  the parked event, directly from the evaluator. No log archaeology, no SQL.
- **Testing is first-class and becomes cheap.** Crash mid-transaction, a call sent but never recorded,
  every interleaving of a batch, a hard kill of the process: the harness, fakes, simulator and
  fault points are built in, so you do not write that scaffolding yourself.
- **The process can be changed while it runs.** New work starts under the new definition; work in
  flight finishes under the one it started with. Nothing needs a migration.
- **A refactor cannot silently change the past.** Handlers are deterministic, so replay re-runs
  them against what was recorded and tells you if the result differs.
- **Interventions are events, not SQL at 3 a.m.** An operator submits an event with their
  name and reason, the definition validates it, and the log stays complete.

## Features

- **Hierarchy with aggregation.** A parent's transition can be guarded by rules over its
  children, evaluated from kernel-maintained counters, never by scanning.
- **Effects with uncertainty policies.** An external call that throws is not a failure. Declare
  the effect `retry-safe`, `query` or `manual`, and the runtime resends under an idempotency
  key, asks the other side, or waits for an operator.
- **A compiled, checked definition.** Unreachable states, dead ends, undeclared events, effect
  outcomes nothing consumes, and aggregation rules that can never be satisfied are compile
  errors.
- **Replay.** Handlers are deterministic, so any transition can be re-run against its recorded
  input and compared with what was committed.
- **Operability.** `voucha why` tells you which rule is blocking a node. Interventions are events
  with an operator and a reason, never SQL.
- **Testing built in.** A harness for process tests, scripted fakes for external systems, a
  simulator that explores interleavings without a database, and an invariant oracle over the
  store.
- **Java and Clojure.** Annotated methods in Java and a plan API in Clojure produce the same
  artifact; the kernel cannot tell which wrote a handler. A process can be written entirely in
  either.
- **PostgreSQL only.** One database is the log, the queue and the lock manager; workers are
  disposable and scale horizontally.

## Quick start

Requires a JDK (17 or later) and the [Clojure CLI](https://clojure.org/guides/install_clojure).
PostgreSQL is embedded for development and tests.

```bash
git clone https://github.com/mikko-ahonen/voucha && cd voucha
clojure -T:build javac                      # compile the Java SDK (once)
clojure -X:test                             # run the test suite
bin/voucha dev voucha.example.batch/app     # run the example with an admin API on :8710
```

Then, in another terminal:

```bash
curl -XPOST localhost:8710/tree  -d '{"tree-id":"t1","root-node-id":"F1","root-node-type":"File"}'
curl -XPOST localhost:8710/event -d '{"tree-id":"t1","node-id":"F1","event-type":"FileReceived",
  "payload":{"name":"pain.001","batches":[{"batch-id":"B1",
  "transactions":[{"tx-id":"B1-T1","amount":100,"payment-type":"SCT"}]}]}}'
curl localhost:8710/tree/t1
```

[Getting started](docs/getting-started.md) walks through running the example and writing your own
first process.

## Documentation

| | |
|---|---|
| [Getting started](docs/getting-started.md) | Run the example, scaffold a project, write a transition |
| [Concepts](docs/concepts.md) | Trees, events, plans, effects, counters, artifacts |
| [SDK guide](docs/sdk-guide.md) | Writing a process in Clojure or Java, task by task |
| [Testing](docs/testing.md) | Harness, fakes, simulation, fault injection |
| [Operator guide](docs/operator-guide.md) | Inspecting, intervening, restarting |
| [Reference](docs/reference/) | Definition format, effect lifecycle, CLI, admin API |
| [Why](docs/intro.md) | The problem this solves and how it approaches it |

Further reading: [lessons for hand-rolling a smaller state machine](docs/hand-rolled-state-machine.md).

## The examples

`voucha.example.order` is the one to read first: an order and its line items, two levels, four
effects, written in Java (`java-src/example/OrderProfile.java` and `OrderHandlers.java`). Each
line reserves its stock; when every line has settled, the order either charges the customer and
ships, or releases what was reserved and is cancelled.

```mermaid
stateDiagram-v2
  direction TB
  state "Order" as Order {
    state "Order new" as ORDER_NEW
    [*] --> ORDER_NEW
    state "Order validating" as ORDER_VALIDATING
    state "Order reserving" as ORDER_RESERVING {
      state "Item" as Item {
        state "New" as ITEM_NEW
        [*] --> ITEM_NEW
        state "Reserving" as ITEM_RESERVING
        state "Reserved" as ITEM_RESERVED
        ITEM_RESERVED --> [*]
        state "Unavailable" as ITEM_UNAVAILABLE
        ITEM_UNAVAILABLE --> [*]
        ITEM_NEW --> ITEM_RESERVING : ItemReserveCommanded / inventory.reserve (guarded)
        ITEM_RESERVING --> ITEM_RESERVED : ItemReserved ^ItemSettled
        ITEM_RESERVING --> ITEM_UNAVAILABLE : ItemOutOfStock ^ItemSettled
      }
    }
    state "Order deciding" as ORDER_DECIDING
    state "Order charging" as ORDER_CHARGING {
      [*] --> CHARGE_CALLING
      state "Charge calling" as CHARGE_CALLING
      state "Charge retry wait" as CHARGE_RETRY_WAIT
      CHARGE_CALLING --> CHARGE_RETRY_WAIT : PaymentFailed
      CHARGE_RETRY_WAIT --> CHARGE_CALLING : ChargeRetry / payment.charge
    }
    state "Order shipping" as ORDER_SHIPPING
    state "Order releasing" as ORDER_RELEASING
    state "Order completed" as ORDER_COMPLETED
    ORDER_COMPLETED --> [*]
    state "Order cancelled" as ORDER_CANCELLED
    ORDER_CANCELLED --> [*]
    state "Order rejected" as ORDER_REJECTED
    ORDER_REJECTED --> [*]
    state "Order shipping failed" as ORDER_SHIPPING_FAILED
    ORDER_SHIPPING_FAILED --> [*]
    ORDER_NEW --> ORDER_VALIDATING : OrderPlaced
    ORDER_VALIDATING --> ORDER_RESERVING : OrderValid
    ORDER_VALIDATING --> ORDER_REJECTED : OrderRejected
    ORDER_RESERVING --> ORDER_DECIDING : ItemSettled (guarded)
    ORDER_DECIDING --> ORDER_CHARGING : OrderAllReserved / payment.charge
    ORDER_DECIDING --> ORDER_RELEASING : OrderShort / inventory.release
    CHARGE_CALLING --> ORDER_SHIPPING : PaymentCharged / shipping.dispatch
    ORDER_CHARGING --> ORDER_RELEASING : OrderCancelRequested / inventory.release
    CHARGE_RETRY_WAIT --> ORDER_RELEASING : ChargeGaveUp / inventory.release
    ORDER_SHIPPING --> ORDER_COMPLETED : OrderShipped
    ORDER_SHIPPING --> ORDER_SHIPPING_FAILED : ShippingFailed
    ORDER_RELEASING --> ORDER_CANCELLED : StockReleaseFailed
    ORDER_RELEASING --> ORDER_CANCELLED : StockReleased
  }
```

`voucha.profiles.file-batch-transaction` and `voucha.example.batch` are the full-size one, in
Clojure: a SEPA credit-transfer file as a debtor bank processes it, four levels deep, with
control-sum validation per batch, sanctions screening per transaction, and per payment attempt a
debtor-account debit, a send over SCT Inst or SCT, and a reversal if the rail rejects. Every term
in it is public ISO 20022 and EPC vocabulary. It is the fixture for most of the test suite.

Its state diagram, four levels of nested machines, is in [docs/diagrams/sepa.md](docs/diagrams/sepa.md).

Both diagrams are generated from the compiled definitions by `voucha graph --mermaid`; `--plantuml`
produces the same diagram as PlantUML.

## Status

Experimental. The kernel, compiler, dispatchers, SDKs and tooling
are implemented and have been comprehensively tested under crash, contention and fault injection,
and the design is believed to be sound.

It is an experiment, with a test suite and a simulator,
and there is no operating history. Expect interfaces to change. The persistence model is PostgreSQL only.
No release has been published to a Maven repository; depend on it as a git or local dependency.

## License

Apache License 2.0. See [LICENSE](LICENSE).

## Contact

Available at mikko@voucha.net
