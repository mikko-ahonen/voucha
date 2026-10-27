# Design Spec: Transactional Hierarchical State Machine Execution Platform

## 1. Summary

This document defines a Java-first transactional execution platform for business processes expressed as compiled, version-pinned, hierarchical state machines.

The platform is a transactional execution VM for hierarchical business state machines. It executes one logical hierarchical state machine instance as an execution tree. Each node in the tree has identity, local state, local transitions, effects, retries, logs, and failure semantics. Parent and child states participate together in transition validity.

The runtime kernel is generic. It does not hard-code business concepts such as `File`, `Batch`, `Transaction`, `Operation`, or `Attempt`.

Instead, those concepts are provided by a standard process profile:

```text
File → Batch → Transaction → Operation → Attempt
```

This profile is the MVP proving ground and a first-class developer experience layer, but not a kernel-level assumption.

The platform provides:

* deterministic business decision logic;
* explicit hierarchical state transitions;
* transactional runtime-owned state mutation;
* durable external effects;
* durable store effects;
* real-time batch-chain execution;
* version-pinned replay;
* hierarchical failure-domain separation;
* operational inspection and restartability;
* reusable process profiles for common execution patterns.

The platform is not primarily a workflow engine. It is not a database. It is a database-backed transactional interpreter for compiled hierarchical state-machine artifacts.

## 2. Core Thesis

The central thesis is:

> Business processes should execute as explicit, deterministic, version-pinned, hierarchical state transitions, with all side effects modeled as durable, correlated, idempotent effects.

The hierarchy is not only a visualization or organizational aid. It is part of the correctness model.

A transition is valid only if it satisfies:

```text
local node state rules
+ hierarchical context rules
+ effect permissions
+ artifact version constraints
```

The runtime therefore does not merely ask:

```text
Can this node move from state X to state Y?
```

It asks:

```text
Can this node transition in the current execution tree context?
```

That context may include parent state, child state, sibling aggregate state, outstanding effects, terminality rules, failure policies, and completion policies.

## 3. Problem Statement

Large enterprise systems often combine:

* microservices for business logic;
* saga orchestration;
* workflow engines;
* batch schedulers;
* queue-based retry systems;
* ad hoc state tables;
* manual reconciliation logic;
* service-to-service coupling;
* implicit side effects;
* incomplete audit trails.

This creates systems that are difficult to reason about, test, replay, operate, and evolve safely.

Traditional mainframe and TP-monitor-era systems had stronger operational discipline around batch chains, restart points, checkpoints, return codes, job logs, and controlled execution. Modern distributed systems gained responsiveness, but often lost that explicit execution discipline.

This platform brings that discipline into real-time, event-driven execution through a generic hierarchical state-machine runtime plus reusable process profiles.

## 4. Positioning

The platform generalizes controlled business execution into real-time, event-driven, transactional hierarchical state-machine execution.

One important standard profile generalizes batch-chain processing:

```text
File → Batch → Transaction → Operation → Attempt
```

This profile preserves mainframe-style operational control:

```text
checkpoints
restartability
dependency chains
return codes
operator visibility
controlled side effects
audit trails
partial failure handling
```

while supporting modern execution patterns:

```text
continuous event ingestion
asynchronous external effects
callbacks
queue responses
external APIs
mainframe calls
database store effects
parallel child execution
real-time inspection
deterministic replay
```

The runtime itself remains domain-neutral.

## 5. Goals

The MVP should provide:

1. Generic Java-first hierarchical state-machine runtime.
2. Java SDK for defining node types, transitions, operations, effects, and store effects.
3. Compiled immutable execution artifacts.
4. Logical execution tree model.
5. Independently persisted state nodes.
6. Hierarchical context validation.
7. Deterministic Java operations.
8. Transactional runtime kernel.
9. Runtime-owned persistent state store.
10. Durable effect lifecycle.
11. Durable store-effect lifecycle.
12. Queue-based asynchronous effect adapter.
13. Event correlation system.
14. Process profile support.
15. Standard `FileBatchTransaction` profile.
16. Real-time batch-chain semantics as a profile-level capability.
17. Replay and audit support.
18. Local testing and debugging tools.
19. Developer-friendly syntax for transitions, external calls, and database writes.

## 6. Non-Goals for MVP

The MVP should not attempt to provide:

* custom storage engine;
* custom transaction manager;
* custom query language;
* distributed consensus;
* visual workflow designer;
* multi-language SDK;
* dynamic runtime DSL editing;
* general-purpose object database;
* distributed artifact registry;
* advanced migration planner;
* full multi-tenant isolation;
* pluggable persistence backends.

The MVP should prove the generic execution semantics and one strong standard profile.

## 7. Layered Architecture

The platform should be layered as follows:

```text
Layer 1: Runtime Kernel
  Generic execution tree runtime.

Layer 2: HSM Model
  Node types, local states, transitions, events, constraints,
  aggregation rules, effect permissions, and routing rules.

Layer 3: Process Profiles
  Reusable templates and conventions such as:
    FileBatchTransaction
    CaseTaskStep
    OrderLineFulfillment
    ClaimExposureEvaluation

Layer 4: Domain Implementation
  Customer-specific business processes, operations, effects,
  store effects, and read models.
```

The kernel must not depend on any specific process profile.

## 8. Conceptual Model

