# Handlers as data: the plan IR, and the P model over it

Plan, 2026-10-27. Realises D17 and completes D15. Clojure first; the Java extractor is a later
phase. Phase A implemented 2026-10-27: `voucha.handler`, `:plan` on transitions, compiler
validation and derivation, dispatch in kernel, model and replay, the SEPA example as plans.
Phase B implemented 2026-10-27: the P model translates plans exactly over dynamic values
(section 6 chose typed tuples from schemas; dynamic `map[string, any]` values proved simpler and
need no schemas, so schemas are deferred to the contracts phase), the driver takes the first
event's payload, and the abstraction remains for code handlers only.

## 1. Goal

Formal verification of the event handlers, not of the platform. A handler today is a pure
function from context and event to a plan, confined at runtime to what the artifact permits,
but written in a general-purpose language that no verifier reads and that the generated P model
can only over-approximate. The step is to write handlers in a small language that is part of
the artifact, executed by the kernel, and translated exactly into the model. Then the thing
that runs is the thing that is checked.

The language is not new: it is the plan API as data, with expressions over the node's data and
the event's payload, and plan-level branching. Everything the two examples' handlers do fits in
it (section 3). What does not fit stays a code handler, or an opaque pure function the model
treats as both outcomes.

## 2. The IR

A transition carries `:plan`, a vector of ops, instead of (or in addition to) `:handler`. The
target state is the transition's `:to`, not repeated in the plan.

Ops:

| Op | Meaning |
|---|---|
| `[:set path expr]` | `assoc-in` on node data |
| `[:inc path expr]` | `inc-in` on node data |
| `[:call effect {k expr}]`, `[:store effect {k expr}]` | create an effect with a request |
| `[:await "Event"]` | await an effect outcome event |
| `[:emit "Event" {k expr}]` | emit, routed upward by the routing rules |
| `[:emit-to :self "Event" {k expr}]` | emit to the node itself |
| `[:emit-to expr "Event" {k expr}]` | emit to a child by id |
| `[:child expr "Type"]` | create a child by id |
| `[:each :x expr op...]` | ops for each element of a collection, bound as `[:var :x]` |
| `[:let {:x expr} op...]` | bind a value once |
| `[:when expr op...]`, `[:if expr [op...] [op...]]` | plan-level branching |

Expressions:

| Expr | Meaning |
|---|---|
| literal | string, integer, boolean, nil |
| `[:data k & ks]`, `[:payload k & ks]` | a field of node data or event payload |
| `[:node-id]`, `[:counter :name]` | the node's id; a kernel-maintained counter |
| `[:var :x]`, `[:get expr :k]`, `[:select expr [k...]]` | a binding; a field of a record; a sub-record |
| `[:count expr]`, `[:sum expr :k]`, `[:map expr :k]` | over collections |
| `[:+ a b]`, `[:- a b]`, `[:str a b ...]` | arithmetic, string concatenation |
| `[:= a b]`, `[:< a b]`, `[:<= a b]`, `[:> a b]`, `[:>= a b]` | comparisons |
| `[:and ...]`, `[:or ...]`, `[:not a]`, `[:nil? a]` | logic; `:or` also serves as default |
| `[:opaque 'ns/sym expr...]` | a registered pure function; the model explores every result |

Names of events, effects, states and child types are literals, never computed, so the compiler
sees every event a plan can emit and every effect it can create without evaluating anything.
Expression-level `:if` is deliberately absent for the same reason; branching is at plan level.

Schemas make the IR typed, which the model needs and the compiler uses: `:data` on a node type
and `:payloads` per event, with types `:int`, `:string`, `:bool`, `[:list record]` and nested
records. Example:

```clojure
"Transaction" {:data {:amount :int :payment-type :string :screening-retries :int :attempts :int
                      :error :string}}
:payloads {"TransactionStartCommanded" {:tx-id :string :amount :int :payment-type :string}}
```

## 3. The examples, in IR

Every SEPA handler is covered; three are shown. The control-sum check:

