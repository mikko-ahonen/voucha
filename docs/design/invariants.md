# Declarative business invariants

Specification, 2026-10-27, revised 2026-10-28 after review. Status: steps 1 to 3 of
section 13 implemented 2026-10-30 (`voucha.invariant`: the forms, validation, the class of each
property, predicate inlining, and the evaluator; the simulator checks the properties on every
world and the runtime oracle over the rows; the examples declare their properties, each with a
test that it catches a planted defect); step 4 implemented the same day (the P model asserts
the properties after every step, the TLC specification checks them as invariants, both
classes); step 5 implemented 2026-10-31: the provable properties are part of what the typed
specification proves; see section 13 for what the induction then found.

## 1. Purpose

The execution framework is checked: the simulator, the P model and the TLA+ specification
verify that a definition's process cannot reject an event, leave a child in a state its parent
forbids, or stop with a live root. None of that says whether the business system built on the
framework behaves correctly: whether a payment can succeed without its debit, whether a
transaction can be paid twice, whether a cancelled order gives its stock back. Those are
properties of the application's data and effects, and the developer must be able to state them
once and have every checker enforce them.

This specification adds a section to the definition in which such properties are declared, in
the plan IR's expression language, over the two things the kernel records for every tree: its
nodes, with their types, states and data, and its effects, with their names, owners and
statuses. One declaration is then checked by the simulator on every explored world, asserted by
the generated P model after every step, emitted as an invariant of the generated TLA+
specification for TLC, evaluated by the runtime's invariant oracle over the database, and,
for the properties the typed specification can carry, made part of what the induction proves.

## 2. Where it lives

A top-level `:invariants` map in the definition, property name to property. A property is a
boolean form that must hold in every reachable state; it is a state invariant, evaluated after
every transition.

```clojure
:invariants
{:one-success-per-transaction
 [:forall :tx [:nodes "Transaction"]
  [:at-most-one :a [:nodes "Attempt" :under [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]]]

 :success-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_SUCCEEDED"]]
  [:exists :e [:effects "account.debit" :owner [:var :a] :status ["COMPLETED"]]]]}
```

Properties are compiled into the artifact like everything else, so they are hashed, pinned per
tree, and part of what `voucha model` and `voucha prove` generate.

## 3. Two classes of property

The typed specification, which is what the induction proves over, carries a node's scalar
fields, the tree and the effects, and nothing else: no collection in node data, and a count or
a sum over one is an arbitrary integer there (testing.md, "Toward proof"). A property is
therefore one of two kinds, and the compiler tells them apart:

- **Provable.** Over the tree (types, states, parents, subtrees), the effects (names, owners,
  statuses) and scalar data fields, with quantifiers and the forms of section 4 but no
  cardinality. Checked by every checker, and part of `Properties` in the typed specification,
  so a proof includes it.
- **Checkable.** Anything else: a `:count` or a `:sum`, a read of a collection field. Checked by
  the simulator, the P model, TLC and the runtime oracle, and left out of the typed
  specification, where it would be trivially false or unexpressible.

`voucha compile` reports the class of each property. A property that was meant to be provable
and is not, because it counts where it could quantify, is the common mistake and the message
says which form to use.

A provable property is not proven by being declared. It joins the invariant the induction
checks, and the step check then has to show every transition preserves it, which in general
needs lemmas of the application's own, found through the `--lemmas` loop like the framework's
properties. Declaring the property makes the loop run on it; it does not shorten the loop.

## 4. Collections

A collection form yields a set of nodes or of effects, from what the kernel records.

| Form | Meaning |
|---|---|
| `[:nodes "Type"]` | every node of the type in the tree |
| `[:nodes "Type" :under e]` | those in the subtree of node `e` (not `e` itself) |
| `[:nodes "Type" :children-of e]` | the direct children of `e` of that type |
| `[:nodes "Type" :in ["S" ...]]` | those in one of the states |
| `[:effects "name"]` | every effect instance of that name in the tree |
| `[:effects "name" :owner e]` | those owned by node `e` |
| `[:effects "name" :owner-under e]` | those owned by a node in the subtree of `e`, `e` included |
| `[:effects "name" :status ["COMPLETED" ...]]` | those in one of the statuses |