The platform has six primary concepts:

```text
1. Execution artifact
   Immutable compiled definition of a hierarchical machine.

2. Execution tree
   One logical hierarchical state-machine instance.

3. State node
   Identifiable node inside the execution tree.

4. Operation
   Pure deterministic Java decision/computation unit.

5. Effect
   Durable representation of external I/O.

6. Process profile
   Reusable node hierarchy, lifecycle templates, constraints,
   chain views, and operational conventions.
```

Example logical execution tree using the standard profile:

```text
FileNode F1
  BatchNode B1
    TransactionNode T1
      OperationNode O1
        AttemptNode A1
    TransactionNode T2
      OperationNode O2
        AttemptNode A2
```

This is one logical hierarchical state machine instance. It may be physically stored as many independently persisted nodes.

## 9. Generic Kernel Concepts

The kernel should only know about generic concepts:

```text
ExecutionTree
StateNode
NodeType
ParentChildRelation
Transition
Event
Operation
Effect
StoreEffect
AggregationRule
Constraint
Timeout
RetryPolicy
ReplayRecord
Artifact
```

The kernel should not know about:

```text
File
Batch
Transaction
OperationAttempt as a business-specific level
Claim
Order
Invoice
Settlement
Case
```

Those are profile or domain concepts.

## 10. Process Profiles

A process profile is a reusable package of hierarchical execution semantics.

A profile may define:

```text
node type hierarchy
allowed child node types
default local states
terminal states
default failure states
standard events
default transition templates
aggregation rules
chain-step mappings
retry policies
effect ownership rules
inspection labels
operator actions
reprocess policies
```

A profile is compiled into the execution artifact. Once compiled, its rules are enforced by the generic kernel as artifact rules.

Profiles are not interpreted as special cases by the kernel.

## 11. Standard MVP Profile: FileBatchTransaction

The MVP should ship with an opinionated standard profile:

```text
Profile: FileBatchTransaction

File
  Batch
    Transaction
      Operation
        Attempt
```

This profile provides a strong out-of-the-box model for file and batch-oriented enterprise processing.

It may include default lifecycle templates such as:

```text
File:
  RECEIVED
  PARSING
  PARSED
  BATCHES_CREATED
  COMPLETED
  FAILED

Batch:
  CREATED
  VALIDATING
  VALIDATED
  REJECTED
  ENRICHMENT_PENDING
  ENRICHED
  ENRICHMENT_STORING
  ENRICHMENT_STORED
  SUBMISSION_PENDING
  SUBMITTED
  COMPLETED
  PARTIALLY_COMPLETED
  FAILED

Transaction:
  CREATED
  VALIDATING
  VALIDATED
  ENRICHING
  ENRICHED
  POSTING
  POSTED
  REJECTED
  FAILED

Operation:
  CREATED
  WAITING_FOR_ATTEMPT
  WAITING_FOR_EFFECT
  COMPLETED
  FAILED
  CANCELLED

Attempt:
  CREATED
  DISPATCHING
  DISPATCHED
  ACKNOWLEDGED
  COMPLETED
  FAILED
  TIMED_OUT
```

These are profile-level defaults. They are not universal kernel states.

## 12. Why Batch and Transaction Are Not Kernel Concepts

`Batch` and `Transaction` are important but domain-shaped concepts.

Other users may define equivalent structures with different names:

```text
Case
  Task
    Step
      Attempt

Order
  LineItem
    Fulfillment
      Attempt

Claim
  Exposure
    Evaluation
      Payment

SettlementCycle
  NettingGroup
    Instruction
      PostingAttempt
```

If the runtime hard-codes `Batch` and `Transaction`, the platform becomes unnecessarily narrow.

Therefore:

> `Batch` and `Transaction` should be built into the first standard process profile, not into the runtime kernel.

This gives strong MVP DX without contaminating the generic execution model.

## 13. Logical Hierarchy vs Physical Persistence

The platform distinguishes logical hierarchy from physical persistence.

Logical model:

```text
one execution tree
one root process
one artifact
one hierarchical correctness model
```

Physical model:

```text
many state nodes
node-level state
node-level locks
node-level transition logs
node-level effects
node-level retries
```

The system is not a set of unrelated flat machines with parent IDs. It is a single logical hierarchical state machine represented by independently executable nodes.

The corrected design principle is:

> One logical hierarchical machine, many independently executable state nodes.

## 14. Why Hierarchy Is Intrinsic

The hierarchy is necessary because parent and child states have complex interrelationships.

Without a true hierarchical state machine, the runtime can enforce local transitions such as:

```text
Transaction.POSTING -> Transaction.POSTED
```

But it cannot cleanly enforce cross-level validity rules such as:

```text
A transaction cannot move to POSTING unless its batch is ENRICHED.

A batch cannot move to SUBMITTING unless all required transactions are VALIDATED or explicitly EXCLUDED.

A file cannot move to COMPLETED unless all batches are terminal.

An attempt cannot be retried if its parent operation is CANCELLED.

A child cannot emit completion if its parent is FAILED or CLOSED.

A parent cannot close while child effects are ACKNOWLEDGED but not COMPLETED.
```

These are execution validity constraints, not dashboard concerns.

Therefore:

> The hierarchy is not a visualization. It is an execution constraint system.

## 15. Hierarchical Transition Validity

