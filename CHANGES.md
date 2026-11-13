# Changes

## 0.1.0 (unreleased)

### Features

- Transactional kernel: one event, one database transaction, one checkpoint. Hierarchical constraint
  validation against the tree's pinned artifact; no external I/O inside the transaction.
- Compiler emitting immutable, content-addressed execution artifacts, with actionable errors for
  hierarchical mistakes (terminal parent permitting non-terminal children, missing aggregation rules,
  effects emitted where not permitted, awaits no effect can satisfy).
- Closed declarative constraint vocabulary: parent state, ancestor state, aggregate counters,
  outstanding effects.
- Kernel-maintained parent aggregate counters tracking current membership.
- Effect lifecycle with acknowledgement as a distinct state, per-effect uncertainty policies
  (retry-safe / query / manual), dispatch retry with backoff, timeout scheduling, and callback
  correlation on external request id.
- Store effects sharing the effect lifecycle, with an idempotent write log.
- Standard `FileBatchTransaction` process profile, and a reference batch application covering four
  integration shapes: synchronous REST, store write, acknowledge-then-callback, and a queue send whose
  consumer answers later on another channel.
- Downward event routing (`plan/emit-to`), so a transition can command a child it just created.
- Callback correlation by `correlation_key` for integrations that return no request id.
- Java SDK: `@Transition` annotations and a fluent plan builder over the same core.
- Replay: audit, deterministic verification, and investigation ("why was this valid?").
- Invariant oracle (`voucha.invariants`, `voucha check`): ten store-level invariants every database must
  satisfy at any instant -- declared states, child-state allowances, counters vs. live children, no live
  effect under a terminal node, no effect stranded in DISPATCHING, event/checkpoint agreement, single
  dispatch for query/manual effects, unique idempotency keys, no stale events, replay fidelity -- each
  with a test proving it detects a hand-corrupted database.
- The kernel's `submit-event!` and `create-tree!` call `voucha.submit_event` and
  `voucha.create_tree`, widened with the edge-auth seam's actor and claims, a correlation key
  and the profile: one implementation of the application contract and one event-id
  derivation, and an undeclared event type or an unknown node is refused at submit rather
  than recorded and rejected at processing.
- The internal API: the worker's whole access to the tables, every read and write of the
  kernel, the dispatcher, the runtime and the operator reads, is a PL/pgSQL function in the
  `voucha` schema, `SECURITY DEFINER` with `EXECUTE` revoked from `PUBLIC`. A worker role is
  granted the surface with `voucha.grant_worker(role)` and has nothing on the tables; the
  test suite runs the order example as such a role. The repository namespaces are one-line
  callers; the invariant oracle keeps reading the tables itself.
- Kernel procedures (`docs/design/kernel-procedures.md`): the kernel's protocol-bearing writes
  are functions in the `voucha` schema. `voucha.claim_event` is the receipt-order claim and
  `voucha.commit_transition` the whole persist step as one call, records in as JSON arrays per
  table, in the kernel's order and under the node's lock version. The kernel computes and the
  database writes, so a later kernel in another language would call the same contract; it is
  also the round-trip fold the performance design pointed at next.
- The SQL interface (`docs/reference/sql-interface.md`): a schema `voucha` of functions and
  views, so an application starts trees and submits events from inside its own transactions
  (`voucha.create_tree`, `voucha.submit_event`, `voucha.intervene`), and a *participant* carries
  out an effect declared `:participant :sql` by claiming it (`voucha.claim_effects`), doing the
  work and reporting (`voucha.report_outcome`) in one transaction; the dispatcher applies the
  reports as callbacks. Artifacts carry a JSON catalog for the functions; the order example's
  warehouse runs as a participant in `voucha.example.order-participant`.
- Idempotency keys may name request fields (`:idempotency-key [:tree-id :node-id :attempt]`), so a
  node re-issuing an effect in a retry cycle creates a distinct intent instead of silently reusing
  the failed one; the reference profile's retried effect (sanctions screening) carries the cycle
  number, and a retried payment is a new Attempt node.
