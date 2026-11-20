# The parametric proof of the runtime's guarantees

Design, 18 November 2026, for ticket #9. Decision D20 in [decisions.md](decisions.md).

## Goal

Prove once, per runtime version, that the runtime's step preserves everything the generated invariant says about the runtime, for every definition the compiler accepts. A definition's own induction then assumes that part and checks only its own rules and its business properties.

## Why

Every counterexample to induction read so far, more than thirty, was a process state the runtime cannot produce. Each became a rule of the generator. The rules are instantiated per definition and the solver pays for them in every per-definition check. Two items on the proof queue are blocked by that cost alone: the two open travel transitions, where the implication check at an effects bound of five runs past an hour once the history rules conclude on the cancelling state, and the four-node SEPA shapes at six hours per transition. The cost sits in the runtime's part of the invariant, which is the same for every definition.

## What the generated invariant already looks like

The typed specification the generator emits for the travel booking is 1,919 lines. Its inductive invariant has two kinds of conjunct.

| Part | Where in the specification | Size for the travel booking |
|---|---|---|
| Runtime template | `WellFormed`, `Accepted`: one fixed text in the generator, written over table operators | 119 conjuncts |
| History rules | `History_Trip`, `History_Reservation`: one operator per node type, generated, generic in form | 326 lines |
| Provenance rules | last-edge, outcome and call provenance: generated per state from the definition's graph | about 20 conjuncts |
| Definition rules | `GuardClosures`, `FallbackStates`, `CommandedChildren`, `CommandProvenance`, `PokeOrder`, `BranchExclusion`, `BranchPresence`, `PokedWhenEnabled`, `NoDeadNode`, `CreatedChildrenPresent` | about 60 conjuncts |
| Properties and lemmas | `Properties`, `Lemmas` | the framework properties and the business properties |

The runtime template names no state, event or effect of the definition. It calls 45 **table operators**, such as `InitialOf(t)`, `Dst(t, s, ev)`, `PrevOf(t, s)`, `ReachOf(t, s)`, `LiveOwnerStates(t, spec)` and `EmitsOnEdge(t, a, b, ev)`. The generator emits each as a CASE table over the definition's literals. The step relation `Next` is 59 per-transition operators `Fire_k`, each with its own `Match_k`, `Guards_k` and `Plan_k`, plus `Drop`, `Refuse` and the effect moves. The specification also has a generic step, `Abstract`, which the models use for a code handler: it does everything the definition declares the transition may do.

## The design

**The definition becomes a parameter.** The tables are no longer CASE literals. The primitive tables are constants: the node types, the states of each type with its initial and terminal states, the transitions as records with their type, source, event, destination, guards, the events they emit, the effects they always and may request, the children they create and the commands they send, the effect specifications with their outcome events, and the routing. The graph tables are not constants. `PrevOf`, `ReachOf`, `AfterCreating`, `LiveOwnerStates`, `AwaitingStates`, `AfterConsumed` and `SelfEmitCauses` are defined once, as operators over the primitive tables, by the same closures the generator computes today in Clojure. Reachability over a bounded state set is a bounded iteration, which Apalache can fold.

**The axioms are what the compiler guarantees.** Every transition's source and destination are states of its type. Every emitted event is a declared event. An effect's outcome events are distinct and declared. The initial state has no transition into it from itself. These are the checks `voucha compile` performs, and they are the only assumptions the proof makes about a definition.

**The step becomes generic.** One `Fire` over the tables replaces the 59 `Fire_k`: match a transition record whose source is the node's state and whose event is the queued one, check its guards against the tables, and apply `Abstract` with the transition's always-requested effects, its possible emits, its children and its commands. A concrete plan does a subset of what `Abstract` does, so a conjunct the abstract step preserves, every concrete plan preserves. Conjuncts that depend on what a plan always does, the call-provenance rule among them, read the always-tables, which the abstraction keeps.

**What is proven once.** The runtime template, the history rules stated over `PrevOf`, `ReachOf` and a `MustPass(t, s, x)` operator, and the provenance rules stated over the tables. Three checks as today: the initial process state satisfies the runtime part, every step preserves it, and it implies nothing by itself. The implication check belongs to the per-definition proof.

**What stays per definition.** The definition rules, the properties, the lemmas, and the implication check. The per-definition step check assumes the runtime part as a hypothesis on the pre-state and checks only that the definition's rules and properties are preserved. The expected saving is the solver's work on the runtime part, which is most of the pre-state's cost today: SEPA's first solver query under the corrected encoding took 24 minutes before the step was considered.