```clojure
{:node-type "Batch" :from "BATCH_NEW" :on "BatchStartCommanded" :to "BATCH_VALIDATING"
 :plan [[:set [:transactions] [:payload :transactions]]
        [:if [:and [:or [:nil? [:payload :control-sum]]
                        [:= [:payload :control-sum] [:sum [:payload :transactions] :amount]]]
                   [:or [:nil? [:payload :count]]
                        [:= [:payload :count] [:count [:payload :transactions]]]]]
          [[:emit-to :self "BatchValidated"]]
          [[:emit-to :self "BatchRejected"]]]]}
```

Children from a payload collection, each commanded with a projection of its record:

```clojure
:plan [[:set [:children] [:map [:data :batches] :batch-id]]
       [:each :b [:data :batches]
        [:child [:get [:var :b] :batch-id] "Batch"]
        [:emit-to [:get [:var :b] :batch-id] "BatchStartCommanded"
         [:select [:var :b] [:transactions :control-sum :count]]]]]
```

A bounded retry:

```clojure
:plan [[:if [:< [:or [:data :attempts] 0] 3]
         [[:inc [:attempts] 1] [:emit-to :self "TransactionRetry"]]
         [[:emit-to :self "TransactionGaveUp"]]]]
```

What remains outside the IR in the SEPA example: nothing. The order example is Java and keeps
its code handlers until the Java phase; it is the regression case for code handlers.

## 4. Execution

`voucha.handler` interprets a plan: reads come from the context the kernel already builds, so
the interpreter sees exactly what a code handler sees; writes accumulate into a `voucha.plan`
plan, which then goes through the same validation and persistence as today. Patches apply in
order, as now. The kernel, the reference model and the simulator all dispatch on the transition:
`:plan` runs the interpreter, `:handler` runs the registered function, both allowed on one
transition only if they agree (a migration aid, checked by replay). Opaque functions are
registered like handlers and must be pure.

Consequence: the handler is in the artifact, so a change to handler logic changes the artifact
id, is pinned per tree, and is replayed under the rules that governed it. Today handler code
changes are invisible to pinning.

## 5. Compiler

The compiler validates a plan without evaluating it: known ops and expressions only; effects
permitted for the node type; awaited events producible by the plan's effects; emitted events
declared and, for `:emit`, routed; child types contained; `:emit-to :self` events handled by
the `:to` state or one reachable from it; paths and fields consistent with the schemas when
schemas are given; `:each` only over list-typed expressions. It derives from the plan what the
declaration keys carry today, `:emit`, `:effects`, `:await`, `:creates`, `:commands`, for the
diagrams, the routing checks and the model, and reports a mismatch if they are also declared.

Totality follows from the form: a plan has no exceptions and no missing branch. The runtime
checks that would still fire are type errors on data that violates a schema, which the kernel
reports as a failed event, as it does for any handler error.

## 6. The P model over the IR

The generator (`voucha.model-p`) gains, per node type, a named tuple for its data from `:data`,
and per event a tuple for its payload from `:payloads`, carried on the queued event. Each
`:plan` becomes a P function on the kernel machine that reads the node's pre-transition data
and the payload, and applies the ops directly: writes to the node's data, children created,
events enqueued, effects added. Translation is one-to-one: `:each` is a loop, `:if` a branch,
`:sum` a loop, `:opaque` a `choose` over the declared result type.

The driver takes the first event's payload from an EDN file, the same `--payload` the
simulator takes, so the tree's shape comes from the data as it does in production and the
`--children` option applies only to transitions still on code handlers. For those, and only
those, the current abstraction stays: one of the declared emits, every child commanded.

Effect outcome payloads are unknown to the model; their fields take the schema's default values,
which is enough because handlers only store them. A plan that branches on an outcome field is
flagged by the compiler as needing an `:opaque`, so the model explores both branches.

With that, the model is exact for IR handlers: liveness and the business properties carry over
to the code, because the code is the IR.

## 7. Phases

- **A. IR and interpreter.** `voucha.handler`; `:plan` on transitions; compiler validation and
  derivation; kernel, model and simulator dispatch; schemas. Port every SEPA handler; the
  registry in `voucha.example.batch` becomes empty. All existing tests, the conformance tests
  and the simulator pass unchanged, which is the proof that the interpreter does what the code
  did. Tests for the interpreter on each op and for every compiler rejection.