A node transition is valid only if it satisfies both local and hierarchical rules.

The validation input is:

```text
tree context
+ target node state
+ triggering event
+ transition artifact
```

The tree context may include:

```text
ancestor states
descendant states
sibling aggregate states
outstanding effects
terminality rules
failure policies
completion policies
retry policies
manual intervention state
artifact constraints
```

Example in the standard profile:

```text
Transaction T1:
  ENRICHED -> READY_FOR_SUBMISSION
```

This transition may be valid only if:

```text
Batch B1 is ENRICHING or ENRICHED
File F1 is not CANCELLED
Transaction T1 has no outstanding mandatory failed operations
All required enrichment effects for T1 are completed
Batch-level enrichment policy allows partial completion
```

The runtime enforces these rules centrally.

## 16. Parent-Child State Constraints

The artifact should support parent-child constraints such as:

```text
allowed child states by parent state
allowed child transitions by parent state
allowed parent transitions by child aggregate state
allowed effect scopes by node state
cancellation propagation rules
completion aggregation rules
failure isolation rules
event bubbling rules
```

Example in the standard profile:

```text
Batch.SUBMITTED allows child Transaction states:
  POSTED
  POSTING
  FAILED
  EXCLUDED

Batch.COMPLETED allows child Transaction states:
  POSTED
  FAILED
  EXCLUDED

Batch.CANCELLED allows child Operation states:
  CANCELLED
  FAILED
  COMPLETED
```

These constraints are compiled into the artifact.

## 17. Aggregation Rules

Parent nodes may define aggregate conditions over child nodes.

Examples:

```text
Batch may transition to READY_FOR_SUBMISSION when:
  all required Transaction nodes are ENRICHED
  and failedTransactionCount <= failureThreshold

File may transition to COMPLETED when:
  all Batch nodes are terminal

Operation may transition to FAILED when:
  all allowed Attempt nodes are exhausted
```

Aggregation rules are not merely projections. They participate in transition validity.

## 18. Real-Time Batch Chain Semantics

Real-time batch-chain semantics are provided by the `FileBatchTransaction` profile.

Traditional batch chain:

```text
Step 1 completes
Step 2 starts
Step 3 starts
Step 4 fails
Operator restarts from Step 4
```

Platform version:

```text
state transition completes
effect is created
external acknowledgement arrives
node advances
child completions aggregate upward
failure is localized
retry/reprocess is state-aware
operator resumes from explicit state
```

A batch chain is no longer only a scheduled sequence of jobs. It becomes a durable execution tree that advances continuously as events, effects, acknowledgements, completions, and timeouts occur.

## 19. Batch Chain Is Profile-Level HSM Semantics

Batch-chain semantics are represented as part of the standard profile’s hierarchical artifact, not bolted on externally and not hard-coded into the kernel.

The chain view is a projection over the execution tree, but the chain rules are profile-level HSM rules.

Example chain step definition:

```text
Step: Enrichment
  node type: Batch
  active states:
    ENRICHMENT_PENDING
    ENRICHING

  complete when:
    all required Transaction.enrichmentState == ENRICHED

  failed when:
    permanentEnrichmentFailureCount > threshold

  restart policy:
    retry failed enrichment operations only
```

This lets the runtime provide operator-friendly chain views while preserving rigorous state-machine semantics.

## 20. Checkpoints and Restartability

Every committed node transition is a checkpoint.

A checkpoint includes:

```text
tree ID
node ID
from state
to state
triggering event
state patch
created effects
emitted events
artifact ID
timestamp
```

Restart does not mean rerunning the whole chain. It means resuming from the latest committed state of the execution tree.

Restart policy is state-aware:

```text
If validation completed, do not revalidate unless explicitly requested.

If an effect was acknowledged, do not resubmit; query or resume using the external request ID.

If a store effect completed, do not rewrite except through idempotent policy.

If a child node completed, do not rerun it unless reprocessing is explicitly modeled.
```

## 21. Runtime-Controlled Reprocessing

Reprocessing is modeled as explicit events and transitions, not manual table manipulation.

Examples from the standard profile:

```text
BatchReprocessRequested
TransactionRetryRequested
EffectReconciliationRequested
ManualCompletionProvided
OperationAttemptRetryRequested
```

Other profiles may define equivalent events with different names.

The artifact defines where these events are valid.

## 22. Operations

Operations are deterministic Java computation units.

They are:

```text
versioned
side-effect free
unit-testable
replayable
supplied with immutable input
forbidden from uncontrolled I/O
```

Operations may perform:

```text
computation
validation
decision logic
transformation
deterministic enrichment from supplied snapshots
```

Operations must not perform:

```text
database writes
HTTP calls
queue sends
mainframe calls
filesystem writes
thread creation
uncontrolled async work
direct current-time reads
random number generation
environment reads
```

Operations answer:

> Given this state, event, and immutable input, what should happen next?

They do not actually perform external work.

## 23. Operations vs Effects

There are two distinct responsibilities:

```text
1. Deciding that something should happen.
2. Actually making it happen.
```

Operations may do the first. They must not do the second.

For example, an operation or transition may decide:

```text
store enrichment data
submit batch to mainframe
emit BatchValidated
create timeout
```

But those become runtime commands:

```text
StatePatch
StoreEffectIntent
EffectIntent
InternalEvent
Timeout
```

