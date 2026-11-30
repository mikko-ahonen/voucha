# Proving Hierarchical Business Processes from Their Executable Handlers: A Transactional State Runtime with a Generated Inductive Invariant

Mikko Ahonen, voucha (mikko@voucha.net)

Draft 16/11/2026

## Abstract

Coordinating a business process across autonomous services is difficult. The services commit their local state independently, messages are delayed, the outcome of an external operation can remain unknown after a timeout or a crash. Distributed ACID transactions would require cooperation from multiple systems and they are typically not used in business systems. Sagas and durable workflows place the correctness obligations on application-specific retry and compensation logic [42].

In this research, we built a runtime that keeps the process state of a business process in one durable hierarchical state machine. Input event is processed within a database transaction. There is one checkpoint which records durably the intents for the necessary external operations. These operations are run after the commit, independently of the transaction, and each outcome is reported as an event. If the outcome does not arrive, it is recorded as unknown, not as a failure. The next step is controlled by the declared policy: a retry, a status query, an operator's decision, or a timeout event that the definition handles.

Each transition is defined as a plan. A plan is a short list of operations, such as setting a field, requesting an external call, emitting an event or creating a child. The plan is represented as data. In Clojure, the plan is created directly. In Java, the plan is written using an annotated method.

In both cases, the runtime executes the plan. From the same plan, the tooling generates three artifacts for validation. The first is a P model. The P checker runs it many times, each time in a random order of events and outcomes, and checks the properties on every run. The second is a TLA+ specification. TLC enumerates every process state that one scenario can reach and checks the properties in each of them. The third is a typed, abstracted TLA+ specification, which Apalache uses to prove that the properties hold for every tree size.

The proof rests on an invariant, a condition on the process state that holds at the start and that every step preserves. Apalache validates the invariant through three checks: the initial check (the initial process state satisfies the invariant), the step check (a step from any process state that satisfies the invariant reaches a process state that satisfies it), and the implication check (the invariant implies the defined properties). When the three checks pass, the properties hold for every tree size. The invariant is derived from the process definition by a generator.

There are two invented examples: a payment batch file process in Clojure and an order process in Java. The step check starts from every process state with at most two nodes, two queued events and two effect instances, and shows that every step from such a state preserves the invariant. Larger process states are not covered. A transition that occurs only in a larger tree, such as one on a node four levels deep, is therefore not exercised, and covering it requires additional tooling for exhaustive validation.

On both examples, the three checks pass for every transition that occurs within those sizes. A fact the generated invariant cannot state would have to be a predicate written by the author -- a lemma. The invented examples did not need lemmas. The properties required by the framework are proven: no event is rejected, no child is in a node state its parent forbids, and no tree goes quiet before finishing.

Declared business properties can be proven as well. In the examples, a payment never succeeds without its debit, a transaction is never paid twice, an order never ships unpaid, and an order is never charged twice while a request may still be acted on. For the order, the three checks were also run from process states of three nodes, an order with two items. They pass, and this exercises the properties that relate two items of one order.

Third example is travel booking scenario, from *BPMN 2.0 by Example*. It is a saga with the client in the loop, compensation and two retry limits. The invariant generator was not tuned to this example. The step check is run separately for each transition of a definition. The travel booking has 59 transitions. The step check passes on 51 of them. Five occur only in larger process states than those covered, or wait on a rule that is written but not yet rerun. The step check found three failures, all on one case, which the generated invariant cannot yet see across a retry cycle. In the runtime, a node handles its events in the order they arrived. Once a reservation has handled the booking command of the next retry cycle, a cancel command from the previous cycle can therefore no longer be waiting in its queue. The generated invariant cannot yet express this. The step check therefore starts from such a process state, which the runtime can never reach, and fails.

When the step check fails, Apalache prints a process state that satisfies the invariant but has a successor that does not. Such a process state is a counterexample to induction. The rules of the generated invariant were derived from more than thirty such counterexamples. Each one exposed a guarantee of the runtime that the invariant lacked, and each guarantee is now derived from the definition. Stating these guarantees needs a history the runtime does not keep: for each node, the order in which it first entered each of its machine states, and for its events, the order in which they were queued. The typed specification carries this history for the proof alone. The step check also found a defect in our own encoding of this history. The encoding limited the history to the number of nodes covered, so most transitions were never exercised. All results in this paper are from runs after the fix.

The induction also found a defect no simulated or enumerated run had reached: an operator's cancel while a charge was in flight. A conformance suite runs the same event sequences through the runtime and the model. A differential test runs the same orders through the Java methods and the plans extracted from them. We report the measurements: the process state counts TLC visits, where enumeration stops, what a proof step costs, and where Apalache's solver stops. We position the runtime against artifact-centric business process management, supervisory control, verified reconcilers, transactional serverless functions, model-to-code systems and inductive invariant inference.

Translation is not proven to preserve the semantics of every handler. PostgreSQL transaction and locking behaviour is also excluded from the verification, as is external participant behaviour beyond what is recorded.

Keywords: hierarchical state machines; transactional orchestration; system-of-systems; intents; uncertain outcomes; model checking; TLA+; P; Apalache; inductive invariants; business process verification.

## 1. Introduction

A business transaction that crosses service boundaries is seldom a single database transaction. An order system records an order, reserves stock, requests a payment and dispatches fulfilment. The payment provider and the warehouse commit their own states independently. When the network fails, the orchestrator does not know whether a request was acted on. If it retries blindly, the effect may happen twice. If it treats a timeout as a failure, its next decision may be wrong.

Distributed transactions make the participants commit together, and they need the cooperation of every participant, which a third party does not give. Sagas and durable workflows let each participant commit alone and place the correctness obligations in application code: the retries, the compensations and the handling of answers that never come [42]. Research on transactional workflows and stateful functions has produced alternatives based on coordinated execution, among them Apiary, Beldi, Styx, RTSFaaS, Orleans transactions and DBOS [1–8]. These systems either assume that all participants share transactional infrastructure, or they separate the correctness of workflows from the atomicity of external effects.

In this research, we built a runtime that keeps a business process in one durable hierarchical state machine and leaves the external systems independent. Each event is processed in one database transaction. The calls the process makes to other systems are recorded in the same transaction and made after it commits, and an answer that does not arrive is recorded as unknown. The behaviour of each transition is written as a short program. The same program is executed by the runtime and translated into formal models: a P model, a TLA+ specification for exhaustive checking, and a typed specification on which an inductive invariant, generated from the process definition, is checked. The measurements say where each check stops.

Section 2 defines the vocabulary and the semantics. Section 3 describes how a process is specified, section 4 how a specification becomes an executable artifact, section 5 how it is verified, and section 6 how the runtime executes it. Section 7 states the claims and their boundaries. Sections 8 to 13 cover related research, measurements, the evaluation still to do, threats to validity, discussion and the conclusion.

## 2. Semantics

This section defines the terms the rest of the paper uses, and the rules by which a process moves. The rules are what the verification checks (section 5) and what the runtime implements (section 6).

### 2.1 Nodes, events, effects and the process state

The runtime keeps a process instance as a **tree** of **nodes**. Each node has a type, and every node but the root has a parent. A node type declares its **machine states**, the states drawn in its state diagram. A node is in exactly one of its type's machine states at a time, and that is its **node state**. The node states of every node, the queued events and the live effects together form the **process state**. The committed process state after a transition is a **checkpoint**.

An **event** is a message addressed to one node. It has a name, a payload and a source node, and a flag that marks it as an **auto request**. An auto request asks a node to take an **auto transition**, which fires without an external event as soon as its guards pass. An **effect** is a request to an external system. All external systems the process calls are **participants**. A transition that requests an effect creates an **effect instance**, with an owner node, a specification and a status. The status is created, dispatched, completed, failed or cancelled, and in the models also lost. The durable record of a requested effect is an **intent**.

The process state has four parts: the nodes with their node states and data, the queue of events, the effect instances, and a flag that records a rejection.

### 2.2 Actions

Three kinds of action change the process state:

1. *Process an event.* The first queued event for the target node is taken, in receipt order. If the type and node state of the target have a transition on that event, and the guards for the transition pass, the plan is executed. The node moves to the target state with the plan's data. The plan's children are created in their types' initial machine state. If the new node state is terminal, the node's live effects are cancelled. The effects the plan has defined are created. The events the plan emitted are routed and queued. An auto request is queued for the node, and for each new child, if its node state has an auto transition whose guards pass. If no transition exists for the event, the event is dropped. In this case, the rejection flag is set, unless the node state ignores the event or the route declares the unsatisfied case ignorable. If a transition exists but its guards fail, the event is refused, with the same flag rule.
2. *Process an auto request.* The node's first auto transition whose guards pass is taken, as above. If none pass, the request is dropped and nothing is flagged.
3. *Move an effect.* A created effect is dispatched. If its specification has a dispatch event, that event is queued. A live effect completes and queues its completion event, or fails and queues its failure event.

Events for one node are processed in the order they were received. Events for different nodes are processed in any order relative to each other. Every action is one atomic step.

### 2.3 Framework properties

The framework guarantees the following properties:

- S1, no rejection. The rejection flag is never set.
- S2, hierarchical admissibility. Every node is in a node state its parent's current node state allows.
- S3, no dead tree. A tree with no queued event and no live effect has a terminal root. We call such a tree **quiescent**.
- S4. A terminal node never moves.
- L1. The tree finishes, under weak fairness of every action.

All of these five properties hold or fail for every specification. Business requirements, such as the absence of a double charge or the completeness of a settlement, are declared per specification (section 3.3) and checked alongside the framework properties.

## 3. Specifying a process

A process is specified as a **definition**, with a plan for every transition and a set of business properties. Three example specifications are described at the end of the section.