- **B. The model over IR.** Typed data and payloads in P; handler functions; the payload-driven
  driver; the abstraction kept only for code handlers. The SEPA model checks clean with exact
  handlers, and the two fault-injection tests keep finding their bugs.
- **C. The Java extractor** -- implemented 2026-10-27 (`voucha.sdk.java-plan`): annotated
  methods in a declared subset are read from source with JavaParser into the same IR, private
  helpers inlined, `code = true` opting a method out; the order example is all plans, and a
  differential test runs the same orders through the methods and the plans. 
- **D. The TLA+ backend** -- implemented 2026-10-27 (`voucha.model-tla`, `voucha prove`): the
  same model as a TLA+ action system over dynamic values (functions from field name, a model
  value for absence; TLC cannot ask a value its type, so the helpers compare with the model
  value and print), plans as operators with loops and sums as recursive operators, checked
  exhaustively by TLC with the exact state count, and liveness under weak fairness. 
- **E. Symmetry and the typed specification** -- implemented 2026-10-27. `--symmetric` for TLC's
  symmetry reduction, which required ids as base-suffix pairs, collections as sets and the queue
  in receipt order. `voucha.model-apalache` emits the typed specification from the schemas of
  section 2 (now in the SEPA profile as `:data` and `:payloads`, with `[:maybe T]` for a field a
  handler tests for absence) with folds for loops and the ancestor walk unrolled; `--symbolic`
  runs Apalache's bounded check and `--inductive` the three checks of the inductive invariant,
  with `--lemmas` for the application's strengthening. Measured on SEPA: type-checks, the
  initial-state check passes, the step and implication checks exhaust memory even at small
  bounds because the typed data (nested sets of records) made the symbolic start state huge.
- **F. The abstraction and the specialisation** -- implemented 2026-10-28. The typed
  specification keeps what a proof reads: integer ids allocated fresh; scalar fields only, with
  collections not carried (a loop over records creates a checker-chosen number of children up
  to the `--children` bound, each commanded with an arbitrary record; a count or a sum is an
  arbitrary integer); counting rules as quantifiers. The definition is specialised per
  transition: one action each with literal states, guards, destination and emits, and no table
  indexed by a symbolic value. Measured on SEPA, one symbolic step: 279 s with the tables as
  operators (Apalache rebuilt the 45-transition sequence at every reference, a million tuple
  cells), out of memory with the tables as constants (Z3 compared every nested cell of the
  records), 25 s specialised. The invariant the induction starts from carries what the runtime
  guarantees, derived from the definition, found by reading the step check's counterexamples
  one by one: child types and where the creating parent can be (the target state of the
  creating transition or one reachable from it), who may have sent a queued event and where
  the sender can be, effect outcomes matched to effects, one auto request per node, creation
  commands first, and every node accepting its queued events in order from its state now,
  simulated as a fold over the queue with the destination table as literal cases, which is the
  rule a queued system needs for the step to close. With it the step check at bounds 2,2,2
  finishes in under a minute; at 3,3,3 it did not finish in fifteen minutes, the post-state's
  queue and tree being the cost, so 2,2,2 is the default.
- **G. The SEPA proof** -- 2026-10-30. The lemma loop run on SEPA: fourteen counterexamples
  read. Eight were runtime guarantees the invariant lacked and are now generated (loss only
  when enabled; outcome events carrying their effect instance; only the last instance of a
  specification pending; a live effect's owner in its awaiting states, computed as the closure
  from the requesting transition avoiding the outcome events, and such an owner having one
  pending; an enabled auto transition poked; a state entered only by self-emitting transitions
  having the event queued; a fresh child having its creation command queued; and the per-node
  progress rule, the inductive form of `NotDead`: a node that is not done has an event or a
  live effect on its line). Six are the application's, in
  `resources/example/batch/lemmas.tla`: what the cover guards guarantee about the children, and
  what the fallback states mean. With them all three checks pass at bounds 2,2,2: init 25 s,
  step 16 min, implies 30 s. The step check's cost grew with the invariant, from 36 s to 16
  min, which bounds how far this loop scales without the solver's help.