The operation does not directly write a database or call an API.

## 24. Runtime-Owned Writes

Runtime-owned state writes are performed by the kernel, not by operations.

The kernel may write:

```text
execution_tree
state_node
node_transition_log
event_log
effect_instance
outbox
timeout_schedule
runtime-owned process records
```

This preserves replay safety and transaction clarity.

## 25. Store Effects

Database writes outside runtime-owned state are modeled as store effects.

Examples:

```text
write enrichment data
update projection table
write normalized records
write audit record to external schema
store large payload reference
write to external database
```

Developer syntax may look simple:

```java
ctx.plan()
    .store(EnrichmentStore.write(batchId, enrichmentResult))
    .await(EnrichmentStored.class)
    .build();
```

But runtime semantics are:

```text
create durable store effect
commit kernel transaction
store dispatcher performs database write
store dispatcher emits completion event
kernel consumes completion event
node transition advances if valid
```

## 26. Effects

Effects represent all external I/O.

Examples:

```text
HTTP call
mainframe call
queue request
queue response
external database write
enrichment store update
file storage operation
status polling call
manual intervention
```

Effects are not executed inside the kernel transaction.

A transition creates effect intents. Dispatchers execute effects after commit.

## 27. Effect Lifecycle

The MVP effect lifecycle should include acknowledgement as a distinct state.

```text
CREATED
  -> DISPATCHING
  -> DISPATCHED
  -> ACKNOWLEDGED
  -> COMPLETED

CREATED/DISPATCHING/DISPATCHED
  -> DISPATCH_FAILED

ACKNOWLEDGED
  -> COMPLETION_TIMED_OUT

ACKNOWLEDGED
  -> FAILED

Any non-terminal state
  -> CANCELLED
```

Definitions:

```text
CREATED:
  Durable effect intent exists.

DISPATCHING:
  Worker has claimed the effect.

DISPATCHED:
  External request was attempted or sent.

ACKNOWLEDGED:
  External system accepted the request and returned a durable identifier.

COMPLETED:
  External system completed the requested work.

FAILED:
  External system or adapter reported terminal failure.

TIMED_OUT:
  Effect did not complete within timeout policy.
```

Acknowledgement is critical for systems that return request IDs before final completion.

## 28. External Identifiers

External identifiers returned by effects must be durable.

Examples:

```text
mainframeRequestId
externalTransactionId
providerCorrelationId
ledgerPostingId
externalBatchId
caseNumber
queueMessageId
```

These identifiers must not remain hidden in adapters.

They belong in:

```text
effect metadata
effect acknowledgement event
effect completion event
runtime process state, if they are business facts
```

Operational identifiers primarily live in `effect_instance`. Business identifiers enter node state through valid transitions.

## 29. Retry Semantics

Retry behavior depends on effect state.

```text
No acknowledgement:
  dispatch may be retried with the same idempotency key.

Unknown outcome:
  adapter must use idempotency key, status query, or reconciliation.

Acknowledged:
  do not create duplicate request.
  resume or poll using external request ID.

Completed:
  do not re-execute.
```

For serious integrations, retry is not simply “call the same endpoint again.” The effect declaration should define dispatch retry, completion retry, timeout, and uncertainty policies.

## 30. Event Model

The platform supports three categories of events.

### External Input Events

```text
FileReceived
ApiRequestReceived
QueueMessageReceived
ManualRetryRequested
```

### Internal State Events

```text
BatchValidated
BatchRejected
TransactionCompleted
OperationFailed
```

### Effect Events

```text
EffectDispatched
EffectAcknowledged
EffectCompleted
EffectFailed
EffectTimedOut
```

Event names above are examples. Profiles and domain artifacts define the concrete event types.

Events are routed deterministically using tree ID, node ID, effect instance ID, correlation key, external request ID, or other declared correlation rules.

## 31. Hierarchical Event Routing

Events may be routed by scope.

```text
local:
  event consumed by target node

upward:
  child event bubbles to parent

downward:
  parent creates or commands child work

sideways:
  sibling coordination through parent or correlation
```

The artifact defines allowed routing paths.

Example from the standard profile:

```text
AttemptCompleted
  routes to Operation

OperationCompleted
  bubbles to Transaction

TransactionCompleted
  bubbles to Batch

BatchCompleted
  bubbles to File
```

Routing is not ad hoc. It is compiled into the execution artifact.

## 32. Failure Domain Separation

Failures do not cross layers implicitly.

Examples from the standard profile:

```text
AttemptFailed
  may cause OperationRetryScheduled

OperationPermanentlyFailed
  may cause TransactionOperationFailed

TransactionBusinessRejected
  may affect BatchPartialCompletion

BatchPartiallyCompleted
  may affect FileCompletedWithErrors
```

Each parent decides through explicit transitions how to react to child failures.

Other profiles may define different failure semantics.

## 33. Versioning

All execution is version pinned.

Versioned items include:

```text
state-machine artifact
profile version
node type definitions
transition logic
operation implementation
effect declaration
store-effect declaration
read query version
schema version
hierarchical constraints
aggregation rules
event routing rules
```

Each execution tree stores its artifact ID.

Existing trees continue using their pinned artifact unless explicitly migrated.

## 34. Compiled Artifact

The compiler emits an immutable hierarchical execution artifact.

Input:

```text
profile definitions
node type definitions
state definitions
transition handlers
operation declarations
effect declarations
store-effect declarations
event declarations
hierarchical constraints
aggregation rules
routing rules
chain step definitions
read model declarations
```

Output:

```text
ArtifactManifest
ProfileSpec
NodeTypeSpec
LocalStateSpec
TransitionSpec
HierarchySpec
ContextConstraintSpec
AggregationRuleSpec
OperationSpec
EffectSpec
StoreEffectSpec
EventRoutingSpec
ChainViewSpec
ReadDependencySpec
```

The artifact should be content-addressed.

```text
artifact_id = sha256(all compiled specs)
```

## 35. Compiler Validation

The compiler should detect:

```text
unknown profile references
unknown node types
unknown states
duplicate transitions
ambiguous event routes
unreachable states
invalid parent-child state combinations
parent terminal state allowing non-terminal mandatory children
child transition allowed under invalid parent state
parent transition missing child aggregation rule
missing failure propagation policy
missing operation version
missing effect version
missing idempotency key
missing correlation key
invalid effect completion mapping
store effect missing adapter
effect emitted where not permitted
invalid chain step definition
invalid timeout policy
```

Compiler errors should be specific and actionable.

Example:

```text
Batch.COMPLETED allows child Transaction.POSTING,
but Transaction.POSTING has outstanding effect transitions.

Either:
  - disallow Batch.COMPLETED while children are POSTING,
  - mark POSTING as terminal under this parent state,
  - or define a cancellation/completion aggregation rule.
```

The compiler can produce this error because `Batch` and `Transaction` are profile node types compiled into the artifact, not because the kernel hard-codes them.

## 36. Java Developer Model

Developers write explicit transition handlers, operations, effects, and store effects.

The Java syntax should be simple:

```java
ctx.plan()
    .state("SUBMISSION_PENDING")
    .call(Mainframe.submitBatch(request))
    .await(MainframeBatchAcknowledged.class)
    .timeoutAfter(Duration.ofMinutes(15))
    .build();
```

But this creates durable runtime commands, not immediate I/O.

## 37. Java Profile Definition Sketch

A profile may be declared in Java or through a profile builder.

Example:

```java
public final class FileBatchTransactionProfile implements ProcessProfile {

    @Override
    public void define(ProfileBuilder p) {
        p.profile("file-batch-transaction", "v1")

            .nodeType("File")
                .mayContain("Batch")

            .nodeType("Batch")
                .mayContain("Transaction")

            .nodeType("Transaction")
                .mayContain("Operation")

            .nodeType("Operation")
                .mayContain("Attempt")

            .nodeType("Attempt")

            .chainView("BatchChain")
                .step("Validate").nodeType("Batch")
                .step("Enrich").nodeType("Batch")
                .step("Submit").nodeType("Batch")
                .step("Reconcile").nodeType("Batch")
                .step("Complete").nodeType("Batch");
    }
}
```

This profile becomes part of the compiled artifact.

## 38. Java Transition Example

```java
@Transition(from = "ENRICHED", on = BatchReadyForSubmission.class)
public TransitionPlan submit(
    BatchContext ctx,
    BatchReadyForSubmission event
) {
    var request = MainframeSubmitRequest.from(
        ctx.batchId(),
        ctx.enrichmentRef(),
        ctx.validationSummary()
    );

    return ctx.plan()
        .state("SUBMISSION_PENDING")
        .call(Mainframe.submitBatch(request))
        .await(MainframeBatchAcknowledged.class)
        .timeoutAfter(Duration.ofMinutes(15))
        .build();
}
```

`Mainframe.submitBatch(request)` does not perform I/O. It creates an effect intent.

## 39. Java Acknowledgement Example

```java
@Transition(from = "SUBMISSION_PENDING", on = MainframeBatchAcknowledged.class)
public TransitionPlan acknowledged(
    BatchContext ctx,
    MainframeBatchAcknowledged event
) {
    return ctx.plan()
        .state("SUBMITTED")
        .patch(batch -> batch.withMainframeRequestId(event.requestId()))
        .build();
}
```

## 40. Java Completion Example

```java
@Transition(from = "SUBMITTED", on = MainframeBatchCompleted.class)
public TransitionPlan completed(
    BatchContext ctx,
    MainframeBatchCompleted event
) {
    return ctx.plan()
        .state("COMPLETED")
        .patch(batch -> batch.withExternalBatchId(event.externalBatchId()))
        .emit(new BatchCompleted(ctx.batchId()))
        .build();
}
```

## 41. Java Store Effect Example

```java
@Transition(from = "ENRICHED", on = BatchEnriched.class)
public TransitionPlan storeEnrichment(
    BatchContext ctx,
    BatchEnriched event
) {
    return ctx.plan()
        .state("ENRICHMENT_STORING")
        .store(EnrichmentStore.write(ctx.batchId(), event.enrichmentRef()))
        .await(EnrichmentStored.class)
        .build();
}
```

`.store(...)` creates a durable store effect. It does not directly write a database during the transition.

## 42. Developer Command Model

The MVP command API should include:

```text
state(...)
patch(...)
emit(...)
call(...)
store(...)
await(...)
timeoutAfter(...)
```

Meaning:

```text
state(...)        target local node state
patch(...)        mutate runtime-owned node data
emit(...)         create internal event
call(...)         create external effect intent
store(...)        create database/storage effect intent
await(...)        declare expected event
timeoutAfter(...) create timeout policy
```

## 43. Database-Backed, Not Database-Replacing

The platform is built on a mature database.

The platform owns:

```text
execution semantics
transition validity
hierarchical context validation
runtime-owned mutation path
effect lifecycle
event routing
retries
timeouts
artifact pinning
replay
```

The database owns:

```text
durable storage
transactions
locking
indexes
constraints
query execution
crash recovery
backup/restore
replication
```

The platform must not become a database.

## 44. Persistence Model

The MVP should use tables that reflect the generic execution-tree model.

Recommended tables:

```text
execution_artifact
execution_tree
state_node
node_transition_log
event_log
effect_instance
effect_attempt
outbox
timeout_schedule
runtime_record
effect_write_log
```

Profile-specific concepts should not become universal kernel tables.

Avoid universal tables such as:

```text
batch_instance
transaction_instance
operation_instance
```

Instead, use generic `state_node` rows with profile-defined node types.

## 45. execution_tree Table

```sql
CREATE TABLE execution_tree (
    tree_id TEXT PRIMARY KEY,
    artifact_id TEXT NOT NULL,
    profile_name TEXT NULL,
    profile_version TEXT NULL,
    root_node_id TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

## 46. state_node Table

```sql
CREATE TABLE state_node (
    tree_id TEXT NOT NULL,
    node_id TEXT NOT NULL,
    parent_node_id TEXT NULL,
    node_type TEXT NOT NULL,
    local_state TEXT NOT NULL,
    local_data JSONB NOT NULL,
    lock_version BIGINT NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tree_id, node_id)
);

CREATE INDEX ix_state_node_parent
ON state_node(tree_id, parent_node_id);

