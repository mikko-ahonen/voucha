# Proving Hierarchical Business Processes from Their Executable Handlers: A Transactional State Runtime with a Generated Inductive Invariant

Mikko Ahonen, voucha (mikko@voucha.net)

Preprint draft, 14 November 2026. Everything stated as measured was measured, and one correction to earlier measurements is reported with the results (section 8.3); the status note at the end says what remains.

## Abstract

Coordinating a business process across autonomous services is difficult when the services commit local state independently, messages are delayed, and the outcome of an external operation can remain unknown after a timeout or a crash. Distributed ACID transactions require the participants' cooperation; sagas and durable workflows place the correctness obligations on application-specific retry and compensation logic [42]. We describe an implemented runtime that keeps the control state of a business process in one durable hierarchical state machine, a tree of typed nodes. Processing an input event is one database transaction that writes one checkpoint and durably records the intents for the external operations the handler requested. The operations run after commit, independently of the runtime, and report their outcomes as events; an outcome that never arrives is represented as unknown, never as failure.

The transition handlers are executable: a restricted subset of Clojure, and annotated Java methods read by an extractor, into one intermediate representation (IR) the runtime itself interprets. From the same IR the tooling generates a P model, a TLA+ specification for exhaustive checking by TLC, and a typed, abstracted TLA+ specification for Apalache, on which an inductive invariant is checked: the initial state satisfies it, every step preserves it, and it implies the properties, which is a proof for every tree size when the three checks pass. The invariant is generated from the definition. On the two examples developed alongside it, a four-level SEPA file process in Clojure and an order process in Java, the three checks pass at the default bounds with no lemma written by hand, on every transition the bound can hold, for the framework's properties, that no event is rejected, no child is in a state its parent forbids and no tree goes quiet before finishing, and for the examples' declared business invariants, that a payment never succeeds without its debit, a transaction is never paid twice, an order never ships unpaid and is never charged twice while a request may still be acted on; the order's checks pass again from any shape of an order with two items. A third example, OMG's travel booking scenario transcribed from *BPMN 2.0 by Example*, a saga with the client in the loop, compensation and two retry limits, was the first definition not shaped alongside the generator: it holds on 51 of its 59 transitions, and the three that fail are one case, a command of the previous retry cycle that in-order consumption makes unreachable and the generated invariant cannot yet see across a cycle. Every counterexample to induction read on the way, more than thirty, was a guarantee of the runtime the invariant lacked, and each is now derived from the definition; the history they asked for, each node's states ranked by first entry and its events ordered by a clock, which the runtime need not keep, is what lets the invariant state them. One correction is reported with the results: an encoding that bounded the history by the node bound had made the first proofs mostly vacuous, and every claim here rests on the reruns after it. The induction also found a defect no simulated or enumerated run had reached, an operator's cancel while a charge was in flight. A conformance suite runs the same event sequences through the runtime and the model, and a differential test runs the same orders through the Java methods and the plans extracted from them. We report the measurements: the state counts TLC visits, where enumeration stops, what a proof step costs and where the solver stops. We position the runtime against artifact-centric business process management, supervisory control, verified reconcilers, transactional serverless functions, model-to-code systems and inductive invariant inference. We do not claim a proof that the translation preserves the semantics of every handler, a model of PostgreSQL's transaction and locking behaviour, or anything about an external participant beyond what the kernel records.

Keywords: hierarchical state machines; transactional orchestration; system-of-systems; intents; uncertain outcomes; model checking; TLA+; P; Apalache; inductive invariants; business process verification.

## 1. Introduction

A business transaction that crosses service boundaries is seldom a single database transaction. An order system records an order, reserves stock, requests a payment and dispatches fulfilment, but the payment provider and the warehouse commit their own states independently. A network failure leaves the orchestrator uncertain whether a request was acted on. Retrying blindly risks a duplicate effect; treating a timeout as a failure risks a wrong follow-up decision. Research on transactional workflows and stateful functions has produced alternatives based on coordinated execution, among them Apiary, Beldi, Styx, RTSFaaS, Orleans transactions and DBOS [1–8]. These either assume common transactional infrastructure or distinguish the workflow's correctness from the atomicity of arbitrary external effects.

We study a different point. One durable hierarchical state machine is the authoritative business representation of the system of systems, while the external services keep their autonomy and their local commit authority. The runtime is not a distributed transaction coordinator for the participants' databases. Each event causes one local, transactionally checkpointed transition together with the durable recording of the intents to attempt after commit. Participants act independently and report in any order. The control state is authoritative about what the business knows, including what it does not yet know: an unresolved external effect is recorded as such.

The runtime adds an implementation-first verification path. Transitions are written as executable plans in a restricted subset of Java or Clojure. The same plans run in the runtime and are extracted to a shared IR, from which the P model and the TLA+ specifications are generated. This allows exploration of the transition logic under reordered and lost outcomes without a handwritten formal design that could drift from the code. Related work translates executable state-machine models to TLA+ and compiles formal designs into programs [30–32]; our contribution has to be argued at the conjunction of transactional hierarchy, post-commit external uncertainty, and translation from executable application code, and not at the existence of state-machine model checking.

Implemented and described here: (i) a one-event, one-transaction checkpoint discipline over a hierarchical artifact; (ii) durable post-commit intents with retry-safe, query and manual resolution policies at the runtime boundary; (iii) one extraction and generation path from Clojure and annotated Java plans to P and TLA+; (iv) exploration of asynchronous outcomes, reordering and, optionally, lost outcomes; (v) exhaustive checking of the framework's safety and conditional liveness properties, with symmetry reduction; (vi) an inductive-invariant check on a typed, abstracted specification, with the invariant generated from the definition, by which both examples' framework properties and their declared business invariants are proven with no application lemmas; (vii) declarative business invariants over the nodes and effects, checked by the simulator, the models and the runtime oracle, and proven when provable; (viii) the outside world's events injected by the simulator and TLC; (ix) conformance and differential evidence of translation fidelity. Section 8 reports the measurements that exist.

Not claimed: a proof that the compiler preserves the semantics of every source construct, a model of PostgreSQL's commit and locking behaviour, and any property of an external participant beyond what the kernel records of it. These are open obligations, not results.

## 2. System model and the examples

### 2.1 Three kinds of authority

The state machine has representation authority: its checkpoint is the canonical durable record of what the business knows about the system of systems. It has decision authority: which intents to authorise in response to the current state and event. It does not have effect authority over the participants: a payment provider or a warehouse changes its own state, may reject an intent, and may act on its own. The checkpoint therefore need not equal an instantaneous snapshot of the external systems; it is the committed knowledge, including the unknowns.

