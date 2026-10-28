# Declarative business invariants

Specification, 2026-10-27. Status: proposed, not implemented.

## 1. Purpose

The execution framework is checked: the simulator, the P model and the TLA+ specification
verify that a definition's process cannot reject an event, leave a child in a state its parent
forbids, or stop with a live root. None of that says whether the business system built on the
framework behaves correctly: whether a customer is ever charged twice, whether a payment can
succeed without its debit, whether a cancelled order gives its stock back. Those are properties
of the application's data and effects, and the developer must be able to state them once and
have every checker enforce them.

This specification adds a section to the definition in which such properties are declared, in
the plan IR's expression language, over the two things the kernel records for every tree: its
nodes, with their types, states and data, and its effects, with their names, owners and
statuses. One declaration is then checked by the simulator on every explored world, asserted by
the generated P model after every step, emitted as an invariant of the generated TLA+
specifications, including the typed one the induction covers, and evaluated by the runtime's
invariant oracle over the database.

## 2. Where it lives

A top-level `:invariants` map in the definition, property name to property. A property is a
boolean form that must hold in every reachable state; it is a state invariant, evaluated after
every transition.

```clojure
:invariants
{:one-success-per-transaction
 [:forall :tx [:nodes "Transaction"]
  [:<= [:count [:nodes "Attempt" :under [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]] 1]]

 :success-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_SUCCEEDED"]]
  [:= [:count [:effects "account.debit" :owner [:var :a] :status ["COMPLETED"]]] 1]]}
```

Properties are compiled into the artifact like everything else, so they are hashed, pinned per
tree, and part of what `voucha model` and `voucha prove` generate.

## 3. Collections

A collection form yields a set of nodes or of effects, from what the kernel records.

| Form | Meaning |
|---|---|
| `[:nodes "Type"]` | every node of the type in the tree |
| `[:nodes "Type" :under e]` | those in the subtree of node `e` (not `e` itself) |
| `[:nodes "Type" :in ["S" ...]]` | those in one of the states |
| `[:effects "name"]` | every effect instance of that name in the tree |
| `[:effects "name" :owner e]` | those owned by node `e` |
| `[:effects "name" :owner-under e]` | those owned by a node in the subtree of `e`, `e` included |
| `[:effects "name" :status ["COMPLETED" ...]]` | those in one of the statuses |

Qualifiers combine: `[:effects "payment.charge" :owner [:var :o] :status ["COMPLETED"]]`. A
collection is a set; `:count`, `:forall` and `:exists` take it. Effect statuses are the kernel's:
`CREATED`, `DISPATCHED`, `ACKNOWLEDGED`, `COMPLETED`, `FAILED`, `CANCELLED`, and in the models
`LOST`.

## 4. Quantifiers and reads

| Form | Meaning |
|---|---|
| `[:forall :x coll body]` | body holds for every element, bound as `[:var :x]`; true for an empty collection |
| `[:exists :x coll body]` | body holds for some element |
| `[:implies a b]` | `a` false, or `b` |
| `[:state-of e]`, `[:type-of e]`, `[:parent-of e]` | a node's state, type, parent (`nil` for the root) |
| `[:data-of e :k & ks]` | a field of a node's data; `nil` when absent |
| `[:owner-of e]`, `[:status-of e]`, `[:effect-of e]` | an effect's owner node, status, effect name |
| `[:counter-of e :name]` | a counter the kernel maintains on node `e` |

Everything a plan expression allows is available with the same meaning: `:=`, `:<`, `:<=`, `:>`,
`:>=`, `:+`, `:-`, `:*`, `:count`, `:sum`, `:map`, `:get`, `:and`, `:or`, `:not`, `:nil?`, `:if`,
and literals. `[:data ...]` and `[:payload ...]` are not available: a property has no current
node and no event. The node read is `[:data-of e ...]`.

A bound variable is a node when its collection is `[:nodes ...]` and an effect when it is
`[:effects ...]`; the compiler rejects a node read on an effect variable and the reverse.

## 5. Named predicates

Properties stay readable when the recurring questions have names. A top-level `:predicates`
map holds them, each a function of one bound variable:

```clojure
:predicates
{:succeeded? [:fn :a [:= [:state-of [:var :a]] "ATTEMPT_SUCCEEDED"]]
 :debited?   [:fn :a [:= [:count [:effects "account.debit" :owner [:var :a] :status ["COMPLETED"]]] 1]]}
```

used as `[:pred :debited? [:var :a]]`. The compiler inlines a predicate at its use, so no
checker has a notion of a call; a predicate may use another, not itself.

## 6. The examples

SEPA:

```clojure
:invariants
{:one-success-per-transaction
 [:forall :tx [:nodes "Transaction"]
  [:<= [:count [:nodes "Attempt" :under [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]] 1]]

 :success-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_SUCCEEDED"]] [:pred :debited? [:var :a]]]

 :reversal-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_REVERSING" "ATTEMPT_FAILED"]]
  [:implies [:> [:count [:effects "account.reverse" :owner [:var :a]]] 0]
            [:pred :debited? [:var :a]]]]

 :paid-means-one-success
 [:forall :tx [:nodes "Transaction" :in ["TX_COMPLETED"]]
  [:= [:count [:nodes "Attempt" :under [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]] 1]]

 :batch-settled-means-transactions-settled
 [:forall :b [:nodes "Batch" :in ["BATCH_COMPLETED"]]
  [:= [:count [:nodes "Transaction" :under [:var :b]]]
      [:count [:nodes "Transaction" :under [:var :b] :in ["TX_COMPLETED" "TX_FAILED"]]]]]}
```

Order:

```clojure
:invariants
{:no-double-charge
 [:forall :o [:nodes "Order"]
  [:<= [:count [:effects "payment.charge" :owner [:var :o] :status ["COMPLETED"]]] 1]]

 :shipped-is-paid
 [:forall :o [:nodes "Order" :in ["ORDER_SHIPPING" "ORDER_COMPLETED"]]
  [:= [:count [:effects "payment.charge" :owner [:var :o] :status ["COMPLETED"]]] 1]]

 :charged-total-is-the-lines
 [:forall :o [:nodes "Order" :in ["ORDER_SHIPPING" "ORDER_COMPLETED"]]
  [:= [:data-of [:var :o] :total]
      [:sum :l [:data-of [:var :o] :items] [:* [:get [:var :l] :qty] [:get [:var :l] :price]]]]]

 :cancelled-holds-nothing
 [:forall :o [:nodes "Order" :in ["ORDER_CANCELLED"]]
  [:implies [:not [:data-of [:var :o] :stock-release-pending]]
            [:= [:count [:effects "inventory.release" :owner [:var :o] :status ["COMPLETED"]]] 1]]]}
```

The last SEPA property already names the kind of defect this section exists to catch: a
transaction reaching `TX_COMPLETED` by the SCT path with a success event the attempt never
earned would violate `paid-means-one-success` in the simulator on its first run.

## 7. What the compiler checks

Without evaluating anything: every type, state, effect and status name exists; a state in `:in`
belongs to the collection's type; a `:data-of` field is in the type's `:data` schema when schemas
are declared; every `:var` is bound and used as the kind its collection gives it; a predicate
exists, is applied to one argument, and does not use itself; the property is a boolean form.
Errors are `:invalid-invariant` with the property's name and the construct.

## 8. Where each property is checked

| Checker | How |
|---|---|
| the simulator | evaluated on every explored world, reported like I2 to I11 with the path to the violation |
| the P model | asserted after every step, the failing node or effect named in the message |
| the TLA+ specification | an invariant in the TLC configuration, with the trace on violation |
| the typed specification | part of `Properties`, so the induction covers it and a proof includes it |
| the runtime | `voucha check` evaluates it over the database's nodes and effects, so what was checked in the model is enforced on the rows |

The expression evaluator is the plan interpreter's with the collection and read forms added;
the P and TLA+ translations extend the plan translations the same way. A property adds nothing
to the state of any model: nodes and effects are already there.

## 9. What it deliberately does not say

- **Nothing about external systems.** `no-double-charge` is "at most one completed charge
  effect per order". Whether the provider honoured the idempotency key is the adapter's
  contract, checked by the adapter's tests and stated in its documentation. A property is over
  what the kernel recorded, which is also what makes it enforceable in production.
- **Nothing temporal.** "Every debit is eventually succeeded or reversed" is a liveness
  property. It belongs with `--liveness`, as a later `:eventually` section, not here.
- **Nothing about data the handlers do not record.** A property over an amount needs the
  amount in node data; the schemas say what is there.

## 10. Java

The same data, verbatim: `.invariant("no-double-charge", "[:forall :o [:nodes \"Order\"] ...]")`
on the profile builder, read as EDN. No Java-side DSL, so the property text is identical across
languages and the compiler sees one form.

## 11. Implementation order

1. The evaluator in `voucha.handler`: the collection and read forms over a world given as
   nodes and effects, which is the simulator's representation already.
2. The compiler: validation and inlining of predicates; properties into the artifact.
3. The simulator and the invariant oracle, which share the evaluator over different sources of
   nodes and effects.
4. The P and TLA+ generators.
5. The examples' properties, and a test that each catches a planted defect.