- Events addressed to a node are processed in receipt order: the kernel's claim never takes an
  event for a node while an older event for that node is still pending, so a response can no
  longer be processed -- and rejected -- before the send it answers (D19).
- Invariant I11 (no dead tree): a tree that is unfinished yet has nothing pending or in flight
  and has been quiet past a bound is reported, closing the liveness blind spot of I1-I10.
- Kernel conformance against an in-memory reference model (`voucha.model`): seeded random event
  sequences and seeded random plans are driven through both, and every node and outcome must
  agree; plus seeded fuzzing of the patch vocabulary round trip and a table of breaking compiler
  mutations each named by the compiler.
- Performance budgets (`docs/testing/budgets.edn`) gated in the test suite, a benchmark harness
  (`voucha.bench`) and a trend ledger (`clojure -X:test voucha.bench/record!`). Decoded artifacts
  are cached by their content-addressed id -- the kernel no longer transfers and re-parses the
  profile on every event -- and the receipt-order claim probe has a composite index for large
  backlogs.
- Auto transitions: a transition marked `:auto` fires on entering its state when its rules
  hold, the first declared one winning, so "are all the children done?" is a decision state
  with declared conditions rather than a check in handler code. The kernel raises the
  transition's event, keeps one decision request pending per node, and re-decides from the
  counters as they are when the request is processed. A transition that only moves the node
  needs no handler. Node types may declare `:hosts`, the state in which a child type's
  instances live. Both examples are reshaped around decision states; the no-pending-work
  events and the handler-side zero checks are gone.
- Composite states (`voucha.substates`): a node type's states may nest. Entering a composite
  enters its initial sub-state; a transition declared on a composite applies in every sub-state
  under it unless a more specific one is declared; anywhere a state is named a composite stands
  for its leaves. The compiler flattens before checking and keeps the tree for diagrams; the
  runtime sees leaves only. The Java builder has `composite(...)`.
- A second example, an order and its line items, written in Java (`example.OrderProfile`,
  `example.OrderHandlers`) and assembled by `voucha.example.order`.
- `voucha graph --mermaid` and `--plantuml` draw a definition as nested composite states, one per
  node type inside its container, so the hierarchy is visible; the examples' diagrams are in
  `docs/diagrams/` as Markdown with inline Mermaid.
- Java SDK: `Plan.emitTo` for targeted events; `@Transition` carries `parentState`,
  `parentStateForbidden` and `countersCoverChildren` rules; `ProfileBuilder` declares events,
  effects (`EffectSpec`) and upward routes, so a whole process can be written in Java. Nested
  Java maps and lists from the builder are converted all the way down.
- The command line is `voucha` (was `txsm`), with a `bin/voucha` launcher; library logging is
  kept to warnings in command output, and a missing database is reported in one line.
- `voucha init` overrides a real transition of the example (`file/received`) and, when run from a
  checkout, makes the new project depend on that checkout. The scaffolded smoke test asserts the
  store effect.
- `voucha.profile/derive-definition` now extends a node type's `:states`, `:terminal-states`,
  `:may-contain` and `:may-emit-effects` instead of replacing them, so a domain layer can add a
  state without restating the profile's list (with a test).
- `voucha.harness/node` reads a node for assertions the expectation helpers do not cover.
- Documentation rewritten for public release: a README, getting-started, concepts, SDK guide,
  testing guide and operator guide in the SEPA vocabulary, and a reference section for the
  definition format, effect lifecycle, CLI and admin API. Internal phase and audit references
  removed from guides and test docstrings.
- The reference example is now the SEPA instant payment example, a credit-transfer file in public ISO 20022 / EPC vocabulary
  (`File -> Batch -> Transaction -> Attempt`): control-sum validation per batch, sanctions screening
  per transaction, and per attempt a debtor-account debit, a send over SCT Inst (asynchronous,
  status inquiry on an unknown outcome) or SCT (synchronous), and a reversal of the debit on
  rejection.
- Compiler liveness checks (D14): a non-terminal state that can reach no terminal state, or an
  effect outcome no reachable transition consumes, is a compile error.