This matters for claims of global consistency. The checkpoint is serialised under one database transaction; an external effect may have happened before its confirmation was observed. Serialisability of the runtime's decisions does not imply a serialisable physical history across the participants.

### 2.2 The examples

Three examples run through the paper and are the subjects of every measurement; the third arrived last and is the test of the generality claim.

*SEPA file processing.* A `File` of payment batches is received and written; it creates a `Batch` per batch, each of which validates against a control sum and a count, creates a `Transaction` per transaction, screens them, and pays them; a `Transaction` that passes screening creates an `Attempt`, which debits an account and submits an instant or a standard credit transfer, reversing the debit when the transfer is rejected. Four levels, counters on the parents (screened, paid, failed), routing of child events to the batch, and a rule on each parent state saying which states its children may be in. The handlers are Clojure plans.

*Order fulfilment.* An `Order` creates an `Item` per line, reserves stock through a warehouse adapter, charges the customer through a payment adapter with an idempotency key, a credit limit and a status query, and ships through a carrier adapter; a cancellation releases stock. The handlers are Java methods, read by the extractor; the adapters write real rows to example tables.

*Travel booking.* OMG's own illustration of event sub-processes and compensation, chapter 9 of *BPMN 2.0 by Example* (2010), transcribed task by task. A `Trip` receives a request for a flight and a hotel room, searches and offers alternatives, and the client has 24 hours to select one or cancel, then 24 hours to provide a card; the two `Reservation` children book with their providers, the card is charged, and a rejected booking or a declined card reverses what was booked, updates the client record and retries, each phase up to its limit, after which the client is notified. The client's replies are effects answered by callbacks with the 24 hours as completion timeouts; bookings and the charge use the query policy; five business invariants, all provable. It is two levels, a different shape from the other two, and written by someone else: what the transcription read into the scenario is three decisions, an empty request cancelled at once, a failed record update or notification that lets the process go on, and a booking in flight awaited rather than interrupted. The handlers are Clojure plans.

An unresolved charge is represented as possibly applied, not as failed. Depending on the declared policy the runtime may repeat the operation under its idempotency key, query the provider, or park the node for an operator. The handler then accepts a conclusive outcome event and moves on. The declared business invariant "one charge request per order" is the subject of section 10, and is among what is proven.

## 3. Architecture and execution boundary

### 3.1 Definitions and plans

A definition declares the node types with their states, initial and terminal states, counters, the states their children may be in per parent state, and the events each state ignores; the transitions, each with its guards (parent or ancestor state, counter comparisons, counters covering the children, no outstanding effects); the routing of events from one node type to an ancestor type; and the effect specifications with their dispatch, completion, failure and timeout events. Every transition has a plan: a list of operations (set and increment a field, request an effect, await its outcome, emit an event, create a child, loop over a collection, branch) over expressions on the node's data and the event's payload. Plans in the Clojure subset are the data the runtime interprets. Annotated Java methods in a declared subset are read from source into the same IR; a method outside the subset fails assembly by name, or is kept as code and abstracted by the models to everything the definition says it may do. The compiler derives from each plan the events it emits, the effects it requests, the children it creates and the commands it sends them, and rejects a plan that disagrees with the transition's declaration. The grammar of the subset is in the definition reference of the repository; Appendix A summarises it and shows one transition in every form, the Java method, the plan extracted from it, its P, its TLA+ and its typed TLA+.

### 3.2 One event, one transaction

