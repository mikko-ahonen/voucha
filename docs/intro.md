# Building modern reliable systems

## Introduction

Modern business systems are complex and fragile. Most transactions within an organization need several
systems to interoperate, and increasingly the chain reaches services in another organization, over
networks nobody in the chain controls.

Historically, reliable systems were built on Transaction Processing (TP) monitors on mainframes. Their
great benefit was that a unit of work spanning several services committed or rolled back as one. The
machinery for that still exists -- XA and two-phase commit -- but the industry abandoned it: a
distributed transaction couples every participant's availability to every other's, and it cannot
enlist a third party you do not control. While the trade was made for good reasons, but what was lost in the
trade was never replaced.

What replaced it is **eventual consistency**: replicas converge once
updates stop, but it has weak guarantees for typical situtions. Business rules such as "every debit has a 
matching credit" hold at no particular moment, and every consumer of the data must be built around the
gap. As there are typically many consumers, including frontends, the consistency problem is multiplied.

The proposed remedy is the **saga**: a sequence of local transactions, each with a compensating action
that undoes it if a later step fails. Two facts undermine this. First, compensation often does not
exist -- money already sent, a message already delivered, a letter already posted. Second, sagas give
up isolation: between steps, every other reader sees the intermediate state and may act on it. Of the
ACID properties, a saga keeps durability and little else.

Transactional message queues can close some of the gap, but the popular ones optimize for throughput.
Kafka transactions, for example, make a group of writes and the consumer's offset commit atomic within
Kafka; but recipient's own processing cannot participate in the transaction. End-to-end transactions 
stop at the broker.

The result is that distributed failure modes which a TP monitor made impossible are reintroduced. They are
rare, and most organizations absorb them with manual reconciliation.

TP monitors also had limitations that contemporary requirements expose. Systems are more
interconnected than before, and external systems are on the critical path: European banks face new
requirements for online payments, and compliance checks may depend on third-party services. A call
into another organization has failure modes a mainframe never had to name. And modern systems must
still interoperate with legacy systems built around batch processing, which fits online processing
badly.

## A Modern Approach

A modern successor to the TP monitor cannot bring the external call back inside the transaction. What
it can do is make the *uncertainty* of that call a first-class, durable part of the system's state,
and resolve it by a declared policy, instead of writing the handling for each service.

The most important requirements for a modern equivalent:

* Business state changes exactly once, durably, in one local transaction, with a checkpoint that lets
  processing resume after any failure.
* An effect on an external system is recorded as an intent in that same transaction and executed
  afterwards. Its outcome -- including "unknown" -- is recorded and drives the next state change.
* The uncertain outcome is handled by a policy declared per effect: a retry-safe call is repeated
  under an idempotency key, a query-able one is asked about, anything else waits for a human.
  "Exactly once" is achieved for recorded state; for the external call the guarantee is
  at-least-once or at-most-once, made safe by idempotency.
* Ordering is preserved where it matters: per node, not globally.

Also needed, with lower weight:

* Temporary network failures are masked automatically.
* External systems are reached over queues, synchronous or asynchronous RPC (e.g. REST).
* Reachability, liveness and the routing of every outcome can be verified before deployment
  and this can be formally verified with external tools.
* Observability sufficient for operations and testing, including deterministic replay from the log.
* Versioned deployment: new versions of a state machine can be rolled out while old versions
  are still available.

One requirement can be dropped for typical business use: the performance of hyperscalers. Most systems
and processes in a corporation process thousands of transactions a second at most, often far fewer.

### How this differs from workflow engines

Durable-execution and workflow engines also give durable state and
retries. The differences are in what is declared rather than coded. Here the state machine is a
compiled artifact that can be verified; the handling of an uncertain external outcome is a policy
attached to the effect, not retry logic in the activity; and the model is hierarchical, with a
parent's completion defined as an aggregate over its children. That last point is what resolves the
batch-versus-online mismatch: a batch is simply a parent node whose children are the online
transactions, and one model serves both.

## How To Build It

Is it realistic to build a successor to systems battle-tested over decades? Three things make it
plausible.

The algorithms are known. The research and the textbooks that describe how TP monitors and database
engines work are available to anyone.

PostgreSQL supplies most of what a TP monitor had to build itself: the durable log, locking, recovery,
and -- through `SELECT ... FOR UPDATE SKIP LOCKED` -- a transactional work queue. Message formats with
bindings for every language take care of the rest. What remains is the state machine kernel, the
effect dispatcher and the compiler, and that core turns out to be small, because the architecture is
simple once the database does the hard part.

Reliability, not throughput, is the optimization target. The industry has optimized throughput partly
because the solutions are well known; most corporate workloads do not need them.

Independent deployment is the microservice promise worth keeping, and the platform keeps it by
versioning the deployed state machines rather than the services around them: a tree is pinned to the
artifact it started under, and a new version applies only to new trees.

Finally, hierarchical state machines become complex enough that formal verification pays for itself.
The compiler already rejects dead-end states and unrouted outcomes; open source model checkers can
take the exported model further.

## How Does It Work