- Simulation executor (`voucha.simulate`, D16): explores interleavings of events and effect
  outcomes over the reference model, exhaustively or by seeded random walk, checking invariants,
  liveness at quiescence and expected states. Its first run found and led to the fix of a profile
  liveness bug: a batch (or file) entering an aggregation phase with nothing left to wait for now
  moves itself on (`BatchNoPendingWork`, `FileNoPendingWork`).
- `voucha model`: a complete P model of a definition, generated from the artifact -- the
  kernel's semantics (event order per node, routing, counters, hierarchy rules, auto
  transitions, effect outcomes) with the definition's tables -- plus a driver and the specs,
  and `--check` to run the P checker on it. A transition whose handler is a plan is translated
  exactly, over node data and payloads held as dynamic values, and the driver sends the first
  event with the payload the run gives (`--payload`), so the tree takes its shape from the
  data. A transition on a code handler is abstracted to what the definition declares it may
  do; `:creates` and `:commands` declare the children such a handler creates and the commands
  it sends them. Replaces the `export-model` skeleton.
- `voucha prove`: the model as a TLA+ specification (`voucha.model-tla`), every planned
  transition exact, checked exhaustively by TLC over the instance the run describes, with the
  exact state count; `--liveness` adds the temporal properties under weak fairness;
  `--symmetric` declares alike children interchangeable for TLC's symmetry reduction, for which
  node ids are base-suffix pairs, collections sets and the queue receipt-ordered. The image
  installs the TLA+ tools.
- `voucha prove --symbolic N` and `--inductive`: the typed TLA+ specification for Apalache
  (`voucha.model-apalache`), from the definition's `:data` and `:payloads` schemas, with every
  planned transition translated over typed records; Apalache's bounded symbolic check, and the
  three checks of an inductive invariant (well-formedness, the properties, the application's
  `--lemmas`), which hold for every size when they pass; `--bounds` sizes the step check's
  start states. The SEPA profile declares its schemas. On it the specification type-checks and
  the initial-state check passes; the step and implication checks exhaust memory at the
  bounds tried, the data being the cost, which the next step addresses. The image installs
  Apalache.
- The typed specification abstracted and specialised: integer ids allocated fresh, scalar
  fields only (collections are not carried; a loop over records creates a checker-chosen number
  of children with arbitrary records, a count or a sum is an arbitrary integer), counting rules
  as quantifiers, and one action per transition with literal states, guards and emits, no table
  indexed symbolically, which cut a step of the SEPA specification from minutes or memory
  exhaustion to seconds. The invariant the induction starts from carries what the runtime
  guarantees, derived from the definition: child types and the creating parent's states, who may
  have sent a queued event and where the sender is, effect outcomes matched to effects, one auto
  request per node, creation commands first, and every node accepting its queued events in
  order. `--bounds` defaults to 2,2,2.
- The SEPA example proven inductive: the generated invariant gains the progress guarantees
  (outcome events carry their effect instance, one pending instance per specification, a live
  effect's owner in its awaiting states, an enabled auto transition poked, transient states
  with their event queued, fresh children with their command, and a node that is not done
  having something moving on its line), and `resources/example/batch/lemmas.tla` holds the
  six lemmas of the application; `voucha prove ... --inductive --lemmas` passes all three
  checks at the default bounds.
- Two lemma shapes derived: what a cover guard guarantees afterwards where it dominates, and
  what a fallback state means; SEPA's lemma file shrinks to the two lemmas that hold for
  reasons in the data. Schemas from Java: `voucha.sdk.Schema` and `.data(field, type)` and
  `.payload(event, field, type, ...)` on the profile builder, the types as the EDN text the
  Clojure API uses; the order example declares its schemas and generates its typed
  specification.
- Declarative business invariants, the compiler step (`voucha.invariant`, design in
  `docs/design/invariants.md`): `:invariants` and `:predicates` in the definition, properties
  over the nodes and effects in the plan IR's expression language with quantifiers, validated
  against the definition (`:invalid-invariant`), classified provable or checkable, predicates
  inlined, carried in the artifact; `.invariant`/`.predicate` on the Java builder. The SEPA
  and order examples declare their properties.