For a checkpoint S, an event e and the intents I the plan requests, the kernel computes delta(S, e) = (S', I) in one PostgreSQL transaction, with the checkpoint and the intents in the same commit, a checkpoint-and-outbox discipline [43]. A rejected event commits nothing. The invariant is about the runtime's atomic checkpoint-and-intent boundary, not a multi-system commit. The actual transaction and lock behaviour of PostgreSQL is assumed by the generated models, not represented in them.

Dispatch happens after commit. A crash between commit and dispatch leaves a durable obligation to dispatch or resolve; a crash after dispatch and before the outcome is stored leaves a possibly applied external effect. The runtime never infers failure from the absence of a reply.

### 3.3 Participants as effectors and observers

A participant accepts requests whose outcomes may be success, failure, transport-level duplication, delay, or unknown to the caller. Events a participant emits on its own are admissible inputs. Events arrive in any order; the definition says which are permissible in the present state, and the models explore the schedules. The models also explore the loss of an outcome, under a `--drop` option. This is not a claim that every transport-level failure mode is modelled.

### 3.4 Intent-resolution policies, and what the models do with them

An effect specification declares how an unresolved intent is settled: *retry-safe*, re-sent under the same idempotency key, when the participant's contract makes replay safe, which an HTTP retry alone does not establish; *query*, the participant is asked for the operation's status, where a "not found" need not mean the request was not executed; *manual*, the node is parked for an operator, whose resolution is an event carrying the operator's identity and is a human assertion, not evidence that the remote effect occurred. Similar rules exist in industrial effect-resolution platforms [38]; their presence is not the contribution.

These policies are runtime behaviour. The generated models do not represent a status query or an operator decision as distinct steps. They abstract every policy to the same thing: an outstanding effect whose outcome event, completion, failure, dispatch acknowledgement, or timeout, arrives in any order with other events, or, under `--drop`, never arrives. That abstraction is sound for the properties checked, which are about the tree's behaviour under any outcome, and it is the reason the models say nothing about whether a particular policy resolves correctly against a particular participant. Modelling the policies as steps, with the participant's contract as an environment, is future work (section 11).

## 4. The model

### 4.1 The state and the actions

The generated models share one action system. The state is a tree of nodes, each with a type, a state, a parent and a record of data; a queue of events, each with a target node, a name, a payload, its source node and whether it is an auto request; a sequence of effect instances, each with an owner node, a specification and a status (created, dispatched, completed, failed, cancelled, or lost in the models); and a flag recording a rejection. The actions are:

1. *Process an event.* The first queued event for its target, in receipt order, is taken. If the target's type and state have a transition on it and the transition's guards hold, the plan runs: the node moves to the transition's target state with the plan's data, its children are created in their initial states, its effects are cancelled if the new state is terminal and the requested ones created, the emitted events are routed and queued, and an auto request is queued for the node and each new child whose state has an enabled auto transition. If no transition exists, the event is dropped, and the rejection flag is set unless the state ignores the event or the route declares the unsatisfied case ignorable. If the guards fail, the event is refused, with the same flag rule.
2. *Process an auto request.* The node's first auto transition whose guards hold now is taken, as above; none, and the request is dropped without rejection.
3. *An effect moves.* A created effect is dispatched, queuing its dispatch event when the specification has one; a live effect completes, queuing its completion event, or fails, queuing its failure event; under `--drop` a live effect is lost, queuing its timeout event.

Per-node receipt order is the kernel's guarantee and the models' assumption: events for one node are processed in the order the kernel received them; events for different nodes interleave freely. Every action is one atomic step, which is the checkpoint boundary of section 3.2.

### 4.2 The properties

Checked by every model: (S1) no rejection, the flag never set; (S2) hierarchical admissibility, every node in a state its parent's current state allows; (S3) no dead tree, a quiescent tree, no queued event and no live effect, has a terminal root. Checked by TLC with `--liveness`: (S4) a terminal node never moves; (L1) the tree finishes under weak fairness of every action. The definitions are printed above from the generator, not reconstructed.

These are properties of the execution framework. Business requirements such as the absence of a double charge or settlement completeness are declared per definition (section 10) and checked and proven alongside them.

### 4.3 External uncertainty

If X(t) is the actual external state and K(C) the set of external states compatible with the runtime's evidence, delayed observations make K(C) a set with more than one element. Guards on safety-critical intents could be interpreted over every member of K(C), a rule of the form for all x in K(C): Safe(x, next intent). This is a research proposal, not an implemented property, and its value depends on the completeness of the participants' contracts.

### 4.4 Fairness and the scope of a check

Weak fairness lets a model prove termination only if a continuously enabled action is eventually taken. It does not make an uncooperative participant respond or resolve an ambiguous real effect. TLC's results are relative to the instance checked: the file given, the number of children, the bound on repeated emits, whether loss is enabled. Section 5.3 is the step beyond an instance.

## 5. From executable source to P, TLA+ and a proof

### 5.1 One IR

Clojure plans and annotated Java methods meet in one IR. The extractor reads a Java method with JavaParser: the plan builder calls, the reads of node data and payload through a small value library, literals, locals, arithmetic, ternaries, map construction, if-with-returns, for-each loops that extend the plan or sum, and private helpers, which are inlined. The order example's handlers are all read; a method marked `code = true` is kept as code. The IR is what the kernel runs: there is no second implementation of a plan.

### 5.2 Generated artifacts

*P* [29]: a machine holding the tree, the queue and the effects, with the definition's tables; plans translated exactly over dynamic values; the payload of the first event drives the tree's shape; the checker samples schedules under seeds. *TLA+ for TLC*: the action system of section 4 over dynamic values, plans as operators with loops as recursive operators; every reachable state of the instance, deduplicated, with the exact count; symmetry reduction when the alike children are declared, for which node ids are pairs, collections sets and the queue receipt-ordered without numbering. *Typed TLA+ for Apalache*: section 5.3.

### 5.3 The typed specification and the inductive invariant

TLC checks one instance. A property that holds for every tree size needs an inductive invariant: true of the initial state, preserved by every step, implying the property. The typed specification is an abstraction of the model, kept to what a proof reads. Node ids are integers allocated fresh. A node's data is a record of the scalar fields of its type's declared schema and a payload a record of the scalar fields of the event's; collections are not carried. A plan that creates one child per record of a collection creates instead a number of children chosen by the checker up to a bound, each commanded with an arbitrary record of the scalars its schema declares; a count or a sum over a collection is an arbitrary integer. Every file is covered by this over-approximation, and a property holds of the abstraction only if it holds of every file. The definition is specialised per transition: one action each with literal states, guards, destination and emits, and no table indexed by a symbolic value, which is what keeps a step cheap for the solver (section 8.3).

The invariant checked is the conjunction of three parts. *Well-formedness* is derived from the definition and says what the runtime guarantees of any state: children are of the types their parent's transitions create, and the parent is in the creating transition's target state or one reachable from it; a queued event is one its target's type handles, sent by nothing (the first event, or an effect's outcome, matched to an effect the target owns in that status), by the target itself, its parent, or a descendant, and the sender is in the emitting transition's target state or beyond; an auto request names an auto transition and there is at most one per node; a command sent only at creation is the first event its fresh child sees; each node accepts its queued events in order from its state now, simulated as a fold over the queue with the destination table as literal cases, which is the rule a queued system needs for the step to close; outcome events carry their effect instance and only the last instance of a specification a node requested can be pending; a live effect's owner is in a state where it awaits it, the closure from the requesting transition avoiding the outcome events, and a node in such a state has one pending; a node whose auto transition is enabled has something queued, a node in a state entered only by transitions that emit to the node itself has that event queued, a fresh child has its creation command queued; and a node that is not terminal has an event queued or a live effect on its own line of ancestors and descendants, which is the inductive form of S3. Two further groups of rules are derived from the definition's graph: what a counters-cover guard guarantees of the children afterwards, in every parent state every path to which from where the children were created passes the guarded transition or one of a group of them, and what a fallback state entered when such a guard failed means; and rules about effect instances, an outcome queued at most once per instance, a consumed outcome placing its owner after the transition that took it, a cancelled effect under a terminal owner, a pending effect's owner in its awaiting states, and a self-emitted event that only an outcome produces having that outcome consumed and not queued behind a pending one. A third group needs history: each node of the typed specification carries the state it came from and, for each state of its type, the rank at which it first entered it (none for never), variables the runtime does not keep and the proof may read. With them the fallback rule is stated per entry; every visited state after the first was entered from a visited state of lower rank, so the history is one walk from the initial state, and the current state is reachable from each of them; a queued event's source visited both ends of a transition that emits it; a child in a state only a command reaches has a parent that visited the target of a transition issuing it; and once a cover-guarded auto transition has fired, for a target nothing else enters first, the children are in the counted states or past them, and so is everything they queued after an auto request or that survived the parent consuming one, since a node consumes its queue in order and an auto request is appended at the node's own transitions. The last rules say when an event was queued relative to the node's own moves, which the per-state simulation of the queue cannot. Plans that branch or loop need care the two first examples never demanded: a state entered by a plan that requests an effect in one branch and tells the node something in the other holds one branch's products and never both; a node awaits an effect only in states every entry into which requests it unconditionally; and a child created inside a loop over a collection, which may be empty, is not assumed present. The travel booking found each of these. *The properties* are S1 to S3 and the definition's provable business invariants (section 10). *Lemmas* are the application's, given as a TLA+ predicate; neither example needs any. Apalache runs three checks: the initial state satisfies the invariant; one step from any state satisfying it stays in it; it implies the properties. When a step breaks it, Apalache prints the state it broke from, the counterexample to induction. The loop of reading that state and deciding whether it is a runtime guarantee, to be derived, or an application fact, to be stated as a lemma, is how every rule above was found, one per counterexample; section 8.3 counts them.