- **H. Derived lemmas, and the Java path** -- 2026-10-30. Four of SEPA's six lemmas were of
  two structural shapes and are now generated: what a cover guard guarantees afterwards, in
  every parent state that, from where the children were created, is only reached through the
  guarded transition (the closure of the counted states under the child's transitions); and
  what a fallback state means, for states entered only by unguarded auto transitions beside
  a guarded one. The two that remain in `lemmas.tla` hold for reasons in the data (a paying
  batch's transactions are past screening because a settlement comes from a transaction that
  was commanded to pay; a settled transaction's attempts are done because it has one in flight
  at a time). `voucha.sdk.Schema` and `.data`/`.payload` on the Java profile builder declare
  the schemas as the EDN text the Clojure API uses, so the order example generates its typed
  specification too. Bounds of three, measured with the full invariant: the step check found
  its step and verified 26 of the invariant's conjuncts in 29 minutes, then Z3 ran out of
  memory under a 14 GB cap; the result stands at bounds of two.
- **I. No lemmas, and a second example** -- 2026-10-30, later. Rerun without the lemma file,
  SEPA passes all three checks: the two remaining lemmas were redundant with the generated
  rules, and the inductive invariant is entirely derived from the definition. The
  guard-closure rule gained the group form, a state every path to which passes one of several
  guarded transitions, which the order example needed. The order example's first step check
  then found a real gap: an operator's cancel while the charge is in flight, after which the
  charge completes and its event reaches a node that cannot take it; neither the simulator
  nor TLC sends operator events, the induction starts from every well-formed state. The
  example now defers a cancel until the charge settles and records a completed charge for a
  refund. Six more generated rules came from the order example's counterexamples (an outcome
  queued at most once per instance, a consumed outcome placing its owner after the transition
  that took it, a cancelled effect under a terminal owner, a pending effect's owner in its
  awaiting states, a self-emitted event that only an outcome produces having that outcome
  consumed and not queued behind a pending one). With them both examples pass all three
  checks with no lemmas: the order example's step in 570 s, SEPA's in 23 min.
- **J. The outside world, and the business invariants proven** -- 2026-10-31. The provable
  business invariants join the typed specification's `Properties` (invariants.md, step 5).
  The simulator and TLC inject the events nothing in the definition produces
  (`compiler/external-events`), once per node and event where the node's state handles it,
  which is what the induction had and the checkers lacked; on the order example TLC found an
  operator's cancel landing in states that had no answer to it, now a cancel path from the
  charged state and declared ignores where it is too late, and SEPA declares the same for a
  cancel after screening. Measured, 2026-10-31: both examples pass the three checks with
  their business invariants and no lemmas, SEPA's step in 25 min, the order's in 11 min.
  Still out: SMT contracts over a plan; the P model injecting the outside world's events.
- **K. The bound, and a history variable** -- 2026-10-31. The step check at bounds of three,
  with a 10 GB heap under a 26 GB cap, ran 68 minutes and found a state the bound-two
  invariant admits that needs three nodes: a batch in its fallback state whose transactions
  are all screened, nothing queued, the file's auto request the only thing moving. Unreachable,
  since the batch leaves the fallback state when the last screening result is routed to it,
  but the fallback rule, generated as a disjunction over the two guarded entries, could not
  say which entry had been taken. The typed node now carries `prev`, the state it came from
  (set on every transition, empty for a fresh node, constrained to the sources of the
  transitions into the current state), and the fallback rule is stated per entry: from S
  because every cover-guarded auto declared before the fallback from S failed, so for each a
  child is outside its counted states, or the parent has something queued. The lesson for
  the paper: a proof at bound k is a proof only if no shape the invariant admits needs more
  than k nodes, queued events or effects, and the bound has to be raised until the step
  check stops finding them.

## 8. Risks and the answers to them

- *Expressiveness.* The IR is kept to what the examples need; growing it into a language is
  what D17 warned against. Anything else is a code handler or an opaque function, both
  visible to the model as "any outcome".
- *Integers only.* Amounts are integers in minor units, as in the ISO 20022 files themselves.
- *Absent fields.* `[:data k]` of an absent field is nil, as in Clojure; `:or` gives defaults,
  and comparisons with nil are false. Schemas make absence a compile-time question for the
  model.
- *Two ways to write a handler.* Code handlers remain supported and tested, so a project can
  move one handler at a time; replay compares the two when both are present.