### 3.1 The definition

A definition declares a process, including the node types. For each type it lists the machine states, which of them are initial and terminal, the counters, the machine states its children may be in under each parent machine state, and the events each machine state ignores. It declares the transitions. A **transition** moves a node from one machine state to another on one event, if its **guards** hold. A guard is a condition on the node state of the parent or an ancestor, on a counter, on whether the counters cover every child, or on whether the node has outstanding effects. The definition declares **routing**, which sends an event from one node type to an ancestor type. It declares the **effect specifications**. An effect specification names an external call and the events that report the dispatch, completion, failure and timeout of that event. An effect specification also declares the policy by which an unknown outcome is settled: retry-safe, query or manual (section 6.3).

### 3.2 Plans

Every transition has a **plan**. A plan is a list of operations over the node's data and the event's payload. An operation sets or increments a field, requests an effect, awaits its outcome, emits an event, creates a child, loops over a collection, or branches. In Clojure, plan is data, and the runtime can interpret it directly. In Java, the plan is written as an annotated method, and section 4 describes how the method is converted into the same data.

### 3.3 Business properties

A definition can add additonal properties in the `:invariants` section. The properties are written in the plan IR's expression language. They range over the nodes, with their types, node states, parents, subtrees and data, and over the effects, with their names, owners and statuses. The compiler inlines named predicates.

In our work, we found that properties split into two classes. A **provable** property ranges over the tree, the effects and scalar fields with quantifiers. A **checkable** property involves a count, a sum or a collection field. The second is that cardinality is stated as pair quantifiers, that is, at most one, exactly one, or none. Cardinality is among the costly encodings for the solver, and every property the examples need has the pair form.

SEPA declares five additional properties, all provable. The order declares four, of which one is checkable, the total charged is the sum of the lines. The travel booking declares five, all provable.

The property "one charge request per order" (in the order processing example), ranges over every charge effect the provider may have acted on, which means every charge not cancelled before dispatch and not definitely failed. The example retries a refused charge under a new key. A request that timed out here may have succeeded there, so it still counts, and a retry after it is the violation. Whether the provider honoured the idempotency key is the adapter's contract, outside the runtime's record.

### 3.4 The examples

The platform has been verified and measured on three projects:

*Payment batch file processing.* The example is based on public payment batch file formats used by banks and SEPA instant payment specifications. The batch file may contain one or more batches, and each batch may contain one or more transactions. A `File` of payment batches is received and is written to permanent storage. The file creates a `Batch` for each batch. Each batch validates its transactions against a control sum and a count, creates a `Transaction` per transaction, screens them, and pays them. A transaction that passes screening creates an `Attempt`. The attempt debits an account and submits an instant or a standard credit transfer. If the transfer is rejected, the attempt reverses the debit. The process has four levels. Each parent keeps **counters** of its children by node state, here screened, paid and failed. Child events are routed to the batch. Each parent machine state has a rule that says which machine states its children may be in. The handlers are Clojure plans.

*Order fulfilment.* The example is a typical order fulfilment process encountered e.g. in web stores. An `Order` creates an `Item` per line. It reserves stock through a warehouse adapter. It charges the customer through a payment adapter, with an idempotency key, a credit limit and a status query. It ships through a carrier adapter. A cancellation releases stock. The handlers are Java methods, read by the extractor. The adapters write real rows to example tables.

*Travel booking.* Based on Object Management Group (OMG) example project of event sub-processes and compensation, chapter 9 of *BPMN 2.0 by Example* (2010). The example has been transcribed directly task by task. A `Trip` receives a request for a flight and a hotel room, searches, and offers alternatives. The client has 24 hours to select one or cancel, and then 24 hours to provide a card. The two `Reservation` children book with their providers, and the trip charges the card. If a booking is rejected or the card is declined, the trip reverses what was booked, updates the client record, and retries. Each phase retries up to its limit. After the limit, the client is notified. The client's replies are modelled as effects answered by callbacks, with the 24 hours as completion timeouts. Bookings and the charge use the query policy. The definition declares five business properties, all provable. The process has two levels, which is a different shape from the other two examples, and the scenario was written by someone else. The transcription had to decide three things the scenario leaves open. An empty request is cancelled at once. A failed record update or notification lets the process go on. A booking in flight is awaited and not interrupted. The handlers are implemented in Clojure.

## 4. From specification to executable artifact

The definition and its plans are compiled into the artifact the runtime executes and the models are generated from.

### 4.1 Plan, IR and bytecode

A plan says what a transition does. It is a list of operations with their conditions left in, so one plan covers every input the transition can receive. The IR is the plan written as data. The runtime executes the IR, the compiler checks it, and the model generators translate it.

In Clojure, the author writes the IR directly. In Java, the author writes the plan as an annotated method, and the Java compiler turns the method into bytecode as it does any method. The bytecode is not the IR. When run, it produces the plan for one input, with the conditions already decided, and that is not enough to list every event a transition can emit or to translate each branch into a model. The extractor therefore reads the method's source and produces the IR, with the conditions left in. The runtime executes that IR. The bytecode is run only in the differential test, which checks that the method and its extracted plan agree.

The extractor reads source with JavaParser. It accepts the plan builder calls, the reads of node data and payload through a small value library, literals, locals, arithmetic, ternaries, map construction, an `if` whose branches return, a for-each loop that extends the plan or sums, and private helpers, which it inlines. Every handler of the order example is read this way. A method marked `code = true` is kept as code. There is no second implementation of a plan.

### 4.2 Compiler checks and the artifact

By default, a method outside the allowed subset fails the compilation. It is possible to mark the method as code, in which case the runtime then runs it as Java, and the models abstract it to the definition. From each plan, the compiler derives emitted events, the effects it requests, the children it creates and the commands it sends them. If the plan disagrees with the transition's declaration, the compiler rejects it. The compiled definition is the **artifact**. A tree is pinned to the artifact it started under. The grammar of the subset is in the definition reference of the repository. Appendix A summarises it and shows one transition in every form the tooling produces.

## 5. Verification

The verification checks the semantics of section 2 over a specification, through three generated models and a generated inductive invariant.

### 5.1 What the models abstract

Events may arrive in any order. The definition says which events are permissible in the present node state, and all orderings are explored by the model verifications, including the loss of an outcome event. It is not possible to prove that every transport-level failure mode is modelled.

The resolution policies of section 6.3 are part of the runtime, and the models are independent of them. An outstanding effect produces one outcome event, which may be a completion, a failure, a dispatch acknowledgement or a timeout. The event may arrive in any order with other events, or it may never arrive. Based on this, we can verify the behaviour of the process under any outcome, but we cannot infer and validate whether a policy resolves correctly against a particular participant. Modelling the policies as process steps is a potential area for future research.

Weak fairness lets a model prove termination only if an action that stays enabled is eventually taken. It does not make an uncooperative participant respond, and it does not resolve an ambiguous real effect. TLC's results hold for the instance checked: the file given, the number of children, the bound on repeated emits, and whether loss is enabled. Section 5.3 goes beyond an instance.

The definitions of the framework properties in section 2.3 are printed from the generator. They are not reconstructed by hand.

### 5.2 Generated artifacts

The tooling generates three artifacts from the IR.

The *P model* [29] is a machine that holds the tree, the queue and the effects, with the definition's tables. Plans are translated exactly, over dynamic values. The payload of the first event drives the tree's shape. The P checker runs the model many times, each time in a random order of events and outcomes.

The *TLA+ specification for TLC* is the action system of section 2 over dynamic values. Plans are operators, and loops are recursive operators. TLC visits every reachable process state of the instance, deduplicated, and reports the exact count. If the author declares which children are alike, TLC identifies process states that differ only by a permutation of them. For that, node ids are pairs, collections are sets, and the queue is receipt-ordered without numbering.

The *typed TLA+ specification for Apalache* is described in section 5.3.

### 5.3 The typed specification and the inductive invariant

TLC checks one instance. A property that holds for every tree size needs an inductive invariant. An inductive invariant is true of the initial process state, is preserved by every step, and implies the property.

The typed specification is a simplified model of the process, with only what the proof reads. Node ids are integers, allocated in order. A node carries only the scalar fields of its type's declared data schema, and a payload only the scalar fields of its event's schema. Collections are dropped.

Two places need a collection and get a substitute. Where a plan creates one child per record of a collection, the specification creates some number of children, chosen by the checker up to a bound, and gives each an arbitrary record of the scalars its schema declares. A count or a sum over a collection becomes an arbitrary integer. The simplified model therefore admits every behaviour of the real one and more, so a property proven of it holds for every input.

The definition is also specialised per transition. Each transition is an action of its own, with its states, guards, destination and emits written as literals, so no table is looked up with a symbolic value. The specialisation keeps a step cheap for the solver (section 9.3).

The invariant has three parts: well-formedness, the properties, and lemmas.

**Well-formedness** is derived from the definition. It says what the runtime guarantees of any process state. Its rules fall into four groups.

The first group is structural.

- Children are of the types their parent's transitions create. The parent is in the creating transition's target state, or in one reachable from it.
- A queued event is one its target's type handles. Its sender is the target itself, its parent, a descendant, or nothing. A sender of nothing means the first event, or an effect's outcome matched to an effect the target owns in that status. The sender is in the emitting transition's target state or beyond it.
- An auto request names an auto transition, and a node has at most one auto request.
- A command sent only at creation is the first event its fresh child sees.
- Each node accepts its queued events in order from its current node state. The rule is simulated as a fold over the queue, with the destination table as literal cases. A queued system needs this rule for the step check to close. It holds of a definition only when every event the runtime queues finds a transition or a declared ignore wherever it may arrive, which the kernel does not enforce. The compiler checks it: a creation command the child's initial state does not take is an error, and an outcome or a self-emitted event that may arrive after an earlier queued event moved the node to a state that neither handles nor ignores it is a warning, as is an effect requested while an earlier instance may still be pending.
- An outcome event carries its effect instance. Of the instances of one specification a node requested, only the last can be pending.
- A live effect's owner is in a node state where it awaits the effect. These are the machine states reachable from the requesting transition without passing an outcome event. A node in such a node state has one pending effect.
- A node whose auto transition is enabled has something queued. A node in a machine state entered only by transitions that emit to the node itself has that event queued. A fresh child has its creation command queued.
- A node that is not terminal has an event queued, or a live effect somewhere on its line of ancestors and descendants. The rule is the inductive form of S3.