### 5.4 Evidence of translation fidelity, and its limits

Three kinds of evidence exist. A conformance suite runs random event sequences through the kernel against a reference model and checks that they agree on every state, and that they accept and reject the same plans. A differential test runs the same orders through the Java methods and through the plans extracted from them, against the real adapters. Fault-injection tests plant a defect in a definition (a missing ignore rule, a wrong counter) and check that the P checker and TLC find it, with the trace. Compiler mutation tests check that every validation rejects what it should.

This is evidence for the cases tested, not a theorem that every execution of every permitted program is preserved. The desirable statement is a forward simulation from runtime states c to model states alpha(c), with stuttering: c --e--> c' implies alpha(c) --e or stutter-->* alpha(c'). Proving it for the subset, or checking it systematically by trace validation against committed runtime traces, would strengthen the work; the compiler, the runtime primitives, event serialisation, database isolation, locks and adapter contracts are the trusted computing base today, as in related compiler and trace-validation work [31, 32].

The third example found a defect at this boundary, in the typed specification rather than the runtime: the generated transition passed the plan's result to the commit as an argument, and Apalache inlines an argument at each of its uses, so each copy drew its own arbitrary values and the copy that decided the effects could take one branch of the plan while the copy that decided the events took the other. The symptom was a step from the initial state that left neither branch's product behind, which no plan can do. Binding the result once removed it, and with it a several-fold duplication of every plan in the solver's input. The duplication only added behaviours, so no earlier proof is weakened; the lesson is that a counterexample to induction can indict the translation as well as the invariant, and that the first definition not shaped alongside the tooling is where that shows.

### 5.5 The outside world's events

An event the definition handles but nothing in it produces, an operator's cancel, a caller's command, comes from outside. The compiler lists them, and the simulator and the TLC specification inject each once per node and event wherever the node's state handles it, so an operator acting at any moment is among the interleavings. The P model does not yet. The state counts of section 8.1 include them.

## 6. Claims and their boundaries

| Claim | Boundary | Evidence today |
|---|---|---|
| One event is one atomic checkpoint with its intents | The runtime's own transaction; not a multi-system commit | Kernel tests, database fault tests, crash drills |
| An unknown outcome is never read as failure | Runtime policies; the models abstract them to outcome events | Effect lifecycle and stranded-effect tests; `--drop` in the models |
| The models are the handlers | Plans in the declared subset; code handlers are abstracted | Conformance suite, Java differential test, fault-injection tests |
| S1–S3 hold of the instance | The instance checked, bounds and fairness stated | TLC state counts, section 8 |
| S1–S3 hold for every size | Under the abstraction of 5.3, and relative to the bounded shapes the step check starts from | Order and SEPA at bounds of two, every transition the bound can hold, and the order with two items at three nodes: all three checks pass, no lemmas; the travel booking on 51 of 59 transitions, three cross-cycle cases open, section 8.3 |
| Business invariants | The provable class, under the same abstraction and bounds; the checkable class by the simulator, the models and the oracle only | Order and SEPA: proven with the framework's properties; the travel booking's five on every transition the step check closes, section 10 |

## 7. Relation to existing research

### 7.1 Distributed ACID, transactional workflows and stateful actors

DBOS argues for stronger correctness guarantees in data-oriented workflows and examines physical backout against sagas [1]. Apiary co-locates function execution with the DBMS [2]; Beldi composes transactional serverless functions with independent state ownership [3]; transactional StateFun and Styx execute multi-function serialisable transactions on dataflows [4–6]; RTSFaaS uses leases and RDMA to cut coordination cost [7]. Transparent transactions across heterogeneous microservices explore stronger distributed commit semantics [8]. Orleans transactional actors, their antecedent and SmSa address ACID across actors and cross-actor state dependencies [9–11]. Chainspace commits atomically among independently replicated shards [12]. The runtime described here differs in not locking or committing the participants' databases at all.

### 7.2 Durable state machines and messaging

Reliable State Machines are durable message-driven state machines with fault transparency [13]. DARQ/CReSt gives atomic receive/process/send steps [14]. Both are precedents for local atomic transitions with reliable messages. Transactional State Machines in shared-memory formal methods address nested transactions and serialisability among concurrent processes, a different problem [15].

### 7.3 Business process state and supervisory control

Guard–Stage–Milestone business artifacts define hierarchical, parallel business lifecycles with atomic incorporation of external events [16, 17]. Statechart-based workflow modelling examined termination, confluence and determinism [18]; POETS puts future obligations and observed economic transfers into enterprise state [19]; BEST enacts processes from event streams and tables [20]. Supervisory control theory formalises control of asynchronous, partly uncontrollable behaviour [21], with extensions for uncertain business processes [22], partially observable service composition [23, 24] and orchestration synthesis [25], and recent work on delayed observation of events and states [26, 27]. This body of work rules out any claim that a central event-driven supervisor is new. The runtime does not synthesise a supervisor; it executes a declared one and checks it.

### 7.4 Verified reconcilers and executable models

Anvil verifies liveness of Rust cloud reconcilers reacting to an independently changing environment [28]. P was designed for model checking asynchronous communicating state machines [29]; here it is a generated target, not the authored language. LLFSMs-to-TLA+ translates executable finite-state models to specifications [30]. PGo derives runnable Go and TLA+ from a formal design [31]; TraceLink links traces of implementations to verified designs [32]. The plausible differentiation is the conjunction: two checking backends and a proof backend derived from restricted executable business code, over a transactional hierarchy with explicitly unresolved external intents, with the inductive invariant generated rather than written. The last point places the work beside inductive invariant inference for distributed protocols. There the invariant is found by search: property-directed reachability generalises from counterexamples to induction [45, 47], Ivy keeps the search interactive and the logic decidable [46], I4 generalises an invariant found on a small instance [48], quantified separators [49] and SWISS [50] search spaces of first-order formulas, DistAI and DuoAI learn candidates from simulated traces and repair them against the solver [51, 52], and Endive does the same for TLA+ with a grammar of candidate conjuncts and Apalache as the oracle [53]. Kondo observes that most of a protocol's inductive invariant is regular, about message history and ownership, generates that part from the protocol's structure and leaves the protocol-specific part to the author [54]. The generator here is of Kondo's kind rather than the learners': a fixed schema of what this runtime guarantees of a queued hierarchical state machine, instantiated from the definition's graph, with the application's part a lemma predicate that both examples leave empty. What the schema knows is the difference: a runtime with one queue discipline, one hierarchy and one effect lifecycle admits rules about the order of a node's queue and about what an auto request says of the past, which no generic learner would propose, and the counterexamples were read once, to extend the schema, not per protocol. The cost is Kondo's too: the schema is specific to the runtime's semantics, and a definition that needs a rule outside it needs a lemma. Apalache [55] is the step oracle in both.