## Bounded first, unbounded later

Apalache proves the runtime part for every definition up to a size: so many types, states per type, transitions, effect specifications. The definition is drawn by `Gen` under the axioms, in the same way the process state is drawn today. The proof then covers every definition the compiler accepts within those sizes. A TLAPS proof over an unbounded definition is the later step, and the bounded one tells which conjuncts need it.

If Apalache's constant initialisation does not take `Gen`, the definition is a variable that `Next` leaves unchanged, drawn in the initial predicate. Apalache handles that form today for the process state.

## Phases

1. **Core.** A hand-written module with the primitive tables as parameters, the derived operators, the generic `Fire`, and the runtime template without the history rules. Apalache step check at the smallest sizes: two types, three states each, four transitions, two effect specifications. The result says whether the solver takes a symbolic definition at all.
2. **History.** The history rules over `PrevOf`, `ReachOf` and `MustPass`. The must-pass rules are the costly ones today and the first candidates for a cheaper statement when the definition is symbolic.
3. **Provenance.** The outcome and call provenance rules, with the always-tables.
4. **The generator.** The generator emits the definition as table constants instead of CASE operators, and a per-definition specification that imports the proven core. The three examples' per-definition checks are rerun, and the time saved is measured against the table in verification-notes.md.
5. **Unbounded.** TLAPS for the conjuncts the bounded proof shows to be independent of the sizes.

## Risks

- The solver may not take a symbolic definition: the tables appear under quantifiers in most conjuncts, and a symbolic table is a function the solver must case-split. Phase 1 answers this before anything else is built.
- The abstraction may be too coarse for some conjunct, so that the generic step breaks a rule every concrete plan keeps. Then the rule needs a table the abstraction respects, as the call-provenance rule needs the always-table, or it moves to the definition part.
- The derived operators must agree with the Clojure closures the generator computes. A test generates both for the three examples and compares the tables.

## Findings, phase 1 (18 November 2026)

The core module is [RuntimeCore.tla](RuntimeCore.tla) (worked on under `tmp/apa/core/`): two node types, four state names, six event names, two effect specifications, up to five transitions, the graph tables derived by unrolling, the generic step, and the runtime template without history and provenance.