The second group is derived from the definition's graph. One rule says what a counters-cover guard guarantees of the children after it fires. The guarantee holds in every parent machine state that every path from the children's creation reaches only through the guarded transition, or through one of a group of them. The other rule says what a fallback state means, when the fallback is entered because such a guard failed.

The third group concerns effect instances.

- An outcome is queued at most once per instance.
- A consumed outcome places its owner after the transition that took it.
- A cancelled effect belongs to a terminal owner.
- A pending effect's owner is in one of its awaiting states.
- A self-emitted event that only an outcome produces has that outcome consumed, and the event is not queued behind a pending outcome.

The fourth group needs history. Each node of the typed specification carries the node state it came from. For each machine state of its type, it also carries the rank at which it first entered that machine state, or none if it never did. The runtime does not keep these variables. The proof may read them. With them, five more rules can be stated.

- The fallback rule is stated per entry.
- Every visited machine state after the first was entered from a visited machine state of lower rank. The history is therefore one walk from the initial machine state, and the current node state is reachable from each visited machine state.
- A queued event's source visited both ends of a transition that emits it.
- A child in a machine state only a command reaches has a parent that visited the target of a transition issuing that command.
- Once a cover-guarded auto transition has fired, for a target nothing else enters first, the children are in the counted states or past them. The same holds for everything they queued after an auto request, or that survived the parent consuming one. The rule follows because a node consumes its queue in order, and an auto request is appended at the node's own transitions.

The last rules say when an event was queued relative to the node's own moves. The per-machine-state simulation of the queue cannot say this.

Plans that branch or loop need three more rules:

- A machine state entered by a plan that requests an effect in one branch and tells the node something in the other holds one branch's products, and never both.
- A node awaits an effect only in machine states every entry into which requests it unconditionally.
- A child created inside a loop over a collection is not assumed present, because the collection may be empty.

**The properties** are S1 to S3 and the definition's provable business properties (section 3.3). **Lemmas** are the application's own facts, given as a TLA+ predicate.

Apalache runs three checks: 
(1) The initial process state satisfies the invariant. 
(2) One step from any process state that satisfies it reaches a process state that satisfies it. 
(3) The invariant implies the properties.

When a step breaks the invariant, Apalache prints the process state it broke from. Such a process state shows either a runtime guarantee the invariant lacks, which the generator should derive, or an application fact, which the author states as a lemma. Every rule above was derived from one counterexample of the first kind. Section 9.3 counts them.

### 5.4 Evidence of translation fidelity, and its limits

Three kinds of evidence exist for validating the translation fidelity:

(1) A conformance suite runs random event sequences through the runtime and through a reference model. It checks that they agree on every process state, and that they accept and reject the same plans.
(2) A differential test runs the same orders through the Java methods and through the plans extracted from them, against the real adapters.
(3) Fault-injection tests plant a defect in a definition, such as a missing ignore rule or a wrong counter, and check that the P checker and TLC find it and print the trace. Compiler mutation tests check that every validation rejects what it should.

The evidence covers the tested cases, but it is not a theorem that every execution of every permitted program is preserved.

The statement we would want is a forward simulation from runtime process states c to model process states alpha(c), with stuttering: c --e--> c' implies alpha(c) --e or stutter--> alpha(c'). Proving it for the subset is future development area.

Checking it systematically, by validating committed runtime traces against the model is another area for future research. Today, the compiler, the runtime primitives, event serialisation, database isolation, locks and adapter contracts are considered trusted computing base, as in related compiler and trace-validation work [31, 32].

The step check on the travel booking's typed specification also found a defect in the translation tooling. The generated step passed the plan's result to the commit as an argument. Apalache copies an argument into each place it is used, and each copy of the plan drew its own arbitrary values. One copy could take one branch of the plan and another copy the other branch. The result was a step that produced neither branch's outcome, which no plan can do. The fix binds the plan's result once. It also removed a several-fold copy of every plan from the solver's input. The copies only added behaviours, so the earlier proofs stand. The step check therefore finds defects in the tooling as well as in a definition: a counterexample to induction can point at the translation, not only at the invariant.

### 5.5 The outside world's events

An operator's cancel and a caller's command are examples of events that are not produced from within the model. The simulator and the TLC specification inject each such event once per node, from every state that handles it. The checks therefore cover an operator's cancel arriving at every point where it would change the process. The current version of the P model does not inject them, but they are included in the state counts of section 9.1.

### 5.6 Checking business properties

The business properties of section 3.3 are checked at every level. The compiler validates every name against the definition and derives each property's class. The simulator evaluates the properties on every world it explores. The runtime oracle evaluates them over every tree's rows. A violation names the property and the node it fails for. The P model asserts the properties after every step, and the TLC specification checks them as invariants, in both classes. The provable ones join the typed specification's properties, so the induction proves them (section 9.3).

Each example has a test that its own property catches a planted defect the framework properties cannot see. An attempt that reports its debit done without requesting it is found by the simulator on the first world that pays it, and by TLC and the P checker. The first evaluation also found a divergence the conformance suite had never compared. The reference model cancelled a terminal node's completed effects along with the live ones, and the runtime does not.

## 6. Operation

The runtime implements the semantics of section 2 over a database.

### 6.1 One event, one transaction