Qualifiers combine: `[:effects "payment.charge" :owner [:var :o] :status ["COMPLETED"]]`. A
collection is a set. Effect statuses are the kernel's effect instance statuses as
`voucha.repo.effect` defines them, `CREATED`, `DISPATCHING`, `DISPATCHED`, `ACKNOWLEDGED`,
`COMPLETED`, `DISPATCH_FAILED`, `FAILED`, `TIMED_OUT` and `CANCELLED`, plus `LOST`, which only
the models have (an effect whose outcome never arrives); the compiler checks against that list.
The models carry a subset (`CREATED`, `DISPATCHED`, `COMPLETED`, `FAILED`, `CANCELLED`,
`LOST`), so a property over `DISPATCHING`, `ACKNOWLEDGED`, `DISPATCH_FAILED` or `TIMED_OUT` is
checked by the runtime oracle and vacuous in the models; the translation must say so. (The
2026-10-28 revision wrongly called `ACKNOWLEDGED` an adapter outcome only.)

`:under` is the subtree; in the typed specification it is the ancestor walk unrolled to the
depth of the hierarchy, which the generator knows. In both examples today every child type sits
directly under its parent type, so `:under` and `:children-of` coincide; they differ once a type
is nested deeper, and `:children-of` is the cheaper of the two everywhere.

## 5. Quantifiers, cardinality and reads

| Form | Meaning | Class |
|---|---|---|
| `[:forall :x coll body]` | body holds for every element, bound as `[:var :x]`; true for an empty collection | provable |
| `[:exists :x coll body]` | body holds for some element; body optional: the collection is not empty | provable |
| `[:none :x coll body]` | body holds for no element; body optional: the collection is empty | provable |
| `[:at-most-one :x coll body]` | no two distinct elements satisfy body; body optional | provable |
| `[:exactly-one :x coll body]` | one does and no other; body optional | provable |
| `[:implies a b]` | `a` false, or `b` | provable |
| `[:count coll]`, `[:sum :x coll term]` | the size of a collection, a sum over it | checkable |
| `[:state-of e]`, `[:type-of e]` | a node's state, type | provable |
| `[:root? e]`, `[:parent-of e]` | whether `e` is the root; its parent, defined only when it is not | provable |
| `[:data-of e :k]` | a scalar field of a node's data | provable |
| `[:data-of e :k & ks]` | a field of a collection in a node's data | checkable |
| `[:owner-of e]`, `[:status-of e]`, `[:effect-of e]` | an effect's owner node, status, effect name | provable |
| `[:counter-of e :name]` | a counter the kernel maintains on node `e` | provable, as a quantifier when compared with 0 or 1 |

The cardinality forms are the point of the class split. Every property the examples need is
"at most one", "exactly one" or "none", and each of those is a quantifier over pairs, which the
solver handles well; `Cardinality` is one of the costly encodings in Apalache and the generated
rules avoid it. `:count` stays for what really needs a number, and makes the property checkable.

Everything a plan expression allows is available with the same meaning: `:=`, `:<`, `:<=`, `:>`,
`:>=`, `:+`, `:-`, `:*`, `:get`, `:and`, `:or`, `:not`, `:nil?`, `:if`, and literals. `[:data ...]`
and `[:payload ...]` are not available: a property has no current node and no event. The node
read is `[:data-of e ...]`. `[:parent-of e]` has no absent value: `[:root? e]` is the test, and a
read of the parent of the root is a compiler error unless guarded by it, which the compiler
checks syntactically (`[:implies [:not [:root? e]] ...]` or `[:if [:root? e] ...]`).

A bound variable is a node when its collection is `[:nodes ...]` and an effect when it is
`[:effects ...]`; the compiler rejects a node read on an effect variable and the reverse.

## 6. When a property holds

A property is evaluated after every transition, the transaction that moved the node and
created its effects having committed. Most "state implies effect" properties are true at the
moment the effect completes, not at the moment the state is entered: an order enters
`ORDER_SHIPPING` because the charge completed, so `shipped-is-paid` holds on entry; an order in
`ORDER_CANCELLED` has asked for its stock back, and the release completes later. Two idioms
cover this:

- `[:implies <the node's own record of what is pending> ...]`, when the plan records the fact
  it is waiting on in a data field, as `stock-release-pending` does.
- `[:when-quiescent body]`: body is evaluated only in states with no queued event and no live
  effect, which the simulator, the P model and TLC already distinguish, and the runtime oracle
  approximates by its stale-event and stranded-effect bounds. A `:when-quiescent` property is
  checkable, not provable: quiescence is not an invariant of the typed specification.

## 7. Named predicates

Properties stay readable when the recurring questions have names. A top-level `:predicates`
map holds them, each a function of one bound variable:

```clojure
:predicates
{:succeeded? [:fn :a [:= [:state-of [:var :a]] "ATTEMPT_SUCCEEDED"]]
 :debited?   [:fn :a [:exists :e [:effects "account.debit" :owner [:var :a] :status ["COMPLETED"]]]]}
```

used as `[:pred :debited? [:var :a]]`. The compiler inlines a predicate at its use, so no
checker has a notion of a call. Predicates may use one another; the compiler orders them
topologically and reports a cycle, through any number of predicates, as an error.

## 8. The examples

SEPA, all provable:

```clojure
:invariants
{:one-success-per-transaction
 [:forall :tx [:nodes "Transaction"]
  [:at-most-one :a [:nodes "Attempt" :children-of [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]]]

 :success-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_SUCCEEDED"]] [:pred :debited? [:var :a]]]

 :reversal-only-after-debit
 [:forall :a [:nodes "Attempt" :in ["ATTEMPT_REVERSING" "ATTEMPT_FAILED"]]
  [:implies [:exists :e [:effects "account.reverse" :owner [:var :a]]]
            [:pred :debited? [:var :a]]]]

 :paid-means-one-success
 [:forall :tx [:nodes "Transaction" :in ["TX_COMPLETED"]]
  [:exactly-one :a [:nodes "Attempt" :children-of [:var :tx] :in ["ATTEMPT_SUCCEEDED"]]]]

 :batch-settled-means-transactions-settled
 [:forall :b [:nodes "Batch" :in ["BATCH_COMPLETED"]]
  [:forall :tx [:nodes "Transaction" :children-of [:var :b]]
   [:or [:= [:state-of [:var :tx]] "TX_COMPLETED"] [:= [:state-of [:var :tx]] "TX_FAILED"]]]]}
```

Order:

```clojure
:invariants
{:one-charge-per-order                                     ; provable
 [:forall :o [:nodes "Order"]
  [:at-most-one :e [:effects "payment.charge" :owner [:var :o]]
   [:not [:or [:= [:status-of [:var :e]] "CANCELLED"] [:= [:status-of [:var :e]] "FAILED"]]]]]

 :shipped-is-paid                                          ; provable
 [:forall :o [:nodes "Order" :in ["ORDER_SHIPPING" "ORDER_COMPLETED"]]
  [:exactly-one :e [:effects "payment.charge" :owner [:var :o] :status ["COMPLETED"]]]]

 :charged-total-is-the-lines                               ; checkable: sums a collection
 [:forall :o [:nodes "Order" :in ["ORDER_SHIPPING" "ORDER_COMPLETED"]]
  [:= [:data-of [:var :o] :total]
      [:sum :l [:data-of [:var :o] :items] [:* [:get [:var :l] :qty] [:get [:var :l] :price]]]]]

 :cancelled-holds-nothing                                  ; provable
 [:forall :o [:nodes "Order" :in ["ORDER_CANCELLED"]]
  [:implies [:not [:data-of [:var :o] :stock-release-pending]]
            [:exactly-one :e [:effects "inventory.release" :owner [:var :o] :status ["COMPLETED"]]]]]}
```

`one-charge-per-order` is stated over every charge effect the provider may have acted on:
not cancelled before dispatch, and not definitely failed, since after a provider's refusal a
new request is a retry, not a double charge (the simulator found that case on the first run:
the example retries a failed charge under a new attempt key). A request that timed out here
may have succeeded there, so it still counts, and a retry after it is the violation. Counting
completions would miss exactly the case that matters. What the property says is that the
kernel never asked twice while a request may still be acted on. Whether the provider honoured the idempotency key on the one request it did make, and
on its retries, is the adapter's contract, outside the kernel's record (section 10), and the
property's name should not suggest otherwise.

The fourth SEPA property names the kind of defect this section exists to catch: a transaction
reaching `TX_COMPLETED` by the SCT path with a success event the attempt never earned would
violate `paid-means-one-success` in the simulator on its first run.

## 9. What the compiler checks

Without evaluating anything: every type, state, effect and status name exists, the statuses
against the kernel's list; a state in `:in` belongs to the collection's type; a `:data-of` field
is in the type's `:data` schema when schemas are declared, and its class follows the schema's
type; every `:var` is bound and used as the kind its collection gives it; a read of the parent
of a possible root is guarded by `:root?`; a predicate exists, is applied to one argument, and
the predicates have no cycle; the property is a boolean form. The class of each property is
derived and reported. Errors are `:invalid-invariant` with the property's name and the
construct.

## 10. Where each property is checked