- Business invariants evaluated: the simulator checks them on every world it explores, and
  the runtime oracle (`voucha check`, `invariants/check-all`) over every tree's rows, a
  violation naming the property and the node it fails for. Each example has a test that a
  planted defect the framework's properties cannot see is caught by its own property. The
  reference model now cancels only a terminal node's live effects, as the kernel does.
- The SEPA proof needs no lemma file: the inductive invariant is generated from the definition
  entirely, and `resources/example/batch/lemmas.tla` is gone. The guard-closure rule gained the
  group form. The order example's induction found a charge completing after an operator's
  cancel, which neither the simulator nor TLC had reached; the example records it for a refund
  (`chargedAfterCancel`), with a test of the scenario.
- `voucha verify <app>`: one command for the checks, within a time budget (default 10m)
  shared over the stages: compile, every interleaving in the simulator, the P checker, TLC,
  and the induction with Apalache. The scenario is the app map's `:verify` entry; a stage that
  does not finish says so, a larger `--budget` takes it further, a missing checker is skipped
  and named. The checkers run under deadlines (`voucha.subprocess`). The determinism check is
  `voucha verify-replay`. The testing guide is rewritten for readers who are not verification
  specialists; the formal notes and measurements moved to `docs/design/verification-notes.md`.
- The typed specification binds a plan's result once per transition: inlined at each use, the
  copies drew their own arbitrary values and could take different branches of the plan, a
  spurious behaviour the travel booking exposed; every plan was also translated several times
  over. Two rules corrected for plans that branch or loop: an awaiting state needs an
  unconditional request, and a created child is present only where its creation is on every
  path; two added: a state entered by a branching plan holds one branch's products, and never
  both.
- `voucha prove --inductive --skeleton T,T:0,...`: pin the tree shape the step check starts
  from, one run per shape, for step checks beyond the default bounds; the history of a node
  must be one walk from its initial state (the travel booking's first counterexample).
- A third example, the travel booking of OMG's *BPMN 2.0 by Example* (section 9) transcribed as
  a definition (`voucha.example.travel`, `docs/examples/travel.md`): a trip with a flight and a
  hotel reservation, the client's replies as effects answered by callbacks with 24-hour
  timeouts, bookings and the charge under the query policy, compensation through the
  reservations and two retry limits, five provable business invariants. The simulator found the
  cycle defect in its first version, a failure left from the last cycle passing for this one's.
  Passed the induction at the default bounds with no lemma, after five counterexamples to
  induction that were the generator's and the translation's, not the process's; the proof is
  being rerun under the corrected history (below).
  The fake effect adapter records each call's request.
- The order of events is history too: a clock, a stamp on each queued event, each node's last
  consumed event and last transition, with the rules in-order consumption gives, and two walk
  rules; a lost call has a timeout; a state entered only by an effect's outcome implies the
  effect; a plan commanding children named by a collection commands every child. The travel
  booking with lost outcomes holds on 44 of 59 transitions at the default bounds and seven
  more at an effects bound of five; the three
  that fail are one cross-cycle case the invariant cannot yet see (the notes say what it would
  take). The transition table carries the nodes each transition needs, and the queue skips what
  a bound cannot hold.
- The history of a node is a rank per state over the whole state set, drawn by a constructor,
  with a per-node counter for the next rank. Before, the visited set and the ranks were drawn
  inside the node by `Gen`, which bounds every collection it generates at the node bound, so
  with the history one walk from the initial state a node more than `NodeBound - 1` hops from
  its start had no pre-state: its transitions were reported disabled and never checked, and the
  bounds-2 passes of 2 and 3 November checked little (the order: 3 transitions of 30). The order
  and SEPA are re-proven at the default bounds under the corrected encoding, one transition per
  solver process; the cost is now that of the pre-state, 2 to 6 minutes per transition for the
  order and about half an hour for SEPA. A lost call's timeout event is the one its effect or
  its requesting transition declares, and a call with neither is only ever awaited (two
  counterexamples under `--drop`, where the field was unconstrained).
- The step check at bounds of three, SEPA: each shape it found was a state the bound-two
  invariant admitted that needs three nodes, unreachable, and each became a rule. A node of the
  typed specification carries the state it came from and the states it visited, variables of
  the proof only: every visited state was entered from a visited one, the current state is
  reachable from each of them, a queued event's source visited both ends of a transition that
  emits it, a child in a state only a command reaches has a parent that issued it, and once a
  cover-guarded auto transition has fired, the children are in the counted states or past them,
  and so is everything they queued after an auto request or that survived the parent consuming
  one. The bounds-three step is run in two halves by transition index, one memory-capped solver
  process at a time (`docs/testing.md`).
- The kernel's round trips: the claim is the kernel transaction's first statement
  (`event/claim-one!`, one lock held until the transaction ends, instead of a claim released
  and re-taken), the locking reads carry the tree's artifact and the clock, the auto
  decisions after a transition read the rows the transaction wrote. About 12 statements per
  event from 16, one transaction from two; the gate's throughput doubled to 228 events per second
  and the budgets are raised. `kernel/process-locked!` processes an event already locked;
  `process-event!` by id is unchanged for callers.
- The claim-order index (`ix_event_log_claim_order` on `status, received_at, event_id`): the
  claim against a backlog aimed at one node probed every candidate before returning the first,
  113 ms at 5,000 pending and quadratic to drain; in the claim's own order it is one probe,
  and the gate's backlog drain went from 262 to 772 events per second.
- Performance tests that find the platform's bottlenecks (`docs/design/performance.md`,
  `dev/voucha/perf.clj`): statement accounting in `voucha.db` (every statement's class,
  table, text and time when `*accounting*` is bound), event latency from the rows, and the
  first scenarios, event anatomy, transaction anatomy and claim cost. First finding: the test
  fixture and the benchmark harness used the embedded server's own datasource, a new
  connection per transaction at 3 ms, two per event; behind the production pool the gate's
  throughput tripled (107 events per second end to end, 267 draining a backlog) and the
  budgets are reset. The dev server and the scaffold's generated test use the pool too.