Take a checkpoint S, an event e, and the intents I requested by the plan. The runtime computes delta(S, e) = (S', I) in one database transaction. The new checkpoint and the intents are written in the same commit. The pattern is the transactional outbox [43], applied to a state machine. A rejected event is rolled back. This provides atomicity at the checkpoint-and-intent boundary of the runtime, but does not make any guarantees over external systems. The runtime relies on the correctness of database transaction and lock behaviour.

The runtime guarantees that events for one node are processed in the order they were received. Events for different nodes are processed in any order relative to each other. Processing one event is one atomic step, and the step ends with one checkpoint.

### 6.2 Dispatch and participants

An intent is dispatched after the commit. If the process crashes between the commit and the dispatch, the intent remains in the database, and a dispatcher sends it after the restart. If the process crashes after the dispatch and before the outcome is stored, the external effect may have been applied. The runtime records such a case as unknown, and the effect's declared policy resolves it (section 6.3). If the effect declares a completion timeout, the runtime fires the timeout event when it elapses, and the definition says how the node handles that event.

All external systems that the process calls are **participants**. Participants accept **requests**. The outcome of a request may be success, failure, a transport-level duplicate, a delay, or the result may be unknown to the caller. A participant may also emit events on its own, and the definition can accept them as inputs.

### 6.3 Resolving unknown outcomes

An effect specification declares how the runtime settles an intent with unknown outcome. Under the **retry-safe** policy, the runtime re-sends the request under the same **idempotency key**. This policy should be used if the participant may safely replay requests. Under the **query** policy, the runtime queries the participant for the status of the operation. Under the **manual** policy, the runtime parks the node and operator must resolve the situation. The operator's resolution is handled as an event that includes the identity of the operator. It is recorded as a seperate human override, instead of faking the success of remote effect occurred. Industrial effect-resolution platforms have similar rules [38].

An unresolved charge is recorded as possibly applied. Depending on the declared policy, the runtime repeats the operation under its idempotency key, queries the provider, or parks the node for an operator. The handler then accepts a conclusive outcome event and moves on.

### 6.4 What the checkpoint is authoritative for

The state machine has representation authority, because its checkpoint is the canonical durable record of what the business knows about the system of systems. The state machine also has decision authority, because it decides which intents to authorise in response to the current node state and event. However, it does not have effect authority over the participants. A payment provider or a warehouse changes its own external system state. It may reject an intent, and it may act on its own. The checkpoint therefore need not equal a snapshot of the external systems at any point in time. The checkpoint is the committed knowledge, including the unknowns.

The distinction matters for claims of global consistency. The checkpoint is serialised under one database transaction. An external effect may have happened before its confirmation was observed. While the runtime's decisions are serialisable, this does not imply a serialisable physical history across all the participants.

## 7. Claims and their boundaries

| Claim | Boundary | Evidence today |
|---|---|---|
| One event is one atomic checkpoint with its intents | The runtime's own transaction; not a multi-system commit | Runtime tests, database fault tests, crash drills |
| An unknown outcome is not read as failure by the runtime; a declared policy or timeout decides | Runtime policies; the models abstract them to outcome events | Effect lifecycle and stranded-effect tests; lost outcomes in the models |
| The models are the handlers | Plans in the declared subset; code handlers are abstracted | Conformance suite, Java differential test, fault-injection tests |
| S1–S3 hold of the instance | The instance checked, bounds and fairness stated | TLC process state counts, section 9 |
| S1–S3 hold for every size | Under the abstraction of 5.3, and relative to the bounded shapes the step check starts from | Order and SEPA at bounds of two, every transition the bound can hold, and the order with two items at three nodes: all three checks pass, no lemmas; the travel booking on 51 of 59 transitions, three cross-cycle cases open, section 9.3 |
| Business properties | The provable class, under the same abstraction and bounds; the checkable class by the simulator, the models and the oracle only | Order and SEPA: proven with the framework's properties; the travel booking's five on every transition the step check closes, section 3.3 |

Compiler is not proven to preserve the meaning of every source code construct. PostgreSQL commit and locking behaviour is not validated. External participant behavior is not modelled or proven beyond the event records.

## 8. Relation to existing research

### 8.1 Distributed ACID, transactional workflows and stateful actors

DBOS argues for stronger correctness guarantees in data-oriented workflows and examines physical backout against sagas [1]. Apiary co-locates function execution with the DBMS [2]. Beldi composes transactional serverless functions with independent state ownership [3]. Transactional StateFun and Styx execute multi-function serialisable transactions on dataflows [4–6]. RTSFaaS uses leases and RDMA to cut coordination cost [7]. Transparent transactions across heterogeneous microservices explore stronger distributed commit semantics [8]. Orleans transactional actors, their antecedent and SmSa address ACID across actors and cross-actor state dependencies [9–11]. Chainspace commits atomically among independently replicated shards [12]. The runtime described here locks and commits none of the participants' databases.

### 8.2 Durable state machines and messaging

Reliable State Machines are durable message-driven state machines with fault transparency [13]. DARQ/CReSt gives atomic receive, process and send steps [14]. Both are precedents for local atomic transitions with reliable messages. Transactional State Machines in shared-memory formal methods address nested transactions and serialisability among concurrent processes [15], which is a different problem.

### 8.3 Business process state and supervisory control

Guard–Stage–Milestone business artifacts define hierarchical, parallel business lifecycles with atomic incorporation of external events [16, 17]. Statechart-based workflow modelling examined termination, confluence and determinism [18]. POETS puts future obligations and observed economic transfers into enterprise state [19]. BEST enacts processes from event streams and tables [20].

Supervisory control theory formalises control of asynchronous, partly uncontrollable behaviour [21]. It has been extended to uncertain business processes [22], partially observable service composition [23, 24] and orchestration synthesis [25]. Recent work covers delayed observation of events and states [26, 27]. Against this body of work, a central event-driven supervisor is not new. The runtime does not synthesise a supervisor. It executes a declared one and checks it.

### 8.4 Verified reconcilers and executable models

Anvil verifies liveness of Rust cloud reconcilers that react to an independently changing environment [28]. P was designed for model checking asynchronous communicating state machines [29]. Here P is a generated target and not the authored language. LLFSMs-to-TLA+ translates executable finite-state models to specifications [30]. PGo derives runnable Go and TLA+ from a formal design [31]. TraceLink links traces of implementations to verified designs [32].

What distinguishes our work from these is the combination. Two checking backends and a proof backend are derived from restricted executable business code. They run over a transactional hierarchy with external intents that may stay unresolved. The inductive invariant is generated.

The generated invariant places the work beside inductive invariant inference for distributed protocols. There the invariant is found by search. Property-directed reachability generalises from counterexamples to induction [45, 47]. Ivy keeps the search interactive and the logic decidable [46]. I4 generalises an invariant found on a small instance [48]. Quantified separators [49] and SWISS [50] search spaces of first-order formulas. DistAI and DuoAI learn candidates from simulated traces and repair them against the solver [51, 52]. Endive does the same for TLA+, with a grammar of candidate conjuncts and Apalache as the oracle [53]. Kondo observes that most of a protocol's inductive invariant is regular, in that it concerns message history and ownership. Kondo generates that part from the protocol's structure and leaves the protocol-specific part to the author [54].

Our generator is of Kondo's kind. It is a fixed schema of what this runtime guarantees of a queued hierarchical state machine, instantiated from the definition's graph. The application's part is a lemma predicate, which both of the first examples leave empty. The schema is what makes the difference from the learners. A runtime with one queue discipline, one hierarchy and one effect lifecycle admits rules about the order of a node's queue, and about what an auto request says of the past. A generic learner would not propose such rules. A counterexample extends the schema once, for every definition, and not the invariant of one protocol. The cost is also Kondo's. The schema is specific to the runtime's semantics, and a definition that needs a rule outside it needs a lemma. Apalache [55] is the step oracle in both.

### 8.5 External-effect boundaries and industrial baselines

Work on tool-call anomalies separates observed outcomes from actual external effects [33]. Cordon stages effectful tool actions as semantic transactions [34]. Temporal, AWS Step Functions, Azure Durable Functions and Kubernetes controllers are the industrial baselines for durable orchestration, external callbacks and reconciliation [35–37, 44]. Anlyon's effect-resolution rules document replay under a retry key, read-back, unknown outcomes and manual settlement [38]. The Digital Twin Consortium's 2026 framework integrates synchronised state, decision, orchestration and actuation [41]. None of these is the verifier described here. Each weakens a claim that any single orchestration mechanism is new on its own.

## 9. Measurements

All runs were made on one development host with 8 cores and 30 GB of memory, in October and November 2026, on the repository's examples. The commands in the repository's testing guide reproduce the numbers.

### 9.1 Exhaustive checking (TLC)

| Instance | Distinct process states | Time | Note |
|---|---|---|---|
| Order, one line, no loss | 219 | seconds | all visited, S1–S3 hold, an operator's cancel injected at every point where it would change the process |
| SEPA, one batch, one transaction | 179,153 | 1 min 19 s | S1–S3 hold, with the operator's cancel injected; 166,353 before the definition's last ignore rules, 88,671 without the cancel |
| SEPA, one batch, two transactions | > 11.9 million, unfinished | stopped at 20 min | 6.4 million in 50 min before the ignore rules; with and without symmetry |

Enumeration stops between one and two transactions per batch. Four levels of hierarchy, with effects at the leaves and events routed up, multiply the orders in which the events can be processed. Declaring the two items of an order alike halves the order instance's count. The same declaration did not bring the two-transaction SEPA instance within reach, because once attempts exist the transactions' records differ by more than their ids.

### 9.2 Fault injection

The test suite plants four defects.

1. The rule by which a failed transaction ignores a later pay command is removed. The batch's command then becomes a rejection. TLC finds the process state and prints the trace to it. The P checker finds it in one of its random runs.
2. A handler never emits its retry decision, which strands a transaction. The simulator finds the dead tree.
3. A handler reports a debit done without requesting it. The simulator, TLC and the P checker each find a business property violated, on the first world that pays.
4. The order example's earlier cancel design releases stock while a charge is in flight. Once the simulator injects the operator's cancel, it finds the late charge's event rejected.

Four is a small number, and the set should grow (RQ2).

### 9.3 The induction (Apalache)

| Step | Encoding | Result |
|---|---|---|
| One symbolic step, SEPA | tables as operators | 279 s |
| One symbolic step, SEPA | tables as constants | out of memory |
| One symbolic step, SEPA | specialised per transition | 25 s |
| SEPA, three checks, with five business properties | bounds 2,2,2, no lemmas | hold: 39 s, 32 min, 50 s |
| Order, three checks, with three business properties | bounds 2,2,2, no lemmas | hold: 21 s, 8 min, 27 s |
| SEPA step check | bounds 3,3,3, 5 GB heap | solver out of memory under 14 GB after 29 min, 26 conjuncts verified |
| SEPA step check | bounds 3,3,3, 10 GB heap | counterexample after 68 min: a three-node shape the bound-two invariant admitted |
| SEPA, initial check and implication | bounds 3,3,3, 8 GB heap, 28 GB cap | hold: 36 s, 72 s |
| SEPA step check, transitions 30 to 59 | bounds 3,3,3, 8 GB heap, 28 GB cap | holds: 3 h |
| SEPA step check, transitions 0 to 29 | bounds 3,3,3, 8 GB heap, 28 GB cap | counterexamples after 4 h and 11 h: two more three-node shapes, each now a rule |
| SEPA, three checks, with the three history rules | bounds 3,3,3, 8 GB heap, 28 GB cap | hold: 39 s; 15 h and 3 h 21 min for the two halves of the step; 5 min |
| SEPA step, the transition the halves missed (60 of 0 to 60) | bounds 3,3,3 | disabled: an Attempt sits at depth four, so every Attempt transition is vacuous at three nodes |
| Travel booking, initial check and implication | bounds 2,2,2 | hold |
| Travel booking, step | bounds 2,2,2 | holds in 1 h 9 min, on the sixth run; the five runs before it found a counterexample each, in 7 to 36 min: three generator gaps, one translation defect, one abstraction artefact |

**Correction of 4 November 2026.** The correction qualifies every proof row above. The starting process state of the step check was drawn with Apalache's `Gen(NodeBound)`. `Gen` bounds every collection inside the value it generates, including each node's visited set. The history rules therefore held only for histories of at most `NodeBound` machine states. Under the one-walk rule of 2 November, a node more than `NodeBound - 1` hops from its initial machine state had no representable starting process state. When the order was rerun at bounds 2, one transition at a time, the step check exercised only the three transitions out of the first two machine states and reported the other 27 disabled. The earlier rule had let a self-loop stand in for a predecessor, which is why the SEPA bounds-3 runs reached deeper under the same cap.

The history is now a rank per machine state over the type's whole set of them, and a constructor draws it instead of `Gen`. A per-node counter gives the next rank. A cardinality in its place doubled the solver's time and ran it to 18 GB. The rules are literal per type and machine state. The rows above were measured under the capped encoding. The claims of sections 7 and 13 rest on the table below. Each rerun is one transition per solver process, with the invariant checked after the step only.

| Check | Bounds | Result |
|---|---|---|
| Order, initial check / implication | 2,2,2 | hold: 55 s, 76 s |
| Order, step, 24 transitions pass, 3 disabled, 3 vacuous | 2,2,2 | holds: 1 h 24 min of solving, 2 to 7 min per transition; the vacuous are the operator's cancels (outside events are not injected into the typed specification yet), the disabled Refuse, the lost move without loss, and the dispatch move |
| SEPA, initial check / implication | 2,2,2 | hold: 1 min 55 s, 6 min 36 s |
| SEPA, step, 17 transitions pass, 5 disabled, 39 vacuous | 2,2,2 | holds: 6 h 18 min of solving, 10 to 38 min per transition, under 5 GB; the vacuous are every Transaction and Attempt transition and the Batch transitions on events only a Transaction emits, which two nodes cannot hold and the queue skips from the transition table |
| Travel booking, with lost outcomes, initial check / implication | 2,2,2 | hold: 3 min 42 s, 6 min 9 s |
| Travel booking, with lost outcomes, step | 2,2,2 | 44 transitions pass (28 h 39 min of solving, median 30 min), 10 disabled by the effects bound of two, of which 7 pass at a bound of five (6 h 40 min), one is the dispatch move, and two fail on a reservation that visited its cancelling state with no cancel effect, a rule written but not yet rerun; 2 vacuous; 3 fail, all the stale command of the previous retry cycle (the frontier, below); a fourth failure, a lost charge without a timeout, was closed by a rule and passed on rerun |
| Order with two items pinned, three checks | 3,3,3 | hold: 57 s, 1 min 49 s; 19 transitions pass in 4 h 12 min, 11 disabled by the shape, the bound or outside events; the pair properties over items are exercised |
| SEPA four-node shape with an attempt, first Attempt transition | 4,3,3 | holds in 6 h 13 min at 12.4 GB; at that cost the shape's 44 transitions are some eleven days, so the four- and five-node shapes, and with them the pair property over attempts, are not reached under this encoding |

The cost of a transition is now the cost of the starting process state. The solver's first query for SEPA has to satisfy the whole invariant over any history. Under the first corrected encoding that query took about 24 min, before the step was considered. Under the capped encoding it took seconds. The difference measures how little the capped encoding was checking. A per-node counter in place of a cardinality in the history rules halved the time. Checking the invariant after the step only brought the implication to under 7 min.

**The order of events, and the frontier.** The travel booking's retry cycles need history that the first-entry ranks do not carry. Two counterexamples at this point were a reservation cancelled without a completed booking, and a search still live on the other branch's path. Two rules close them. A machine state entered only by an effect's outcome implies the effect with that outcome. A live effect's owner cannot be on the path the other branch's self-emit opens.

Two further counterexamples were stale events of the previous cycle. One was a cancel command still queued to a reservation that had since consumed the next cycle's booking command. Another was a release notice still queued behind a booked notice. The runtime cannot reach these process states, because each node consumes its events in order.

The specification now carries that order. A global clock counts the commits and the outcomes. Each queued event is stamped when queued. Each node carries the stamp of the event it consumed last and the clock of its last transition. Four local rules follow.

- Nothing queued for a node is older than what the node consumed last.
- The queue's order agrees with the stamps.
- An event a node queued is no later than the node's last transition. An event as late as that was queued by the transition the node took last.
- Whatever a node's last transition always queues, for itself, for the ancestor it routes to, or for each child, is still queued with that stamp, or the target has consumed something at least as late.

Two walk rules joined them. The previous node state lies ahead of every visited machine state but the one just entered. The machine states that every path from a visited machine state to the current node state must pass are visited. The second rule is restricted to the machine states other rules read, because the full set of pairs ran the solver past an hour on the implication alone. The rules closed the booked-notice case and the closings after a cancellation.

Three cases remain, and they are one case. A cancel command of the previous cycle is still queued to a reservation that has consumed the next cycle's booking command. The stamps are consistent with that process state, because the evidence against it runs through consumed events whose stamps the process state no longer holds. Counting would close the case: how often each node took each edge, how many commands each child consumed, and the graph fact that every return to booking passes reversal. The case is the frontier of the generated invariant as it stands. The other route is the one-time parametric proof of section 12, where in-order consumption is a theorem about the runtime and not a stamp carried in the process state.

The bounds are the sizes of the arbitrary process state the step check starts from: nodes, queued events, effects. The first version of the typed specification carried the nested collections of the data and exhausted an 8 GB heap at the first step. The abstraction of section 5.3 and the specialisation made a step cost seconds.

The derived rules come from some twenty counterexamples to induction at bounds of two, on SEPA and on the order example, and from three more at bounds of three (below). Every counterexample was a process state the runtime cannot produce, and every one became a rule derived from the definition, which the generator produces for any definition. The rules are the structural rules of section 5.3, the two lemma shapes SEPA needed, and the six rules about effect instances the order example needed. The order example's schemas are declared from Java. No example needs a lemma file.

With the examples' provable business properties among the properties, the three checks pass on SEPA and on the order, and on 51 of the travel booking's 59 transitions (table above). The properties are S1 to S3 and the business properties. For SEPA, a payment never succeeds without its debit, a transaction is never paid twice, and a settled batch's transactions are settled. For the order, an order never ships unpaid, is never charged twice while a request may still be acted on, and holds no stock once cancelled. For the travel booking, a trip is confirmed on exactly one completed charge and every reservation booked, a reservation is reversed with its provider only after a booking, and a failed trip has reversed every booking it made. They hold in every reachable process state of every input, under the abstraction of 5.3 and relative to the bounded shapes.

The order example's first step check also found a real defect. An operator's cancel arrived while a charge was in flight. The charge then completed, and its event reached a node that could not take it. Neither the simulator nor TLC had reached the process state, because neither sent an operator's event. The induction starts from every well-formed process state, and so it did. The example now defers a cancel until the charge settles, and records a completed charge for a refund. The simulator and TLC now inject the events nothing in the definition produces (section 5.5). With that, TLC found the same cancel landing in two more machine states that had no answer to it, and both are now handled or declared ignored. The SEPA definition gained the corresponding ignores, for a cancel after screening and for outcomes a cancel overtook.

Two costs are the findings. The first is solver time. The step check grew from 36 s with the structural invariant to 25 min with the full one, so the solver bounds the loop's iteration time through the invariant's size. What grows is the shape of the invariant: quantifiers over pairs of effects, and a fold over the queue per node.

The second is that the bound is not a formality. The step check at bounds of three, given a 10 GB heap, found after 68 minutes a process state the bound-two invariant admits. The process state needs three nodes. A batch sits in its fallback state with all its transactions screened, nothing is queued, and the file's own auto request is the only thing moving. The runtime cannot reach the process state, because a batch leaves its fallback state when the last screening result is routed to it. The generated fallback rule could not say that, because it was a disjunction over the two guarded entries into the fallback state and did not know which entry had been taken. The repair is a history variable. Each node of the typed specification carries the node state it came from, constrained to the sources of the transitions into its current node state. The runtime does not keep it. The fallback rule is then stated per entry.

The general lesson is that a step check at bound k proves nothing about shapes that need more than k nodes, events or effects. The bound must be raised until the step check stops finding new shapes, and each shape it finds is a rule the invariant lacked. Two more shapes followed at bounds of three, each after hours of solving. The first was a history that skipped machine states. The rule that closed it requires a node's current node state to be reachable from every machine state it visited. The second was a queue still holding a child's event from before an auto transition the parent had since moved past. The rule that closed it says what an auto request tells about the order of the queue: everything behind it, and everything that survives the node consuming it, came after the auto transition it fired.

With the last rule the SEPA proof holds at bounds of three. The initial check takes 39 s, the two halves of the step check 15 h and 3 h 21 min, and the implication check 5 min. The bound-three invariant is the bound-two invariant plus rules, and nothing in it names a bound. The observation starts the argument section 10 asks for.

Two corrections belong with the bounds-three result. Apalache numbers the effect moves before the fired transitions, so SEPA has 61 symbolic transitions, and the two halves had covered 60 of them. The last, run alone, is disabled at three nodes, as every transition of the fourth level is, because no three-node shape holds an Attempt. The bound a property needs is the depth of the type it quantifies over plus the siblings it relates. One success per transaction is a pair over attempts and is first exercised at five nodes. Two items under an order are exercised at three. The step checks at four and five nodes therefore run shape by shape. The starting process state's nodes are pinned by type and parent, and each transition runs in its own solver process, which can be resumed. The measurement in progress uses this tooling.

### 9.4 Translation fidelity

The repository's suite has 313 tests and about 2,700 assertions. The conformance suite agrees on random event sequences between the runtime and the reference model. The Java differential test agrees on every order between the methods and their extracted plans. Both run over the examples' handlers. They cover the constructs the examples use, and not the subset's grammar systematically (RQ1).

## 10. Evaluation still to do

**RQ1, fidelity per construct.** For each construct of the subset, do the interpreter, P, TLC and the typed specification agree on the next process state, the rejection and the intents? Answering needs a corpus of generated programs, mutation testing and reference traces. Report programs, process states, mismatches and boundary cases.

**RQ2, defects found.** Grow the planted-defect set over hierarchy rules, terminal states and plan bodies. Report the counterexamples each backend finds, with depth, time and memory.

**RQ3, uncertainty exploration.** Enumerate duplicated, reordered, lost and ambiguous outcomes, with and without lost outcomes. Report premature resolutions, wrong retries and impossible transitions found. Separate modelled assumptions from provider behaviour.

**RQ4, scale.** Measure depth, width, outstanding intents and event alphabet against the growth of the process state space and checker resources, for TLC and for the induction. The step check at four nodes was measured on one SEPA transition under the final encoding, at 6 h and 12 GB (section 9.3). A four-node shape would take some eleven days at that cost. Reaching it needs a cheaper invariant for the shapes, or a split finer than a transition, and an argument that the invariant does not depend on the bound. What exists is an observation: no derived rule names a bound.

**RQ5, the runtime boundary.** Crash before and after commit, dispatch and outcome persistence. Compare committed traces with model traces.

**RQ6, practical value.** Build the same workflow in an existing durable orchestrator with explicit tests. Compare the effort to state properties, the time to counterexample, and the defects found. A performance win is not a premise.

**RQ7, generality of the derived invariant.** Run the loop on a definition written by someone else, of a different shape. Count the counterexamples that are runtime guarantees the generator does not yet derive, against those that are the application's. Two examples shaped alongside the generator do not settle the question. The travel booking (section 3.4) is the test in progress. Under the final encoding the step check passes on 51 of 59 transitions, after ten counterexamples at bounds of two. Eight of the ten were guarantees the generator did not yet derive and are now rules. One was a translation defect. One was an abstraction artefact. None was the application's. The three that remain are one guarantee, in-order consumption across a retry cycle, that the history the generator derives cannot yet state (section 9.3).

## 11. Threats to validity and limitations

*Local versus global transactionality.* One atomic checkpoint does not make independently committed payments or stock movements atomic. The runtime has a representation of uncertainty, and it has no undo.

*Authority versus observation.* The tree is authoritative as the committed business representation. It is no real-time oracle of every external system state, and it must keep unknown outcomes explicit.

*The subset.* Verification depends on the restricted subset. Reflection, concurrency, nondeterminism, overflow, exceptions or I/O in a handler break any unqualified correspondence. The extractor refuses them. A code handler is abstracted and not verified.

*External contracts.* Retry-safe replay relies on the participant's idempotency semantics, which are the key's identity, its lifetime and what counts as the same request. Status queries need documented consistency and correlation. Operator decisions need trust and evidence policies. The models abstract all three to outcome events (section 5.1).

*The formal boundary.* The models do not represent PostgreSQL's locking and transaction internals. They assume the checkpoint-and-intent atomicity the runtime states.

*Property scope.* The business properties proven are the examples' declared ones, in the provable class. A property over a sum or a collection field is checked and not proven. A property over what the runtime does not record cannot be stated.

*Proof scope.* TLC's exploration holds for the instance. The induction holds under the abstraction of 5.3 and relative to the bounds the step check starts from. The bounds are two nodes, two queued events and two effects for both examples, and three of each for SEPA. A bound that does not fit a level of the hierarchy leaves that level vacuous. At three nodes none of SEPA's Attempt transitions is exercised, and a property over siblings is exercised only where the siblings fit. The abstraction also chooses the number of children a plan creates independently of the count the plan tests, which admits behaviours the runtime cannot produce. Model-to-runtime correspondence has conformance and differential evidence and no theorem.

*The rules of the generator.* Each rule of the generator was written after a counterexample, to exclude a process state the runtime cannot produce. A rule that excludes a state the runtime can produce makes the proof silent about that state, and the solver cannot tell the two cases apart. DeMillo, Lipton and Perlis raised this objection to program proofs in 1979, and DeMillo and Lipton raise it again in 2026 against machine-generated proofs: who checks the definitions [56, 57]. Today each rule rests on a reading of the kernel's code, and the reading can be wrong. The rule of section 5.3 that only the last requested instance of a specification can be pending is not a runtime guarantee. The kernel admits a transition that requests a specification while an earlier instance is live. The rule holds for the three examples because no transition in them does that, and since November 2026 the compiler rejects a definition that does. The parametric proof of section 12 is the general answer. It would prove the rules from the runtime's step once, under axioms the compiler checks.

*The checker.* The proof rests on the generator, on Apalache and on its solver, and the gap between the models and the runtime stays open (section 5.4). A proof can pass and check nothing, as the correction of 4 November shows (section 9.3). Three checks catch that. The verdict of every transition is pass, disabled or vacuous, and the tables count each kind. A change to the encoding runs through the implication check before any step check. A starting state that the solver finds in seconds where it took minutes is read as a lost conjunct, not as a speed-up.

## 12. Discussion and future work


The methodological point is that executable handler logic in a restricted application language permits mechanical derivation of the formal artifacts. The derivation runs through a bounded check, an exhaustive check and an induction, and there is no separate design to maintain. Its novelty must be judged against executable statechart translations and verified controllers, and against the measurements of section 9, which show where each backend stops.

The results reframe the claim. The inductive invariant of a queued hierarchical state machine is a function of its definition. The claim held on three examples of different shape and authoring language, the third written by someone else, with no lemma written by hand. The declared business properties ride on the invariant without lemmas of their own. On the third example the invariant closes all but one guarantee, in-order consumption across a retry cycle, and that guarantee names the next history the generator must derive.

Each rule of the generator answers one counterexample from the solver. On the third definition, each failing check named a guarantee the generator did not yet derive, or a defect in the tooling, and the three failures that remain name the same guarantee. The work therefore stands against inductive invariant inference for distributed protocols (section 8.4), and not only against code-to-specification correspondence. The generator is to this runtime what Kondo's regular invariants are to message passing. It is a fixed schema of guarantees instantiated per definition, with the application's part left to be written, and here left empty.

The proof is a tool for finding defects, and not the result. A pass says one bit. A counterexample says where to look, and each one was read. The induction found an operator's cancel while a charge was in flight, which no simulated or enumerated run had reached. It found the copied plan in the translation (section 5.4). Its parametric form found a rule the generator stated as a guarantee that the kernel does not keep (section 11). What the work leaves behind is the generator's rules, each one a sentence about the runtime, and the compiler checks that came from them. The proof objects are evidence that the rules hold at the bounds, and nothing more is claimed for them.

There is no proof to repair. Fedorin lists proof repair, the work of adapting a proof to code that changed, as the cost that keeps verification out of ordinary software engineering [58]. Here the invariant is a function of the definition. A changed definition regenerates its invariant, and the cost of the change is solver time, hours per transition, with no one editing a proof. The same survey asks whether verification can be gradual, as typing can. The two classes of section 5.6 are that: a property is checked on an instance by enumeration first, and proven for every size by induction when it is in the provable class, and a definition moves from one to the other without changing its form.

Three extensions would strengthen a publication. The first concerns the third definition. It exposed eight guarantees the generator lacked, a defect in the translation of branching plans, an artefact of the abstraction, and the frontier, with no lemma. Closing the frontier needs the counting history of section 9.3 or the parametric proof below.

The second is a one-time parametric proof of the generic part of the invariant, over an uninterpreted definition. The generic part is everything that does not mention a particular definition's machine states. The proof would be Kondo's regular invariants as a library. It would turn "the runtime guarantees this by construction" from a belief rediscovered one counterexample at a time into a theorem per runtime version, and leave a definition's induction only its own part.

The third is closing the gap between the models and the PostgreSQL-backed runtime, by trace validation or a refinement proof. Related to it, modelling the resolution policies as steps against a participant contract would let the models say something about the policies themselves. The question connects to partial-observation supervisory control: what is the strongest global invariant enforceable with a given mix of retryable, queryable and manually resolvable operations?

A further direction concerns external uncertainty. Let X(t) be the actual external system state, and let K(C) be the set of external system states compatible with the runtime's evidence. Delayed observations make K(C) a set with more than one element. A guard on a safety-critical intent could be interpreted over every member of K(C). The rule would read: for all x in K(C), Safe(x, next intent). The rule is not implemented. Its value depends on how complete the participants' contracts are.

## 13. Conclusion

In this research, we built a transactional state runtime for hierarchical business processes over autonomous services. Each event is one atomic checkpoint with its durable intents. Participants act independently and report asynchronously. Unresolved effects are explicit, and declared policies resolve them. The executable Java and Clojure handlers are extracted into one IR. From it we generate a P model, a TLA+ specification for exhaustive checking with symmetry reduction, and a typed, abstracted TLA+ specification. On the last, Apalache checks an inductive invariant derived from the definition. The measurements say where enumeration stops, what a proof step costs and where the solver stops.

The claim is limited. The framework's properties and the examples' declared business properties are checked exhaustively for instances. They are proven for every size on two examples, under a stated abstraction and relative to a bound, with an invariant generated entirely from the definition and no lemma. On the third example they are proven on every transition but three. On those three, one guarantee, in-order consumption across a retry cycle, is not yet derived. Runtime refinement remains outside. The status note lists what remains.

## Status note

The note says where the measurements stand at the time of writing, 14 November 2026, with the shape-by-shape tooling of section 9.3 under the final encoding. The order and SEPA base proofs at bounds of two are complete. The order with two items at three nodes, and the travel booking at bounds of two with lost outcomes, are complete as well. All are in the table of section 9.3. SEPA's four-node shapes were measured on one transition, at 6 h and 12 GB, and not run further, so the five-node shape, the first that exercises the pair property over attempts, is not reached. A rule for a reservation that visited its cancelling state without a cancel effect is in the generator. The rule says that a machine state entered only by requesting an effect implies the effect, and it is stated only for effects a business property asks to exist regardless of outcome. With the rule alone the implication check takes 25 minutes against 12, and the two transitions still fail, because the history rules do not conclude that a reservation booked and now closed passed its cancelling state. With that conclusion added, the implication check runs past an hour. The two travel transitions therefore remain open, with the three cross-cycle cases.

What remains for a submission beyond the preprint:

- The per-construct fidelity corpus (RQ1) and a larger planted-defect set (RQ2).
- Injection of the outside world's events into the P model and the typed specification. The simulator and TLC already do this.
- Tying the abstract count of a collection to the number of children created from it.
- Trace validation or a refinement argument between the models and the runtime.
- A baseline comparison (RQ6).
- For the cross-cycle frontier, the counting history of section 9.3 or the one-time parametric proof of section 12.

The references were checked as follows. The USENIX entries [50, 51, 52, 54] were checked against the proceedings pages. Entries [45, 46, 48, 49, 55, 47] were checked against Crossref. Entry [53] is cited by venue and pages, because its DOI was unresolved at the time of writing. The 2026 preprints [33, 34] were re-checked against arXiv on 14 November, and the titles and identifiers match. The consortium announcement [41] is cited as found, because its page could not be fetched by script. Section 9.1's TLC counts were rerun on 14 November on the current definitions.

## Appendix A. The subset, and one transition in every form

The Java subset the extractor reads is the plan builder and what feeds it. Reads of the node's data and the event's payload go through a small value library, with `Values.field`, `Values.number`, `Values.count` and `Values.isEmpty`. The subset includes `equals` and `toString`, literals and locals, arithmetic and comparisons, the conditional expression, a request map built with `put`, an `if` whose branches return, and a `for` over a collection that extends the plan or sums a term. It also includes calls to the class's own private helpers, which the extractor inlines. A method outside the subset fails assembly, and the error names the construct. The author may instead mark the method as code, and the models abstract it.

The plan IR the runtime interprets has the ops `set`, `inc`, `call`, `store`, `await`, `emit`, `emit-to`, `child`, `timeout`, `each`, `let`, `when` and `if`. They range over expressions on the node's data, the payload, bound variables, counters, collection size and sums, arithmetic, comparison and logic. Names of events, effects and child types are literals and never computed.

Below is the order example's first transition, an order placed, in every form the tooling produces. First, the Java method, as written by the application:

```java
@Transition(nodeType = "Order", from = "ORDER_NEW", on = "OrderPlaced", to = "ORDER_VALIDATING",
            emit = {"OrderValid", "OrderRejected"})
public IPersistentMap placed(NodeContext ctx, Event event) {
    Object items = event.payload("items");
    boolean empty = Values.isEmpty(items);
    return ctx.plan()
        .state("ORDER_VALIDATING")
        .set("customer", event.payload("customer"))
        .set("items", items)
        .emitTo(ctx.nodeId(), empty ? "OrderRejected" : "OrderValid")
        .build();
}
```

Second, the plan the extractor reads from it. The plan is the IR the runtime runs, and it is what a Clojure definition would write directly:

```clojure
{:node-type "Order" :from "ORDER_NEW" :on "OrderPlaced" :to "ORDER_VALIDATING"
 :plan [[:set [:customer] [:payload :customer]]
        [:set [:items] [:payload :items]]
        [:if [:= [:count [:payload :items]] 0]
         [[:emit-to :self "OrderRejected"]]
         [[:emit-to :self "OrderValid"]]]]}
```

Third, its P translation. It is a function of the P machine that models the runtime, over dynamic values:

```
// Order.ORDER_NEW -on OrderPlaced-> ORDER_VALIDATING
fun Plan_15(node: string, payload: map[string, any], ti: int) {
  var d0: map[string, any];
  d0 = nodeData[node];
  nodeData[node] = SetIn1(nodeData[node], "customer", Get(payload, "customer"));
  nodeData[node] = SetIn1(nodeData[node], "items", Get(payload, "items"));
  if ((Count(Get(payload, "items")) == 0)) {
    Enqueue(node, E_OrderRejected, false, node, nodeType[node], EmptyMap());
  } else {
    Enqueue(node, E_OrderValid, false, node, nodeType[node], EmptyMap());
  }
}
```

Fourth, its TLA+ operator for TLC. It works over the same dynamic values, with an accumulator threaded through the ops:

```
\* Order.ORDER_NEW -on OrderPlaced-> ORDER_VALIDATING
Plan_16(node, d0, payload, ns) ==
  LET a39 == [Acc0(d0) EXCEPT !.data = Put(@, "customer", Get(payload, "customer"))] IN
  LET a40 == [a39 EXCEPT !.data = Put(@, "items", Get(payload, "items"))] IN
  LET a41 == IF Eq(Count(Get(payload, "items")), 0)
             THEN [a40 EXCEPT !.events = Append(@, [target |-> node, evt |-> "OrderRejected",
                                                    source |-> node, sourceType |-> ns[node].type, payload |-> EmptyMap])]
             ELSE [a40 EXCEPT !.events = Append(@, [target |-> node, evt |-> "OrderValid",
                                                    source |-> node, sourceType |-> ns[node].type, payload |-> EmptyMap])]
  IN a41
```

Fifth, its typed operator for Apalache, over the schema's scalar fields. The collection is not carried, so its count is an arbitrary integer. The record field is typed:

```
\* 16: Order.ORDER_NEW -on OrderPlaced-> ORDER_VALIDATING
Plan_16(node, d0, payload, ns, fresh, kids) ==
  LET a37 == [Acc0(d0, fresh) EXCEPT !.data = [@ EXCEPT !.customer = payload.customer]] IN
  LET a38 == a37 IN
  LET a39 == IF Gen(1) = 0
             THEN [a38 EXCEPT !.events = Append(@, [target |-> node, evt |-> "OrderRejected", eff |-> NoId, auto |-> FALSE,
                                                    source |-> node, sourceType |-> ns[node].type, payload |-> DefaultPayload])]
             ELSE [a38 EXCEPT !.events = Append(@, [target |-> node, evt |-> "OrderValid", eff |-> NoId, auto |-> FALSE,
                                                    source |-> node, sourceType |-> ns[node].type, payload |-> DefaultPayload])]
  IN a39
```

The transition's action binds the result once and commits it: `LET r == Plan_16(id, n.data, q.payload, nodes, nextId, kids) IN Commit(i, 16, "ORDER_VALIDATING", FALSE, FALSE, r, "Order")`. The single binding is the one section 5.4 describes.

## References

[1] M. Stonebraker, X. Zhou, P. Kraft, and Q. Li. “Consistency and Correctness in Data-Oriented Workflow Systems.” CIDR, 2026. https://www.vldb.org/cidrdb/2026/consistency-and-correctness-in-data-oriented-workflow-systems.html
[2] P. Kraft et al. “Apiary: A DBMS-Integrated Transactional Function-as-a-Service Framework.” arXiv:2208.13068, 2022. https://arxiv.org/abs/2208.13068
[3] H. Zhang, A. Cardoza, P. B. Chen, S. Angel, and V. Liu. “Fault-tolerant and Transactional Stateful Serverless Workflows.” OSDI, 2020. https://www.usenix.org/conference/osdi20/presentation/zhang-haoran
[4] M. de Heus, K. Psarakis, M. Fragkoulis, and A. Katsifodimos. “Transactions across Serverless Functions Leveraging Stateful Dataflows.” Information Systems 108, 102015, 2022. https://doi.org/10.1016/j.is.2022.102015
[5] K. Psarakis, G. Christodoulou, G. Siachamis, M. Fragkoulis, and A. Katsifodimos. “Styx: Transactional Stateful Functions on Streaming Dataflows.” Proceedings of the ACM on Management of Data 3(3), Article 226, 2025. https://doi.org/10.1145/3725363
[6] K. Psarakis, G. Christodoulou, G. Siachamis, M. Fragkoulis, and A. Katsifodimos. “State Migration in Styx: Towards Serverless Transactional Functions.” The VLDB Journal 35, Article 31, 2026. https://doi.org/10.1007/s00778-026-00971-x
[7] J. Zhao et al. “Towards High-Performance Transactional Stateful Serverless Workflows with Affinity-Aware Leasing.” USENIX ATC, 2025, pp. 1535–1551. https://www.usenix.org/conference/atc25/presentation/zhao-jianjun
[8] L. Nikolić, V. Dimitrieski, and M. Čeliković. “An Approach for Supporting Transparent ACID Transactions over Heterogeneous Data Stores in Microservice Architectures.” Computer Science and Information Systems 21(1), pp. 167–202, 2024. https://doi.org/10.2298/CSIS221210006N
[9] T. Eldeeb, S. Burckhardt, R. Bond, A. Cidon, J. Yang, and P. A. Bernstein. “Cloud Actor-Oriented Database Transactions in Orleans.” Proceedings of the VLDB Endowment 17, pp. 3720–3730, 2024. https://www.microsoft.com/en-us/research/publication/cloud-actor-oriented-database-transactions-in-orleans/
[10] T. Eldeeb and P. A. Bernstein. “Transactions for Distributed Actors in the Cloud.” Microsoft Research technical report MSR-TR-2016-1001, 2016. https://www.microsoft.com/en-us/research/publication/transactions-distributed-actors-cloud-2/
[11] Y. Liu, R. Laigner, and Y. Zhou. “Rethinking State Management in Actor Systems for Cloud-Native Applications.” SoCC, 2024, pp. 898–914. https://doi.org/10.1145/3698038.3698540
[12] M. Al-Bassam, A. Sonnino, S. Bano, D. Hrycyszyn, and G. Danezis. “Chainspace: A Sharded Smart Contracts Platform.” NDSS, 2018. https://arxiv.org/abs/1708.03778
[13] S. Mukherjee et al. “Reliable State Machines: A Framework for Programming Reliable Cloud Services.” ECOOP, 2019. https://www.microsoft.com/en-us/research/publication/reliable-state-machines-a-framework-for-programming-reliable-cloud-services/
[14] T. Li, B. Chandramouli, S. Burckhardt, and S. Madden. “DARQ Matter Binds Everything: Performant and Composable Cloud Programming via Resilient Steps.” Proceedings of the ACM on Management of Data 1(2), Article 117, 2023. https://doi.org/10.1145/3589262
[15] K. Etessami and P. Godefroid. “A Model of Transactional Programming.” Microsoft Research technical report MSR-TR-2008-19, 2008. https://www.microsoft.com/en-us/research/publication/a-model-of-transactional-programming/
[16] R. Hull et al. “Business Artifacts with Guard–Stage–Milestone Lifecycles: Managing Artifact Interactions with Conditions and Events.” DEBS, 2011, pp. 51–62. https://doi.org/10.1145/2002259.2002270
[17] E. Damaggio, R. Hull, and R. Vaculín. “On the Equivalence of Incremental and Fixpoint Semantics for Business Artifacts with Guard–Stage–Milestone Lifecycles.” Information Systems 38(4), pp. 561–584, 2013. https://doi.org/10.1016/j.is.2012.09.002
[18] W. Y. Mok and D. Paper. “Using Harel's Statecharts to Model Business Workflows.” Journal of Database Management 13(3), pp. 17–34, 2002. https://doi.org/10.4018/jdm.2002070102
[19] F. Henglein, K. F. Larsen, J. G. Simonsen, and C. Stefansen. “POETS: Process-Oriented Event-Driven Transaction Systems.” Journal of Logic and Algebraic Programming 78(5), pp. 381–401, 2009. https://doi.org/10.1016/j.jlap.2008.08.007
[20] A. Awad, F. Awaysheh, and H. A. López. “BEST: A Unified Business Process Enactment via Streams and Tables for Service Computing.” Process Science 2, Article 23, 2025. https://doi.org/10.1007/s44311-025-00030-8
[21] P. J. Ramadge and W. M. Wonham. “Supervisory Control of a Class of Discrete Event Processes.” SIAM Journal on Control and Optimization 25(1), pp. 206–230, 1987. https://doi.org/10.1137/0325013
[22] D. Bresolin and M. Zavatteri. “Supervisory Control of Business Processes with Resources, Parallel and Mutually Exclusive Branches, Loops, and Uncertainty.” Information Systems 119, 102288, 2023. https://doi.org/10.1016/j.is.2023.102288
[23] H. Farhat. “Composition of Partially-Observable Services.” IEEE Access 7, pp. 2281–2290, 2019 (online 2018). https://doi.org/10.1109/ACCESS.2018.2885948
[24] G. De Giacomo, R. De Masellis, and F. Patrizi. “Composition of Partially Observable Services Exporting Their Behaviour.” ICAPS, 2009. https://doi.org/10.1609/icaps.v19i1.13360
[25] D. Basile, M. H. ter Beek, and R. Pugliese. “Synthesis of Orchestrations and Choreographies: Bridging the Gap between Supervisory Control and Coordination of Services.” Logical Methods in Computer Science 16(2), Article 9, 2020. https://doi.org/10.23638/LMCS-16(2:9)2020
[26] J. Liang et al. “Supervisory Control under Delayed Observations of Events and States.” European Journal of Control 80, 101069, 2024. https://doi.org/10.1016/j.ejcon.2024.101069
[27] H. Zhang et al. “Observations of Both Events and States for Supervisory Control.” Systems & Control Letters 216, 106515, 2026. https://doi.org/10.1016/j.sysconle.2026.106515
[28] X. Sun et al. “Anvil: Verifying Liveness of Cluster Management Controllers.” OSDI, 2024, pp. 649–666. https://www.usenix.org/conference/osdi24/presentation/sun-xudong
[29] A. Desai, V. Gupta, E. K. Jackson, S. Qadeer, S. K. Rajamani, and D. Zufferey. “P: Safe Asynchronous Event-Driven Programming.” PLDI, 2013, pp. 321–332. https://doi.org/10.1145/2491956.2462184
[30] V. Estivill-Castro, M. Carrillo, and D. A. Rosenblueth. “LLFSMs to TLA+: A Model-to-Text Transformation of Executable Models Enabling Specification and Verification of Multi-Threaded and Concurrent Systems.” MODELSWARD, 2025, pp. 15–26. https://doi.org/10.5220/0013094700003896
[31] F. Hackett, S. Hosseini, R. Costa, M. Do, and I. Beschastnikh. “Compiling Distributed System Models with PGo.” ASPLOS, 2023. https://distcompiler.github.io/
[32] F. Hackett and I. Beschastnikh. “TraceLinking Implementations with Their Verified Designs.” Proceedings of the ACM on Programming Languages 9 (OOPSLA2), Article 350, 2025. https://doi.org/10.1145/3763128
[33] A. Trofimov and B. Novikov. “When Tool Calls Succeed but Workflows Fail: Anomalies at the Agent–Tool Boundary.” arXiv:2609.15397, 2026 (preprint). https://arxiv.org/abs/2609.15397
[34] Z. Chen et al. “Cordon: Semantic Transactions for Tool-Using LLM Agents.” arXiv:2606.17573, 2026 (preprint). https://arxiv.org/abs/2606.17573
[35] Temporal Technologies. “Temporal Documentation: Tasks and Durable Execution.” Technical documentation, accessed 2026. https://docs.temporal.io/tasks
[36] Amazon Web Services. “AWS Step Functions: Integrating Services.” Technical documentation, accessed 2026. https://docs.aws.amazon.com/step-functions/latest/dg/connect-to-resource.html
[37] Kubernetes. “Controllers.” Technical documentation, accessed 2026. https://kubernetes.io/docs/concepts/architecture/controller/
[38] Anlyon. “When the Outcome Is Unknown.” Product/technical documentation, accessed 2026. https://docs.anlyon.com/execution/when-the-outcome-is-unknown
[39] TLA+ community. “TLC Model Checker.” Technical documentation, accessed 2026. https://docs.tlapl.us/using:tlc:start
[40] TLA+ Proof System. “TLAPS: About.” Technical documentation, accessed 2026. https://proofs.tlapl.us/doc/web/content/Home.html
[41] Digital Twin Consortium. “Digital Twin Consortium Announces the Digital Twin System Framework.” Industry framework announcement, 25 August 2026. https://www.digitaltwinconsortium.org/press-room/digital-twin-consortium-announces-the-digital-twin-system-framework/
[42] H. Garcia-Molina and K. Salem. “Sagas.” ACM SIGMOD Conference, 1987, pp. 249–259. https://doi.org/10.1145/38713.38742
[43] C. Richardson. “Pattern: Transactional Outbox.” Microservices.io, technical pattern documentation, accessed 2026. https://microservices.io/patterns/data/transactional-outbox.html
[44] Microsoft. “Handle External Events in Durable Orchestrations.” Azure Durable Functions technical documentation, accessed 2026. https://learn.microsoft.com/en-us/azure/azure-functions/durable/durable-functions-external-events
[45] A. R. Bradley. “SAT-Based Model Checking without Unrolling.” VMCAI, 2011, LNCS 6538, pp. 70–87. https://doi.org/10.1007/978-3-642-18275-4_7
[46] O. Padon, K. L. McMillan, A. Panda, M. Sagiv, and S. Shoham. “Ivy: Safety Verification by Interactive Generalization.” PLDI, 2016, pp. 614–630. https://doi.org/10.1145/2908080.2908118
[47] A. Karbyshev, N. Bjørner, S. Itzhaky, N. Rinetzky, and S. Shoham. “Property-Directed Inference of Universal Invariants or Proving Their Absence.” Journal of the ACM 64(1), Article 7, 2017. https://doi.org/10.1145/3022187
[48] H. Ma, A. Goel, J.-B. Jeannin, M. Kapritsos, B. Kasikci, and K. A. Sakallah. “I4: Incremental Inference of Inductive Invariants for Verification of Distributed Protocols.” SOSP, 2019, pp. 370–384. https://doi.org/10.1145/3341301.3359651
[49] J. R. Koenig, O. Padon, N. Immerman, and A. Aiken. “First-Order Quantified Separators.” PLDI, 2020, pp. 703–717. https://doi.org/10.1145/3385412.3386018
[50] T. Hance, M. Heule, R. Martins, and B. Parno. “Finding Invariants of Distributed Systems: It's a Small (Enough) World After All.” NSDI, 2021. https://www.usenix.org/conference/nsdi21/presentation/hance
[51] J. Yao, R. Tao, R. Gu, J. Nieh, S. Jana, and G. Ryan. “DistAI: Data-Driven Automated Invariant Learning for Distributed Protocols.” OSDI, 2021. https://www.usenix.org/conference/osdi21/presentation/yao
[52] J. Yao, R. Tao, R. Gu, and J. Nieh. “DuoAI: Fast, Automated Inference of Inductive Invariants for Verifying Distributed Protocols.” OSDI, 2022. https://www.usenix.org/conference/osdi22/presentation/yao
[53] W. Schultz, I. Dardik, and S. Tripakis. “Plain and Simple Inductive Invariant Inference for Distributed Protocols in TLA+.” FMCAD, 2022, pp. 273–283. TU Wien Academic Press.
[54] T. N. Zhang, T. Hance, M. Kapritsos, T. Chajed, and B. Parno. “Inductive Invariants That Spark Joy: Using Invariant Taxonomies to Streamline Distributed Protocol Proofs.” OSDI, 2024. https://www.usenix.org/conference/osdi24/presentation/zhang-nuda
[55] I. Konnov, J. Kukovec, and T.-H. Tran. “TLA+ Model Checking Made Symbolic.” Proceedings of the ACM on Programming Languages 3 (OOPSLA), Article 123, 2019. https://doi.org/10.1145/3360549
[56] R. A. DeMillo, R. J. Lipton, and A. J. Perlis. “Social Processes and Proofs of Theorems and Programs.” Communications of the ACM 22(5), 1979, pp. 271–280. https://doi.org/10.1145/359104.359106
[57] R. DeMillo and R. Lipton. “The Industrialization of Noise: Why Automated Proof-Solving is the Same Old Dead End.” arXiv:2611.31286, 2026. https://arxiv.org/abs/2611.31286
[58] D. Fedorin. “So You Want to Build a Mainstream Formally Verifiable Language.” danilafe.com, read 30 November 2026. https://danilafe.com/blog/verifiable_language/