| Checker | How | Class |
|---|---|---|
| the simulator | evaluated on every explored world, reported like I2 to I11 with the path to the violation | both |
| the P model | asserted after every step, the failing node or effect named in the message | both |
| the TLA+ specification | an invariant in the TLC configuration, with the trace on violation | both |
| the typed specification | part of `Properties`, so the induction checks it and a proof includes it, lemmas permitting | provable only |
| the runtime | `voucha check` evaluates it over the database's nodes and effects, so what was checked in the model is enforced on the rows | both |

The expression evaluator is the plan interpreter's with the collection and read forms added;
the P and TLA+ translations extend the plan translations the same way, and the typed
translation uses the same per-transition machinery the generated rules do, with `:under` as
the unrolled ancestor walk and the cardinality forms as pair quantifiers. A property adds
nothing to the state of any model: nodes and effects are already there.

## 11. What it deliberately does not say

- **Nothing about external systems.** A property is over what the kernel recorded, which is
  also what makes it enforceable in production. Whether a provider honoured an idempotency key
  is the adapter's contract, checked by the adapter's tests and stated in its documentation.
  Recording the key on the effect instance would let a property say "two requests with
  different keys", which is a later addition to the kernel's record, not to this section.
- **Nothing temporal.** "Every debit is eventually succeeded or reversed" is a liveness
  property. It belongs with `--liveness`, as a later `:eventually` section, not here.
- **Nothing about data the handlers do not record.** A property over an amount needs the
  amount in node data; the schemas say what is there.

## 12. Java

The same data, verbatim: `.invariant("one-charge-per-order", "[:forall :o [:nodes \"Order\"] ...]")`
on the profile builder, read as EDN. No Java-side DSL, so the property text is identical across
languages and the compiler sees one form. The compile-time checks of section 9 run at assembly,
not in the Java compiler; a wrong property fails `jsdk/definition`, by name, the same way a
method outside the extractor's subset does.

## 13. Implementation order

1. The compiler: the forms, the class of each property, validation, predicate inlining;
   properties into the artifact. The class split decides the forms, so it comes first.
   *Done 2026-10-30:* `voucha.invariant`, errors as `:invalid-invariant`; the artifact's
   `:invariants` is `{name {:property inlined-form :class :provable|:checkable}}` over leaf
   states, `:predicates` dropped after inlining; `.invariant`/`.predicate` on the Java
   builder; the SEPA and order properties of section 8 declared and compiling with the
   classes stated there.
2. The evaluator in `voucha.handler`: the collection and read forms over a world given as
   nodes and effects, which is the simulator's representation already.
   *Done 2026-10-30*, in `voucha.invariant` rather than the handler namespace: `holds?` and
   `violations` over `{:nodes :effects :quiescent?}`, a violation naming the outermost
   failing node. Two findings on the first run: the simulator's reference model cancelled a
   terminal node's completed effects along with its live ones, which the kernel does not,
   and the conformance suite had never compared effect statuses; and `one-charge-per-order`
   had to exclude definitely failed requests, since the example retries a refused charge.
3. The simulator and the invariant oracle, which share the evaluator over different sources of
   nodes and effects. *Done 2026-10-30*: `simulate/invariant-violations` and
   `invariants/business-invariants`, the latter in `check-all`, reported by the property's
   name; `:when-quiescent` is evaluated for a tree with no pending event and no live effect.
4. The P and TLC generators, both classes. *Done 2026-10-30*: in TLC each property is an
   operator `Inv_<name>` over the dynamic state, quantifiers over set comprehensions of node
   ids and effect indices, `:at-most-one` and `:exactly-one` as cardinalities, a `:sum` as a
   generated recursive operator, listed in the configuration's INVARIANTS; in P each is a
   function returning bool, quantifiers as loops over the node ids or the effects, asserted
   after every step, with a status the model lacks matching nothing.
5. The typed generator, provable class only, and the SEPA properties through the induction's
   lemma loop, which is where their cost shows. *Done 2026-10-31*: each provable property is
   an operator `Inv_<name>` over the typed state, `:at-most-one` and `:exactly-one` as pair
   quantifiers, a data read as the scalar field, and `Properties` is their conjunction with
   the framework's, so the three checks cover them; a checkable property is named in a
   comment and left out. Results, 2026-10-31: both examples pass the three checks with their
   provable properties and no lemmas, SEPA's five in a 25-minute step check, the order's
   three in 11 minutes; none needed a lemma beyond the generated invariant.
6. The examples' properties, and a test that each catches a planted defect.