- The outside world's events: the simulator and the TLC specification inject an event nothing
  in the definition produces (`compiler/external-events`), once per node and event where the
  node's state handles it, so an operator's cancel at any moment is explored; the order
  example's late-charge race is found by the simulator with the earlier design.
- Business invariants in the proof: the provable ones are part of the typed specification's
  `Properties`, so `voucha prove --inductive` proves them with the framework's, and the report
  names them; a checkable one is left out and named. Both examples prove with theirs and no
  lemmas: SEPA's five in a 25-minute step check, the order's three in 11 minutes.
- Business invariants in the models: the generated P model asserts them after every step and
  the TLC specification checks them as invariants, both classes, so `voucha model --check` and
  `voucha prove --check` report a violation with the schedule or the trace to it.
- Java handlers read as plans (`voucha.sdk.java-plan`, phase C of the handler IR): with the
  handlers' source files given as `:sources`, every annotated method in the extractor's subset
  becomes a `:plan` on its transition; a method outside it fails assembly by name, or stays code
  with `@Transition(code = true)`. `voucha.sdk.Values` holds the reads the subset uses. The IR
  gains `:*`, a sum of a term (`[:sum :x coll term]`) and a value-level `:if`, in the interpreter
  and the P model. The order example's handlers are all read as plans.
- The order example runs against real data: its effects reach a warehouse, a payment provider
  and a carrier, each an adapter over tables in the same database that the example's own
  migrations create; a catalogue and customers are loaded at start, and `voucha dev --scenario N`
  places N generated orders. An app may bring `:migrations`, `:setup`, `:adapters` and
  `:scenario`; `voucha.migrate/migrate!` takes a migration directory.
- Handlers as data (`voucha.handler`, D17): a transition's `:plan` is its handler as a vector
  of ops with expressions over node data and payload, interpreted by the kernel; the compiler
  validates it without running it and derives `:effects`, `:await`, `:emit`, `:creates`,
  `:commands` and `:timeout` from it. The SEPA example's handlers are all plans; its registry
  is empty. A registered function under a planned transition's symbol is not called. The
  reference model now orders an auto request among the events of the same step by id, as the
  kernel does.
