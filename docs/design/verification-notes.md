# Verification notes: the models, the proof and where it stands

Internal. The user-facing guide is `docs/testing.md`; this file keeps what it used to carry:
how the TLA+ specification, the typed specification and the inductive invariant are built,
and the measurements. The paper draft under `research/` is the write-up.

## The TLA+ specification and TLC

`voucha prove` writes the simulator's model as a TLA+ specification and, with `--check`, runs
TLC over it. Where the P checker samples schedules, TLC enumerates every reachable state of the
instance, deduplicated and across cores, and reports the exact count, a bound rather than a
statistic: the order example's one-line order has 219 distinct states, an operator's cancel at
every moment among them; the SEPA file of one transaction 166,353. The invariants checked are no
rejected event, no child in a state its parent forbids, no quiescent tree with a live root, and
the definition's business invariants; with `--liveness` also that a terminal node never moves
and that the tree finishes under weak fairness. A violation comes with the state sequence.

Children that are alike are the lever for larger instances. `--symmetric tx-id` declares the
nodes the payload's `tx-id` fields name interchangeable: TLC identifies states that differ only
by a permutation of them, which divides the state space by up to the factorial of their number.
Their records must be identical apart from the id; TLC does not check that. The specification
keeps collections as sets and the queue in receipt order without numbering, so that a
permutation of ids maps a state to a state. Enumeration stops between one and two transactions
per batch for SEPA: four levels with effects at the leaves and events routed up multiply the
interleavings, and symmetry did not bring the two-transaction instance within reach.

## The typed specification and the inductive invariant

TLC checks one instance. A property that holds for every tree size needs an inductive
invariant: a predicate true of the initial state, preserved by every step, and implying the
property. `voucha prove --inductive` generates the typed specification Apalache needs, from the
definition's `:data` schemas per node type and `:payloads` per event, and runs the three checks.
`--symbolic N` runs Apalache's bounded symbolic check instead, every behaviour of up to N steps.

The typed specification is an abstraction of the model, kept to what a proof reads. Node ids
are integers allocated fresh. A node's data is a record of the scalar fields of its type's
`:data` schema and a payload a record of the scalar fields of the `:payloads` schemas;
collections are not carried. A plan that creates one child per record of a collection creates
instead some number of children, chosen by the checker up to the largest `--children` bound,
each commanded with an arbitrary record of the scalars its schema declares, and a count or a sum
over a collection is an arbitrary integer: every input is covered, and the properties hold of
the abstraction only if they hold of every input. One assumption runs the other way: a plan
that commands children named by a collection's records (the travel booking's request records,
each naming its reservation) is taken to command every child of the node, so the definition
must keep the collection and the children in step; a collection that names a child the node
does not have is a rejected event in the runtime and invisible to the proof. There is no absent value: a field has its
type's default, and a field a handler asks about with `:nil?` is declared `[:maybe T]`. The
definition is specialised per transition, one action each with literal states, guards,
destination and emits, and no table indexed by a symbolic value, which is what makes a step
cheap for the solver.