CREATE INDEX ix_state_node_type_state
ON state_node(node_type, local_state);
```

## 47. node_transition_log Table

```sql
CREATE TABLE node_transition_log (
    transition_id TEXT PRIMARY KEY,
    tree_id TEXT NOT NULL,
    node_id TEXT NOT NULL,
    artifact_id TEXT NOT NULL,
    triggering_event_id TEXT NOT NULL,
    from_state TEXT NOT NULL,
    to_state TEXT NOT NULL,
    handler_name TEXT NOT NULL,
    hierarchical_context_hash TEXT NULL,
    operation_inputs_hash TEXT NULL,
    operation_outputs JSONB NULL,
    state_patch JSONB NOT NULL,
    emitted_events JSONB NOT NULL,
    created_effects JSONB NOT NULL,
    created_store_effects JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX ix_node_transition_log_node
ON node_transition_log(tree_id, node_id, created_at);
```

## 48. event_log Table

```sql
CREATE TABLE event_log (
    event_id TEXT PRIMARY KEY,
    tree_id TEXT NULL,
    target_node_id TEXT NULL,
    event_type TEXT NOT NULL,
    artifact_id TEXT NULL,
    correlation_key TEXT NULL,
    causation_id TEXT NULL,
    payload JSONB NOT NULL,
    status TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at TIMESTAMPTZ NULL
);

CREATE INDEX ix_event_log_target
ON event_log(tree_id, target_node_id);

CREATE INDEX ix_event_log_correlation
ON event_log(correlation_key);
```

## 49. effect_instance Table

```sql
CREATE TABLE effect_instance (
    effect_instance_id TEXT PRIMARY KEY,
    tree_id TEXT NOT NULL,
    owner_node_id TEXT NOT NULL,
    effect_name TEXT NOT NULL,
    effect_version TEXT NOT NULL,
    artifact_id TEXT NOT NULL,
    status TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    correlation_key TEXT NOT NULL,
    external_request_id TEXT NULL,
    external_transaction_id TEXT NULL,
    external_correlation_id TEXT NULL,
    external_resource_id TEXT NULL,
    request_payload JSONB NOT NULL,
    request_payload_hash TEXT NOT NULL,
    ack_payload JSONB NULL,
    completion_payload JSONB NULL,
    failure_payload JSONB NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NULL,
    timeout_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX ux_effect_idempotency
ON effect_instance(effect_name, effect_version, idempotency_key);

CREATE INDEX ix_effect_owner
ON effect_instance(tree_id, owner_node_id);

CREATE INDEX ix_effect_status_next_attempt
ON effect_instance(status, next_attempt_at);

CREATE INDEX ix_effect_external_request
ON effect_instance(external_request_id);
```

## 50. runtime_record Table

Profile or domain-specific runtime records should use a generic extension table rather than kernel-specific batch tables.

```sql
CREATE TABLE runtime_record (
    tree_id TEXT NOT NULL,
    node_id TEXT NOT NULL,
    record_type TEXT NOT NULL,
    record_key TEXT NOT NULL,
    record_version TEXT NOT NULL,
    payload JSONB NOT NULL,
    payload_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tree_id, node_id, record_type, record_key, record_version)
);
```

Examples in the standard profile:

```text
record_type = validation_result
record_type = enrichment_result
record_type = reconciliation_result
```

This avoids hard-coding `batch_validation_result` or `batch_enrichment_result` into the kernel.

A deployment may still create profile-optimized tables later, but they should be profile/storage adapters, not core runtime requirements.

## 51. outbox Table

```sql
CREATE TABLE outbox (
    outbox_id TEXT PRIMARY KEY,
    tree_id TEXT NULL,
    node_id TEXT NULL,
    type TEXT NOT NULL,
    payload JSONB NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    dispatched_at TIMESTAMPTZ NULL
);

CREATE INDEX ix_outbox_status_created
ON outbox(status, created_at);
```

## 52. Transaction Execution Semantics

The kernel transaction is the atomic unit of deterministic execution.

Inside one database transaction, the kernel may:

```text
load target node
load required tree context
verify artifact ID
resolve event route
validate local transition
validate hierarchical context constraints
resolve operation inputs
execute deterministic code
validate transition plan
apply node state patch
persist node transition log
persist internal events
persist effect intents
persist store-effect intents
persist timeout records
persist outbox records
commit
```

The kernel transaction must not:

```text
call external APIs
write external databases
publish queues directly
block on mainframe calls
perform uncontrolled async execution
```

## 53. Hierarchical Context Loading

For a transition, the runtime may load:

```text
target node
ancestor nodes
selected child nodes
selected sibling aggregates
outstanding effects for node or subtree
terminality markers
aggregation counters
```

The artifact defines what context is required for each transition. The runtime should avoid loading the full tree unnecessarily.

## 54. Concurrency Control

State nodes use optimistic locking.

```sql
UPDATE state_node
SET local_state = ?,
    local_data = ?,
    lock_version = lock_version + 1,
    updated_at = now()
WHERE tree_id = ?
  AND node_id = ?
  AND lock_version = ?;
```

Node-level locking allows parallel progress inside one logical execution tree.

If a hierarchical transition depends on parent or aggregate state, the runtime must also lock or validate the relevant context version.

## 55. Parent and Child Consistency

The runtime should support different consistency levels for parent-child relationships.

### Strong Consistency

Required when parent transition correctness depends immediately on child state.

Example:

```text
A parent cannot move to READY_FOR_SUBMISSION until all required children are ENRICHED.
```

### Eventual Projection

Allowed for operational dashboards.

Example:

```text
progress count for completed child nodes
```

### Event-Driven Parent Update

Child emits event; parent consumes event and updates authoritative aggregate state.

Example:

```text
ChildCompleted
  -> Parent updates completedCount
  -> Parent transitions when threshold reached
```

## 56. Chain View

A chain view is a profile-defined projection over the execution tree.

Example from `FileBatchTransaction`:

```text
Batch B123

[✓] Receive file
[✓] Parse file
[✓] Validate batch
[~] Enrich records
    completed: 7500
    failed: 10
    pending: 2478
[ ] Store enrichment
[ ] Submit to mainframe
[ ] Reconcile
[ ] Complete
```

This view is not a separate execution model. It is derived from HSM semantics, node states, effect states, transition logs, and aggregation rules.

Other profiles may define different chain views.

## 57. Replay

Replay reconstructs execution using:

```text
artifact version
profile version
execution tree
node transition logs
recorded events
operation inputs
operation outputs
hierarchical context hash
state patches
effect metadata
read snapshots
```

Replay never re-executes effects or store effects.

Replay modes:

```text
Audit replay:
  reconstruct what happened from logs.

Deterministic replay:
  re-run deterministic operations and compare outputs.

Hierarchical replay:
  reconstruct how parent-child state constraints affected decisions.

Investigation replay:
  explain why a transition was or was not valid.
```

## 58. Determinism Enforcement

The MVP should enforce determinism through:

```text
restricted SDK interfaces
compiler validation
architecture tests
static dependency scanning
runtime recording
replay tests
```

Operations and transitions should not directly depend on:

```text
DataSource
EntityManager
JdbcTemplate
RestTemplate
WebClient
HttpClient
ExecutorService
Thread
Random
SecureRandom
FileWriter
System.getenv
Instant.now directly
UUID.randomUUID directly
```

Allowed alternatives:

```text
ctx.plan().call(...)
ctx.plan().store(...)
ctx.plan().patch(...)
ctx.plan().emit(...)
ctx.facts().transactionTime()
ctx.facts().ids().next()
```

## 59. Developer Experience

The MVP DX should optimize for:

```text
easy to define
hard to misuse
easy to test
easy to inspect
easy to replay
```

Required MVP DX features:

```text
Java SDK
profile system
standard FileBatchTransaction profile
compiler
test harness
fake effects
fake store effects
local runtime mode
CLI inspect/history/replay
graph export
chain view
example batch application
clear compiler errors
```

## 60. CLI Commands

```bash
voucha init
voucha compile
voucha dev
voucha send-event
voucha inspect
voucha history
voucha replay
voucha graph
voucha chain
voucha profiles
```

`voucha profiles` lists available process profiles.

`voucha chain` displays a profile-defined chain view over the execution tree.

## 61. Local Runtime

`voucha dev` starts:

```text
runtime kernel
local database
in-memory event queue
fake effect dispatcher
fake store dispatcher
admin API
CLI endpoint
```

It should support simulation of:

```text
external acknowledgement
external completion
effect failure
effect timeout
store completion
manual intervention
retry
reprocess
```

## 62. Test Harness

Example hierarchical constraint test:

```java
@Test
void transactionCannotPostWhenParentBatchNotEnriched() {
    MachineTestHarness.forArtifact(BatchArtifact.class)
        .givenTree(tree -> tree
            .node("F1", "File").state("PROCESSING")
            .child("F1", "B1", "Batch").state("VALIDATING")
            .child("B1", "T1", "Transaction").state("ENRICHED"))
        .whenEvent("T1", new TransactionReadyForPosting("T1"))
        .expectRejectedTransition("Parent Batch is not ENRICHED");
}
```

Example effect test:

```java
@Test
void enrichedBatchCreatesMainframeEffect() {
    MachineTestHarness.forArtifact(BatchArtifact.class)
        .givenTree(tree -> tree
            .node("B1", "Batch").state("ENRICHED"))
        .whenEvent("B1", new BatchReadyForSubmission("B1"))
        .expectState("B1", "SUBMISSION_PENDING")
        .expectEffect("mainframe.submitBatch:v1")
        .expectAwait(MainframeBatchAcknowledged.class);
}
```

## 63. Observability

The runtime should expose:

```text
tree state
node state
node type
profile name/version
allowed next events
blocked transitions
hierarchical constraint failures
transition history
event history
effect history
effect attempts
outstanding effects
external request IDs
retry counts
timeouts
artifact ID
operation input/output hash
profile chain progress
```

The system should answer:

```text
Why is this node stuck?
Which parent condition blocks it?
Which child states prevent parent completion?
Which effects are outstanding?
Which external ID was returned?
Which artifact version governed this transition?
Which profile rule applied?
```

## 64. MVP Deployment Shape

MVP deployment:

```text
one runtime service
one PostgreSQL database
one or more identical runtime nodes
one or more dispatcher workers
same artifact deployed across nodes
```

Runtime nodes may be horizontally scaled if they share the database and use DB-backed locking/claiming.

## 65. Core Invariants

The implementation must preserve these invariants:

```text
No node transition without a triggering event.
No node transition without artifact validation.
No node transition without local state validation.
No node transition without hierarchical context validation.
No parent transition unless child aggregation rules are satisfied.
No runtime-owned state change without node_transition_log entry.
No effect without owner node.
No effect without idempotency key.
No callback/completion without correlation.
No external I/O inside kernel transaction.
No operation replay that executes effects.
No direct external mutation of state_node.
No child completion that violates parent state constraints.
No kernel logic that special-cases Batch or Transaction.
No kernel table that assumes a specific process profile.
```

## 66. MVP Build Plan

Recommended implementation order:

```text
1. PostgreSQL schema migrations
2. execution_tree and state_node repositories
3. node transition logging
4. Java SDK annotations and command API
5. profile definition API
6. standard FileBatchTransaction profile
7. compiler skeleton
8. hierarchical artifact manifest
9. event ingestion and routing
10. local transition validation
11. hierarchical context validation
12. transactional kernel
13. effect_instance creation
14. outbox creation
15. effect dispatcher
16. acknowledgement/completion event flow
17. store-effect dispatcher
18. chain-view projection API
19. reference batch application
20. test harness
21. CLI inspect/history/chain/profiles
22. replay v1
23. determinism linting
```

## 67. Reference Batch Example

The reference app should use the standard `FileBatchTransaction` profile and demonstrate:

```text
file received
file parsed
batch created
batch validation
transaction child creation
transaction validation
batch-level enrichment
transaction-level enrichment
enrichment store effect
mainframe submit effect
acknowledgement with external request ID
completion with external batch ID
parent-child transition constraints
partial completion
retryable dispatch failure
timeout
manual reprocess
inspection
replay
chain view
```

This example proves the standard profile, not a hard-coded kernel.

## 68. Open Questions

The MVP should explicitly track:

```text
How expressive should hierarchical constraints be in v1?
Should constraints be Java guards, declarative specs, or both?
How are aggregation counters maintained strongly without excessive locking?
How are large child sets queried efficiently?
How much tree context should be captured in transition logs?
Should state patches be JSON patches or typed object replacement?
How are artifact migrations represented for existing trees?
How are poison events handled?
How are uncertain external outcomes reconciled?
Should store effects and external effects share one table?
How strict should determinism checks be in MVP?
How are manual interventions authorized and audited?
How should profile versions evolve independently from domain artifacts?
Should profiles be packaged as Java libraries, artifact modules, or both?
```

## 69. Final Definition

The platform executes a single logical hierarchical state machine instance represented as an execution tree.

Each node in the tree has:

```text
identity
node type
local state
local data
local transitions
effects
store effects
timeouts
transition log
failure semantics
retry semantics
```

The tree as a whole has:

```text
artifact version
optional process profile
hierarchical constraints
parent-child validity rules
aggregation rules
routing rules
replayable execution history
```

The runtime kernel is generic. It executes compiled hierarchical artifacts. It does not know what a batch or transaction is.

The standard MVP profile provides:

```text
File → Batch → Transaction → Operation → Attempt
```

as an opinionated, reusable execution model for real-time batch-chain processing.

The strongest concise statement is:

> Parent and child states are part of the same correctness boundary, even when they are physically stored and locked separately.

And the platform identity is:

> A Java-first transactional execution VM for hierarchical business state machines, combining TP-monitor-style transactional control, mainframe-style restartability, deterministic replay, and modern event-driven effect orchestration through a generic kernel and reusable process profiles.