### 7.5 External-effect boundaries and industrial baselines

Work on tool-call anomalies separates observed outcomes from actual external effects [33]; Cordon stages effectful tool actions as semantic transactions [34]. Temporal, AWS Step Functions, Azure Durable Functions and Kubernetes controllers are the industrial baselines for durable orchestration, external callbacks and reconciliation [35–37, 44]. Anlyon's effect-resolution rules document replay under a retry key, read-back, unknown outcomes and manual settlement [38]. The Digital Twin Consortium's 2026 framework integrates synchronised state, decision, orchestration and actuation [41]. None is the verifier described here, and each weakens a claim that any single orchestration mechanism is new in isolation.

## 8. Measurements

All runs on one development host (8 cores, 30 GB), October and November 2026, from the repository's examples. Numbers are reproducible from the commands in the repository's testing guide.

### 8.1 Exhaustive checking (TLC)

| Instance | Distinct states | Time | Note |
|---|---|---|---|
| Order, one line, no loss | 219 | seconds | all visited, S1–S3 hold, an operator's cancel at every moment among the interleavings |
| SEPA, one batch, one transaction | 179,153 | 1 min 19 s | S1–S3 hold, with the operator's cancel injected; 166,353 before the definition's last ignore rules, 88,671 without the cancel |
| SEPA, one batch, two transactions | > 11.9 million, unfinished | stopped at 20 min | 6.4 million in 50 min before the ignore rules; with and without symmetry |

Enumeration stops between one and two transactions per batch: four levels of hierarchy with effects at the leaves and events routed up multiply the interleavings. Symmetry divides the order instance's count by two with two alike items; it did not bring the two-transaction SEPA instance within reach, since the transactions' records differ by more than their ids once attempts exist.

### 8.2 Fault injection

Four defects are planted in the test suite. Removing the rule by which a failed transaction ignores a later pay command makes the batch's command a rejection: TLC finds the state and prints the trace to it, and the P checker finds it under sampled schedules. A handler that never emits its retry decision strands a transaction: the simulator finds the dead tree. A handler that reports a debit done without requesting it: the simulator, TLC and the P checker each find a business invariant violated, on the first world that pays. And the order example's earlier cancel design, releasing stock with a charge in flight: the simulator finds the late charge's event rejected, once it injects the operator's cancel. The number is small and should grow (RQ2).

### 8.3 The induction (Apalache)

| Step | Encoding | Result |
|---|---|---|
| One symbolic step, SEPA | tables as operators | 279 s |
| One symbolic step, SEPA | tables as constants | out of memory |
| One symbolic step, SEPA | specialised per transition | 25 s |
| SEPA, three checks, with five business invariants | bounds 2,2,2, no lemmas | hold: 39 s, 32 min, 50 s |
| Order, three checks, with three business invariants | bounds 2,2,2, no lemmas | hold: 21 s, 8 min, 27 s |
| SEPA step check | bounds 3,3,3, 5 GB heap | solver out of memory under 14 GB after 29 min, 26 conjuncts verified |
| SEPA step check | bounds 3,3,3, 10 GB heap | counterexample after 68 min: a three-node shape the bound-two invariant admitted |
| SEPA, initial state and implication | bounds 3,3,3, 8 GB heap, 28 GB cap | hold: 36 s, 72 s |
| SEPA step check, transitions 30 to 59 | bounds 3,3,3, 8 GB heap, 28 GB cap | holds: 3 h |
| SEPA step check, transitions 0 to 29 | bounds 3,3,3, 8 GB heap, 28 GB cap | counterexamples after 4 h and 11 h: two more three-node shapes, each now a rule |
| SEPA, three checks, with the three history rules | bounds 3,3,3, 8 GB heap, 28 GB cap | hold: 39 s; 15 h and 3 h 21 min for the two halves of the step; 5 min |
| SEPA step, the transition the halves missed (60 of 0 to 60) | bounds 3,3,3 | disabled: an Attempt sits at depth four, so every Attempt transition is vacuous at three nodes |
| Travel booking, initial state and implication | bounds 2,2,2 | hold |
| Travel booking, step | bounds 2,2,2 | holds in 1 h 9 min, on the sixth run; the five runs before it found a counterexample each, in 7 to 36 min: three generator gaps, one translation defect, one abstraction artefact |