- `:ignores` on a node type: events a state drops as ignored instead of rejecting, as a failed
  transaction does with the batch's pay command. The Java builder has `ignores(...)`.
- `voucha simulate`: the simulator as a command. One tree from its root's first event, every
  interleaving of events and effect outcomes or seeded random walks, with no database; a
  rejected event is now a reported violation, as a command sent twice would produce.
- Stranded-effect reclaim: an effect left in DISPATCHING past the dispatcher lease (a dispatcher that
  died between the adapter call and recording the outcome) is resolved by its uncertainty policy --
  retried under its idempotency key, queried, or parked -- never re-dispatched blindly.
- Inspection, chain views, Graphviz export, determinism linting, health metrics, and the `voucha` CLI.
- Test harness with scripted fake effect and store adapters.
- `voucha dev`: kernel, dispatchers, embedded PostgreSQL, fake adapters for every effect lacking a real
  one, and an admin API in one process. `voucha init` scaffolds a project that boots under it.
- Admin API (dev mode, loopback, no auth): create a tree, post events, read tree/node/why/chain and
  health, and inject acknowledgements, completions, failures and timeouts without a REPL.

### Fixes

- Hierarchical constraint reads are now locked for the life of the transition that made them
  (design §54). A transition validated against its parent's state could previously commit after that
  parent had concurrently moved, because ancestor reads took no lock and nothing revalidated them at
  commit. Ancestors a constraint reads are loaded `FOR SHARE`; a transition that will write its
  parent's aggregate counters takes `FOR UPDATE` there instead of upgrading later. Locks are acquired
  shallowest-first, which is what keeps the kernel deadlock-free. Siblings that only read their parent
  still advance in parallel.
- The effect lifecycle terminates. A node reaching a terminal state now cancels the effects it still
  owes rather than stranding them: an effect that never left the runtime is closed, and one that may
  have reached the external system is closed *and* flagged for an operator, because cancelling an
  effect here does not undo it there. Such effects appear in a new `metrics/unresolved-external-work`.
- Effects carry their own completion timeout (`:completion-timeout-ms`, `:timeout-event`), distinct
  from the transition-level timeout that acknowledgement disarms. An acknowledged effect that never
  completes now becomes `TIMED_OUT` and drives its owner node.
- Handler-returned plans are validated against the artifact's declared events. An undeclared event type
  or an `emit-to` addressing a node that does not exist now aborts the transition instead of writing a
  durable event nothing can route. The compiler additionally warns about emissions no transition
  consumes and no routing rule mentions.
- A plan must land in the state its transition declares. Reaching some *other* state the node type
  defines used to be accepted, which made the artifact's declared edges — and everything derived from
  them, including the row lock the kernel takes before running the handler — untrue.
- A dispatcher whose adapter answers after its effect was cancelled no longer resurrects it. Adapters
  run outside the transaction, so an effect can go terminal mid-call; every write that moves an effect
  now refuses a terminal one, and emits no event, since no transition remains to consume it.
- An event is locked for the transaction that processes it. `claim-pending` releases its locks at
  commit, so two workers could process one event; the second would evaluate it against a node the first
  had already moved and overwrite the real outcome with a spurious `REJECTED`.

- Kernel persistence layer: generic execution-tree schema (`execution_tree`, `state_node`,
  `node_transition_log`, `event_log`, `effect_instance`, `effect_attempt`, `outbox`,
  `timeout_schedule`, `runtime_record`, `effect_write_log`, `execution_artifact`) with no
  process-profile assumptions.
- Optimistic locking on state nodes, allowing sibling nodes to advance in parallel within one
  logical execution tree.
- Append-only transition-log checkpoints carrying hierarchical context hash and constraint read-set.
- S-expression state patch format (`assoc-in`, `dissoc-in`, `inc-in`, `conj-in`) with a closed,
  serialisable operation vocabulary.
- Canonical EDN encoding and content-addressed hashing.