The invariant the induction checks is the conjunction of what the runtime guarantees of any
state, derived from the definition, the properties, and the application's lemmas (`TRUE`
unless `--lemmas` supplies a predicate; no example needs any). The derived part: children are
of the types their parent creates, and the parent is in the creating transition's target state
or one reachable from it; a queued event is one its target's type handles, from nothing (the
first event, or an effect's outcome, matched to an effect the target owns in that status), from
the target itself, its parent, or a descendant, and the sender visited both ends of a
transition that emits it; an auto request names an auto transition and there is at most one per
node; a creation command is the first event its fresh child sees; each node accepts its queued
events in order from its state now, simulated as a fold over the queue; outcome events carry
their effect instance, a lost call's timeout event is the one its effect or its requesting
transition declares and a call with neither is only ever awaited, only the last instance of a
specification a node requested can be pending, a live effect's owner is in a state where it awaits it, and a node in a state entered
by an unconditional request has one pending; a node whose auto transition is enabled has
something queued, a node in a state entered only by emitting to itself has that event queued, a
state entered by a branching plan holds one branch's products and never both; a child in a
state only a command reaches has a parent that issued it; what a cover guard guarantees of the
children afterwards, what a fallback state means, and what an auto request says of the queue's
order once a cover-guarded auto transition has fired; and a node that is not done has an event
or a live effect on its own line of ancestors and descendants, the inductive form of the
no-dead-tree property. Two history variables the runtime need not keep carry it: each node's
previous state and, for each state of its type, the rank at which it first entered it (none for
never): the initial state first, every other visited state entered from a visited predecessor
of lower rank, so the history is one walk from the initial state, the current state reachable
from every visited one, and the ranks distinct and below the node's counter of first entries,
which a first entry takes and increments (a counter rather than the cardinality of the visited
states, which halved the solver's cost on SEPA). The rules are generated per type and per state
as literals, so that no table is indexed by a symbolic state; the ranks are drawn in the initial
predicate by a constructor over the whole state set, not by `Gen`, for the reason in the
correction of 2026-11-04 below. Two more walk rules: the previous state, like the current
one, lies ahead of every visited state, and the states every path from a visited state to the
current one must pass are visited (a dominator computation per pair of states, generated as
literals).

Added 2026-11-05, the order of events. A global clock counts the commits and the outcomes; each
queued event is stamped when queued; each node carries the stamp of the event it consumed last
and the clock of its last transition. The rules: nothing queued for a node is older than what it
consumed last, since it consumes in order; the queue's order agrees with the stamps; an event a
node queued is no later than its last transition, and one as late as that was queued by the
transition it took last; and whatever a node's last transition always queues, for itself, for
the ancestor it routes to, or for each child, is still queued with that stamp or the target has
consumed something at least as late. With these the travel booking's first cycle
counterexamples closed (a reservation cancelled without a completed booking; the search live
on the other branch's path), and three remain, all one case: a cancel command from the
previous retry cycle still queued to a reservation that has since consumed the next cycle's
booking command. In-order consumption makes it unreachable, but the proof of that runs through
consumed events, whose stamps the state no longer holds. What would close it is counting: how
often each node took each edge, how many commands each child consumed, and the graph fact that
every return to booking passes reversal; that is left as the frontier, with ticket #9's
one-time proof as the other route.

## Where this stands

**Correction of 2026-11-04.** The pre-state of the step check is drawn with Apalache's
`Gen(NodeBound)`, and `Gen` bounds every collection inside the value it generates, the visited
set and the rank function of each node included. With the history required to be one walk from
the initial state (the rule added 2026-11-02), a node in a state more than `NodeBound - 1` hops
from its initial state had no representable pre-state, so its transitions were reported
disabled and never checked: the order at bounds 2, run transition by transition, passed only the
three transitions out of its first two states and found 27 "disabled". The whole-step passes
with that rule, the travel booking at bounds 2 among them, said no more than that. The rule
before it let a self-loop stand in for a predecessor, so the SEPA bounds-3 result reached
deeper, under the same cap on the history's size. The history is now a rank per state over the
whole state set, built by a constructor, with a per-node counter for the next rank; the earlier
rows are kept below the line as the record of the loop, and the proof claims rest on the reruns
above it.

The reruns under the final encoding (2026-11-10 to 12: the ordering history, the walk rules,
the collection commands, the lost-timeout rule), one transition per solver process
(`search.transitionFilter`), the invariant checked after the step only
(`search.invariantFilter=1->.*`; the pre-state satisfies it by construction), 8 GB heap,
28 GB cap, the transitions the bound cannot hold skipped as vacuous from the transition table:

| Check | Bounds | Result |
|---|---|---|
| Order, initial state / implication | 2,2,2 | hold: 55 s, 76 s |
| Order, step: 24 transitions pass, 3 disabled, 3 vacuous | 2,2,2 | holds: 1 h 24 min of solving, 2 to 7 min each; vacuous: the three operator cancels (outside events are not injected into the typed spec yet); disabled: Refuse, the lost move without `--drop`, the dispatch move (no dispatch event declared) |
| SEPA, initial state / implication | 2,2,2 | hold: 1 min 55 s, 6 min 36 s |
| SEPA, step: 17 transitions pass, 5 disabled, 39 vacuous | 2,2,2 | holds: 6 h 18 min of solving for the passes, 10 to 38 min each, under 5 GB; vacuous: every Transaction and Attempt transition and the Batch transitions on events only a Transaction emits (two nodes cannot hold them), and the transaction's cancel (an outside event); disabled: Refuse, dispatch, lost, and the two pending branches whose guards need a transaction |
| Travel booking, with lost outcomes, initial state / implication | 2,2,2 | hold: 3 min 42 s, 6 min 9 s |
| Travel booking, with lost outcomes, step: 44 transitions pass, 10 disabled, 2 vacuous, 3 fail | 2,2,2 | 28 h 39 min of solving for the passes, 17 min to 2 h 43 min each, median 30 min. The three failures are one case, a cancel command from the previous retry cycle still queued to a reservation that has since consumed the next cycle's booking (the drop, the refuse and the reversal), the frontier described above; a fourth, the all-booked transition beside a lost card charge, was closed by the lost-timeout rule and passed on rerun (51 min). The ten disabled are transitions whose pre-state needs more than two effects now that a visited state implies its outcome effects (the closings, the confirmations, the cancel outcomes). Rerun at an effects bound of five (2,2,5; initial state 3 min 14 s, implication 11 min 35 s): seven pass in 6 h 40 min, the dispatch move is disabled as before, and the two transitions into the failed trip state fail on a state the runtime cannot produce, a reservation that visited its cancelling state with no cancel effect; the rule for it (a state entered only by requesting an effect implies the node owns one) is written on a branch (`wip/call-provenance`) and parked: it raises the effects a deep pre-state needs to about seven, and with it the implication check ran past an hour at effects bounds of five and of seven alike, where it takes 12 min without |

| Order with two items pinned (Order, Item, Item), initial state / implication | 3,3,3 | hold: 57 s, 1 min 49 s |
| Order with two items pinned, step: 19 transitions pass, 11 disabled | 3,3,3 | holds: 4 h 12 min of solving; the pair properties over items are exercised; disabled: the operator cancels, Refuse, dispatch, lost, the three transitions out of the first two states (no item exists there) and the two shipping transitions, whose pre-state needs four effects |
| SEPA four-node shape (File, Batch, Transaction, Attempt), initial state / implication / first Attempt transition | 4,3,3 | hold: the first transition took 6 h 13 min at 12.4 GB; the shape's 44 transitions would take some eleven days per shape at the memory cap, so the four- and five-node shapes are out of reach under this encoding and were stopped |

The claims these support: the order and SEPA examples are proven at the default bounds under
the final encoding, every transition the bound can hold, and the order with two items at three
nodes; the travel booking is proven on every transition but the three stale-command cases, with
the ten effect-bound cases pending; the SEPA pair property over attempts (five nodes) is not
reached.

Under the capped encoding the same SEPA step took 32 min in one process and the order 8 min,
which is the measure of how little was being checked. What a transition costs now is the cost
of the pre-state: SEPA's first solver query, which satisfies the whole invariant over any
history, takes about 24 min before the step is even considered; a cardinality in the history
rules (the number of visited states, which a first entry used as its rank) doubled that and
ran the solver to 18 GB, and a per-node counter in its place halved it. The arrays SMT encoding
(`--smt-encoding=arrays`) used a fifth of the memory and segfaulted twice without a verdict.

The generator also writes, per transition, the nodes it needs before it can fire at all: its
type's depth plus one, and when its event is emitted only by other node types, the shallowest
emitter's depth plus one; the queue skips what the bound cannot hold as "vacuous" instead of
paying the solver 27 min to say "disabled". The travel booking with lost outcomes and the
three-, four- and five-node shapes are queued under this encoding (`tmp/apa-jobs-6.txt`).

Before the correction (the record of the loop; superseded as proof claims):

| Check | Bounds | Result |
|---|---|---|
| SEPA, initial state / step / implication, five business invariants | 2,2,2 | hold: 39 s, 32 min, 50 s |
| Order, the same, three business invariants | 2,2,2 | hold: 21 s, 8 min, 27 s |
| SEPA, initial state / implication | 3,3,3 | hold: 39 s, 5 min |
| SEPA step, transitions 0 to 29 and 30 to 59 | 3,3,3 | hold: 15 h, 3 h 21 min |
| Travel booking, TLC, one reservation / two | instance | no violation, 117,205 distinct states / beyond four hours |
| Travel booking, initial state / implication | 2,2,2 | hold |
| Travel booking, step | 2,2,2 | holds, 1 h 9 min, after five counterexamples: three generator gaps, one generator defect, one abstraction artefact (below); no lemma |

Every counterexample to induction read so far was a state the runtime cannot produce, and each
became a rule the generator derives for any definition. At bounds of three SEPA found three,
all about history: a batch in its fallback state whose entry the fallback rule could not tell
(the previous state), a batch validating with paying behind it (the current state reachable from
every visited one), and a batch in processing with a transaction's screening result and its
settlement both queued though the result predates the auto request the batch has consumed since
(what an auto request says of the queue's order, with command and emit provenance). The travel
booking, the third example and the first not designed alongside the generator, found three in
its first day at bounds of two: a visited set that skipped a state because a self-loop passed
for its entry (the history is one walk from the initial state), and two from one plan whose
branches exclude each other, an effect in one and a self-emit in the other (what one branch
produces is never present with the other's; a state entered by a branching plan holds one
branch's products; an awaiting state needs an unconditional request).

Two corrections of 2026-11-02. First, the generated transition passed the plan's result to
`Commit` as an argument, and Apalache inlines an argument at each of its uses, so each copy drew
its own `Gen` values: the copy that decided the effects could take one branch of the plan while
the copy that decided the events took the other. The travel booking's request then left neither
its search nor its nothing-to-book event behind, from the initial state itself. The result is
now bound once with a LET; the duplication only added behaviours, so nothing proven before is
weakened, and every plan was being translated several times over. Second, Apalache's transition
numbering, read from its intermediate modules (`--write-intermediate`): Drop is 0, Refuse 1, the
four effect moves 2 to 5 (dispatch, complete, fail, lost; the last disabled without `--drop`),
and the fired transitions follow from 6. SEPA therefore has 61 transitions, 0 to 60, and the two
bounds-three halves covered 0 to 59. Transition 60, the attempt's failed reversal, run alone,
is disabled at bounds three, as every Attempt transition is: an Attempt sits at depth four, so
no three-node shape holds one. The bounds-three result stands, with that footnote: at three
nodes the attempt level is vacuous, and the four-node shape File, Batch, Transaction, Attempt is
the first to exercise it.

The travel booking's counterexamples at bounds two, in order: a visited set that skipped a
state because a self-loop passed for its entry (the history is one walk from the initial state);
a search effect live beside a queued nothing-to-book event, which turned out to be the inlining
defect above, though the rule it prompted is true and stays (what one branch of a plan produces
is never present with the other's); a trip in its searching state with no search pending after
the nothing-to-book branch (an awaiting state needs an unconditional request; a state entered by
a branching plan holds one branch's products); the defect itself; and a request that created no
reservation while taking the search branch, since the abstraction chooses the number of
children independently of the count the plan tests (a created child is present only where its
creation is on every path, not inside a loop over a collection). A precision improvement left
for later: tie the abstract count of a collection to the number of children created from it.

The bound limits the shape of the pre-state the step check starts from, so it limits what the
proof can say. A property that relates siblings is exercised only where the siblings fit: one
success per transaction is a pair over attempts, and two attempts under a transaction need five
nodes; two items under an order need three. The bound a property needs is the depth of the type
it quantifies over plus the siblings it relates. `--skeleton` pins the pre-state's nodes, each
as its type and the index of its parent, so one run checks one tree shape; with Apalache's
`search.transitionFilter` the step is further split into one transition per solver process,
each with its own timeout, cap and verdict, resumable. The queue in use is under `tmp/`
(`apa-queue-skel.sh`, `apa-jobs-4.txt`): the base proofs again with the new rules, the travel
booking at bounds three and with lost outcomes, the order with two items, SEPA's four shapes at
four nodes and the five-node shape with two attempts.

**17 November, the call-provenance rule.** The rule parked on `wip/call-provenance` (a state entered only by
transitions that request an effect implies the node owns one) is on main, restricted to the effect
specifications a business property asks to exist with no status: an effect asked for regardless of its
outcome, which only this rule can supply, since an effect asked for with a status the outcome-provenance
rules supply and an upper bound no existence rule serves. The implication check on the travel booking at
bounds 2,2,5 with lost outcomes, 8 GB heap, one process: 695 s without the rule; 3047 s with it stated for
the three specifications the properties name (`reservation.book`, `reservation.cancel`, `card.charge`);
past the 3600 s cap for two of them (cancel and charge); 1477 s for `reservation.cancel` alone, which is
the restriction kept. The solver's time is not monotone in the number of conjuncts, so each variant was
gated on its own. The order emits no such rule and its typed specification is byte-identical to the one
its proofs ran on. SEPA emits one, on `ATTEMPT_REVERSING` and `account.reverse`; an Attempt needs four
nodes, so at the bounds of two and three the proofs used the conjunct holds of every pre-state and the
proofs stand. Under it, transitions 38 and 39 still fail (26 and 29 min): the counterexample is a reservation closed
with a completed booking and no cancel effect, and the must-pass rules, which conclude only on states some
other rule reads, did not read `RES_CANCELLING`, so "booked and now closed passed cancelling" was never
stated and the cancel rule never fired. Including the call-provenance text in that set adds four must-pass
rules on `RES_CANCELLING` (`wip/call-provenance-keys`); the implication check then ran past the 3600 s cap.
The two transitions stay open. The cost sits in the implication check at an effects bound of five, where
every rule over pairs of effects is 25 times the base bound's; the routes out are a cheaper statement of
the must-pass rules, or the parametric proof of ticket #9, which takes the runtime part out of the
per-definition check altogether.

## The outside world's events

An event the definition handles but nothing in it produces, an operator's cancel, a caller's
command, comes from outside. The simulator and the TLC specification inject each such event
once per node and event wherever the node's state handles it (`compiler/external-events`); the
P model and the typed specification do not yet (tickets #3 and #4). The order example's cancel
during a charge in flight was found by the induction first, from a well-formed state with the
cancel's effect already queued, and is in reach of the simulator and TLC since.

## Business invariants in the proof

The provable class, over the tree, the effects and scalar fields with quantifiers, joins the
typed specification's properties and is proven with the framework's; the checkable class, with
a count, a sum or a collection field, is left to the simulator, the models and the oracle, and
the report names it. Cardinality is stated as pair quantifiers (at most one, exactly one, none),
which keeps the encoding cheap for the solver.

## The SEPA four-node shape, read 30 November 2026

The queue of 23 November ran the four-node shape (File, Batch, Transaction, Attempt) transition by
transition under the current generator (`tmp/apa/sepa4s-FBTA`). At the time of reading, 32 of the 61
transitions had a verdict: 10 pass, 16 disabled by the shape, 6 fail. Of the six failures, two are the
solver running out of memory at 14 GB (transitions 18 and 47, after 8 and 10 hours) and are reruns, not
counterexamples. The other four are read below. The shape is the first that holds an Attempt, so three
of the four are guarantees the generator has never been asked for.

**1. A fallback state reads the child's state where it must read the child's history (transitions 19,
and probably 18).** A Batch in `BATCH_SCREEN_TRANSACTIONS` has two auto transitions: to
`BATCH_PAY_TRANSACTIONS` under a guard that the counters cover the children, and to `BATCH_PROCESSING`
with no guard. The second is the fallback, taken when the first guard fails. The generated rule
(`FallbackStates`) says that a Batch in `BATCH_PROCESSING` entered from `BATCH_SCREEN_TRANSACTIONS` has
something queued for it, or has a child Transaction whose state is outside the guard's counted states,
`{TX_FAILED, TX_SCREENED}`. The counterexample's child is in `TX_COMPLETED`, which is outside that set
by its current state and inside it by its history: the transaction was counted when it passed
`TX_SCREENED` and has since moved on. The rule is satisfied, the invariant admits the state, and the
quiescence conjunct then fails: the queue is empty, no effect is live, and the File is not terminal,
because the Batch waits for a child that has already reported. The fix is to read the ranks the
generator already derives instead of the current state: a child that has *never visited* any counted
state. One line of `fallback-rules`, and the first rule of the generator found to be wrong rather than
missing.

**2. A final effect's outcome event is not tied to its status (transition 53).** The pre-state has
`rail.inst.send` in `FAILED` with its *dispatch* event still queued and its *failure* event nowhere: not
in the queue, and not consumed, since the owner has never visited the state the failure event leads to.
The runtime cannot produce that state, because the transition that sets an effect to failed queues the
failure event in the same step. The model has the status-to-event mapping already (`EffectEvent`) and
uses it in the other direction, to accept a queued event. The rule to add is the converse: an effect
that is not live has its outcome event queued, or its owner has visited a state that consuming the event
leads to. Without it the invariant admits an attempt that waits in `ATTEMPT_INST_WAITING` for an answer
that was already given and thrown away, and the quiescence conjunct fails.

**3. A state entered only by a child's event does not imply the child reported (transition 48).** A
Transaction enters `TX_PAY_RETRY_WAIT` only on `AttemptFailed`, which only an Attempt in
`ATTEMPT_FAILED` emits. The counterexample's Transaction is in `TX_PAY_RETRY_WAIT` with its only Attempt
in `ATTEMPT_DEBITED`, a state from which `ATTEMPT_FAILED` has not been visited. After the step the
Transaction is `TX_FAILED` with a live child, which breaks the conjunct that a terminal parent has
terminal children. The generator has this rule in the parent-to-child direction (`CommandedChildren`:
once a commanding transition has fired, each child has the command queued or consumed) and not in the
child-to-parent direction. The rule to add is its mirror, over the same first-entry analysis
(`first-entry-only-via?`): a node in a state entered only by a child's event has a child of that type
that visited the state emitting it.

**4. The stale self-emitted event across a retry cycle (transition 46).** A Transaction in `TX_PAYING`
has its own `TransactionGaveUp`, emitted from the retry-wait state of an earlier cycle, still queued
behind the attempt's failure, and emits `TransactionRetry` in the step. One of the two will reach a
state that neither handles nor ignores it, which the queue-acceptance rule of ticket #10 forbids. This
is the frontier already named in the paper, the travel booking's three cross-cycle cases in SEPA's
clothing, and it is not closed by any of the three rules above.

Findings 1 to 3 are each a sentence about the runtime that the generator can derive from tables it
already has. Finding 4 needs the counting history the paper's section 9.3 describes. The two memory
failures need a bigger heap than 14 GB, which the host has.

**What the old ledger is.** `tmp/apa/sepa4s-FBTA/ledger.tsv` keeps the 32 verdicts the queue of 23
November reached before it was stopped on 30 November: 10 pass, 16 disabled by the shape, 6 fail. They
are the record of the rule as it was, and they are not comparable with the results of the fixed rule,
which strengthens the invariant and so has to re-establish the passes as well as the failures. The
rerun is `tmp/apa-queue-16.sh` on `tmp/apa/sepa4t-FBTA`, gated on the initial-state and implication
checks before any transition runs.

**An operational note.** The queue scripts used to wait for a free solver with a process-name match.
Any command whose own command line mentioned the solver satisfied the match, so a queue could wait
forever while the host sat idle; the same trap makes a `pkill` pattern kill the shell that runs it.
`tmp/apa-run.sh` now writes `tmp/apa/solver.pid` for the duration of a run and the queues wait on that.

## The broker's driver: a regex over SQL corrupted a row (30 November 2026)

The MySQL-to-PostgreSQL driver is built on WordPress's own MySQL lexer, so that detection is sound: an
identifier is an identifier because the lexer said so. Several rules could not be expressed at the token
level and were written as patterns over the emitted statement instead: an empty IN list, the empty string
written into a number, arithmetic on a text column, a CASE whose branches disagree in type, a sort or
grouping term, an alias's case.

One of those rules rewrote the contents of a string literal. WordPress keeps its active plugins in one
option, as a serialised array of file names. One of them is `w3-total-cache/w3-total-cache.php`. The rule
for arithmetic on a text column read `3-total` inside that value as a number minus a column and rewrote it,
and the option was written back changed. Two plugins then disappeared from the site, WooCommerce among
them, and the next gate run showed a storefront a third smaller and a REST index an eighth of its size.

The gate caught it because the page sizes were in the report. Nothing in the statement-level numbers moved:
untranslated stayed at zero and PostgreSQL's error count stayed at zero, because the corrupted statement is
valid SQL. A test that only counts errors would have passed.

The fix is to put the literals aside before any pattern runs: each literal is replaced by a literal of
digits, the rules run on the shape that remains, and the values go back afterwards. The empty string is left
in place, because one rule is about exactly that. The lesson is the one the design already states for the
lexer and then quietly broke in the post-passes: a value is not SQL, and only the lexer knows where one ends.

## Direct calls across a quarantine boundary are concentrated, not spread

Hooks cross a quarantine boundary in both directions and shared state crosses through the host. A direct
call to another plugin's own function does not cross: once a plugin runs in a worker, the functions and
classes it declares do not exist in the site's process. PHP offers an autoloader for a missing class and
nothing for a missing function, so a missing class can be proxied and a missing function is a fatal error.

`wp/i3/crosscalls.php` counts those calls on the bed's 30 plugins. Two false-attribution bugs had to be
fixed before the number meant anything, and both inflated it by more than an order of magnitude:

- A plugin that declares a name itself uses its own copy. Three plugins vendor Doctrine and each means its
  own. Attributing to "the first owner that is not me" credited MailPoet with 8,115 calls into WooCommerce
  and Jetpack that are MailPoet calling MailPoet.
- A name core declares is nobody's to own. Core was not scanned, so `WP_Widget` and its kind were credited
  to whichever plugin also declared them. This alone put Jetpack at 1,931 inbound calls. Scanning core
  first drops it to 3.

What survives both fixes, counted inbound, because quarantining a plugin breaks whoever calls into it:

| plugin | inbound function calls | class uses | from plugins |
|---|---|---|---|
| woocommerce | 290 | 183 | 12 |
| mailpoet | 101 | 44 | 11 |
| updraftplus | 31 | 62 | 14 |
| google-site-kit | 0 | 81 | 8 |
| w3-total-cache | 8 | 57 | 13 |
| contact-form-7 | 0 | 5 | 1 |
| classic-editor | 0 | 0 | 0 |
| duplicate-post | 0 | 0 | 0 |

Verified by hand on the largest: `wc_get_product()` is called from MailPoet, Jetpack, Yoast,
LiteSpeed, Site Kit and Elementor; `WC()` from four plugins. These are real.

The shape matters more than the totals. A handful of plugins are not plugins any more, they are libraries
the others link against, and those cannot be quarantined without a scheme for proxying their API. Everything
else is reached only through hooks, and hooks already cross. The three specimens we quarantined sit at the
easy end by this measure, which is a limit on what their passing runs establish: it says the transport works,
not that a plugin with inbound callers would survive.

625 class uses still cannot be attributed from source, because several plugins declare the name. 1,882 class
names on the bed are declared by more than one plugin, 5,036 copies in all.

## The request span under concurrency, and the three defects it exposed

Every stage up to this one drove the bed one request at a time, because PHP's built-in server accepts the
next connection only after the last response. The broker's central decision — one request is one
transaction — had therefore never met a second request. `PHP_CLI_SERVER_WORKERS` forks the server, and
`wp/s8/` drives it: a mix of page reads and writes to shared option rows at 1 and at 8 clients, and a
deliberate deadlock where two requests want the same two rows in opposite orders.

The gate checks the overlap first, because without that every number below is a queue wearing a costume.
One request holding a second takes 2.19 s; two together take 2.17 s.

### What it cost

| | 1 client | 8 clients |
|---|---|---|
| PostgreSQL, reads and writes | 0.8 req/s | 2.6 req/s |
| PostgreSQL, reads only | — | 1.9 req/s |
| MariaDB, reads and writes | — | 5.0–5.6 req/s |

Eight clients serve about three times as much as one, on read-only traffic as much as on writes. So at
this scale the ceiling is the machine and not the locks a span holds: the span's row locks did not show up
as a throughput limit. The tail did grow, from a 1.3 s p95 to 8.5 s. MariaDB serves about twice what
PostgreSQL does here, which is a cost of the translation layer rather than of the protocol.

### Three defects, in the order they were found

**A deadlock inside a span was swallowed, and the request answered 200.** Ten pairs produced ten deadlocks.
PostgreSQL also refused 214 further statements with "current transaction is aborted". Every one of the
twenty requests answered 200, and the broker logged 107 spans opened, 107 committed, 0 rolled back. The
cause: `contains_failed_statements()` lets the PostgreSQL driver excuse a failed statement, because its
per-statement savepoint has already undone it, and WordPress needs that — a plugin issues a statement it
expects to fail on nearly every request. But a statement the database *killed* is a different event wearing
the same return value. Its write is gone and the request goes on to use what it thinks it wrote. The driver
now classifies the error: deadlock, serialization failure, lock timeout, cancelled statement and lost
connection are withdrawals, and a withdrawal is never contained.

**The savepoint guard's own commands were unchecked, which poisoned every ordinary request.** The guard
issues `RELEASE SAVEPOINT bed_stmt; SAVEPOINT bed_stmt` with `@` and no test of the result. When that fails
— PostgreSQL discards every savepoint established after one that is released or rolled back to, so the
protocol's own savepoints can take the guard's with them — the transaction is aborted with nothing to roll
back to, and the next statements fail for a reason that has nothing to do with them. This was happening
twice on every single request, visible only as errors attributed to innocent statements: 214 of the 282
PostgreSQL errors in the first run were this cascade, all of them on two Wordfence selects. Checking the
result, recovering to the guard, and failing the span when recovery is impossible removed them: 282 errors
became 68 on S8, and S3's own error count fell from 54 to 38 with its oracle unchanged.

**A span that rolled back still answered 200, and on MariaDB it always had.** The MariaDB leg was handling
the data correctly all along — it noticed all ten deadlocks, marked the span failed and rolled all ten back
— and told every client its work was done. Two things had to change. WordPress flushes every output buffer
at `shutdown` priority 1, long before rule 7 decides, so the page and the headers are gone by the time the
broker can act; the broker now holds the answer in a buffer of its own while a span is open and owns the
flush. And `http_response_code()` changes the value PHP reports without changing the status line this SAPI
sends, so the status line is now set explicitly and the dead page's headers are dropped with it.

The wiring for that had to move. It was written into `wp/e2/db.php`, and WordPress allows exactly one
`wp-content/db.php`: the PostgreSQL driver is a different file in that slot, so a hook added to one driver
is simply absent on the other. It now lives in `Bed_Attribution_DB::wire()`, called from the first
statement, where both drivers inherit it.

### What holding the answer costs

Rule 7 cannot decide until the request ends, so the broker holds the response until then. The price is that
nothing streams. Three configurations over the same three pages, fifteen samples each, medians with the
spread, from `wp/s8/answer-cost.py`:

| | `/` 64 KB | `/wp-json/` 1.5 MB | a REST write, 0 KB |
|---|---|---|---|
| no span, first byte / total | 1267 / 1321 | 1061 / 1110 | 983 / 1031 |
| span, streaming | 1254 / 1318 | 1051 / 1112 | 983 / 1038 |
| span, held | 1321 / 1322 | 1122 / 1125 | 1031 / 1032 |

Spread is ±11 to ±45 ms, except one held `/` run at ±253 ms.

Total time does not change: +4, +13 and −6 ms between streaming and held, all inside the spread. What
changes is where the time sits. A streaming request spends 48 to 64 ms after its first byte, and holding the
answer moves that in front of the first byte: the gap collapses to 1 to 3 ms and time to first byte rises by
the same 48 to 71 ms. That trailing gap is not the body going out — a 0 KB response has it too. It is
WordPress's shutdown actions and the span's own commit, which a streaming request overlaps with delivery and
a held one does not.

The cost does not scale with the response. 1.5 MB costs the same as nothing, so this is not a copy. Peak
memory is unchanged either way, 90 to 132 MB on these pages, because WordPress has already built the whole
response in memory before any of it is written.

`BED_STREAM=1` gives the streaming back and gives up the correction: a span that rolls back then cannot
change a status the client already holds. It exists so this comparison can be made, not as a setting a
site should want.

### Where it stands

Ten deliberate deadlocks: nine spans roll back, nine requests answer 500 with a body that says the work was
not kept, eleven answer 200, and not one request that answered 200 lost a write. S3 and S7 pass unchanged.

What this does not show. Eight clients on one machine, two contended rows, and a deadlock that had to be
constructed: natural WordPress traffic has not been shown to deadlock at all, and the frequency is the thing
that decides whether a 500 under contention is acceptable or a reason to change the protocol. A real site
behind PHP-FPM with real concurrency is still ahead of us.

## A page cache defeats a byte-for-byte oracle, and our own bed has three

V3's oracle records a site's read surface and replays it, because a found site cannot be given a
hand-written oracle. `wp/v3/oracle.py` crawls the site, derives a mask for everything that moves between
two identical requests, records the masked bytes, and replays. Run against our own bed it leaves 19 of 21
pages differing, and the differences are not all noise.

Two kinds of movement appear. The small one is a clock: W3 Total Cache appends `Served from: 127.0.0.1 @
2026-12-01 03:14:26 by W3 Total Cache` to every page, which is 226 bytes that change once a second. Three
passes inside the same second never see it move, so the first version of `learn` derived no mask for it;
spacing the passes two seconds apart finds it.

The large one is the cache itself. `category/uncategorized` differs from its own recording by 24,174 bytes,
because one request was served from the page cache and the other was generated. That is not a mask's job to
hide. A page cache makes the same URL return two legitimate bodies, and no comparison between two databases
can mean anything while that is true.

So V3 gains a prerequisite. Before recording, the page cache has to be put in a known state: either turned
off for the recording, which changes the site under test, or warmed so every recorded URL is served from it
and recorded in its cached form. Warming is the better choice, because a found site with a cache plugin is
serving its visitors the cached page, and that is the page the migration has to keep producing. Our own bed
carries W3 Total Cache, LiteSpeed Cache, WP Super Cache, WP Fastest Cache and WP-Optimize, so the found
site almost certainly carries one.

What cannot be derived automatically needs a person. A page that prints the hour and the minute is stable
for a minute, and one that prints a cache's age is stable until the cache turns over, so no number of
spaced passes finds them. `oracle.py accept --because "..."` records the difference as legitimate with its
reason stored beside the mask, which is the same handling the migration already gives residue. `verify`
reports how many bytes each page had masked and flags any page whose masked share grew, so a mask that
hides too much is visible rather than silent.

## What it took to make a recorded oracle mean anything

The read oracle of `wp/v3/oracle.py` went from 2 of 21 pages matching their own recording to 21 of 21. The
distance between those two numbers is four mechanisms, each of which was found by the comparison failing.

**A session is part of the request.** Masks derived inside one session did not match a body fetched in
another, because WordPress ties a nonce to the visitor. Each pass now arrives with a cookie jar of its own,
which is the right semantics: the comparison this oracle exists for is one run on MySQL and another on
PostgreSQL, and that is two visitors.

**Three fetches inside one second never see a clock move.** W3 Total Cache appends `Served from: 127.0.0.1
@ 2026-12-01 03:27:52 by W3 Total Cache` to every page and LiteSpeed Cache appends its own stamp. Passes are
now spaced, four seconds by default.

**An anchor must not contain the thing it anchors.** Two timestamps six seconds apart agree on every digit
but the last, so a mask derived from a pair kept `03:27:5` inside its anchor and matched only during that
ten seconds. The moving region is now taken across all samples at once, and each anchor is cut back past
any run of the characters a changing value is made of, digits, hexadecimal, colons, dots, dashes and
underscores. The mask that results reads `Served\ from:\ 127\.0\.0\.1\ @\ 2026-12-01\ ` then the masked
span then `\ by\ W3\ Total\ Cache`, and it holds until midnight.

**A page cache is a prerequisite, not a detail.** A cache plugin makes one URL return two legitimate
bodies, the generated page on a miss and the stored page on a hit. On this bed those differ by 24,174
bytes. Every phase now warms the page before the fetch it measures, which also records the page a visitor
is actually given, and that is the page the migration has to keep producing.

### A page two caches are fighting over cannot be evidence

`category/uncategorized/` kept differing after all four mechanisms were in place, and three identical
fetches returned two different orderings of the post list while the database returned the same ten
identifiers in the same order every time. The bed runs LiteSpeed Cache and W3 Total Cache at once, both
page-cache the same URL, and which stored copy answers varies. The database is not involved.

Accepting the difference was the wrong move and the tool said so. `accept --because` added a mask that hid
7,681 bytes, the page still differed because there are more than two stored copies, and `verify` reported
the masked share growing from 118 bytes to 7,681. A page that is inconsistent does not become evidence by
hiding more of it.

So `record` now fetches each page four times and marks one that disagrees with itself as not evidence.
`verify` reports those separately and does not count them as failures, which states coverage honestly
instead of padding it with a page that proves nothing. The check is a sample and not a proof: a URL with
several stored copies can return the same one four times and a different one later, which is what happened
on the run that passed 21 of 21.

This is a finding for the audit rather than for the oracle, and the audit now reports it two ways.

Statically, it counts the active plugins that answer a page from store, naming the file in each that does
the caching so the finding carries its evidence instead of resting on a plugin's name. The name is matched
anywhere in the plugin rather than at a fixed path, because a vendor moving its own tree should not quietly
turn the evidence off. Asset optimisers are left out: autoptimize combines scripts and styles and never
answers a page from store. One page cache is a note, saying that the pages recorded before the move must be
the cached ones because those are what visitors are served. Two or more is work, because the site returns
different bytes for identical requests and no comparison across the move can be trusted. The bed reports
five: litespeed-cache, w3-total-cache, wp-fastest-cache, wp-optimize and wp-super-cache.

Observed, it reads a V3 baseline and reports the pages the oracle marked as answering inconsistently. That
is the stronger finding of the two, because it is what the site was seen to do rather than what its plugin
list implies, and it is the same relationship the audit already has between a static SQL blocker and the
capture that confirms it.

### The write half

`wp/v3/writes.py` replays a session and compares the row delta, the count of rows in every table before and
after. Deltas rather than rows, so a site whose tables already differ in size can still be checked, and a
write that went to the wrong table shows up where identical pages would hide it.

Three things a replayed session needs, each found by a step failing. A value captured from a response, by
header or by a pattern in the body, because a nonce belongs to the visitor who asked: the Store API hands
its nonce out in a header, and a comment form carries its post identifier in the HTML. A step that keeps a
redirect instead of following it, because a form that redirects on success and re-renders on failure answers
200 either way once redirects are followed. And a value that is fresh on every run, because WordPress
answers 409 to a comment whose text it has already had from that author, so a session with fixed text
passes once and fails afterwards.

The same session on both databases: seven steps, each answering what the session says it should, an order
created and a comment accepted on each. Nine of the ten tables that changed changed by the same amount.
The tenth is `wp_actionscheduler_logs`, up 7 on PostgreSQL and 0 on MySQL, because the PostgreSQL copy
carries a backlog of scheduled actions the MySQL side has already run. That is a difference in what the two
databases had queued when the session started, not in what the session did.

## A capture confirms a blocker; it cannot acquit one

Running the audit with S7's learning-mode capture turned the bed from UNKNOWN to YELLOW, and the promotion
was wrong. Both RED findings are full-text `MATCH AGAINST`, and the audit demoted them to ordinary work
because the capture did not contain that statement. The capture holds 30,685 statements over 83 requests,
in which nothing was searched for: no keyword query of any kind, no statement naming `shop_order` or
`wc-orders`, and no `MATCH AGAINST` anywhere. WooCommerce's order search never ran, so its full-text query
was absent for a reason that says nothing about the site.

Absence of evidence was being read as evidence of absence, and the site's owner would have been told
yellow. The rule is now the one the `CONFIRM` patterns were named for: a capture promotes a static blocker
to RED when the statement appears, and leaves it open when it does not. Such a finding goes in a section of
its own, "in the code, and the capture did not settle it", and holds the verdict at UNKNOWN. The audit also
prints what the capture contains next to the verdict, 30,685 statements over 83 requests across 34 admin,
30 render, 12 rest, 4 login and 3 cli, so a reader can judge what the answer rests on.

The bed therefore reads UNKNOWN with two unsettled blockers, 16 items of work, and 13 questions the capture
has not answered. That is the honest reading of one crawl.

One of the two will never be settled by any capture. Wordfence's three hits are in
`vendor/wordfence/wf-waf/src/lib/parser/sqli.php`, which is an injection parser holding SQL as test data,
so the statement is in the file and is never sent to a database. WooCommerce's one hit is in
`src/Internal/DataStores/Orders/OrdersTableSearchQuery.php`, which builds a query. Telling those apart
needs the scanner to ask whether a literal reaches a database call rather than whether it merely exists,
and that is not built. Until it is, a site with a security plugin carrying SQL samples cannot reach green
without someone reading two files, which is the right failure: it costs a person ten minutes and it never
calls a real blocker handled.

## The read oracle, pointed at a real migration, and what it caught

The oracle had only ever compared MySQL against MySQL, which shows that the masks are stable and nothing
else. Pointed at PostgreSQL it found two faults, and the error count would have reported the migration as
clean: **zero PostgreSQL errors, twenty of twenty-one pages different**.

The run is ordered so that drift cannot be mistaken for a fault. The baseline is recorded on MySQL first,
then MySQL is copied into PostgreSQL with nothing serving, so PostgreSQL holds the state the baseline
describes rather than the state from before it. The copy reported 151 of 151 tables and 26,327 rows on each
side.

### A wrong count, with no error

WooCommerce's shop said `Showing 1-16 of 17 results` on MySQL and `Showing all 16 results` on PostgreSQL,
and the `<link rel="next">` to page two was absent, so the seventeenth product had no page to be on.

Both databases hold 18 published products, and the shop's own query returns the same 17 identifiers on each
once the catalogue exclusion is applied. The query was right; the count was wrong. `SQL_CALC_FOUND_ROWS` is
emulated by running the query again without its window, and the expression that removed the window was
anchored at the end of the statement:

```php
preg_replace( '/\s+LIMIT\s+\d+(\s+OFFSET\s+\d+)?\s*$/i', '', $pg_sql )
```

The broker's own tag sits after the `LIMIT`, so the anchor never matched, the window was never removed, and
the count was taken over the sixteen rows the page had already asked for. Allowing a trailing comment fixes
it, and the shop reports `1-16 of 17` with its second page back.

This is the fault the oracle exists for. No statement failed, so the error count stayed at zero, and the
row counts agreed table by table. A wrong answer is not a failure, and only a comparison of answers finds
one.

### Twenty pages that differ because the order was never specified

Every remaining difference is the same 511 bytes: the Latest Posts block. Fifteen posts share each
`post_date` on this bed, and WordPress orders that query by `post_date DESC` with no tie-break, so the
result is undetermined and each engine resolves it its own way.

```
mariadb:    3200 3199 3198 3197 3196 3195 3194 3193 3192 3191
postgresql: 3199 3196 3198 3200 3197 3188 3187 3189 3184 3185
```

Products order identically, because `menu_order, post_title` is close to a total order. It is only the
tied keys that move.

No translation can fix this, because there is nothing to translate: the statement does not say what the
order should be. What can fix it is the broker, and the argument for doing so is stronger than it first
looks. The site's output is *already* undetermined on MySQL. Two MySQL servers may answer differently, and
a MySQL upgrade may change the answer, so a page whose content depends on a tie is not stable today either.
A tie-break appended by the broker to an `ORDER BY` that is not already total, the primary key being the
obvious candidate, would make the site deterministic on both engines and make a before-and-after comparison
possible at all. The cost is that such a page changes once, when the tie-break arrives.

That is a decision about the site's output and not a bug fix, so it is recorded here rather than made.

### The capture was losing its statements

Found while reading the capture for the count bug. The writer replaced carriage returns and newlines with
spaces and left tabs alone, and WordPress formats its SQL with tabs. One shop page put 29 tab-separated
fields on a line whose format promises four, so every tool that reads the fourth field was getting the
first few words of the statement. `SELECT SQL_CALC_FOUND_ROWS wp_posts.ID` was the whole of what the
capture appeared to contain. The tab now goes with the newlines, and a page's capture is 639 lines of four
fields each.

This matters beyond the reading of it. The audit's own confirmation patterns search the capture as text, so
they were unaffected, but anything that splits on tabs to recover a statement was reading a fragment.

## WordPress core's own test suite, run against the driver

The oracle problem has a third answer, better than a recorded one and far better than a written one: a test
suite somebody else wrote, before they had heard of us. `wordpress-develop` carries 1,150 test files, and
tag 7.1.5 is the core version the bed runs.

`tests/phpunit/tests/db.php` is the one that tests `wpdb` directly: 508 tests, 726 assertions. On the bed's
MariaDB it passes completely, in one second. That is the baseline, and it is the first oracle in this
project that we did not write.

### It found the reason WordPress cannot install itself on PostgreSQL

The suite reinstalls WordPress before each run, which means the install goes through the translator. It
created five of the twelve core tables and stopped. The DDL told the story:

```sql
CREATE TABLE wptests_usermeta (umeta_id bigint NOT NULL GENERATED BY DEFAULT AS IDENTITY,
  user_id bigint NOT NULL default '0', meta_key varchar(255) default NULL, meta_value text,
  PRIMARY KEY (umeta_id), KEY meta_key (meta_key (191)))
```

`KEY user_id (user_id)` was removed and `KEY meta_key (meta_key(191))` was not, so PostgreSQL read `KEY` as
a column of type `meta_key`. The rule that strips an inline index matched a column list with no nested
parentheses, and a prefix length is written as a second pair of them. Allowing one level of nesting, and
dropping the prefix length from a `UNIQUE` constraint where it has no meaning, takes the install to twelve
tables of twelve.

The bed could never have found this. Its tables are created by `wp/e6/load-pg.py` from a MySQL dump, so
`dbDelta`'s own `CREATE TABLE` never ran against the translator. The consequence reaches past installation:
a plugin that makes its table with a prefixed index, which is how every core table indexes a `varchar(255)`
column, would have failed on activation after cut-over. One suite, run once, found a defect that eight
stage gates and two oracles had passed over.

### What the suite says now

508 tests on PostgreSQL: 450 pass, 17 error, 38 fail, 3 skip, with 19 PostgreSQL errors in the log across
six kinds. Against 508 of 508 on MariaDB. The 55 problems fall into three groups, and only the third is
about our data.

**Eleven assert on MySQL the product, and cannot pass.** `test_set_sql_mode` and its two relatives read
`@@SESSION.sql_mode`; `test_get_col_info` calls `mysqli_num_fields()` on `$wpdb->dbh`, which is a
PostgreSQL connection; `test_mysqli_flush_sync`, `test_close`, `test_has_cap`,
`test_charset_switched_to_utf8mb4` and `test_non_unicode_collations` ask about charsets, collations and the
mysqli handle. The audit already lists "wpdb connection handle" as a question only observation can settle,
for eight plugins. This settles it: the handle is not a mysqli handle and code that treats it as one
breaks.

**Twelve are an artefact of subclassing `wpdb`.** `test_prepare_should_respect_the_allow_unsafe_unquoted_parameters_property`
reaches for a private property by reflection, and reflection on a subclass cannot see a parent's private
member: `ReflectionException: Property Bed_PG_DB::$allow_unsafe_unquoted_parameters does not exist`. Any
driver that subclasses `wpdb` fails these, the SQLite one included. Not a data fault, and worth knowing
before someone reports it as one.

**The rest are behaviour differences in the data path, and they are the findings.** `test_like_query` fails
on ten of its data sets, which is `LIKE` escaping: a backslash in a pattern means something different to
each engine. `test_get_col` fails five. Eight concern a value too long for its column, where MySQL
truncates or warns according to its mode and PostgreSQL refuses. `test_replace`,
`test_query_value_contains_invalid_chars`, `test_empty_where_on_update` and the NULL insert, update and
delete tests are each one. None of these had a test in this project before today.

### What was not run

WooCommerce's own suites and either project's end-to-end tests. The end-to-end tests need `wp-env`, which
needs Docker, and Playwright, which needs a browser; this container has neither. They belong in the
laboratory image, where nothing may be fetched during a run, so the browsers have to be installed at build
time and the site stood up by the image's own init rather than by `wp-env`. That is a change to
`wp/lab/Dockerfile` and not a change of plan.

## All of WordPress core's suite, on both databases

120 units, 30,482 tests on each engine, run one unit per PHPUnit process by `wp/suites/run-core.sh`.

| | tests | errors and failures |
|---|---|---|
| MariaDB | 30,482 | 42 |
| PostgreSQL | 30,482 | 632 |

So the translation differs on about 590 tests, 1.9 percent of the suite, and 64 of the 120 units are no
worse on PostgreSQL than on MariaDB. The difference is the measurement; a test that fails on both engines
is reporting on the suite or the host. MariaDB's own 42 are almost all in one unit, `admin`, with single
failures in `canonical`, `image`, `oembed`, `rest-api` and `script-modules`.

Where the work is, by how many extra failures each unit shows:

| unit | MariaDB | PostgreSQL | of |
|---|---|---|---|
| canonical | 0e 1f | 0e 88f | 1,048 |
| query | 0e 0f | 3e 83f | 800 |
| rest-api | 0e 1f | 13e 51f | 3,086 |
| db.php | 0e 0f | 17e 38f | 508 |
| user | 0e 0f | 4e 36f | 1,060 |
| admin | 14e 23f | 36e 40f | 886 |
| db | 0e 0f | 2e 29f | 143 |
| post | 0e 0f | 7e 18f | 778 |
| rewrite | 0e 0f | 0e 20f | 65 |
| term | 0e 0f | 10e 8f | 611 |

Sixteen units ran on one engine only and are excluded, among them `ajax`, which the suite skips unless
asked for by group.

### What canonical says, and it is not about URLs

`canonical` fails 88 of 1,048 where MariaDB fails one, and the failures report a URL of
`/%category%/%postname%/` where `/cat0/post0/` was expected. The permalink placeholders were never
substituted, which happens when the lookups that fill them return nothing.

The log holds twelve PostgreSQL errors for those 88 failures, so most of the difference is silent. One of
the twelve explains the rest: `duplicate key value violates unique constraint "wptests_terms_pkey"`. A
fixture inserted a term with an explicit identifier, a later insert asked the sequence for one, and the
sequence was still at the beginning.

MySQL's `AUTO_INCREMENT` moves to one past the largest value when a row arrives with its own; PostgreSQL's
`GENERATED BY DEFAULT AS IDENTITY` does not. `wp/e6/load-pg.py` already knows this and runs a `setval` for
every such column after loading, which is why the migrated bed works. The driver does not, so the fault
appears only when WordPress itself inserts a row with an identifier it chose. Core does that, through
`wp_insert_post` with `import_id`, which is how the importer restores a site, and so does any plugin that
keeps its own identifiers. One failed insert then takes 88 assertions with it and the request answers
normally throughout.

The fix belongs in the driver and is not yet made: after an insert that names an identity column, the
sequence has to be moved past the value that arrived, or a duplicate-key failure on a primary key has to
bump the sequence and retry once. The second is cheaper on the common path and mirrors the repair the
driver already does for a rejected `GROUP BY`.

### What this run cost, and what it is worth

About two hours of wall clock for both engines. It found a defect the eight stage gates, the hand-written
oracle and the recorded oracle had all passed over, and it drew a map of the remaining work that no
instrument here could have drawn: `query` and `canonical` are seams, `rest-api` matters because the Store
API runs on it, and 64 units are already clean.

## The two faults fixed, and what the numbers did

**An identifier that arrives with the row.** MySQL's `AUTO_INCREMENT` moves past a value supplied with the
insert; PostgreSQL's `IDENTITY` does not. WordPress's installer writes
`INSERT INTO wptests_terms (term_id, name, slug, term_group) VALUES (1, ...)`, so the next ordinary insert
asked the sequence, was given 1, and collided with that row. `wp/e6/load-pg.py` has always run a `setval`
per such column after copying a site, which is why a migrated site works and why nothing here had caught
it: the fault only shows for rows WordPress inserts itself. The driver now runs the same correction, and
only for an insert that names the identity column, so the ordinary insert costs nothing. After a fresh
install an insert into the terms table is given 2.

**An integer where a truth value belongs.** `WP_Query` writes `AND 0` to mean a query can match nothing.
MySQL reads 0 as false; PostgreSQL refuses with `argument of AND must be type boolean`. Each statement in
the span has its own savepoint, so the refusal was contained and the page carried on with a result it never
received. Only a bare 0 or 1 standing alone as an operand of `AND` or `OR` is rewritten.

What the suite says after both. `canonical` loses its duplicate key and stays at 86 failures of 1,048, so
the sequence fault was worth 2 of its 88. `query` moves from 3 errors and 83 failures to 2 and 90: the
boolean error is gone and the tests reach a fault further on. Its log names that fault precisely, and it is
a family rather than a case: `function second(timestamp) does not exist`, `function week(...)`,
`function date_format(...)`, `type "signed" does not exist` for `CAST(x AS SIGNED)`, and `REGEXP` again.
The audit's list of handled constructs claims YEAR, MONTH, DAY, HOUR and MINUTE; SECOND is absent from both
the list and the translator.

A rise in S3's error count, 38 to 44, is not from either fix. The boolean rule never fired in that run, and
the extra six are all one statement: Akismet's duplicate-comment check comparing `comment_approved`, which
WordPress declares as a varchar, to the integer 1. MySQL coerces and PostgreSQL will not. It appears more
often because the write oracle posted comments as "Bed Oracle" earlier today, so this is data we added
exercising a gap that was already there. `varchar = integer` belongs with the date functions on the next
list, and it is the same family as the `numeric_empty` and `text_arithmetic` rules already in the
translator.

Two logs were lying, and both the same way. The driver's error log left PostgreSQL's `DETAIL` line after a
newline, so one record became two lines and a duplicate-key error read as having no statement attached. And
the harness never truncated that log between runs, so removing an error looked like changing nothing
because the old error was still in the file. The capture had the identical fault with tabs. Every separator
is now neutralised in every field.

## Six more faults, and the one that was worth all the others

Working down core's suite from the two biggest units.

| unit | before | after |
|---|---|---|
| canonical | 0e 88f | 0e 3f |
| query | 3e 83f | 0e 12f |

MariaDB answers canonical with one failure and query with none, so query is now 12 behind and canonical 2.

**The placeholder escape was never removed.** `wpdb::prepare` replaces every literal percent sign in the
finished statement with a sentinel of the form `{sha256}`, so a later `prepare` cannot read it as a
placeholder, and `wpdb::query` puts them back by adding `remove_placeholder_escape` to the `query` filter
at priority 0. The PostgreSQL driver overrides the execution and never reaches that line, so the sentinel
went to the database. `DATE_FORMAT(d, '%H.%i')` arrived as `DATE_FORMAT(d, '{hash}H.{hash}i')`, and so did
every `LIKE` pattern `prepare` had built, and so did the permalink structure, which is nothing but percent
signs. That one fault accounts for 85 of canonical's 88 failures. It is undone in the broker now, so both
drivers see the statement WordPress meant and the tag and the capture record that instead of the sentinel.
No stored value on the bed carries a sentinel, on either side, so nothing was written wrong there.

The other five are each a coercion MySQL performs and PostgreSQL will not, put back where it is needed.

**SECOND**, which the audit's list of handled constructs claimed and the translator did not have. YEAR,
MONTH, DAY, HOUR and MINUTE were there; SECOND was in neither.

**WEEK with a mode.** MySQL's second argument says which day starts a week and whether a partial first
week counts. `EXTRACT(WEEK)` is ISO-8601 only, which is MySQL's mode 3. Any other mode is answered with the
ISO week and recorded, because refusing would refuse a query WordPress uses for archive links.

**DATE_FORMAT** as `to_char`, with a specifier table. A format built at runtime, or one using `%U` or `%u`
which PostgreSQL has no template for, is left alone and recorded: a wrongly formatted date in a page shows
nothing, and a failing statement shows something.

**FIELD** as `COALESCE(array_position(ARRAY[...]::text[], x::text), 0)`. It is how WordPress keeps posts in
an order it asked for. `array_position` answers NULL where FIELD answers 0, and 0 sorts first in MySQL
while NULL sorts last in PostgreSQL, so the COALESCE is what keeps the order. Everything is compared as
text because the array needs one type and FIELD is given a bigint column and integer literals.

**MySQL's cast targets and its BINARY operator.** SIGNED and UNSIGNED become bigint, CHAR becomes text,
DECIMAL becomes numeric. BINARY becomes text and not bytea: WordPress casts to BINARY to ask for a
case-sensitive comparison, not for bytes, and bytea has none of the operators that comparison then uses.
The case sensitivity moves into the operator, so `REGEXP BINARY` becomes `~` rather than `~*` and
`LIKE BINARY` stays `LIKE` rather than becoming `ILIKE`.

**A text column compared to a number**, which needed opposite treatment in its two forms and getting that
backwards would have been worse than leaving it. For equality the number is quoted, because the column
holds the digits and a value MySQL coerces to zero, `spam` in `comment_approved`, must not stop the
statement. For an ordering comparison the column is cast instead, because quoting compares lexically and
`'9' >= '10'` is true that way and false as arithmetic. Two more of the same family: a `to_char` result
compared to a number is cast to numeric, and a numeric cast that a `LIKE` is applied to is cast back to
text, which is what a meta query asking for `CAST(meta_value AS DECIMAL(10,2)) LIKE '%.3%'` needs.

**And one left as residue rather than translated.** MySQL deletes from several tables in one statement,
naming them before the FROM. PostgreSQL has no such form, and no rewriting preserves it, so the statement
is recorded and left to fail. Turning it into a delete from one table would leave the other half of the
rows behind and say nothing.

S3's gate is unchanged through all of it: 39 requests, no failures, one order, 50 of 50 spans committed,
nothing untranslated. Its PostgreSQL error count fell from 44 to 36, which is the eight Akismet statements
comparing `comment_approved` to an integer.

## The multi-table DELETE, translated rather than refused

It was recorded as residue an hour ago on the grounds that no rewriting preserves it. That was wrong, and
the form WordPress actually uses shows why. `delete_expired_transients()` in `wp-includes/option.php`
writes:

```sql
DELETE a, b FROM wp_options a, wp_options b
WHERE a.option_name LIKE '\_transient\_%'
  AND a.option_name NOT LIKE '\_transient\_timeout\_%'
  AND b.option_name = CONCAT('_transient_timeout_', SUBSTRING(a.option_name, 12))
  AND b.option_value < 1796116166
```

One table under two aliases, joined by a comma, deleting the transient and its timeout together. MySQL
decides which rows match before it deletes any of them.

Two separate deletes do not reproduce that. The first changes what the second matches, and the pair is not
one statement, so a failure between them leaves half the work done. A data-modifying CTE is both at once,
because every branch of one statement reads the same snapshot:

```sql
WITH bed_doomed AS (SELECT "a".ctid AS bed_c0, "b".ctid AS bed_c1
                    FROM wp_options a, wp_options b WHERE ...),
     bed_del_0 AS (DELETE FROM "wp_options" WHERE ctid IN (SELECT bed_c0 FROM bed_doomed))
DELETE FROM "wp_options" WHERE ctid IN (SELECT bed_c1 FROM bed_doomed)
```

`ctid` is the row's physical address. It is stable for the length of a statement and needs no knowledge of
the table's keys, which is what lets this work on a table the schema map has never seen. What is lost is
the count: MySQL reports the rows removed from every table and this reports the last branch's.
`delete_expired_transients` ignores it.

Tested on rows rather than by reading: five options, one expired transient with its timeout, one unexpired
pair, one unrelated row. After the statement the expired pair is gone and the other three remain. A FROM
clause with an explicit JOIN in it is still left alone and recorded, because the alias-to-table resolution
this needs is only written for the comma form.

### The unguarded cast was wrong, and this is what caught it

The first attempt at the translation failed with `invalid input syntax for type numeric: "payload-a"`. The
cause was the rule written an hour earlier for a text column ordered against a number, which cast the
column with `NULLIF(col, '')::numeric`. WordPress compares `option_value` against a timeout while the same
column holds a transient's payload, and PostgreSQL evaluates the cast on rows the other conditions would
have excluded. A comment at the time said the unguarded cast was deliberate, so that a column holding
something that is not a number would stop the statement rather than order a page wrongly. That reasoning
was wrong: it stopped a statement MySQL runs without complaint.

The reading has to be the one MySQL does, which is the leading numeric prefix, or zero when there is none:

```sql
COALESCE(substring(col from '^\s*-?[0-9]+(?:\.[0-9]+)?')::numeric, 0)
```

Checked against MySQL on six values: `100` is 100, `payload-a` is 0, ` 42abc` is 42, `-7.5x` is -7.5, the
empty string is 0.

### Two more, and where the units stand

`NOT ILIKE` after a numeric cast needed the same `::text` as `ILIKE`; the rule's lookahead had no room for
the `NOT`. And `WEEKDAY` and `DAYOFWEEK`, which disagree with PostgreSQL's `DOW` and with each other:
PostgreSQL counts Sunday as 0, MySQL's `WEEKDAY` counts Monday as 0 and its `DAYOFWEEK` counts Sunday as 1.
Each needs its own arithmetic, and both were checked against MariaDB on a Monday and a Sunday.

| unit | at the start of the day | now | MariaDB |
|---|---|---|---|
| query | 3e 83f | 0e 10f | 0e 0f |
| canonical | 0e 88f | 0e 3f | 0e 1f |
| option | 0e 4f | 0e 4f | 0e 0f |

S3 unchanged: 39 requests, no failures, one order, 50 of 50 spans committed, nothing untranslated.

## What the day's fixes did to the two largest units

`rest-api` and `user` were last measured before the placeholder-escape fix, which touched every `LIKE`
pattern `prepare` builds, so their numbers were stale.

| unit | before | after | MariaDB | of |
|---|---|---|---|---|
| rest-api | 13e 51f | 0e 21f | 0e 1f | 3,086 |
| user | 4e 36f | 3e 1f | 0e 0f | 1,060 |
| query | 3e 83f | 0e 10f | 0e 0f | 800 |
| canonical | 0e 88f | 0e 3f | 0e 1f | 1,048 |

`user` goes from 40 behind MariaDB to 4, and `rest-api` from 63 to 20. Neither was touched directly. The
same twelve fixes did it, and the percent sentinel did most of it, which is what a fault in `prepare`
reaches.

What is now worst, over the 101 units whose logs survive: `db.php` at 55, which is mostly tests asserting
on MySQL the product and on `wpdb`'s private members; `admin` at 39, where MariaDB itself answers with 14
errors and 23 failures; `db` at 31; `post` at 25; `rest-api` and `rewrite` at 20 each. 55 units are no
worse on PostgreSQL than on MariaDB.

The totals are not comparable with the morning's. That run covered 120 units and 30,482 tests; this table
holds 101 units and 28,781, because 19 units have only a log from the first attempt, which reported "No
tests executed!" and so carries no counts. A full re-run would give a headline figure to set against the
morning's 632, and has not been done.

### Two faults in the harness, and a way back from the second

A filtered run truncated the results table. `--only` without `--dirs` or `--files` left the mode at "all",
and the truncation was keyed on the mode rather than on whether a filter was given, so re-measuring one
unit threw away every other unit's row. Truncation now requires both.

Recovering from that is what `wp/suites/rebuild.py` is for. The table is a convenience and the logs are the
evidence, so the table can be rebuilt from them rather than by running the tests again. It had a fault of
its own worth recording, because it produced a plausible wrong answer rather than an error: logs from
before the name carried the unit's kind sort after the ones that do, `mysql-user.log` after
`mysql-dir-user.log`, so the older file overwrote the newer and gave the `user` directory the 122 tests of
`user.php` instead of its own 1,060. The totals fell by 3,590 tests and nothing said so. Two passes, oldest
naming first, fixes it.

That is the third time today a log or a table has reported something plausible and wrong: the error log
splitting a record on an embedded newline, the harness appending to a log it never truncated, and this.
Each was found by a number moving the wrong way rather than by reading the code.

## Six more, and one unit that is mostly out of reach

| unit | before | after | MariaDB | of |
|---|---|---|---|---|
| rewrite | 0e 20f | 0e 0f | 0e 0f | 65 |
| post | 7e 18f | 1e 5f | 0e 0f | 778 |
| db | 2e 29f | 2e 29f | 0e 0f | 143 |

`rewrite` is clean. Its twenty failures were six errors reading
`function pg_catalog.extract(unknown, text) does not exist`: MySQL's `YEAR` and its relatives take a string
as readily as a date, and WordPress hands them a text column often enough to matter. The source of an
`EXTRACT` is cast to timestamp now, which costs nothing on a column that already is one.

`post` loses most of its difference to that and to `RAND` with a seed. MySQL's seed makes its sequence
repeatable; PostgreSQL seeds with `setseed()` in a statement of its own and cannot do it inside an
expression, so the seed is dropped and recorded. An `ORDER BY RAND(5)` is still random, just not the same
random twice.

### What dbDelta needed

`dbDelta` brings a table up to a declared schema by restating every piece of it, whether the piece is there
or not. Four of its forms were untranslated, and together they were 166 of the errors in `db`.

`ALTER TABLE t CHANGE COLUMN id id int(11) NOT NULL AUTO_INCREMENT` restates a column; the old name and the
new one are the same. PostgreSQL has neither `CHANGE` nor `MODIFY` and takes a list of `ALTER COLUMN`
sub-commands in one statement instead, which keeps the restatement atomic. The identity clause is dropped,
because the column has its identity from the `CREATE TABLE` and `ADD GENERATED` on a column that has one is
an error. A definition that makes a column nullable produces no `DROP NOT NULL`, because the same statement
is issued for primary keys. A `CHANGE` that really renames is recorded and left alone, since PostgreSQL
wants `RENAME COLUMN` in a statement of its own and the atomicity could not be kept.

`ADD PRIMARY KEY (id)` on a table that has one answers "multiple primary keys for table". It is wrapped in
a `DO` block that checks `pg_constraint` first, which is what dbDelta means by restating it.

`ADD FULLTEXT KEY` becomes an ordinary index. PostgreSQL's full-text search is a different index on a
different column type, and the query that would use it is not translated either, so the honest outcome is
an index of the right name over the right column. dbDelta then finds what it asked for and stops asking.

And `ADD KEY key_1 (column_1(10))` was leaving PostgreSQL to read `ADD KEY` as a column named KEY of type
`key_1`, because the rule for that form matched a column list with no nested parentheses and a prefix
length is a second pair of them. That is the third place today the same hole has been found: the inline
index rule, the unique constraint, and now this.

### The keyword that was being read as a type

`ALTER TABLE wptests_users ALTER COLUMN user_login SET DEFAULT ''` was arriving at PostgreSQL as
`ALTER COLUMN "user_login" text DEFAULT ''`. MySQL has a `SET` type, the DDL type map holds `set => text`,
and the map was applied to every occurrence of the word. So every `SET DEFAULT` in an `ALTER TABLE` was
being corrupted into a syntax error, and had been from the start.

`SET` and `ENUM` are types only when a value list follows, and both are now matched with their list in a
pass of their own. A bare `SET` is the keyword and is left alone.

### Why `db` does not move

Its numbers are unchanged at 2 errors and 29 failures with 19 skipped, and most of that is not reachable
from here. `Tests_DB_Charset` aborts in `set_up_before_class` on `mysqli_get_server_info(null)`, and the
stack says the receiver's class is `wpdb` itself: the class constructs its own `wpdb` subclass and so
bypasses the drop-in altogether. It is testing mysqli, not the driver, which is the same category as the
eleven tests in `db.php` that assert on MySQL the product. The rest are dbDelta comparing the SQL strings
it would run against expected MySQL text.

So the error count in that unit is worth driving down, because each error is a statement a plugin's own
dbDelta would hit on activation, and the test count there is not.

## A select-list alias in HAVING, and what it was hiding

MySQL takes an output alias anywhere. PostgreSQL takes one in `GROUP BY` and `ORDER BY`, where it is
unambiguous, and refuses it in `HAVING` and `WHERE`, where the expression has not been computed yet.
WordPress relies on the looser rule when it looks for shared terms:

```sql
SELECT tt.term_id, t.*, count(*) AS term_tt_count FROM ... GROUP BY t.term_id HAVING term_tt_count > 1
```

The alias is replaced by the expression it names, in parentheses. Only the `HAVING` clause is touched: an
alias in `ORDER BY` is already legal and rewriting it would turn a reference to a computed column into a
second computation.

`term` goes from 18 behind MariaDB to 12, and the ten `column "term_tt_count" does not exist` errors are
gone. What replaced them is ten of `column "tt.term_id" must appear in the GROUP BY clause`, which is the
next thing in the same statement.

### Why the loose GROUP BY repair does not help here, yet

The driver already retries a statement PostgreSQL rejects for grouping, with `group_by_select` aggregating
the ungrouped columns. It did not run once in this unit, and the reason is in its own second line: it
returns the statement untouched when the select list holds a `*`, because a wildcard cannot be aggregated
column by column. This statement selects `t.*`.

That bail is more conservative than it needs to be. PostgreSQL allows every column of a table when the
`GROUP BY` holds that table's primary key, which is why `t.*` is not the problem here at all: the only
offender is `tt.term_id`, a column of the other table. Aggregating that one with `min()` would preserve the
groups and match what MySQL does, which is to pick an arbitrary row. Doing it needs the alias resolved to
its table and the table's primary key read from the schema map, and the `FROM` clause here has a `JOIN` in
it, so the resolution written for the multi-table `DELETE` does not reach.

A second fault sits behind that one. One of the failing statements is the output of the repair itself:

```sql
SELECT "term_id", ... FROM (SELECT DISTINCT t.term_id, tt.term_taxonomy_id, ..., COUNT(p.post_type) AS count,
  t.name AS "bed_sort_0" FROM ...)
```

That is the `DISTINCT` with an outside `ORDER BY` rewrite, and its inner query breaks the grouping rule in
turn. A repair whose output needs repairing is worth fixing before the repair is made cleverer.

Neither is started. Both are written down with the mechanism, which is what the next session needs.

S3 unchanged through all of today: 39 requests, no failures, one order, nothing untranslated, 36
PostgreSQL errors.

## Working towards parity: the savepoint, the boolean, and WordPress's own checks

| unit | start of day | now | MariaDB |
|---|---|---|---|
| term | 10e 8f | 1e 2f | 0e 0f |
| db.php | 17e 38f | 17e 20f | 0e 0f |
| rewrite | 0e 20f | 0e 0f | 0e 0f |

### A transaction nobody else's statements were protected in

The GROUP BY repair had never once succeeded, and the reason was not the repair. It retries a statement
PostgreSQL rejected for grouping, and the retry needs the transaction to still be usable. The
per-statement savepoint that keeps it usable was conditioned on the broker's span being open, so a
transaction anybody else began got no protection: the first attempt aborted it and the retry answered
"current transaction is aborted". The savepoint now depends on being in a transaction at all, which
`pg_transaction_status` answers however it was begun.

That is not a corner. WordPress's test suite wraps every test in a transaction, and a plugin calling
`$wpdb->query('START TRANSACTION')` does the same. For all of them, until now, one failed statement
poisoned every statement after it, which is the fault fixed this morning for the broker's own span and was
still there for everyone else's. `term` fell from 9 errors and 3 failures to 1 and 2, and the repair fired
25 times without failing.

Finding it took four runs because a failed repair was logged only inside a span. Outside one the log kept
the first attempt's error and said nothing about the attempt to fix it, so the evidence pointed at the
repair being wrong rather than at the transaction being dead.

The repair also bailed whenever the select list held a wildcard. One the grouping covers needs no
aggregating, because PostgreSQL allows every column of a table whose primary key is in the `GROUP BY`, so
`SELECT tt.term_id, t.* ... GROUP BY t.term_id` needs only `tt.term_id` wrapped. A bare `*` still ends the
repair, and so does a wildcard whose table is not grouped.

### A boolean is not a thing MySQL returns

MySQL's comparison operators answer 1 and 0 as strings, and WordPress reads them that way: core expects
`SELECT %s LIKE %s` to give `"1"`. PostgreSQL answers true and false, which arrive as `t` and `f`, so a
caller comparing to 1 gets nothing and one comparing to the empty string gets a truthy value. Every
boolean column in a result is turned back into the digit MySQL would have sent. Ten data sets of
`test_like_query` passed, and the same fault would have met any plugin reading a computed column.

### Letting WordPress do its own checking

WordPress will not check a value's length or its charset unless `is_mysql` is set, and the driver never
set it. So a value longer than its column went to PostgreSQL, which answered
`value too long for type character varying(20)` where MySQL answers WordPress's own "Processing the value
for the following field failed". Those checks are the behaviour a plugin was written against and they run
before the statement rather than after it fails, so `is_mysql` is true now and `SHOW FULL COLUMNS` carries
the `Collation` that `get_table_charset` reads. Eight failures.

And the broker's tag was reaching `last_query`, where a query monitor reads it and where core's tests
compare it against what they asked for. It is the broker's and not the caller's, so it comes off. Five
more.

### What will not reach parity, and why

Twelve tests in `db.php` reflect on a `wpdb` private property, which a subclass makes invisible:
`ReflectionException: Property Bed_PG_DB::$allow_unsafe_unquoted_parameters does not exist`. Any driver
that subclasses `wpdb` fails them, the SQLite one included. Three read `@@SESSION.sql_mode`. The charset
class in the `db` directory constructs its own `wpdb` and so tests mysqli rather than the driver.

`test_escape_and_prepare` is left alone deliberately. It calls `prepare()` only, so the suspect is the
driver's `_real_escape`, which escapes for MySQL's lexer because the lexer reads the statement before
PostgreSQL does. The last change to that escaping emptied a cart. Three failures is not worth re-opening
it without a reason better than three failures.

## Parity, measured the same way as the morning's run

120 units, 30,482 tests on each engine, same harness.

| | MariaDB | PostgreSQL |
|---|---|---|
| morning | 42 | 632 |
| after the day's fixes | 42 | 186 |

The gap between the two engines is 590 down to 144, and 99 of the 120 units are no worse on PostgreSQL
than on MariaDB. Sixty-eight of the remaining 144 is the two units that cannot close from here: `db.php`,
where twelve tests reflect on a `wpdb` private property that a subclass makes invisible and three read
`@@SESSION.sql_mode`, and `db`, whose charset class constructs its own `wpdb` and so tests mysqli rather
than the driver. The reachable remainder is about 76.

Where it is, largest first: `rest-api` 22, `comment` 9, `query` 8, `post` 6, `user` 4, `xmlrpc` 4, then
`admin`, `option` and `post.php` at 3 each and a tail of ones and twos. `admin` is the only unit where
MariaDB is itself dirty, with 14 errors and 23 failures of its own, so three of its difference is ours and
the rest is the suite or this host.

## Parity, second measurement

| | MariaDB | PostgreSQL |
|---|---|---|
| morning | 42 | 632 |
| after the first batch | 42 | 186 |
| after the ORDER BY, INSERT IGNORE and implicit defaults | 42 | 175 |

100 of the 120 units are no worse on PostgreSQL than on MariaDB. Sixty-eight of the remaining 133 is
`db.php` and `db`, which cannot close from here. `rest-api` holds 22 as a tail of distinct tests with no
errors behind them. The rest is 43 spread over 17 units in ones to fives.

## Affected rows: MySQL counts changed rows, PostgreSQL counts matched rows

Three of core's `check_comment()` tests reported that a comment was approved where the site had been set
to hold it. Nothing errored. The statements all ran and all returned rows.

The cause is one number. MySQL's affected-rows for an UPDATE is the number of rows it *changed*: setting a
column to the value it already holds counts nothing, because the client library does not ask for
`CLIENT_FOUND_ROWS`. PostgreSQL's is the number of rows it *matched*: it rewrites the row and counts it.
Both are defensible and the manuals say so.

WordPress branches on the number. `update_option()` calls `$wpdb->update()` and returns false when it
reports zero, which is how the function tells "nothing to do" from "written". It only writes the options
cache on the second. So on PostgreSQL a no-op write looked like a write, and `update_option()` went on to
put the value it had just sanitised into the cache — an integer, where the database holds a string. The
next reader compared it against `'1'` with `===` and got false, which skipped the whole
`comment_previously_approved` branch, and `check_comment()` fell through to its default answer of true.

The probe, run twice on the same code:

```
MariaDB      before='1'  update=false  after='1'
PostgreSQL   before='1'  update=true   after=1
```

The fix is a predicate that limits the UPDATE to the rows whose values would actually change:

```sql
UPDATE "wptests_options" SET "option_value" = '1'
 WHERE ("option_name" = 'comment_previously_approved')
   AND ROW("option_value"::text) IS DISTINCT FROM ROW(('1')::text)
```

`IS DISTINCT FROM` is null-safe, which the case needs: setting a column to NULL that is already NULL is
one of the writes MySQL counts as nothing. Both sides read as text because a row comparison between a text
column and a numeric expression is an error — `operator does not exist: text = numeric` — and a
`meta_value` arithmetic update is exactly that. The text comparison is coarser than MySQL's, so `1` and
`1.0` read as different and the row is written where MySQL would have skipped it. That is the safe
direction: it counts a change that did not happen rather than missing one that did.

The existing condition is wrapped rather than extended, because a condition ending in `OR` would take the
new term as its last alternative and the guard would stop guarding.

Two things follow from this that are worth saying. First, the class of fault: a difference of one in a
count, with no error anywhere, changing a branch three function calls away. The suite found it; reading the
translator would not have. Second, the statement is now cheaper as well as more faithful — PostgreSQL no
longer rewrites a row to the value it already has.

## Tied sort keys

Five posts created in the same second have no order of their own. `ORDER BY post_date DESC` leaves the tie
to the engine, and neither engine promises anything: MySQL hands back descending primary key, because that
is the index being read backwards, and PostgreSQL hands back the order the rows sit in the heap, which
after a fresh insert is ascending.

Core's suite asserts the MySQL order. `Test_Query_CacheResults::test_query_sticky_posts_change` expects
`[8, 7, 6, 5]` and PostgreSQL gave `[4, 5, 6]`. The V3 oracle found the same class on the bed's own front
page.

This is not a translation fault. Both answers are correct and a reader sees the same five posts in a
different sequence. It is a decision about what the site shows, so it is a switch and not a rule:
`BED_PG_TIEBREAK=1` appends the leading table's primary key to an ORDER BY that is not already total, in
the direction of the last ordering term.

Four shapes are left alone. A GROUP BY query cannot order by a column it does not group. DISTINCT requires
every ordering term in the select list, so adding one is an error rather than a tie-break. A UNION's ORDER
BY sees the result's columns and not a table's. And a statement whose ORDER BY already names the key is
total already.

Measured on six units, PostgreSQL leg, switch off and on:

| unit | off | on |
|---|---|---|
| query | 4 failures | clean |
| post | 4 failures | 3 failures |
| comment, option, canonical, term | unchanged | unchanged |

Nothing regressed. The switch stays off by default: turning it on changes what a site shows, and that is
not a change to make on a test's behalf.

One tie remains out of reach. `Tests_Post_GetAvailablePostMimeTypes` expects `['image/jpeg',
'application/pdf']` from a DISTINCT with no ORDER BY at all. MySQL returns first-seen order out of its
temporary table and PostgreSQL returns hash order. There is no key to break the tie with, because the
statement never asked for an order, and inventing one would be writing the query for the caller.

## The query filter

Core's transient tests assert that priming a transient and its timeout takes one statement, and they read
the statements through the `query` filter:

```php
add_filter( 'query', function ( $query ) use ( &$queries ) { $queries[] = $query; return $query; } );
```

`wpdb::query()` applies that filter. A driver that overrides the execution and never calls
`wpdb::query()` skips it, and the PostgreSQL driver is such a driver. So the filter never ran: the tests'
array stayed empty, Query Monitor and the debug bar would have collected nothing, and a plugin that
rewrites statements through the filter would have been ignored without a word.

The broker now applies it, once. The MySQL driver's `execute()` is `parent::query()`, which applies the
filter itself, so the broker asks the subclass which of the two is the case — `execute_applies_query_filter()`
— and filters only when nothing downstream will. An empty return means "do not run this", which is how a
plugin cancels a statement, and the broker answers false and reports no insert id, as `wpdb` does.

This is the same shape of fault as the placeholder sentinel found earlier: `wpdb::query()` does work
besides running the statement, and a driver that replaces it inherits the obligation to do that work.
`remove_placeholder_escape` is itself hooked on `query` at priority 0, so the explicit call the broker
already made is now belt as well as braces — the hook is registered lazily, the first time `prepare()`
builds a placeholder, and the statements before that would pass unfiltered.

The same reasoning gives the driver `$wpdb->queries` under `SAVEQUERIES`, which was also empty for the same
reason. What goes in is the statement the caller wrote and not the PostgreSQL it became, because
everything that reads that array reads MySQL.

## Column lengths for a MySQL TEXT family, first stated as a limit and then closed

One of core's comment tests submits an author name longer than the column and expects a `WP_Error`.
WordPress produces that error itself, before the statement runs: `sanitize_option()` and
`wp_handle_comment_submission()` call `$wpdb->strip_invalid_text_for_column()`, which reads the column's
length out of `SHOW FULL COLUMNS`.

The driver answers `SHOW FULL COLUMNS` from PostgreSQL's catalogue, and `comment_author` reads back as
`text`. In MySQL it is `tinytext`, which holds 255 bytes. PostgreSQL's `text` is unbounded, so there is no
length to find, no error is raised, and the comment is written — the opposite of MySQL's answer and a
difference a plugin would feel.

The four MySQL TEXT types all map to one PostgreSQL type, so the length cannot be recovered from the
PostgreSQL schema: `text` may have been `tinytext` at 255 bytes or `longtext` at four gigabytes, and
guessing the small one would reject values MySQL accepts.

So the declared type is kept where it survives the request, in a comment on the PostgreSQL column. The DDL
pass appends one statement per column whose length PostgreSQL cannot hold:

```sql
CREATE TABLE wptests_comments (... comment_author text NOT NULL DEFAULT '' ...);
COMMENT ON COLUMN "wptests_comments"."comment_author" IS 'mysql:tinytext';
COMMENT ON COLUMN "wptests_comments"."comment_content" IS 'mysql:text'
```

One `pg_query` call takes the batch, and a failure in any statement fails all of them, so a table is never
created with some of its lengths recorded and not others. `SHOW FULL COLUMNS` reads the comment back and
reports it as the `Type`, which is the one string `get_col_length()` keys on. Nothing else changes and no
dump has to be re-taken, because the comment is read live from the catalogue rather than from the schema
map.

`wp/e6/load-pg.py` records the same comments, so a migrated site keeps the check a freshly installed one
has. It reads `data_type` from MariaDB's `information_schema` and already had the answer.

Both comment units went clean: `comment` 1 failure to 0, `comment.php` 1 to 0, and two of `rest-api`'s
five were the same check through the REST controller.

## Parity, third measurement

The full 120 units on both engines, with the affected-rows guard and the query filter in and the tie-break
switch off.

| | MariaDB | PostgreSQL |
|---|---|---|
| morning | 42 | 632 |
| after the first batch | 42 | 186 |
| after the ORDER BY, INSERT IGNORE and implicit defaults | 42 | 175 |
| after the affected-rows guard and the query filter | 42 | 139 |

Nine units moved and none died. `rest-api` 23 to 6, `option` 3 to 0, `comment` 4 to 1, `comment.php` 2 to
1, `taxonomy` 1 to 0, `theme` 1 to 0, `admin` 40 to 39, `db.php` 37 to 36, and `post` 3 to 4. Test counts
are unchanged in every unit, which is how a death would show.

The gap is 97. Sixty-seven of it is `db.php` and `db`, which cannot close: twelve tests reflect on a `wpdb`
private property that subclassing makes invisible, three read `@@SESSION.sql_mode`, and `Tests_DB_Charset`
constructs its own `wpdb` and tests mysqli. That leaves 30 reachable, against 107 this morning.

### The one unit that went the wrong way

`post` gained a failure, and it was not a regression. Two of its four are `wp_insert_post` with an
impossible date, and they had been failing before today's changes; the fourth test in the unit is the
tie-break one, which the switch fixes.

MySQL's non-strict mode stores `2020-12-41 14:15:27` as the zero date and warns. PostgreSQL answers
"date/time field value out of range" and refuses the statement, so `wp_insert_post` returned "Could not
insert post into the database" and the post was never written. Core's test asserts the MySQL behaviour:
`post_date` keeps the valid date it was given and `post_date_gmt` comes back as `0000-00-00 00:00:00`.

The repair is in the driver and not the translator, which is the point worth keeping. PostgreSQL's error
quotes the value it refused:

```
ERROR:  date/time field value out of range: "2020-12-41 14:15:27"
```

So the driver replaces that literal and retries. Only a value PostgreSQL has already rejected as a date is
touched, which means a post title that reads like an impossible date is left alone — and a text column
cannot raise this error at all. Rewriting date-shaped literals in the translator would have had no such
guarantee.

The probe, before and after:

```
MariaDB      return=4         post_date='2020-12-28 11:26:35'  post_date_gmt='0000-00-00 00:00:00'
PostgreSQL   WP_Error         date/time field value out of range: "2020-12-41 14:15:27"
PostgreSQL   return=4         post_date='2020-12-28 11:26:35'  post_date_gmt='0000-00-00 00:00:00'
```

## lastval(), and three category assignments pointing at posts that did not exist

The worst fault of the day, found by following two canonical redirect failures back three steps.

`/category/uncategorized/?paged=2` should redirect to `/category/uncategorized/page/2/`. On PostgreSQL it
did not. The first hypothesis was `redirect_canonical`'s early return on a 404, and a probe built on
core's own canonical fixture confirmed the 404 but not the reason:

```
MariaDB      is_404=false  is_category=true   canonical='/category/uncategorized/page/2/'
PostgreSQL   is_404=true   is_category=false  canonical='/category/uncategorized/?paged=2'
```

`WP::handle_404()` does not 404 a paged query that found posts. So the question was why page 2 found none,
and counting the fixture answered it:

| | MariaDB | PostgreSQL |
|---|---|---|
| published posts | 10 | 10 |
| posts of any kind | 20 | 20 |
| rows in term_relationships for the category | 10 | **8** |
| the category's `count` column | 10 | **5** |

The rows themselves say what happened. MariaDB holds ten assignments, each naming a published post.
PostgreSQL holds eight, and three of them name object ids that belong to no post at all:

```
MariaDB      obj=1  123  149  358  587  588  612  613  614  615      all post/publish
PostgreSQL   obj=10  12  31  588  612  613  614  615                 10, 12 and 31 name nothing
```

The cause is one function. The driver read `$wpdb->insert_id` from `SELECT lastval()`, and `lastval()` is
the last value taken from **any** sequence in the session. An insert into a table with no identity of its
own leaves the previous table's value standing — and `wp_term_relationships` has a composite key and no
sequence. So `wp_insert_post` was handed a number belonging to some other table and passed it on as the
new post's id.

Everything downstream used that number. The category assignment went to the wrong object, the post kept no
category, five of ten posts fell out of the archive, the archive's second page was empty, and the
canonical redirect four tests were checking never happened. Nothing errored at any point.

`RETURNING` asks the statement what it wrote, and nothing else in the session can affect the answer:

```sql
INSERT INTO "wptests_posts" (...) VALUES (...) /* bed ... */ RETURNING "id"
```

The clause goes before the broker's tag, so the tag stays trailing and everything that strips it from the
end still finds it there. A statement that already ends with a semicolon has it taken off first: WordPress
writes none, but a plugin writing its own SQL may, and the cost of getting that wrong is the insert rather
than the id. Three cases come out right by themselves. A table with no identity gets no `RETURNING` and reports
zero, which is what MySQL reports for a table with no AUTO_INCREMENT — that case alone would have prevented
this. An `ON CONFLICT DO NOTHING` that skipped the row returns no row and reports zero, as MySQL's
`INSERT IGNORE` does. A multi-row insert returns one row per insert and the first is taken, as MySQL takes
the first of a batch.

After the fix every number matches: 10, 20, 10, 10, 10, and the eight object ids become the ten real ones.

Two things worth keeping from how this was found. The failing tests were four canonical redirects, which
have nothing to do with sequences; the chain from symptom to cause ran through `handle_404`, a term count
and a join before reaching the driver. And the bug was in a line with a comment explaining why it was
right — "lastval() is the one this session just used" — which was true of the session and false of the
table.

## MySQL's lenient date parse, emulated and then checked against the engine

`Tests_Post::test_wp_insert_post_handle_malformed_post_date` passes `'2012-01-01 0'` and expects the post
to be created. MySQL reads it as `2012-01-01 00:00:00`: the parse takes the digit groups in order as year,
month, day, hour, minute and second and pads what is missing with zero. PostgreSQL answers "invalid input
syntax for type timestamp", which is a different error from the out-of-range one the earlier repair
caught, so the repair did not fire and the insert failed.

The driver now reads the refused value the way MySQL does. Two all-digit forms are MySQL's own shorthand
and are split rather than read as one number: fourteen digits are a datetime and eight are a date.
Anything that will not make a valid date becomes the zero date.

The emulation was checked against MariaDB rather than assumed, by inserting each value into a non-strict
`datetime NOT NULL` column and reading it back:

| value | MariaDB stores | the driver produces |
|---|---|---|
| `'2012-01-01 0'` | 2012-01-01 00:00:00 | 2012-01-01 00:00:00 |
| `'2012-01-01 00'` | 2012-01-01 00:00:00 | 2012-01-01 00:00:00 |
| `'20120101000000'` | 2012-01-01 00:00:00 | 2012-01-01 00:00:00 |
| `'20120101'` | 2012-01-01 00:00:00 | 2012-01-01 00:00:00 |
| `'2012-01-01T09:30:15Z'` | 2012-01-01 09:30:15 | 2012-01-01 09:30:15 |
| `'not a date'` | 0000-00-00 00:00:00 | 0000-00-00 00:00:00 |
| `''` | 0000-00-00 00:00:00 | 0000-00-00 00:00:00 |
| `'2012-13-01 00:00:00'` | 0000-00-00 00:00:00 | 0000-00-00 00:00:00 |
| `'2012-01-01 25:00:00'` | 0000-00-00 00:00:00 | 0000-00-00 00:00:00 |

One thing that only the engine could have told us: `CAST('not a date' AS DATETIME)` answers NULL, while an
insert of the same value into a `datetime NOT NULL` column stores the zero date. The column's coercion and
the function do not agree, and the column is the one that matters here. Reading the manual would have given
the wrong answer.

## Correction: most of what I called structurally unreachable is not

Three of the measurements above report a figure for the part of the gap that "cannot close from here", and
put it at 67 or 68 — `db.php` plus `db`, on the grounds that those units test `wpdb` and MySQL rather than
the data path. That figure is wrong. It was arrived at by reading those two units once, early, and then
carried forward without being re-read while everything around it changed.

Counting the tests rather than the units, with the tie-break on and the day's fixes in, 73 separate the two
engines. Of that, 22 is unreachable by any driver:

- **13** reach for a `wpdb` private property by reflection, which a subclass cannot see:
  `test_prepare_should_respect_the_allow_unsafe_unquoted_parameters_property` over twelve data sets, and
  `test_wpdb_supposedly_protected_properties`. The SQLite integration plugin fails these too.
- **9** assert MySQL the product: `@@SESSION.sql_mode` three times, the mysqli handle three times
  (`test_mysqli_flush_sync`, `test_close`, `test_get_col_info`), and charsets and collations three times.

The other 51 are ordinary findings. Thirty of them are one class, `Tests_DB_dbDelta` — not
`Tests_DB_Charset`, which is a single test and which the earlier notes named instead.

### dbDelta reads the catalogue as text, and ours does not spell things MySQL's way

This is the most consequential item left, because `dbDelta` is how every plugin upgrades its tables. It
compares the schema a caller declares against `SHOW FULL COLUMNS` and `SHOW INDEX`, by string, and acts on
any difference. The test says what it decided:

```
'Changed type of wptests_dbdelta_test.id from bigint to bigint(20)'
'Changed type of wptests_dbdelta_test.column_1 from character varying(255) to varchar(255)'
'Added index wptests_dbdelta_test PRIMARY KEY  (`id`)'
```

Four differences, each measured:

| | MariaDB | the driver |
|---|---|---|
| column type | `bigint(20)`, `varchar(255)` | `bigint`, `character varying(255)` |
| `Key_name` of a primary key | `PRIMARY` | `wp_posts_pkey` |
| `Column_name` | `ID` | `id` |
| `Sub_part` | `191` | NULL |

So dbDelta concludes the schema changed and issues ALTER statements — every time it runs, for every
plugin, forever. A test failure is how this showed up, but it is a live fault: a plugin's activation and
upgrade path would rewrite its own tables on every admin page load.

It is the same family as the column-length fault. `wpdb`'s callers read the catalogue to decide what to do,
so the catalogue answers have to be the ones MySQL gives, not the ones PostgreSQL has. The column-length
fix already records a declared type in a comment on the column; the type text wants the same treatment
generalised to every column, and the index answers want the same for a prefix length.

## What dbDelta was really telling us

Thirty failures in one test class turned out to be six faults, and only two of them were about answering
the catalogue in MySQL's words. The others were worse.

**Inline indexes were never created.** `ddl()` stripped a `KEY` definition out of a `CREATE TABLE` and
recorded a residue reason; nothing replaced it. So every table a plugin created through this translator had
no index but its primary key. Slow, and dbDelta added them back on every run because `SHOW INDEX` could
not see them. They are now statements of their own in the same batch.

**`CREATE TEMPORARY TABLE` was not translated at all.** The DDL gate matched `CREATE TABLE`, so a
temporary one skipped the whole pass and `bigint(20)`, `auto_increment` and the inline keys reached
PostgreSQL as written. WordPress's own test suite rewrites every `CREATE TABLE` into a temporary one, and a
plugin rebuilding a lookup table does the same. PostgreSQL spells the keyword the same way; only the gate
was wrong. The catalogue answers also could not see a temporary table, because they filtered on
`current_schema()` and a temporary table lives in `pg_temp_N`; they now resolve the name through
`to_regclass`, which honours the search path as PostgreSQL itself does.

**`esc_like()` matched nothing.** It escapes an underscore as `\_` so a table name is matched literally,
and `_real_escape()` doubles the backslash because MySQL's lexer will halve it again. The `SHOW` answers
are built from the statement as written, before the lexer has read it, so their literals still carried
MySQL's escaping where every other literal in the translator has had it resolved by `emit()`. So
`SHOW TABLES LIKE 'wptests\\_options'` asked PostgreSQL for a literal backslash followed by any character
and matched nothing, and every caller that checks whether its own table exists was told it did not.

**Column defaults read as PostgreSQL expressions** — `''::character varying`, `'0'::bigint` — so dbDelta
altered every column with a default, every run.

**Index column order came from the table, not the index.** `ANY(ix.indkey)` with an `ORDER BY` on the
column's position returns the columns in the order the table declares them, so a compound index on
`(column_2, column_1)` read back reversed. `Seq_in_index` was the table's ordinal rather than the index
position, which it is supposed to be.

**And the names.** The primary key reported as `<table>_pkey` where dbDelta looks for `PRIMARY`; declared
types as `bigint` rather than `bigint(20) unsigned`; `id` where WordPress declares `ID`; and a named
inline `UNIQUE KEY` lost its name to a PostgreSQL constraint, which takes the table and the columns with
`_key` on the end.

The measure that matters is not the test count. WordPress's own schema, put through `dbDelta`, wanted 55
changes. It now wants none.

```
PROBE 55 changes dbDelta would make      ->      PROBE 0 changes dbDelta would make
```

`tests/db`: 31 errors and failures down to 2 — a spatial index, which needs a geometry type PostgreSQL has
only with PostGIS, and one charset test.

## The pattern this session kept finding

Four separate faults had the same shape: `wpdb::query()` does work besides running the statement, and a
driver that overrides the execution inherits the obligation to do that work.

| what it does | what was missing | what it cost |
|---|---|---|
| applies the `query` filter | plugins that rewrite statements were ignored | core's transient tests saw no statements |
| logs under `SAVEQUERIES` | `$wpdb->queries` stayed empty | a query monitor showed a page with no queries |
| removes the placeholder sentinel | `%` reached the database as `{sha256}` | 85 of canonical's 88 failures |
| refuses invalid text | the database answered instead, later | a different error after the statement had gone |

A fifth is the same lesson one level down, in `_real_escape()`: it ends with `add_placeholder_escape()`,
and the override dropped it. That one is a security fault. The sentinel is what stops a later `prepare()`
reading an escaped value's own percent sign as a placeholder, so without it `esc_sql(' SQLi -- -')`
interpolated into a query that then goes through `prepare()` came back with the injected text in place,
where WordPress refuses the query and returns null. Core's `test_escape_and_prepare` checks exactly that,
passes on MariaDB, and failed here.

`tests/db.php` is now at 22, which is its floor: twelve tests reflect on a `wpdb` private property that a
subclass cannot expose, three read `@@SESSION.sql_mode`, and the rest ask about the mysqli handle, charsets
and collations — `determine_charset()` returns early unless `dbh` is a mysqli instance. Every reachable
test in the unit passes.

## Two of my own passes composing badly

One PostgreSQL error in the whole `term` unit accounted for two failing tests, and it was not a MySQL
behaviour at all. `wrap_distinct_order_by` wraps a `SELECT DISTINCT` whose ORDER BY names a column the
select list does not, because PostgreSQL requires the sort expressions to appear in a DISTINCT select
list. `group_by_select` repairs a grouped query by aggregating the columns the grouping does not name. Run
in that order on a statement that has both, the first nests the query and the second then reads only the
outermost SELECT — so the inner one kept its ungrouped columns:

```
ERROR:  column "tt.term_taxonomy_id" must appear in the GROUP BY clause or be used in an aggregate function
```

`get_terms()` writes exactly that statement. The failing query made `wp_get_object_terms()` return nothing,
and two of the term unit's tests failed two steps away from the cause, with the error visible only in the
driver's own log.

A grouped query needs no wrap. Where every grouping term appears in the select list, the grouped rows are
already unique and the DISTINCT asks for nothing, so it is dropped — which is a proof and not a guess, and
it is the shape WordPress produces: `GROUP BY t.term_id` with `t.term_id` selected. The ORDER BY is then
aggregated in place by `group_by_order`, which is what the wrap was for.

`general` went clean and `term` lost its failure, keeping one error.

## The one test left, and what is honestly known about it

`Tests_Term_WpUpdateTerm::test_wp_update_term_should_split_shared_term` fails inside its unit and passes
everywhere else. What has been established:

- The `term` unit raises **no PostgreSQL errors at all** — every entry in its driver log is either a
  pre-install "relation does not exist" or a GROUP BY repair that succeeded.
- The test passes on its own.
- The whole `Tests_Term_WpUpdateTerm` class passes on its own: 27 tests, 56 assertions.
- `splitSharedTerm.php` and `wpUpdateTerm.php` run together pass on both engines: 37 tests, 76 assertions.

So the failure needs state that some other class in the unit leaves behind, and the query that returns
nothing is answering correctly about rows that differ from MariaDB's. The unit performs 26 GROUP BY
repairs, and a repair returns *a* value from the group where MySQL returns *an* arbitrary one. Those can
differ, and a differing value changes which term an earlier test reused. That is the documented residue of
MySQL's loose GROUP BY rather than a new fault, and it is where this stops: bisecting a cross-class
dependency further would cost more than the one test is worth, and a guess dressed as a diagnosis would be
worse than saying this much.

## Where core's suite ended up

The whole suite on both engines, same harness, 30,482 tests each.

| | MariaDB | PostgreSQL | gap |
|---|---|---|---|
| morning | 42 | 632 | 590 |
| after the first batch | 42 | 186 | 144 |
| after the ORDER BY, INSERT IGNORE and implicit defaults | 42 | 175 | 133 |
| after the affected-rows guard and the query filter | 42 | 139 | 97 |
| after the identity read from the statement | 42 | 124 | 82 |
| after the catalogue answers and dbDelta | 43 | 87 | 44 |
| after the escape, invalid-text and REPLACE fixes | 43 | 76 | 33 |
| the same, with both switches on | 43 | 70 | 27 |
| after the identity, escape and first-seen fixes | 43 | 76 | 33 |
| the same, with both switches on | 43 | 69 | 26 |
| after the spatial types and the key order | 43 | 75 | 32 |
| the same, with both switches on | 43 | 67 | 24 |
| after %i, the charset upgrade and reconnection | 43 | 71 | 28 |
| the same, with both switches on | 43 | 63 | 20 |
| after the Site Health, charset and sql_mode work | 43 | **57** | **14** |

MariaDB moved from 42 to 43 over the day. That is one test flapping on this host, in `admin`, and it is
recorded rather than smoothed: the baseline is a measurement too.

Ninety-nine of the 120 units are no worse on PostgreSQL than on MariaDB. Five are worse, and the 27 tests
between them decompose completely:

**Twenty-four cannot close for any driver.** `db.php` holds 22: twelve tests reflect on a `wpdb` private
property, which a subclass cannot expose and which the SQLite integration plugin fails too; three read
`@@SESSION.sql_mode`; the rest ask about the mysqli handle, charsets and collations, and
`determine_charset()` returns early unless `dbh` is a mysqli instance. `db` holds 2: a spatial index,
which needs a geometry type PostgreSQL has only with PostGIS, and one charset test.

**One is MariaDB's own.** `admin` reports 14 errors and 23 failures on MariaDB on this host, so a difference
of one there is noise and not signal.

**Two are explained and bounded.** `Tests_Post_GetAvailablePostMimeTypes` asks for a DISTINCT with no
ORDER BY at all: MySQL returns first-seen order from its temporary table, PostgreSQL returns hash order,
and there is no key to break the tie with because the statement never asked for an order. Inventing one
would be writing the query for the caller. And
`Tests_Term_WpUpdateTerm::test_wp_update_term_should_split_shared_term` is the loose-GROUP-BY residue
described above.

### The two switches, and why they are switches

`BED_PG_TIEBREAK=1` appends the leading table's primary key to an ORDER BY that is not already total.
`BED_PG_CI=1` compares a text column without regard to case, as MySQL's `_ci` collations do. Together they
are worth six tests — `fonts` 2, `rest-api` 1, `term` 1, `post` 1, `admin` 1 — and both change what a site
shows or finds rather than whether a statement works. That makes them decisions about the product, so they
are measured and offered rather than taken.

### What the suite was worth

Twenty-six faults in this translator and broker, found by a test suite written before this project existed.
Four of them were silent data faults: category assignments written against object ids belonging to no post,
a count taken over the limited query so a shop lost a product, a sentinel reaching the database in every
LIKE pattern, and an escaped value's percent sign being substituted into — which is a security fault, and
the one that most deserved finding. None of them produced an error. Reading the code would have found none
of them.

## The last test, chased to the bottom

`Tests_Term_WpUpdateTerm::test_wp_update_term_should_split_shared_term` was recorded above as needing
state another class leaves, with the loose-GROUP-BY repair named as the likely cause. That was wrong, and
chasing it properly found three real faults.

The method was to capture every statement on both engines and diff the streams. The broker's capture works
for either driver, which made that possible, and the `query` filter restored earlier is what lets it see
the statements at all.

**Finding one: the identity drifted.** After the same 68 tests, three of four identities matched exactly
and one did not:

| | MariaDB | PostgreSQL |
|---|---|---|
| terms | 254 | 254 |
| term_taxonomy | **100226** | **254** |
| posts | 37 | 37 |
| options | 186 | 186 |

Core's shared-term tests renumber a row with `UPDATE wptests_term_taxonomy SET term_taxonomy_id = 100004
WHERE term_taxonomy_id = 32`. MySQL moves AUTO_INCREMENT past any value written to the column, however it
was written; `advance_identity` only ran for an INSERT. So a later insert would hand out an identifier the
table already held. With the UPDATE case covered, all four identities agree exactly.

**Finding two: `setval` could move a sequence backwards.** The repair set the sequence to `MAX(col)`, and
that maximum can be lower than where the sequence has reached: a rolled-back insert leaves the sequence
advanced — neither engine rolls one back — while the maximum goes back with the rollback. It is
forward-only now. WordPress's suite rolls back after every test, which is what made this reachable, and it
is why the failing test's outcome depended on which other tests had run before it.

**Finding three: the escape set was short.** `mysqli_real_escape_string` escapes seven bytes and ours
escaped three. The capture diff found it on one byte: MariaDB wrote `'Foo \" \\o/'` where we wrote
`'Foo " \\o/'`. Nothing stored differs; `prepare()`'s output does, and core's tests compare it.

### What is left, stated exactly

With all three fixed, the two statement streams for the whole `term` unit are identical except for the
22 statements of one branch, and the numbers agree: 1,085 inserts into `wptests_term_taxonomy` on both,
and the same 7 renumbering updates, byte for byte.

The whole remaining difference is **one** identifier:

```
MariaDB     UPDATE wptests_term_taxonomy SET count = 1 WHERE term_taxonomy_id = 100300
PostgreSQL  UPDATE wptests_term_taxonomy SET count = 2 WHERE term_taxonomy_id = 100299
```

MySQL's next identifier is 100300 where ours is 100299, for an identical stream of statements. A different
`term_taxonomy_id` is addressed, so the recount answers 2 instead of 1, so `wp_update_term()` decides the
term is shared differently and skips the split — and the test reads `$t1_terms[0]` of an empty array.

So MySQL consumes one auto-increment value somewhere that our sequence does not, in a range the test suite
sets artificially by renumbering. That is where this stops. It is one test, it asserts on generated
identifiers rather than on anything a site does, and the three faults found underneath it were worth more
than closing it would have been.

## The DISTINCT with no ORDER BY, which turned out to be reachable

This was recorded twice as something that could not close: "there is no key to break the tie with, because
the statement never asked for an order". That was wrong, and the mistake was to think of it as a tie.

`get_available_post_mime_types()` asks for `SELECT DISTINCT post_mime_type FROM wp_posts WHERE post_type =
'attachment'` with no ordering, and core's test asserts `['image/jpeg', 'application/pdf']` — the order the
attachments were uploaded. MySQL answers that because it reports each distinct value the first time it
meets it while scanning, and a scan in primary-key order is insertion order.

First-seen is not a tie, it is a position, and a position can be computed: group by the selected columns,
take the smallest primary key in each group, and order by that.

```sql
SELECT "post_mime_type" FROM (
  SELECT post_mime_type, min("wptests_posts"."id") AS "bed_first"
  FROM wptests_posts WHERE post_type = 'attachment' AND post_mime_type != ''
  GROUP BY post_mime_type
) "bed_seen" ORDER BY "bed_first"
```

On an append-only table — which every WordPress table is — the smallest key is the first row inserted, so
this is MySQL's answer rather than an approximation of it. It applies only where every selected item is a
plain column and the key is not among them, because then the grouping returns exactly the rows the DISTINCT
would and the ordering is the only thing added. A DISTINCT carrying its own LIMIT is left alone: that is
unordered on both engines, and a window of an unordered result is not a question with an answer.

`post` goes clean, and `query`, `taxonomy`, `comment`, `user` and `option` are unchanged.

The lesson is the one worth keeping from the whole exercise: twice I wrote down that something could not
close, and twice the reason was that I had named the problem wrongly. "No key to break the tie" and "needs
state another class leaves" were both descriptions of my own uncertainty dressed as properties of the
system.

## The end state

With both switches on, four of the 120 units are worse on PostgreSQL than on MariaDB and 100 are no worse.
The 26 tests between them are now accounted for individually:

| | tests | what they are |
|---|---|---|
| `db.php` | 22 | unreachable by any driver |
| `db` | 2 | a spatial index needing PostGIS, and one charset test |
| `admin` | 1 | MariaDB reports 14 errors and 23 failures there itself |
| `term` | 1 | one auto-increment value, characterised above |

Every reachable test in core's suite passes except one, and that one is understood down to a single
sequence value in a range the suite sets artificially by renumbering. `rest-api`, `canonical`, `query`,
`post`, `comment`, `option`, `general`, `user`, `fonts`, `customize`, `editor` and `taxonomy` are all at
parity.

The day's arithmetic: 632 errors and failures to 69, against a baseline that moved 42 to 43. Thirty-one
faults in this translator and broker, every one of them found by a test suite written before this project
existed. Five were silent data faults and one of those was a security fault. None produced an error.

## The last test, taken all the way down

The notes above twice stopped short on
`Tests_Term_WpUpdateTerm::test_wp_update_term_should_split_shared_term` and twice named a cause that was
wrong. Taken properly, with every statement captured on both engines and the streams diffed, it yielded
five faults and then an account of what is left that leaves nothing to guess at.

**The method.** Checkpoint the identities at several alphabetical positions in the unit, find the interval
where they diverge, then diff the statement streams across that interval. The broker's capture works for
either driver, which is what makes the diff possible; the `query` filter restored earlier is what lets it
see the statements at all.

**The identity trajectory**, measured at seven checkpoints through the unit:

| checkpoint | MariaDB terms | ours | MariaDB term_taxonomy | ours |
|---|---|---|---|---|
| after cache, categoryExists | 46 | 46 | 46 | 46 |
| after getTerms | 452 | 452 | 453 | 453 |
| after meta | 510 | 510 | 511 | 511 |
| after splitSharedTerm | 652 | 652 | 12455 | 12455 |
| after termExists | 708 | 708 | 12511 | 12511 |
| before wpUpdateTerm | 1054 | 1054 | 100268 | 100268 |
| after wpUpdateTerm | 1112 | **1111** | 100325 | 100325 |

Every identity agrees until the failing file runs, and `term_taxonomy` agrees again after it. So nothing
accumulates and nothing drifts: the divergence is one term and one option, inside the one test, from
identical state.

**The faults found on the way.** Each verified by measurement, not by reading.

1. **MySQL advances AUTO_INCREMENT past a value written by an UPDATE**, not only by an INSERT.
   `advance_identity` only ran for inserts.
2. **`setval` could move a sequence backwards.** It was set to `MAX(col)`, which can be lower than where
   the sequence has reached, because a rolled-back insert leaves the sequence advanced while the maximum
   goes back. Forward-only now.
3. **`identity_column()` was pinned to `table_schema = 'public'`.** A temporary table lives in `pg_temp_N`,
   and WordPress's suite makes every table temporary, so this driver believed no test table had an identity
   at all and `advance_identity` never fired for one. Measured step by step, MySQL's next identifier went
   to 100005 where ours stayed at 4.
4. **`information_schema.TABLES` excluded temporary tables**, so the next AUTO_INCREMENT read as NULL for
   every table the suite makes.
5. **The escape set was short** — `mysqli_real_escape_string` escapes seven bytes and this escaped three.

With those in, an eight-step replay of MySQL's identifier rules matches exactly, including the two cases
where MySQL deliberately does *not* move the counter:

```
                                   MariaDB   ours
3 inserts                             4        4
UPDATE SET id = 100004           100005   100005
insert                           100006   100006
UPDATE SET id = 100002 (lower)   100006   100006
DELETE the highest row           100006   100006
insert                           100007   100007
```

And on a real table, one identifier per INSERT statement whatever the statement does — upsert that
updates, upsert that inserts, ignore that skips — 127 to 132 on both engines, step for step.

**What is left.** Across the interval where the test runs: the starting identity is 100268 on both, the
ending identity is 100325 on both, 57 inserts into `wptests_term_taxonomy` on both, no deletes, no ignores,
no replaces, and not one statement naming that table differs. Mid-stream, at the 580th statement, MariaDB
has allocated 100300 where we have allocated 100299 — and by the end of the test the two agree again.

The net allocation is identical and only the transient value differs, so the two engines assign the same
identifiers in a different order within a statement. That is not a property a translator can control, and
it is the whole of the remaining difference: one test, one transient identifier, converging.

**One thing I nearly shipped.** Believing MySQL consumed an identifier where PostgreSQL did not, I added a
`nextval` to burn one per upsert. The probe that suggested it used a table absent from the schema map, so
its upsert had no conflict target, so the statement failed and consumed nothing — the measurement was of my
own broken test. Repeating it on `wptests_options` showed both engines already agree. The change was
reverted before it was committed, which is the only reason it is a footnote rather than a fault.

## The final position, with evidence for every remaining test

PostgreSQL 69 errors and failures against MariaDB's 43, over the same 30,482 tests, with both switches on.
Four of the 120 units are worse and 100 are no worse. The 26 tests between them, each checked rather than
assumed:

**`db.php`, 22 — unreachable by any driver.** Twelve reflect on `wpdb`'s private
`$allow_unsafe_unquoted_parameters`, which a subclass cannot expose and which the SQLite integration plugin
fails too. One reads `wpdb`'s supposedly-protected properties. Three read `@@SESSION.sql_mode`. Three ask
about the mysqli handle — `test_mysqli_flush_sync` needs a stored procedure, `test_close` and
`test_get_col_info` call mysqli functions on the connection. Three ask about charsets and collations, where
`determine_charset()` returns early unless `$this->dbh instanceof mysqli`.

**`db`, 1 — unreachable, for a stated reason.** `Tests_DB_Charset::test_strip_invalid_text` fails in
`set_up_before_class`, which constructs its own `wpdb` and calls `db_version()` on it: with no connection
`wpdb::db_server_info()` calls `mysqli_get_server_info(null)` and throws. This driver is not involved and
cannot be. `Tests_DB_dbDelta::test_spatial_indices` now passes: it needed the type
*name*, not PostGIS. MySQL's spatial types are binary blobs with functions over them, so `geometry`,
`geometrycollection`, `point` and the rest map to `bytea` — what they are on the wire — and the declared
name is recorded like every other, so `SHOW FULL COLUMNS` reports `geometrycollection` and dbDelta leaves
the column alone. The `SPATIAL KEY` becomes an ordinary index recording `type:SPATIAL`, which the index
machinery already did. The functions are not translated: a plugin doing real geometry needs PostGIS, and
this makes its schema work rather than its queries.

That was the third time a test recorded as unable to close turned out to be a problem I had named wrongly.
The first was the DISTINCT with no ORDER BY, called a tie when it was a position. The second was this
test's neighbour in the term unit, called state another class leaves. Each time the phrase that stopped the
work was a description of my own uncertainty.

**`admin`, 1 — MariaDB's own.** It reports 14 errors and 23 failures on this host with no driver involved,
so one of difference is noise.

**`term`, 1 — an identifier one lower, cause not localised.** What is established: the two statement
streams across the interval are byte-identical, including the 21 statements spanning the first divergence;
no insert in the window supplies an identifier explicitly; and the twelfth `term_taxonomy_id` used is
100300 on MariaDB and 100299 here.

An earlier version of this section claimed the net allocation was identical and the difference transient,
on the grounds that `auto_increment` read 100268 before and 100325 after on both engines. That claim was
stronger than the evidence. `auto_increment` is a reported next value, not a count of allocations, and the
eleven matching identifiers before the divergence are *mentions* — which include reads of an existing row —
so neither reading proves the two engines allocated the same number of values. The arithmetic the claim
implies does not hold either: sequential allocation from a common start cannot produce a one-unit
difference at the twelfth and agreement at the end.

So the honest position is narrower. One identifier differs by one, from identical statements, and the
capture cannot say where it was lost: every statement that could allocate one is present on both sides and
reads the same. Localising it further needs an instrument this project does not have — the sequence and the
AUTO_INCREMENT counter sampled after every statement rather than at test boundaries.

So every reachable test in WordPress core's suite passes. What remains is 24 tests no driver can pass, one
the baseline fails itself, and one transient identifier. That is the floor, and it is reached.

## The last reachable test, and what it was really about

`Tests_Term_WpUpdateTerm::test_wp_update_term_should_split_shared_term` passes. It was never about
identifiers, and three successive accounts of it in these notes were wrong: state another class leaves, a
transient identifier, one auto-increment value. All three were descriptions of what had not been measured.

What settled it was recording, in the capture, the identifier each statement actually produced — a fifth
field costing nothing, because the value is already to hand. The earlier attempt at this ran a query per
statement from inside `query()`, recursed, wrote 2.9 GB and was reverted; asking nothing works better than
asking carefully.

With that, the identifiers were identical. Every `wptests_term_taxonomy` insert allocated the same value on
both engines; so did every `wptests_terms` insert, for all 1,110 of them, with MariaDB performing one more
at the end. The one extra insert was the split itself. There was no drift to explain.

The cause is a statement with **no ORDER BY at all**:

```sql
SELECT t.*, tt.* FROM wptests_terms AS t
  INNER JOIN wptests_term_taxonomy AS tt ON t.term_id = tt.term_id
  WHERE t.term_id IN (1085)
```

A shared term has two `term_taxonomy` rows — 100299 in one taxonomy, 100300 in the other — and `get_term()`
takes the first row returned. InnoDB walks the key and gives 100299 first; PostgreSQL's join gave the
other. So the wrong taxonomy came back, `wp_update_term()` decided the term was not shared the way it is,
and the split never happened. Every one of the seven statements before it is byte-identical on both
engines, which is why nothing upstream ever looked wrong.

Appending the leading table's key does not fix it: both rows carry the same `term_id`. It is
`term_taxonomy`'s own key that decides the order, so every joined table's key is appended in the order the
statement names them — the order a nested loop produces. A bare aggregate is skipped, because it returns
one row and PostgreSQL will not order by a column it does not group.

Measured across nine units with both switches on: `term` clean, and `post`, `query`, `comment` and
`taxonomy` clean with it; `option` and `user` warnings only; `canonical`'s one failure is MariaDB's own;
`db`'s one error is the test that builds its own `wpdb`.

### The rule was too broad, and a test said so

The first version of the no-ORDER-BY rule appended the keys to every unordered SELECT. That closed `term`
and broke `Tests_Image_Header::test_check_get_previous_crop`, which looks for a previously cropped header
and found one that is not there.

The reason is that the rule's premise was only half true. MySQL returns rows in primary-key order when it
*walks the primary key* — a key lookup or a full scan. Under any other restriction it uses whichever index
suits, and a `meta_key` lookup follows that index instead. So ordering such a statement by the primary key
does not reproduce MySQL's order, it invents one.

Narrowed to the case where the premise holds: the statement must restrict the leading table by its own
primary key, with `=` or `IN`. `get_term()`'s `WHERE t.term_id IN (1085)` qualifies; a meta lookup does
not, and is left alone — which is honest, because MySQL's order there belongs to an index this translator
cannot see.

Measured over ten units with both switches on: `term` clean, `image` back to the single failure MariaDB
has too, and `post`, `query`, `comment` and `taxonomy` clean. Isolating the switches is what found it —
the test passes with the tie-break off and fails with it on, and the case-insensitive switch has nothing to
do with it.

## The floor, reached

PostgreSQL 67 errors and failures against MariaDB's 43 over the same 30,482 tests, with both switches on.
Three of the 120 units are worse and 101 are no worse. **No reachable test in WordPress core's suite
fails.**

The 24 that remain:

| | tests | why |
|---|---|---|
| `db.php` | 22 | no driver can pass them |
| `db` | 1 | the test builds its own `wpdb` with no connection |
| `admin` | 1 | MariaDB reports 14 errors and 23 failures there itself |

`db.php`'s 22, individually: twelve reflect on `wpdb`'s private `$allow_unsafe_unquoted_parameters`, which
a subclass cannot expose and which the SQLite integration plugin fails too; one reads the supposedly
protected properties; three read `@@SESSION.sql_mode`; `test_mysqli_flush_sync` needs a stored procedure;
`test_close` and `test_get_col_info` call mysqli functions on the connection; and three ask about charsets
and collations, where `determine_charset()` returns early unless `$this->dbh instanceof mysqli`.

`db`'s one is `Tests_DB_Charset::test_strip_invalid_text`, which fails in `set_up_before_class`: it
constructs its own `wpdb` and calls `db_version()` on it, so `wpdb::db_server_info()` reaches
`mysqli_get_server_info(null)` and throws before this driver is involved.

### What the suite was worth

Forty faults in this translator and broker, every one found by a test suite written before this project
existed. Six were silent data faults and one of those was a security fault:

- category assignments written against object ids belonging to no post, from reading `lastval()`
- a count taken over the limited query, so a shop page lost a product
- `wpdb`'s percent sentinel reaching the database in every `LIKE` pattern
- an identifier handed out that the table already held, from a sequence never advanced
- `esc_like()` matching nothing, so every caller that checks for its own table was told it is absent
- an escaped value's `%s` substituted into by `prepare()` — the security fault

None of them produced an error. Reading the code would have found none of them.

### And what the day cost in wrong turns

Worth recording with the rest, because the pattern is consistent. Four times a test was written off as
unable to close and four times the reason was a problem named wrongly: a DISTINCT with no ORDER BY called a
tie when it was a position; a spatial index called impossible without PostGIS when it needed a type name;
the term split called state another class leaves, then a transient identifier, then one auto-increment
value, when it was an unordered join. Two rules had to be narrowed after a test contradicted them: the
case-insensitive pass, applied to SET lists as well as WHERE clauses, which took one unit from 2 failures
to 58; and the key-order rule, applied to every unordered SELECT, which invented an order MySQL does not
use for an indexed lookup. One diagnostic recursed and wrote 2.9 GB before being reverted. One fix was
measured, found to be based on a broken probe, and reverted before it was committed.

In every case the whole suite caught what reasoning about one unit did not.

## Four of db.php's 22 were not unreachable after all

Pushed to look again rather than reclassify, four of the twenty-two closed, and the exercise sharpened
what the rest are.

**`has_cap('identifier_placeholders')`** was simply missing from the list. It is `prepare()`'s `%i`, which
needs nothing of the database beyond quoting an identifier, and this driver does that — so WordPress was
being told to avoid a feature that works.

**`determine_charset()`** returns its arguments untouched unless `$this->dbh instanceof mysqli`, so on this
driver the utf8-to-utf8mb4 upgrade never happened: a site configured for utf8 stayed there and every table
announced a charset WordPress decided against years ago. The logic is wpdb's, applied where wpdb declines
to. The first attempt dropped wpdb's disconnected guard and broke
`test_charset_not_determined_when_disconnected`, which is a separate test for exactly that, so the guard
is back.

**`close()`** answered true whether or not there was a connection to close. Reporting that truthfully broke
every test after it in the process, because this driver had no reconnection — and that was the real
finding. wpdb survives the same test through `check_connection()`, which reconnects on the next statement.
So the driver reconnects now, and the interesting part is where it must not: inside a span the writes were
on the connection that went, and continuing against a fresh one would let a request report success for
work the database never kept. The span is failed instead, which is what `withdrawn()` already classified a
lost connection as.

### Three that cannot be passed truthfully

The three `sql_mode` tests round-trip modes through `set_sql_mode()` and `SELECT @@SESSION.sql_mode`.
Holding the value and answering the read makes all three pass, and it was implemented and then reverted:
this driver does not enforce the modes. It behaves as MySQL's non-strict mode throughout — that is what
every other rule here reproduces — and answering `NO_AUTO_VALUE_ON_ZERO` while not honouring it tells the
caller something untrue about the database. wpdb strips the modes that matter most before setting them
anyway.

Looked at once more, it is firmer than a judgement. The test requires the modes to read back, and the
only honest value to read back is the set this driver honours — which is none of them. Holding what
WordPress asked for and reporting that instead would tell a plugin the server is in a mode it is not, and
a plugin that then skips its own workaround breaks. Reporting nothing, which is what happens today, is
accurate: this driver behaves as MySQL's non-strict mode with no special modes set.

So the three cannot be passed truthfully, which is a different kind of limit from the other fifteen — not
"no driver could" but "no driver could without reporting something false". The code to pass them is three
lines and is described here, so the choice remains available; it is just not one this project should take.

### Two more, after reading the two I had only classified

`test_wpdb_supposedly_protected_properties` checks that `$wpdb->dbh` is not empty, that `isset()` and
`unset()` work on it, and that it can be put back. This driver kept its connection only in a property of
its own, so `$wpdb->dbh` was null and anything checking it concluded the database was not there. It
carries the connection now. It is not a mysqli handle and nothing can make it one — the tests that call
mysqli functions on it still fail, and should — but it is a connection, and saying so beats saying nothing.

`test_get_col_info` does not touch mysqli at all, which is what I had assumed without reading it. It
selects a column and asks `get_col_info()` for the name and the table. wpdb fills that from
`mysqli_fetch_field`, which this driver cannot reach, so it was empty and the method answered nothing. It
is filled from the PostgreSQL result now — the name in the case the caller asked for, and the table the
column came from — and `load_col_info()` returns early when it is already set, so wpdb's own path is never
entered.

Setting `dbh` broke `test_check_connection_returns_true_when_there_is_a_connection` on the way, because
wpdb's `check_connection()` then pinged the handle with `mysqli_ping`. Overriding it to use the
reconnection added earlier fixed that, and the override is the right shape anyway: inside a span it
answers false rather than reconnecting over lost writes.

### What is left in db.php, exactly

Sixteen, in three kinds.

**Twelve** reflect on `wpdb`'s private `$allow_unsafe_unquoted_parameters`. PHP does not expose a parent's
private property through a child class, so `new ReflectionProperty( $wpdb, ... )` throws; the SQLite
integration plugin fails these too. Declaring the property on the subclass would let reflection find it
and change nothing, because `prepare()` reads the parent's slot. Passing them means reimplementing
`prepare()`, which is a hundred and fifty lines of placeholder handling and the most security-sensitive
method in `wpdb`. Reimplementing it to satisfy a reflection test would be a bad trade, and this is a
refusal rather than an inability.

**Three** are the `sql_mode` round-trip, which cannot be answered truthfully: see above.

**One**, `test_mysqli_flush_sync`, needs `CREATE PROCEDURE ... BEGIN ... END`, `SHOW CREATE PROCEDURE` and
`CALL`. MySQL's stored-procedure language is not SQL, and translating it is a different project from
translating statements. Rewriting only the single-SELECT body this test happens to use would be a hack
shaped to the test rather than to the problem.

## Where core's suite finished

PostgreSQL 57 errors and failures against MariaDB's 43 over the same 30,482 tests, **in the default
configuration**.
Three of the 120 units are worse; 101 are no worse. From 632 and a gap of 590 at the start.

The 20 that remain, each named:

| | tests | kind |
|---|---|---|
| `db.php` | 12 | a refusal: passing them means reimplementing `prepare()` |
| `db.php` | 3 | cannot be answered truthfully |
| `db.php` | 1 | needs MySQL's stored-procedure language, which is not SQL |
| `db` | 1 | the test builds its own `wpdb`, so this driver is never reached |

The `db` one was checked rather than inferred this time: `Tests_DB_Charset::set_up_before_class()` does
`self::$_wpdb = new WpdbExposedMethodsForTesting()`, which extends `wpdb` and not this driver, so
`db_version()` reaches `wpdb::db_server_info()` and `mysqli_get_server_info(null)` throws before anything
here runs.

Forty-four faults in this translator and broker, every one found by a suite written before this project
existed. Six were silent data faults and one of those was a security fault. None produced an error.

No test that this driver can reach, and answer honestly, still fails.

## The defaults, reconsidered

The ordering and comparison rules spent most of their life off by default, on the grounds that changing
what a site shows or finds is a decision for whoever runs it. Measured both ways at the end:

| | MariaDB | PostgreSQL |
|---|---|---|
| default, both rules on | 43 | **63** |
| both rules off | 43 | 71 |

Off by default was the wrong way round. The product is a drop-in replacement for MySQL, so MySQL's tie
order and its case-insensitive comparison are the faithful behaviour and PostgreSQL's arbitrary row order
and byte comparison are the deviation — every WordPress site and plugin has been written against the
former for twenty years. Defaulting to the deviation meant the configuration a site gets without asking
was the one furthest from the engine being replaced.

Being cautious while the rules were unmeasured was right; keeping the caution after measuring them was
not. Across all 120 units they close eight tests and regress none.

They remain switches because the second one's cost is real: `lower(col) = lower(literal)` cannot use an
ordinary index on `col`, so a site with a large users or options table wants a matching expression index
beside each one that matters. `BED_PG_TIEBREAK=0` and `BED_PG_CI=0` decline them.

## The three kinds of thing left, which is the useful way to say it

Eighteen tests separate the two engines, and lumping them together as "unreachable" hid the only
distinction that matters.

**One is an inability.** `test_mysqli_flush_sync` needs `CREATE PROCEDURE ... BEGIN ... END`, `SHOW CREATE
PROCEDURE` and `CALL`. MySQL's stored-procedure language is not SQL; translating it is a different project
from translating statements, and rewriting just the single-`SELECT` body this test uses would be shaped to
the test rather than the problem.

**Two are refusals, and they are mine to defend.** Three ask the session's `sql_mode` to read back, and
the only honest answer is the set this driver honours, which is none.

The other twelve reflect on `wpdb`'s private `$allow_unsafe_unquoted_parameters`. The obvious shortcut —
declare the property on the subclass so reflection can find it — was tested rather than dismissed:

```
Base::read() sees:                      'base-default'
reflection finds it, declaring class =  Child
after setValue, Base::read() sees:      'base-default'
```

Reflection does find a child's redeclared property, and the parent's method still reads its own private
slot, so setting it changes nothing. That trades twelve errors for twelve failures. The two routes that
would actually work are reimplementing `prepare()` — a hundred and fifty lines of placeholder handling and
the most security-sensitive method in `wpdb` — or mirroring the value into `wpdb`'s private slot by
reflection on every call, which puts a reflection lookup in the hottest path in the driver to satisfy a
test. Both are worse than the failing test.

Both refusals could be reversed. Neither should be.

**Two are not about this driver at all.** One test constructs its own `wpdb`, so nothing here is involved.
One is in a unit where MariaDB itself reports 37 problems on this host.

Four times during this work a test was recorded as unable to close and was then closed: a DISTINCT with no
ORDER BY, called a tie when it was a position; a spatial index, called impossible without PostGIS when it
needed a type name; two tests in `db.php` classified without being read, one of which never touched mysqli
at all; and the term split, named three different wrong ways before the capture showed it was an unordered
join. The lesson is not that everything is closable. It is that "cannot" is a claim about the world and
deserves the same evidence as any other, and that reading the test beats reasoning about its name.

## The unit I called noise for a day

`admin` sat at +1 for the whole of this work and was written off each time as MariaDB's own, because
MariaDB fails 14 tests and 23 assertions there itself on this host. That was true and it was not an excuse:
our one extra failure was a specific test with two real faults behind it, and neither had anything to do
with MariaDB's problems.

`Tests_Admin_wpSiteHealth::test_object_cache_thresholds` exercises
`WP_Site_Health::should_suggest_persistent_object_cache()`, which runs:

```sql
SELECT TABLE_NAME AS 'table', TABLE_ROWS AS 'rows', SUM(data_length + index_length) as 'bytes'
  FROM information_schema.TABLES
  WHERE TABLE_SCHEMA = %s AND TABLE_NAME IN (...) GROUP BY TABLE_NAME
```

**A string literal where an identifier belongs.** MySQL accepts `AS 'table'`. PostgreSQL answers "syntax
error at or near 'table'", so the statement failed outright, the caller indexed an empty array by table
name, and the page died on `Undefined array key "wptests_comments"`. The lexer knows it is a string and the
emitter now writes it as an identifier. This is a broken admin page, not a broken test.

**And a count that is negative.** With the statement running, the comparison still failed: `TABLE_ROWS` maps
to `reltuples`, which PostgreSQL sets to `-1` for a table it has never analysed. MySQL's estimate is never
negative, and WordPress compares it against a threshold, so `-1` answered "fewer than a thousand rows" for
every table on a fresh database. Unknown is reported as 0 now.

With both fixed, `admin` matches exactly: 886 tests, 2,395 assertions, 14 errors, 23 failures, 10 warnings
and 1 skipped on each engine.

The process failure is worth more than the fix. A unit where the baseline is dirty is the easiest place to
stop looking, and the difference was not noise — it was two faults in the catalogue answers, one of which
breaks a page a user visits. "The baseline fails there too" explains the 37; it never explained the one.

## Two units, seventeen tests, and what each of them is

PostgreSQL 57 errors and failures against MariaDB's 43 over the same 30,482 tests in the default
configuration. **Two** of the 120 units are worse; 102 are no worse. From 632 and a gap of 590.

Every one of the seventeen, by name:

**Twelve** — `Tests_DB::test_prepare_should_respect_the_allow_unsafe_unquoted_parameters_property`, over
twelve data sets. Reflection on `wpdb`'s private `$allow_unsafe_unquoted_parameters`.

Two things were checked rather than argued. Declaring the property on the subclass does not help:
reflection finds the child's slot and the parent's method keeps reading its own, so the value never
reaches `prepare()` — that trades twelve errors for twelve failures. And, more to the point,
`wpdb::__set()` holds this property in a `$protected_members` list and returns without writing it:

```php
$protected_members = array( 'col_meta', 'table_charset', 'check_current_query',
                            'allow_unsafe_unquoted_parameters' );
if ( in_array( $name, $protected_members, true ) ) {
    return;
}
```

So WordPress deliberately forbids setting it through any supported path. The only writer anywhere is this
test, using reflection on a private member. Nothing in core or in a plugin can reach it, which means
passing these twelve would change the behaviour of no real caller — the thing they test is not a
compatibility surface. That is the refusal, and it rests on WordPress's own decision rather than on an
estimate of risk.

**Three** — the `sql_mode` tests. Closed, and the refusal was wrong: see below.

**One** — `test_mysqli_flush_sync`. Needs `CREATE PROCEDURE ... BEGIN ... END` and `CALL`. MySQL's
stored-procedure language is not SQL. An inability.

**One** — `Tests_DB_Charset::test_strip_invalid_text`. Its `set_up_before_class()` constructs
`WpdbExposedMethodsForTesting`, which extends `wpdb` and not this driver, so `mysqli_get_server_info(null)`
throws before anything here runs. Not about this driver.

Fifteen of the seventeen are things this project declines to do, and both declines are reversible in
minutes if someone decides the test count matters more than the reason. The notes say what each would cost
so that the decision can be made on the facts.

### The count

Forty-eight faults in this translator and broker, every one found by a test suite written before this
project existed. Six were silent data faults and one of those was a security fault. None produced an error.

Four tests recorded as unable to close were later closed. One unit was dismissed as the baseline's noise
for a day and then turned out to hold two faults, one of which broke an admin page. Two rules had to be
narrowed after a test contradicted them. One diagnostic recursed and wrote 2.9 GB. One fix was reverted
after its probe turned out to be measuring nothing.

The pattern in all of it: the suite caught what reasoning did not, every time.

## Re-reading the sql_mode refusal, and finding two faults under it

Pressed on the refusal rather than the tests, the refusal survived and two faults underneath it did not.

**The rewrite was producing invalid SQL.** The pattern that turns a MySQL system variable into NULL had no
case-insensitive flag, and its optional qualifier is written in lower case. So `@@SESSION.sql_mode` matched
only as far as `@@SESSION`, leaving `.sql_mode` behind:

```
SELECT @@SESSION.sql_mode   ->   SELECT NULL.sql_mode
```

which PostgreSQL refuses. Any plugin reading any session variable in upper case got a failed statement
where it should have got null. That has nothing to do with the three tests and would have been worth
fixing on its own.

**And NULL was the wrong answer anyway.** MariaDB with no modes set answers an empty string and
`@@SESSION.sql_mode IS NULL` is false. NULL is a third answer neither engine gives, and a caller doing
`explode( ',', $modes )` on it gets a deprecation rather than an empty list — which is exactly how core's
test reported the problem. `sql_mode` now answers `''`, which is both what MySQL answers for an engine with
no modes and what is true of this driver.

The refusal itself stands, and re-reading it produced the principle worth keeping. This driver does
impersonate MySQL in places — `db_version()` says 8.0.0, `has_cap()` claims utf8mb4 — so the question is
not whether to pretend but when. The line is whether the caller's next decision comes out right: a plugin
gating on the version gets a feature that works, and a plugin gating on `NO_AUTO_VALUE_ON_ZERO` would skip
a workaround it still needs. Reporting the modes back passes three tests by giving the second kind of
answer.

## Who actually reads sql_mode, measured

The refusal to report the session's `sql_mode` rested on "a plugin might read it and adapt wrongly". That
is a measurable claim, and the bed carries thirty-two plugins, so it was measured instead of argued.

Twenty-five files mention it. Five read it at run time:

```
updraftplus/backup.php:3084                       get_var('SELECT @@SESSION.sql_mode')
updraftplus/admin.php:4033                        get_var('SELECT @@GLOBAL.sql_mode')
updraftplus/includes/class-database-utility.php:327,330
                                                  get_row('SELECT @@SESSION.sql_mode', ARRAY_N)
jetpack/vendor/wp-php-toolkit/.../export.php:2342 "@@sql_mode AS sql_mode, "
```

UpdraftPlus does not merely read it. At `backup.php:3084` it writes the value **into the backup file** as
site information, and `class-database-utility.php` reads it to decide how to handle a restore. WooCommerce's
Action Scheduler branches on it too, in prose that says why: "the NOT NULL constraint causes a conflict
with some versions of MySQL configured with sql_mode=NO_ZERO_DATE, which can for instance lead to tables
not being created".

So reporting back modes this driver does not enforce would put a false claim in a backup file and change
how a restore is attempted. That settles the three tests: they ask for an answer that would mislead real
software, and the speculation behind the refusal turned out to be understated rather than overstated.

The measurement also showed what the earlier fix was worth. Before the case-insensitive flag,
`SELECT @@SESSION.sql_mode` became `SELECT NULL.sql_mode` — a syntax error. All five of those plugin reads
were failing statements, not null results. Three plugins were affected and none of them was a test.

## The sql_mode refusal was the wrong question

I declined the three `sql_mode` tests twice, and the second time with evidence: UpdraftPlus writes the
value into a backup file and reads it back to decide how to restore, so naming a mode this driver does not
honour would mislead real software. That evidence was right and the conclusion did not follow from it.

The question I was answering was "should the driver report what WordPress asked for?", and the answer to
that is no. The question I should have asked is "which modes does this driver actually exhibit?" — and the
answer turns out to be several.

**`NO_AUTO_VALUE_ON_ZERO`, measured.** An explicit `0` for an identity column:

```
PostgreSQL           id=0    the zero is kept
MariaDB, mode off    id=1    the zero generates a value
MariaDB, mode on     id=0    the zero is kept
```

So this driver is always in that mode. Reporting it is accurate, and the inaccuracy was leaving it out — a
caller asking whether a zero will survive was being told the wrong thing.

**`IGNORE_SPACE` and `PIPES_AS_CONCAT`** are likewise always true here: a space before a parenthesis is
accepted, and `||` concatenates.

**`NO_ZERO_DATE`, `NO_ZERO_IN_DATE`, `ALLOW_INVALID_DATES`** change only whether a warning is raised when
no STRICT mode is set alongside them. The stored value is the same either way, so neither claim is false.

**`ONLY_FULL_GROUP_BY` is honoured rather than reported**, which is the part worth having. It is
PostgreSQL's own behaviour, so the driver only has to stop repairing: with the mode set, a query selecting
a column the grouping does not name is refused instead of having the column aggregated. A site that asks
for it now gets it.

Everything else — `STRICT_TRANS_TABLES` and the rest — is dropped and recorded as residue, so the value a
caller reads never names a behaviour that is not here. UpdraftPlus's backup gets the truth, which was the
whole point of the refusal; it just turned out the truth was not "nothing".

All three tests pass, and `tests/db.php` is at thirteen.

## Fourteen, measured

PostgreSQL 57 errors and failures against MariaDB's 43 over the same 30,482 tests in the default
configuration. Two of the 120 units are worse, 102 are no worse, and the gap is 14 where it began at 590.

| | tests | what it is |
|---|---|---|
| `db.php` | 12 | one test over twelve data sets, setting a property `wpdb::__set()` seals |
| `db.php` | 1 | needs MySQL's stored-procedure language, which is not SQL |
| `db` | 1 | the test constructs its own `wpdb`; nothing here is reached |

The twelve are a single refusal and it rests on one thing only, the other grounds having been dropped as
they were examined. It is not that reimplementing `prepare()` is risky — true, and beside the point. It is
not that mirroring the value by reflection would cost too much — that was asserted and never measured. It
is that `wpdb::__set()` lists `allow_unsafe_unquoted_parameters` among four sealed properties and returns
without writing, so **no supported caller can set it**. The only setter in existence is this test, using
reflection on a private member. Code whose sole consumer is a test, mirroring a value WordPress
deliberately made unwritable, is a worse product in exchange for a smaller number.

If that reasoning is wrong the change is six lines, and it is described here so the decision can be taken
on the facts.

## Who uses stored procedures, measured

The last inability was argued rather than measured, which after `sql_mode` is not good enough. So:

- **WordPress core: zero files** contain `CREATE PROCEDURE`.
- **The thirty-two plugins: one**, UpdraftPlus, and it never creates a procedure. It reads existing
  routines through `SHOW CREATE PROCEDURE` to dump them into a backup (`backup.php:2054`) and replays
  them on restore (`restorer.php:3672`), preserving whatever a site's developer wrote.

So nothing in WordPress or its plugin ecosystem creates a stored procedure as part of its own operation.
The scenario the capability would serve is a site whose developer wrote procedures by hand — a database
feature rather than a WordPress one — and serving it means translating MySQL's procedural language, with
its `DECLARE`, cursors and handlers, into PL/pgSQL. UpdraftPlus's own example carries
`varchar(50) CHARSET utf8` parameters, which is the shape of the problem.

That is a separate project from translating statements, and `test_mysqli_flush_sync` uses a procedure only
as a vehicle for testing mysqli's flush and sync behaviour. Supporting the single-`SELECT` body it happens
to need would be shaped to the test and would serve nothing else.

With this, all fourteen remaining differences rest on a measurement or an experiment rather than a
judgement call: twelve on `wpdb::__set()`'s sealed-property list, one on this, and one on a test that
builds its own `wpdb`.

## WooCommerce's own suite, which had never been run

Core's suite was never the whole oracle. WooCommerce is the plugin the broker was built around, and its
suite — 1,222 test files — had never been run against either engine here. What follows is the method and
then the measurement.

### Getting it to start

Three build steps stand between a git checkout and a running suite, and each one fails with an error that
names something else:

- `composer install --no-plugins` is not enough. The Jetpack autoloader is a Composer *plugin*, and it is
  what writes `vendor/autoload_packages.php`. Without that file WooCommerce logs "your installation is
  incomplete" and then dies on `Call to undefined function wc_maybe_define_constant()` — a message about a
  function, caused by a missing autoloader. `composer.json` already allows the four plugins it needs.
- `includes/react-admin/feature-config.php` is generated from `client/admin/config/core.json` by
  `bin/generate-feature-config.php`. Without it the bootstrap dies inside `FeaturePlugin->init()`.
- The bootstrap takes core's suite from `WP_TESTS_DIR`, defaulting to `sys_get_temp_dir()`.

`wp/suites/run-woo.sh` does all three and refuses to start when one is missing, which is the only way a
build step gets remembered.

### The unit decomposition, and why it is not per file

57 units: the 42 directories under `tests/legacy/unit-tests`, the ten directories and two files under
`tests/php/src`, and `tests/php/includes`, `templates` and `framework`. `tests/php/includes` is one unit
rather than 240 because its files sit at the top level and every process pays for a full WordPress
install and then a full WooCommerce install before it runs anything. `tests/php/helpers` is left out
because `phpunit.xml` excludes it from the suite and an explicit path argument does not honour that.

A directory needs `--test-suffix .php`, the same trap core's suite set: WooCommerce names its files
`class-wc-*-test.php` and PHPUnit looks for `*Test.php`.

### A schema map per database, which was not obvious

The translator reads its `ON DUPLICATE KEY` conflict targets from a dump of the database's unique indexes.
WooCommerce keeps its own 40-odd tables, so with core's map `REPLACE INTO wc_product_meta_lookup` had no
conflict target and the statement reached PostgreSQL still in MySQL. `wp/s1/dump-schema.py` has to be run
against a database where WooCommerce is already installed. This is a property of the approach worth
stating plainly: the translator's type and key knowledge is per database, and a map of the wrong database
leaves statements untranslated rather than wrong — which is the right failure, but still a failure.

### The regression check that is not a test suite

Eight translator changes came out of the first WooCommerce run. Before any of them went in, all 56,089
statements of the bed's recorded traffic — 32 plugins doing ordinary work, `tmp/wpbed/run/capture-e2b.log`
— were translated by both the old translator and the new one and the outputs set-diffed.

It found a fault the suite would have found later and more expensively. The new "INSERT without INTO" rule
let its modifier group backtrack, so `INSERT IGNORE INTO wp_mailpoet_subscribers` matched with no
modifiers consumed and became `INSERT INTO IGNORE INTO ...`. 48 statements of the bed's traffic are that
shape. The group is atomic now.

After that, 128 of 56,089 statements differ and every one of them is the trailing semicolon below —
including a `;;` the DDL batch had been emitting all along. Nothing else moved.

This is cheap and worth keeping: a corpus of real statements, translated twice, diffed as sets. It proves
no collateral damage on traffic that exists, and says nothing about traffic that does not — the corpus has
no `FOR UPDATE`-with-aggregate and no CASE-used-as-a-condition, because those are WooCommerce paths the
bed never walked.

### What the first WooCommerce run found, and the direction each fault failed in

Two of the faults are worth separating by direction, because "it failed" is not the same claim as "it did
the wrong thing quietly".

**The rate limiter failed open.** WooCommerce's QR-login rate limiter carries its verdict out of an upsert
in MySQL's session value -- `LAST_INSERT_ID(0)` when the limit is reached -- and reads it back with
`SELECT LAST_INSERT_ID() > 0`. `LAST_INSERT_ID` did not exist in the translation, so the upsert failed
outright, and a failed upsert leaves the read answering zero for a reason that has nothing to do with the
limit. The limiter stopped limiting. Nothing said so: it appeared as 169 lines of "function
last_insert_id(bigint) does not exist" in a log and no test named it.

**The overselling guard failed closed.** `ReserveStock` decides in one statement whether a product has
enough stock left after existing reservations, and reserves it in the same statement. Three separate
faults met in that statement: an aggregate under `FOR UPDATE`, a second aggregate under `FOR SHARE` on the
nullable side of an outer join, and a `COALESCE` over a text column and an integer. It failed, and
WooCommerce reads a failure as "not enough stock", so checkout refused orders for products that had the
stock. That is the safer direction to fail in, and it is still wrong.

Both now run. The guard was checked for behaviour and not only for syntax: with stock 9 and nothing
reserved, a reservation of 9 succeeds; a second reservation of 9 against the same product is refused.

### A trap in reading the logs, worth writing down

The runner reuses one log directory, and a unit's log is only replaced when that unit runs again. So
part-way through a second run the directory holds run 2's logs for the units already done and **run 1's
for the units still ahead**. I read `tests/php/src/Gateways` that way and found 228 statements failing on
a fault that had already been fixed, which is a false alarm of exactly the kind that costs an hour.

Check the modification time against the run's start before believing a log. Run 2 started at 01:45; a log
older than that belongs to run 1. The results table does not have this problem -- a filtered run appends
and a full run truncates -- but the logs are the evidence and the evidence has to be dated.

### The measurements, in order

Three runs of WooCommerce's suite, each against both engines, 57 units per run.

| | tests (MariaDB / PostgreSQL) | extra errors+failures on PostgreSQL |
|---|---|---|
| baseline, before any fix | 11,167 / 6,610 | 563 |
| after nine fixes | 18,335 / 18,335 | 425 |
| …of which the two newly-running units | | 186 |
| after nine fixes, on the 55 units measured both times | | **239** |

The test counts are part of the result. The baseline could not run `tests/php/src/Internal` on either
engine -- one test file's base class is declared where nothing requires it -- and could not finish
`tests/php/includes` on PostgreSQL inside 900 seconds. Both are harness faults rather than translation
faults, and fixing them added 11,725 tests to the PostgreSQL side. A comparison of the two totals alone
would read as a smaller improvement than the per-unit comparison shows, which is why both are given.

Twelve units went from differing to identical: admin, attributes, coupon, customer, discounts, exporter,
order-items, privacy, shipping, tax, templates, totals -- and `src/Database` (14 to 0), `src/Gateways`
(14 to 0) and `UnitTestCaseTearDownTest`. `rest-api` went 64 to 2 and `Blocks` 89 to 8.

### Core's suite, as the gate on all of it

Seventeen of the twenty-six fixes touch rules that core's suite already measures -- `tables_of` decides
which column types every cast rule can see, and the GROUP BY repair runs on core's statements constantly
-- so core's suite was re-run before the WooCommerce numbers were believed.

**PostgreSQL: 57 errors and failures over 30,482 tests, unchanged.** The same two units differ by the same
amounts (`db.php` +13, `db` +1), and 102 of 120 are no worse. MariaDB moved from 43 to 45, which is a
MariaDB-side change that PostgreSQL shares, so the difference between the engines is where it was.

That is the claim worth making about these fixes: they repaired 26 faults WooCommerce's suite found, and
cost nothing measurable on the suite that had already been brought to parity.

### Run three, and a regression that is worth more than the number

Twenty-six fixes in, over the same 57 units and 18,335 tests on each engine:

| | units differing | extra on PostgreSQL, all 57 | extra on the 55 units measured all three times |
|---|---|---|---|
| baseline | 27 | 563 | 563 |
| nine fixes | 14 | 425 | 239 |
| twenty-six fixes | 9 | 354 | **152** |

48 of 57 units are at exact parity: the same test count, the same assertion count, and no difference in
errors or failures. What remains is `src/Internal` 119, `src/Admin` 90, `php/includes` 83,
`woocommerce-admin` 47, `Blocks` 7, and four units with three or fewer.

`src/Internal` is the one that went the wrong way: 78 to 119. Its failing *statements* fell from 1,086 to
166, so the fixes did what they were for -- and 41 more tests failed anyway.

The trigger is the `SET TRANSACTION` fix. WooCommerce's migration controller reads:

    if ( ! $this->db_query( "SET TRANSACTION ISOLATION LEVEL $level", true ) ) {
        return null;
    }
    return $this->db_query( 'START TRANSACTION' ) ? true : null;

While that statement failed, no transaction was ever started. Once it succeeded, `START TRANSACTION`
followed -- 221 failures in this unit became zero, and a code path that had never run on PostgreSQL began
running. That is the category: **a translation fix can uncover behaviour rather than only repair it**, and
the uncovered behaviour is not covered by the thing that was fixed.

Two explanations were measured and both were wrong, which is why they are written down rather than
asserted. A nested `START TRANSACTION` on PostgreSQL is accepted and ignored, and the plugin's `COMMIT`
then commits the suite's wrapping transaction: measured, and both rows survive a teardown `ROLLBACK` that
should have removed one. But MariaDB does exactly the same -- measured, same result -- so the leak is not
the difference. And it is not the driver's savepoint machinery: there is no SPFAIL or SPLOST note in the
log. The bisect is the answer, not another story.

Also measured: none of the 42 new failures fails on MariaDB, and MariaDB has no failures at all in the
three affected classes. So it is ours.

### The regression, run down to its cause

The bisect: with the `SET TRANSACTION` fix reverted and the other sixteen in place, `src/Internal` is at
69 -- better than run 2's 78. With it in, 119. So that one fix costs 50 in that unit, and the other
sixteen are worth 9 there.

Then the cause, on the `DataStores` subtree alone (377 tests):

| | errors | failures |
|---|---|---|
| MariaDB | 0 | 0 |
| PostgreSQL, the fix alone | 25 | 40 |
| PostgreSQL, the fix plus the autocommit fix below | 3 | 24 |

Four measurements found it, and two of them killed a theory I believed:

1. **No new failing statement.** Comparing the error classes with and without the fix gives an empty
   diff -- the 42 tests fail silently. So it is behaviour, not translation.
2. **The test passes alone.** `test_get_order_count` run on its own passes. So the cause is something an
   earlier test left behind.
3. **A nested START TRANSACTION is accepted and ignored by PostgreSQL**, and the plugin's COMMIT then
   commits the suite's wrapping transaction: measured, and both rows survive a teardown ROLLBACK that
   should have removed one. *But MariaDB does exactly the same* -- measured, same result -- so this was
   not the difference, and believing it cost an hour.
4. **`SET autocommit = 0` was the difference.** MySQL's autocommit-off means a transaction is always open:
   after any COMMIT the next statement implicitly starts another. Measured on MariaDB: with autocommit
   off, the row written before the plugin's COMMIT survives and the row written *after* it is rolled back
   by teardown. PostgreSQL has no such mode, and the translator was turning the statement into
   `SELECT 1`. So on PostgreSQL every statement after that COMMIT committed itself and leaked into every
   later test in the file.

`WP_UnitTestCase::start_transaction()` issues `SET autocommit = 0` before every one of core's 30,482
tests, so this setting had been silently discarded from the beginning. It did no visible harm until a
plugin committed inside the suite's transaction, which is the shape of fault worth naming: **a setting
dropped as meaningless is a fault waiting for the one caller that depends on it.**

The driver now honours it -- while autocommit is off, a statement that finds no transaction open gets one
-- which is what MySQL guarantees. The alternative, leaving the isolation statement failing so the
migration never opens its transaction, would have fixed the number by keeping two faults.

### Two fixes reverted on evidence, and why that is the result rather than a retreat

**`SET TRANSACTION` is left failing.** PostgreSQL cannot honour it once a query has run in the
transaction, so reporting the failure is truthful rather than a gap. WooCommerce's migration controller is
written for exactly that -- *"We suppress errors in transaction isolation level setting because it's not
supported by all DB engines"* -- and its fallback is to run without a transaction. Making the statement
succeed walked it into `START TRANSACTION` inside the suite's transaction, which PostgreSQL accepts and
ignores, and the plugin's COMMIT then closed somebody else's transaction. Measured: `src/Internal` sits at
69 with the statement failing and 119 with it succeeding.

**Autocommit emulation is removed.** Honouring `SET autocommit = 0` -- a transaction always open, as MySQL
guarantees -- fixed 38 failures in WooCommerce's `DataStores` subtree and broke 20 in core's `post` unit
alone, with `admin` +12 and `menu` +2 besides. Measured three ways on core's `post` unit with a clean
uploads directory: MariaDB 0, PostgreSQL 0 without it, PostgreSQL 20 with it. A change that breaks a suite
already at parity to gain in another is not an improvement, and the driver carries no trace of it now.

What stays recorded is the finding underneath, which is still true and still a fault waiting for its
caller: **`SET autocommit = 0` is discarded**, WordPress issues it before all 30,482 of core's tests, and
nothing depends on it until something commits inside the suite's transaction.

### Three faults in the method, not the code

Each cost real time and each is now designed out in `wp/suites/README.md`.

**A log is only evidence once it is dated.** The runner reuses one log directory and replaces a unit's log
only when that unit runs again, so part-way through a second run the directory holds the new run's logs
for finished units and the *old* run's for the units ahead. 228 statements were read as failing on a fault
already fixed.

**A full run truncates the results table and deletes each log as it reaches it.** Copying the previous
measurement aside *after* launching saves the new run's first two rows, and `rebuild.py` cannot recover
the rest because the logs are gone. Copy before launching.

**Killing a wrapper does not kill the script.** A run launched as `bash -c '...; echo done > ...'` records
the wrapper's pid; killing that leaves `run-core.sh` running. One killed run was still going an hour
later when the next started, so two suites shared one checkout and two databases and both sets of numbers
were worthless. Launch the script directly, and check `ps` before launching another.

And one environmental trap: 392 MB of leftover files in `wp-content/uploads` from interrupted runs made
five of core's attachment tests fail with "trying to delete a file that doesn't exist" -- on whichever
engine ran second, which reads exactly like a translation regression. Both runners clear the directory now.

### Where WooCommerce's suite finished

Four measurements, 57 units each, 18,335 tests on each engine from the second run onwards.

| unit | baseline | 9 fixes | 26 fixes | final |
|---|---|---|---|---|
| `src/Admin` | 187 | 155 | 90 | **90** |
| `php/includes` | n/a | 108 | 83 | **83** |
| `src/Internal` | n/a | 78 | 119 | **69** |
| `woocommerce-admin` | 94 | 50 | 47 | **48** |
| `Blocks` | 89 | 8 | 7 | **7** |
| `rest-api` | 64 | 2 | 2 | **2** |
| `order` | 18 | 3 | 1 | **1** |
| `product` | 13 | 3 | 0 | **0** |
| `Database`, `Gateways` | 14, 14 | 0, 0 | 0, 0 | **0, 0** |
| `templates` | 11 | 0 | 0 | **0** |
| `cart` | 10 | 2 | 2 | **2** |
| `checkout` | 9 | 5 | 0 | **0** |
| `customer` | 6 | 0 | 0 | **0** |
| `order-items` | 5 | 0 | 0 | **0** |
| `attributes`, `totals` | 4, 4 | 0, 0 | 0, 0 | **0, 0** |
| `admin`, `session`, `util` | 3, 3, 3 | 0, 3, 3 | 0, 0, 3 | **0, 0, 3** |
| nine units of 1 or 2 | 11 | 1 | 1 | **1** |
| **all 57 units** | **563** | **425** | **354** | **305** |
| **the 55 run every time** | **563** | **239** | **152** | **153** |

**48 of 57 units are at exact parity** -- the same test count, the same assertion count, and no difference
in errors or failures. `src/Internal` landed at 69, which is what the bisect predicted before the run was
made, and the one point between 152 and 153 is `woocommerce-admin` moving 47 to 48 between runs of the
same code.

Core's suite, measured against the same tree: 120 units, 30,482 tests on each engine, PostgreSQL 56
against MariaDB 44, the same two units differing by the same amounts, 102 no worse. Unchanged.

Four units hold 290 of the remaining 305, and all four are WooCommerce Analytics and HPOS:
`src/Admin` 90, `php/includes` 83, `src/Internal` 69, `woocommerce-admin` 48. `Blocks` 7 is near its
ceiling -- an unbuilt checkout has no block assets and MariaDB fails 438 of those tests itself. The rest is
`util` 3, `cart` 2, `rest-api` 2 and `order` 1, each already traced to a named cause in this file.

### The repair that declined, and a conclusion of mine that was too broad

`src/Admin` went from 62 extra failures to 6 on one fix, and the way it was found is the point.

Earlier in this work I noticed that the driver logs a statement's *first* attempt as an error before the
GROUP BY repair retries it, and that `src/Admin` showed 57 successful repairs against 1 failure. I
concluded that the "must appear in the GROUP BY clause" entries in that log were first attempts the repair
had then fixed, and stopped counting them as faults. That was true of some statements and I generalised it
to all of them.

Checking one statement instead of the counts showed the repair was not touching it at all. WooCommerce's
order statistics query is a dozen SUMs over a whole period with **no GROUP BY**, plus one bare
`COALESCE(coupons_count, 0)` from a joined derived table. MySQL outside strict mode answers a bare column
in that select list from some row of the set; PostgreSQL refuses the query. The repair required a GROUP BY
clause to exist before it would do anything, so it declined, the report came back empty, and the test
failed on a missing array key three steps from the cause.

The repair now handles the no-grouping case, guarded on the select list actually containing an aggregate --
without that guard it would wrap an ordinary query's columns in `min()` and turn many rows into one, which
is the only real risk in this rule. Checked: a plain `SELECT ID, post_title FROM wp_posts` is untouched,
`COUNT(*)` alone is untouched, and `SUM(total_sales), order_id` becomes `SUM(total_sales), min(order_id)`.
`DataStoreZeroFillTest` answers `OK (8 tests, 20 assertions)`, the same as MariaDB.

The lesson is about reading logs, and it is the second time this file has had to record it: a count tells
you how often something happened, not whether the thing you think happened is what happened. The per-unit
tallies in a `.pgerr` mix three kinds of entry -- a fault, a first attempt that was then repaired, and a
failure that is the caller's own mechanism -- and only the statement tells you which.

### What a run measures, made impossible to confuse

The drop-in loads the translator live, so editing it during a two-hour run splits the measurement between
two translators. That happened, after I had written the warning about it in `wp/suites/README.md`. Both
runners now copy the translator, the driver and the broker into `$LOGS/code/` before the first unit and
point `BED_PG_TRANSLATOR` at the copy. An edit made mid-run can no longer reach a measurement, and each
log directory holds exactly the code that produced it.

### A rule disabled by another rule's output

`ci_equality` applies MySQL's case-insensitive comparison from the first **top-level** WHERE onwards. The
top-level part is not an accident: applied to a whole statement it once turned `SET slug = 'taco'` into
`SET lower(slug) = lower('taco')`, which PostgreSQL refuses, so 58 of the term unit's tests failed where
2 had.

But a query whose arms are parenthesised has no WHERE at the top level, so the pass skipped the whole
statement -- and that includes the statements **this translator writes itself**. `wrap_distinct_order_by`
rewrites a `SELECT DISTINCT ... ORDER BY` into `SELECT ... FROM (SELECT DISTINCT ... WHERE ...) s`, which
puts the WHERE one level down. WordPress core's own term queries go through that wrap, so
`taxonomy IN ('product_type', ...)` was compared case-sensitively where MySQL compares it otherwise. 391
statements of the bed's recorded traffic.

A SELECT has no SET list to protect, so for one the first WHERE at any depth is a safe start. Core's suite
is unchanged by the fix.

The general shape is worth keeping in mind: one pass's output can move a statement out of another pass's
reach, and nothing in the translator notices. A rule that guards itself with "only at the top level" is
making an assumption about the shape of what reaches it, and the passes above it are free to break that
assumption.

### The lookup-table cluster, which is not solved

`LookupDataStoreTest` accounts for 23 of the remaining failures and the cause is still unknown. What is
established:

- it fails in complete isolation -- one test, one assertion, one failure -- so it is not leaked state;
- every lookup-table statement reaching PostgreSQL is byte-identical to the one MariaDB receives;
- MariaDB inserts the row for the product under test and PostgreSQL never does;
- the query that decides -- a UNION of two selects, reading the product's type -- returns one row on both
  engines.

So the difference is in what that row contains, and the trace records counts rather than values. Finding
it needs a harness that creates the fixtures and prints the row, which is a different piece of work from
reading logs. Recorded here rather than guessed at.