- **A table drawn by `Gen` is partial.** `Gen` over a function type produces a function with an arbitrary domain, and Apalache leaves an application outside the domain unspecified, so two encodings of the same term may differ and a state can violate the predicate that produced it. The tables are drawn as `[t \in TY |-> Gen(1)]`, total over their alphabet.
- **The definition axioms are cheap.** With the invariant reduced to the axioms, the initial check at the full alphabet takes 28 s.
- **"Only the last requested effect is pending" is not a runtime guarantee.** The kernel admits a transition that requests a specification while an earlier instance is live; the idempotency key merges or mints. The rule holds for the three examples because no transition in them requests an effect from a state where that effect may be live. In the parametric proof it is conditional on that property of the definition, stated as an axiom the generator must check per definition. The compiler should report a definition that breaks it (ticket below).
- **A set-valued table entry needs `Gen` sized to its alphabet.** `Gen(1)` for a `Set(Str)` entry is a set of at most one element. Drawn that way, every node type had one state, every transition was a self-loop, and the re-request axiom then forbade any effect: under the invariant no state had an ignorable queued event or a live effect, which a hand-built state (`ConcreteInit` in the module) showed the invariant itself admits. The first half-alphabet pass (557 s) covered only those one-state definitions and is withdrawn; the tables are now drawn with `Gen(|ST|)` and the checks rerun.
- **The step check passes at half the alphabet, with the tables drawn properly.** One type, three states, four events, one specification, three transitions, bounds 1,1,1: 333 s. Seven counterexamples were read on the way, each in 20 s to 5 min, and each became an axiom, a derived-table fix, or a correction of the module's own step:
  1. A transition requests an effect while one of the same specification is live: the re-request axiom (ticket #10).
  2. A queued dispatch event beside an already completed effect: the module's step lets an effect move only once its previous outcome event is consumed, and the rule for a queued dispatch event now says the effect is dispatched and not beyond.
  3. A creation command the fresh child's initial state does not handle: a command is handled from the child type's initial state, not merely by the type.
  4. An auto request behind a creation command, no longer enabled after the command moved the child: the queue simulation accepts an auto request that finds nothing enabled, since the runtime drops it without a rejection. The generated specification's simulation is strict here and relies on the examples not having an auto transition at a commanded initial state; worth a compiler check.
  5. A transition emitting three events to itself: the abstract step emits at most one of a transition's declared events, as the generated abstraction of a code handler does, and a self-emit is handled or ignored from the transition's target state; a routed emit from every state of the ancestor type.
  6. An ignored event queued to a state that handles it nowhere: `EventsOf` counts declared ignores, as the generated table does.
  7. Two commands to one fresh child, the second unhandled after the first: one creation command per transition.
  8. A dispatch event reaching its owner in a live-owner state that neither handles nor ignores it: every outcome event is handled or ignored from every live-owner state, which is the compiler's liveness check stated as an axiom.
- **Size is the obstacle.** At an intermediate size (two types, three states, five events, one specification, four transitions, bounds 2,2,2) the pre-state is found in about five minutes and the per-transition checks do not finish in the remaining thirty-five. With the reachability closures drawn as tables pinned by their equations (`RT`, `RA` in the module under `tmp/apa/core-fix`), the pre-state is found in 30 s at the same size, and the per-transition checks still exceed the cap; measured one transition at a time with the final module: Refuse passes in 763 s, the other six exceed 15 min each. The scaling study from the half-size base with the closure tables, one dimension at a time, 10 min cap:

  | Variant | Step check |
  |---|---|
  | base: one type, three states, four events, one specification, three transitions, bounds 1,1,1 | 193 s |
  | a fifth event | 185 s |
  | an effects bound of two | 220 s |
  | a fourth state | 481 s |
  | a queue bound of two | counterexample in 57 s (below) |
  | a second type | past 600 s |
  | a fourth transition | past 600 s |
  | a node bound of two | past 600 s |

  Events and effects are free, states cost linearly, and a second type, a fourth transition or a second node each break the budget. All three multiply the comprehensions over the symbolic transition set that the derived tables still perform under every quantifier (`Matching`, `AutoAt`, `EventsOf`, `MayCreate`, the seeds of the closures). The closure tables removed only the reachability part of that. Tabulating the whole definition, every derived table drawn as a function and pinned by its equation once, made it worse: the half-size base no longer finishes in 10 min. The equations that pin a set-valued table are set equalities over the alphabet, and a dozen of them cost more than the comprehensions they replace. Tabulating only the scalar tables (destination, guard, ignore, auto event) costs too: 405 s for the base against 193 s, and the fourth transition still past 10 min. The comprehension form with the two closure tables is the best encoding found.
- **A ninth finding, at a queue bound of two.** A node with a self-emitted event already queued emits the same event again; the first moves it to a state that neither handles nor ignores the second. The compiler does not forbid this, and the examples avoid it with declared ignores that TLC found for them. The axiom now requires a self-emit to be handled or ignored from every state reachable after the emitting transition, not only its target. With it the half-size base passes in 346 s, and the queue-bound-two case is undecided at 15 min.

## Where phase 1 ends (18 November 2026)

The module [RuntimeCore.tla](RuntimeCore.tla) is the half-alphabet form with the closure tables and every axiom found. The step check passes for one node type, three states, four events, one effect specification, three transitions, and bounds of one node, one queued event and one effect: every step from every definition the axioms admit, and every process state, preserves the runtime template without history and provenance. Nine counterexamples were read on the way, each in 20 s to 5 min; two were defects of the module's own step, three were my derived tables, and four were properties of a definition that neither the compiler nor the kernel enforces and the generated invariant assumes: no re-request of a live effect, one creation command per transition handled from the child's initial state, outcome events handled or ignored from every live-owner state, and self-emits handled or ignored from every state reachable after the emitting transition. Ticket #10 carried them to the compiler, implemented on 20 November: the creation command is an error, the three races are warnings that reason over the node's queue, and the three examples raise none.

What phase 1 did not reach is size. A second type, a fourth transition or a second node each take the step check past ten minutes, and the two tabulations tried cost more than they saved. The loop works at the half alphabet, in minutes per counterexample, and that is where phase 2, the history rules, can be developed. The claim such a proof supports is bounded to tiny definitions, so the unbounded proof of phase 5 is not an afterthought but the step that gives the result its weight. The alternative to pursue first, if the bounded loop stays at this size, is TLAPS over the same module with the alphabets as uninterpreted sets, where the quantifier structure of the template is what a prover handles well and the solver does not. At the full alphabet the solver does not find a pre-state in ten minutes. The derived reachability is unrolled four times and appears under every quantifier that reads a graph table; precomputing the closures as drawn tables constrained by their fixpoint equations is the first thing to try.