*Correction of 4 November 2026, which qualifies every proof row above.* The pre-state of the step check was drawn with Apalache's `Gen(NodeBound)`, and `Gen` bounds every collection inside the value it generates, each node's visited set included. The history rules therefore held only for histories of at most `NodeBound` states: under the one-walk rule of 2 November, a node more than `NodeBound - 1` hops from its initial state had no representable pre-state, and the order at bounds 2, rerun one transition at a time, checked only the three transitions out of its first two states and reported the other 27 disabled. The earlier rule let a self-loop stand in for a predecessor, so the SEPA bounds-3 runs reached deeper, under the same cap. The history is now a rank per state over the whole state set, drawn by a constructor rather than by `Gen`, with a per-node counter for the next rank (a cardinality in its place doubled the solver's time and ran it to 18 GB), and the rules are literal per type and state. The rows above are kept as the record of the loop; the proof claims of sections 6 and 13 rest on the reruns below, one transition per solver process, the invariant checked after the step only.

| Check | Bounds | Result |
|---|---|---|
| Order, initial state / implication | 2,2,2 | hold: 55 s, 76 s |
| Order, step, 24 transitions pass, 3 disabled, 3 vacuous | 2,2,2 | holds: 1 h 24 min of solving, 2 to 7 min per transition; the vacuous are the operator's cancels (outside events are not injected into the typed specification yet), the disabled Refuse, the lost move without loss, and the dispatch move |
| SEPA, initial state / implication | 2,2,2 | hold: 1 min 55 s, 6 min 36 s |
| SEPA, step, 17 transitions pass, 5 disabled, 39 vacuous | 2,2,2 | holds: 6 h 18 min of solving, 10 to 38 min per transition, under 5 GB; the vacuous are every Transaction and Attempt transition and the Batch transitions on events only a Transaction emits, which two nodes cannot hold and the queue skips from the transition table |
| Travel booking, with lost outcomes, initial state / implication | 2,2,2 | hold: 3 min 42 s, 6 min 9 s |
| Travel booking, with lost outcomes, step | 2,2,2 | 44 transitions pass (28 h 39 min of solving, median 30 min), 10 disabled by the effects bound of two, of which 7 pass at a bound of five (6 h 40 min), one is the dispatch move, and two fail on a reservation that visited its cancelling state with no cancel effect, a rule written but not yet rerun; 2 vacuous; 3 fail, all the stale command of the previous retry cycle (the frontier, below); a fourth failure, a lost charge without a timeout, was closed by a rule and passed on rerun |
| Order with two items pinned, three checks | 3,3,3 | hold: 57 s, 1 min 49 s; 19 transitions pass in 4 h 12 min, 11 disabled by the shape, the bound or outside events; the pair properties over items are exercised |
| SEPA four-node shape with an attempt, first Attempt transition | 4,3,3 | holds in 6 h 13 min at 12.4 GB; at that cost the shape's 44 transitions are some eleven days, so the four- and five-node shapes, and with them the pair property over attempts, are not reached under this encoding |

What a transition costs now is the cost of the pre-state: SEPA's first solver query, which satisfies the whole invariant over any history, took about 24 min under the first corrected encoding before the step was considered, against seconds under the capped one, which is the measure of how little that encoding was checking; a per-node counter in place of a cardinality in the history rules halved it, and the invariant checked after the step only brought the implication to under 7 min.

*The order of events, and the frontier.* The travel booking's retry cycles asked for history the first-entry ranks do not carry. Its first counterexamples under the corrected encoding were a reservation cancelled without a completed booking and a search still live on the other branch's path; the generator closed them with two rules (a state entered only by an effect's outcome implies the effect with that outcome; a live effect's owner cannot be on the path the other branch's self-emit opens). The next were stale events of the previous cycle: a cancel command still queued to a reservation that had since consumed the next cycle's booking command, a release notice still queued behind a booked notice. In the runtime these are unreachable because each node consumes its events in order. The specification now carries that order: a global clock counts the commits and the outcomes, each queued event is stamped when queued, and each node carries the stamp of the event it consumed last and the clock of its last transition. Four local rules follow: nothing queued for a node is older than what it consumed last; the queue's order agrees with the stamps; an event a node queued is no later than its last transition, and one as late as that was queued by the transition it took last; and whatever a node's last transition always queues, for itself, for the ancestor it routes to, or for each child, is still queued with that stamp or the target has consumed something at least as late. Two walk rules joined them, the previous state ahead of every visited state but the one just entered, and the states every path from a visited state to the current one must pass visited, restricted to the states other rules read (the full set of pairs, beside the previous-state rule, ran the solver past an hour on the implication alone). These closed the booked-notice case and the closings after a cancellation. Three cases remain, all one: a cancel command of the previous cycle still queued to a reservation that has consumed the next cycle's booking command. The stamps are consistent with them, because the evidence runs through consumed events whose stamps the state no longer holds. What would close them is counting, how often each node took each edge and how many commands each child consumed, with the graph fact that every return to booking passes reversal; that is the frontier of the generated invariant as it stands, and the one-time parametric proof of section 12 the other route, where in-order consumption is a theorem about the kernel rather than a stamp carried in the state.

The bounds are the sizes of the arbitrary state the step check starts from: nodes, queued events, effects. The first version of the typed specification, carrying the nested collections of the data, exhausted an 8 GB heap at the first step; the abstraction of section 5.3 and the specialisation made a step cost seconds.

The loop of section 5.3 was then run with the step check as the oracle, on SEPA and then on the order example through the same path with its schemas declared from Java. Some twenty counterexamples to induction were read at bounds of two, and three more at bounds of three (below). Every one was a state the runtime cannot produce, and every one became a rule derived from the definition, which the generator produces for any definition: the structural rules of section 5.3, the two lemma shapes SEPA first needed, and the six rules about effect instances the order example needed. No example needs a lemma file. With the examples' provable business invariants among the properties, all three checks pass on all three: the properties S1 to S3, and that a payment never succeeds without its debit, a transaction is never paid twice, a settled batch's transactions are settled, an order never ships unpaid, is never charged twice while a request may still be acted on, and holds no stock once cancelled, a trip is confirmed on exactly one completed charge and every reservation booked, a reservation is reversed with its provider only after a booking, and a failed trip has reversed every booking it made, hold in every reachable state of every input, under the abstraction of 5.3 and relative to the bounded shapes. (As measured before the correction of 4 November below; what stands after it is the table that follows the correction.)

The order example's first step check also found a real defect: an operator's cancel while a charge was in flight, after which the charge completed and its event reached a node that could not take it. No run of the simulator or of TLC had reached it, because neither sent an operator's event; the induction starts from every well-formed state. The example now defers a cancel until the charge settles and records a completed charge for a refund. The simulator and TLC since inject the events nothing in the definition produces (section 5.5), and with that TLC found the same cancel landing in two more states that had no answer to it, now handled or declared ignored; the SEPA definition gained the corresponding ignores for a cancel after screening and for outcomes a cancel overtook.

Two costs are the findings. The step check grew from 36 s with the structural invariant to 25 min with the full one, so the loop's iteration time is bounded by the solver on the invariant's size, and the shape of the invariant, quantifiers over pairs of effects and a fold over the queue per node, is what grows. And the bound is not a formality. The step check at bounds of three, given a 10 GB heap, found after 68 minutes a state the bound-two invariant admits that needs three nodes: a batch in its fallback state whose transactions are all screened, nothing queued, the file's own auto request the only thing moving. The state is unreachable, since a batch leaves its fallback state when the last screening result is routed to it, but the generated fallback rule, a disjunction over the two guarded entries into that state, could not say which entry had been taken. The repair is a history variable: each node of the typed specification carries the state it came from, which the runtime need not keep, constrained to the sources of the transitions into its current state, and the fallback rule is stated per entry. The general lesson is that a step check at bound k proves nothing about shapes that need more than k nodes, events or effects; the bound must be raised until the step check stops finding them, and each shape it finds is a rule the invariant lacked. Two more shapes followed at bounds of three, each after hours of solving: a history that skipped states, closed by requiring a node's current state to be reachable from every state it visited; and a queue still holding a child's event from before an auto transition the parent has since moved past, closed by what an auto request says about the order of the queue, that everything behind it, and everything that survives the node consuming it, came after the auto transition it fired. With the last rule the SEPA proof holds at bounds of three: 39 s for the initial state, 15 h and 3 h 21 min for the two halves of the step, 5 min for the implication. The bound-three invariant is the bound-two one plus rules; nothing in it names a bound, which is the start of the argument section 9 asks for. Two corrections belong with the bounds-three result. Apalache numbers the effect moves before the fired transitions, so SEPA has 61 symbolic transitions and the two halves had covered 60 of them; the last, run alone, is disabled at three nodes, as every transition of the fourth level is, since no three-node shape holds an Attempt. The bound a property needs is the depth of the type it quantifies over plus the siblings it relates: one success per transaction is a pair over attempts and is first exercised at five nodes, two items under an order at three. The step checks at four and five nodes therefore run shape by shape, the pre-state's nodes pinned by type and parent and one transition per solver process, resumable, which is the tooling the measurement in progress uses.

### 8.4 Translation fidelity

The repository's suite has 313 tests and about 2,700 assertions. The conformance suite agrees on random event sequences between the kernel and the reference model; the Java differential test agrees on every order between the methods and their extracted plans. Both are over the examples' handlers, that is, over the constructs the examples use, not over the subset's grammar systematically (RQ1).

## 9. Evaluation still to do

RQ1 — Fidelity per construct. For each construct of the subset, do the interpreter, P, TLC and the typed specification agree on the next state, the rejection and the intents? A corpus of generated programs, mutation testing, reference traces; report programs, states, mismatches and boundary cases.
RQ2 — Defects found. Grow the planted-defect set over hierarchy rules, terminal states and plan bodies; report counterexamples found by each backend, depth, time and memory.
RQ3 — Uncertainty exploration. Enumerate duplicated, reordered, lost and ambiguous outcomes with and without `--drop`; report premature resolutions, wrong retries and impossible transitions found, and separate modelled assumptions from provider behaviour.
RQ4 — Scale. Depth, width, outstanding intents and event alphabet against state-space growth and checker resources, for TLC and for the induction: the step check at four nodes, measured on one SEPA transition under the final encoding at 6 h and 12 GB (section 8.3), so some eleven days per four-node shape: it needs a cheaper invariant for the shapes or a split finer than a transition, and an argument that the invariant does not depend on the bound. What exists is an observation: no derived rule names a bound.
RQ5 — The runtime boundary. Crash before and after commit, dispatch and outcome persistence; compare committed traces with model traces.
RQ6 — Practical value. The same workflow in an existing durable orchestrator with explicit tests; effort to state properties, time to counterexample, defects found. A performance win is not a premise.
RQ7 — Generality of the derived invariant. Run the loop on a definition written by someone else, of a different shape; count the counterexamples that are runtime guarantees the generator does not yet derive against those that are the application's. Two examples shaped alongside the generator do not settle this. In progress with the travel booking (section 2.2): under the final encoding it holds on 51 of 59 transitions after ten counterexamples at bounds of two, eight of them guarantees the generator did not yet derive and now rules, one a translation defect, one an abstraction artefact, none the application's; the three that remain are one guarantee, in-order consumption across a retry cycle, that the history the generator derives cannot yet state (section 8.3).

## 10. Declarative business invariants

A definition states, as an `:invariants` section, properties of every tree beyond what the framework checks, in the plan IR's expression language over the nodes (types, states, parents, subtrees, data) and the effects (names, owners, statuses), with named predicates inlined by the compiler. Two findings of the design's review shape it. Properties split into *provable*, over the tree, the effects and scalar fields with quantifiers, and *checkable*, anything with a count, a sum or a collection field. And cardinality is stated as pair quantifiers, at most one, exactly one, none, since cardinality is among the costly encodings for the solver; every property the examples need has that form.

Implemented: the compiler validates every name against the definition and derives each property's class; the simulator evaluates the properties on every world it explores and the runtime oracle over every tree's rows, a violation naming the property and the node it fails for; the P model asserts them after every step and the TLC specification checks them as invariants, both classes; and the provable ones join the typed specification's properties, so the induction proves them (section 8.3). SEPA declares five, all provable; the order four, one checkable (the total charged is the lines' total, a sum); the travel booking five, all provable. Each example has a test that a planted defect the framework's properties cannot see is caught by its own property: an attempt that reports its debit done without requesting it is found by the simulator on the first world that pays it, and by TLC and the P checker. The first evaluation also found the reference model cancelling a terminal node's completed effects along with the live ones, which the kernel does not, a divergence the conformance suite had never compared.

The headline example is "one charge request per order", stated over every charge effect the provider may have acted on, not cancelled before dispatch and not definitely failed, since the example retries a refused charge under a new key; a request that timed out here may have succeeded there, so it still counts, and a retry after it is the violation. Whether the provider honoured the idempotency key is the adapter's contract, outside the kernel's record.

## 11. Threats to validity and limitations

*Local versus global transactionality.* One atomic checkpoint does not make independently committed payments or stock movements atomic. The runtime has a representation of uncertainty, not an undo.

*Authority versus observation.* The tree is authoritative as the committed business representation, not a real-time oracle of every participant's state, and it must keep unknown outcomes explicit.

*The subset.* Verification depends on the restricted subset. Reflection, concurrency, nondeterminism, overflow, exceptions or I/O in a handler break any unqualified correspondence; the extractor refuses them, and a code handler is abstracted, not verified.

*External contracts.* Retry-safe replay relies on participant-specific idempotency semantics, key identity, lifetime and request equivalence; status queries need documented consistency and correlation; operator decisions need trust and evidence policies. The models abstract all three to outcome events (section 3.4).

*The formal boundary.* The models do not represent PostgreSQL's locking and transaction internals; they assume the checkpoint-and-intent atomicity the kernel states.

*Property scope.* The business invariants proven are the examples' declared ones, in the provable class; a property over a sum or a collection field is checked, not proven, and a property over what the kernel does not record cannot be stated.

*Proof scope.* TLC's exploration is relative to the instance. The induction is relative to the abstraction of 5.3 and to the bounds the step check starts from: two nodes, two queued events and two effects for both examples, three of each for SEPA. A bound that does not fit a level of the hierarchy leaves that level vacuous: at three nodes none of SEPA's Attempt transitions is exercised, and a property over siblings is exercised only where the siblings fit. The abstraction also chooses the number of children a plan creates independently of the count the plan tests, which admits behaviours the runtime cannot produce. Model-to-runtime correspondence has conformance and differential evidence and no theorem.

## 12. Discussion and future work

The methodological point is that executable handler logic in a restricted application language permits mechanical derivation of the formal artifacts, through a bounded check, an exhaustive check and an induction, with no separate design to maintain. Its novelty must be judged against executable statechart translations and verified controllers, and against the measurements of section 8, which show where each backend stops.

The results reframe the claim: the inductive invariant of a queued hierarchical state machine is a function of its definition, on three examples of different shape and authoring language, the third written by someone else, with no lemma written by hand, and the declared business invariants ride on it without lemmas of their own; on the third it closes all but one guarantee, in-order consumption across a retry cycle, which names the next history the generator must derive. The loop that found the rules was a dialogue with the solver; for the third definition it was a check that failed, each time naming a guarantee the generator did not yet derive or a defect in the tooling, until the three failures left all named the same one. That places the work against inductive invariant inference for distributed protocols (section 7.4) rather than against code-to-specification correspondence alone: the generator is to this runtime what Kondo's regular invariants are to message passing, a fixed schema of guarantees instantiated per definition, with the application's part left to be written, here empty.

Three extensions would strengthen a publication. The third definition, written by someone else, is in hand and did what it was for: it found eight guarantees the generator lacked, a defect in the translation of branching plans, an artefact of the abstraction, and the frontier, with no lemma; closing the frontier is the counting history of section 8.3 or the parametric proof below. The generic part of the invariant, everything that does not mention a particular definition's states, is a candidate for a one-time parametric proof over an uninterpreted definition, Kondo's regular invariants as a library: it would turn "the kernel guarantees this by construction" from a belief rediscovered one counterexample at a time into a theorem per kernel version, and leave a definition's induction only its own part. Trace validation or a refinement proof would close the gap between the models and the PostgreSQL-backed runtime. Modelling the resolution policies as steps against a participant contract would let the models say something about the policies themselves, and connect to partial-observation supervisory control: the strongest global invariant enforceable with a given mix of retryable, queryable and manually resolvable operations.

## 13. Conclusion

We described an implemented transactional state runtime for hierarchical business processes over autonomous services: each event is one atomic checkpoint with its durable intents; participants act independently and report asynchronously; unresolved effects are explicit and resolved by declared policies. The executable Java and Clojure handlers are extracted into one IR and translated into P, into TLA+ for exhaustive checking with symmetry reduction, and into a typed, abstracted TLA+ specification on which an inductive invariant, derived from the definition, is checked by Apalache. The measurements say where enumeration stops, what a proof step costs and where the solver stops. The claim is limited: the framework's properties and the examples' declared business invariants are checked exhaustively for instances, and proven for every size on two examples under a stated abstraction and relative to a bound, with an invariant generated entirely from the definition and no lemma, and on the third on every transition but the three where one guarantee, in-order consumption across a retry cycle, is not yet derived; runtime refinement remains outside. The status note lists what remains.

## Status note

Where the measurements stand at the time of writing, 14 November 2026, with the shape-by-shape tooling of section 8.3 under the final encoding: the order and SEPA base proofs at bounds of two, the order with two items at three nodes, and the travel booking at bounds of two with lost outcomes are complete and in the table of section 8.3. SEPA's four-node shapes were measured on one transition, 6 h at 12 GB, and not run further, so the five-node shape, the first that exercises the pair property over attempts, is not reached. A rule for a reservation that visited its cancelling state without a cancel effect (a state entered only by requesting an effect implies the effect) is written and parked: with it the implication check ran past an hour at two effects bounds, so the two travel transitions it concerns are reported as open, with the three cross-cycle cases.

What remains for a submission beyond the preprint: the per-construct fidelity corpus (RQ1) and a larger planted-defect set (RQ2); injection of the outside world's events into the P model and the typed specification, which the simulator and TLC already do; tying the abstract count of a collection to the number of children created from it; trace validation or a refinement argument between the models and the runtime; a baseline comparison (RQ6); and, for the cross-cycle frontier, the counting history of section 8.3 or the one-time parametric proof of section 12.

References: the USENIX entries [50, 51, 52, 54] were checked against the proceedings pages, and [45, 46, 48, 49, 55, 47] against Crossref; [53] is cited by venue and pages, its DOI unresolved at the time of writing; the 2026 preprints [33, 34] were re-checked against arXiv on 14 November (titles and identifiers match); the consortium announcement [41] is cited as found, its page not fetchable by script; section 8.1's TLC counts were rerun on 14 November on the current definitions.

## Appendix A. The subset, and one transition in every form

The Java subset the extractor reads is the plan builder and what feeds it: reads of the node's data and the event's payload through a small value library (`Values.field`, `Values.number`, `Values.count`, `Values.isEmpty`), `equals` and `toString`, literals and locals, arithmetic and comparisons, the conditional expression, a request map built with `put`, an `if` whose branches return, a `for` over a collection that extends the plan or sums a term, and calls to the class's own private helpers, which are inlined. A method outside it fails assembly with the construct named, or is marked as code and abstracted. The plan IR the kernel interprets has the ops `set`, `inc`, `call`, `store`, `await`, `emit`, `emit-to`, `child`, `timeout`, `each`, `let`, `when` and `if`, over expressions on the node's data, the payload, bound variables, counters, collection size and sums, arithmetic, comparison and logic; names of events, effects and child types are literals, never computed.

The order example's first transition, an order placed, in every form the tooling produces. The Java method, as written by the application:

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

The plan the extractor reads from it, which is the IR the kernel runs and what a Clojure definition would write directly:

```clojure
{:node-type "Order" :from "ORDER_NEW" :on "OrderPlaced" :to "ORDER_VALIDATING"
 :plan [[:set [:customer] [:payload :customer]]
        [:set [:items] [:payload :items]]
        [:if [:= [:count [:payload :items]] 0]
         [[:emit-to :self "OrderRejected"]]
         [[:emit-to :self "OrderValid"]]]]}
```

Its P translation, a function of the kernel machine over dynamic values:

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

Its TLA+ operator for TLC, over the same dynamic values, an accumulator threaded through the ops:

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

And its typed operator for Apalache, over the schema's scalar fields: the collection is not carried, so its count is an arbitrary integer, and the record field is typed:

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

The transition's action binds the result once and commits it, `LET r == Plan_16(id, n.data, q.payload, nodes, nextId, kids) IN Commit(i, 16, "ORDER_VALIDATING", FALSE, FALSE, r, "Order")`, which is the binding section 5.4 describes.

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
