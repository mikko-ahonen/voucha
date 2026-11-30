# VOUCHA Debugger — Concept Specification

**Status:** Concept  
**Product:** VOUCHA — Transactional State Runtime  
**Scope:** Execution inspection, explanation, replay, simulation, and debugging of hierarchical state machines

---

## 1. Overview

The VOUCHA Debugger is an execution-oriented debugging environment for deterministic, transactional, hierarchical state machines.

Unlike traditional debuggers, which primarily inspect source-code execution, variables, and call stacks, the VOUCHA Debugger focuses on **state-machine execution semantics**.

Its purpose is to help developers and operators understand not only what happened, but also why it happened, whether it was permitted, what consequences followed, and what alternative outcomes were possible.

The debugger treats the hierarchical state machine as the primary unit of understanding.

Its central questions are:

- What is the current state of the execution?
- How did the execution reach this state?
- Why was a particular transition allowed or rejected?
- Which hierarchical constraints influenced the decision?
- What changed as a result of a transition?
- Which effects were created, dispatched, acknowledged, or completed?
- Why is an execution waiting or unable to advance?
- What would happen if a particular event occurred?
- Can the recorded execution be reproduced deterministically?

The debugger should make the correctness and execution guarantees of VOUCHA directly observable.

## 2. Core Vision

> Debug the state machine, not merely the code implementing it.

The debugger should provide a unified view of a hierarchical execution as a sequence of transactional decisions and their consequences.

Each committed transition represents a meaningful execution checkpoint.

At any checkpoint, the debugger should be able to explain:

1. The event that triggered evaluation.
2. The state of the targeted node.
3. The relevant hierarchical context.
4. The transition rules and constraints evaluated.
5. The deterministic decision that was made.
6. The resulting state changes.
7. The events and effects produced.
8. The relationship of the transition to the wider execution tree.

The debugger should also support exploration of hypothetical execution paths without affecting real external systems.

## 3. Design Principles

### 3.1 State-machine orientation

The primary abstraction is the hierarchical state machine, not a source-code call stack or workflow task list.

States, transitions, events, effects, and hierarchical relationships should be first-class debugging concepts.

### 3.2 Hierarchy is part of correctness

Parent and child states are not merely organizational relationships.

They form a shared correctness context in which a transition at one level may depend on conditions at another.

The debugger must therefore explain transitions using the relevant execution-tree context rather than only the local node state.

### 3.3 Historical accuracy

A historical checkpoint must show execution facts as they existed at that point.

The debugger must not evaluate historical decisions against current parent states, counters, effect statuses, or other mutable execution data.

### 3.4 Explainability over raw information

The debugger should explain the meaning of execution facts rather than simply display stored data.

For example, it should explain why an ancestor state prevented a child transition, not merely display the ancestor's state value.

### 3.5 Deterministic reproducibility

Recorded execution should be inspectable and, where sufficient information is available, verifiable through deterministic replay.

Replay must not repeat external effects.

### 3.6 Safe exploration

Hypothetical events, simulated failures, and alternative execution paths must be explored without modifying actual execution state or invoking real external systems.

### 3.7 A unified execution model

Inspection, replay, simulation, and explanation should describe the same state-machine semantics.

The debugger must not introduce alternative interpretations of transition validity or hierarchical correctness.

### 3.8 General-purpose semantics

The debugger must remain independent of particular process hierarchies.

Concepts such as files, batches, transactions, operations, and attempts may be supported through process profiles, but should not determine the debugger's fundamental model.

## 4. Primary Debugging Capabilities

The debugger consists of four complementary capabilities.

| Capability | Purpose |
|---|---|
| Inspect | Understand execution state and hierarchical relationships |
| Explain | Understand decisions, constraints, blocking conditions, and consequences |
| Replay | Navigate historical execution and verify deterministic behavior |
| Explore | Investigate hypothetical events, failures, and alternative outcomes |

These capabilities should feel like different perspectives on the same execution rather than separate tools.

## 5. Execution Tree Inspection

### 5.1 Purpose

The execution tree is the primary navigation model.

It represents the logical hierarchical state-machine instance, including its nested stateful nodes and their relationships.

Each node should expose its own identity, state, lifecycle, and execution history while remaining part of the larger hierarchical machine.

### 5.2 Tree navigation

The debugger should allow users to navigate between:

- Root execution and nested nodes.
- Parent and child nodes.
- Sibling nodes.
- Local transitions.
- Related events and effects.
- Historical checkpoints.

Selecting a node should reveal its local state and relevant execution context.

### 5.3 Node inspection

For any node, users should be able to inspect:

- Node identity and type.
- Current lifecycle state.
- Relevant process data.
- Parent and child relationships.
- Available transitions and expected events.
- Outstanding effects and timeouts.
- Relevant hierarchical constraints.
- Recent execution history.
- Blocking conditions.
- Associated execution artifact.

### 5.4 Local and global perspectives

The debugger should support two complementary perspectives.

**Local perspective:** Focus on an individual node, its states, transitions, effects, and events.

**Hierarchical perspective:** Understand how that node interacts with ancestors, descendants, and relevant sibling state.

A developer should be able to move between these perspectives without losing the selected execution context.

### 5.5 Large execution trees

Execution trees may contain thousands or millions of nodes.

The debugger should support progressive exploration through grouping, filtering, searching, and aggregate summaries.

It should not require the entire tree to be displayed simultaneously.

## 6. State-Machine Visualization

### 6.1 Local state graph

For the selected node, the debugger should visualize its compiled state-machine definition.

The graph should distinguish:

- Current state.
- Previously visited states.
- Available transitions.
- Blocked transitions.
- Terminal states.
- Expected events.
- Failure and recovery paths.

The graph should represent what the artifact permits, not only what the execution has already done.

### 6.2 Relationship to hierarchy

The local state graph should be connected to the execution tree.

When a transition depends on a parent or child condition, the user should be able to inspect that dependency directly.

### 6.3 Historical state visualization

When navigating execution history, the graph should reflect the selected historical checkpoint.

It should be possible to see which transition was taken, which alternatives were available, and which constraints were satisfied at that time.

## 7. Transactional Checkpoint Navigation

### 7.1 Checkpoint as a debugging unit

The fundamental stepping unit is a committed state-machine transition.

A checkpoint represents a durable execution milestone.

This differs from conventional instruction-level or source-line stepping.

The debugger should primarily move between meaningful execution decisions rather than arbitrary program instructions.

### 7.2 Transition phases

Each checkpoint should be understandable through four conceptual phases.

**Before transition**

The state and relevant hierarchical context before the triggering event was processed.

**Decision**

The event routing, transition selection, guard evaluation, deterministic computation, and proposed outcome.

**Commit**

The state changes, emitted events, created nodes, effect intents, and other results committed atomically.

**After commit**

The subsequent asynchronous execution of effects, acknowledgements, completions, retries, and timeouts.

These phases provide a structured explanation of how a transition affected the system.

### 7.3 Navigation dimensions

The debugger should support two independent navigation dimensions.

**Temporal navigation:** Move backward or forward through recorded execution checkpoints.

**Hierarchical navigation:** Move between related nodes in the execution tree.

These dimensions must remain synchronized.

For example, selecting a historical child transition should reveal the parent state at the same historical checkpoint.

### 7.4 Execution ordering

The debugger should represent causal relationships explicitly.

Where events or transitions are concurrent, it should not imply that their observed order necessarily represents a unique global execution order.

The debugger should distinguish established causal dependencies from unrelated concurrent activity.

## 8. Transition Explanation

### 8.1 Purpose

Transition explanation is a core differentiator of the VOUCHA Debugger.

The debugger should answer:

> Why was this transition allowed, rejected, or not selected?

This capability should apply to historical decisions, current execution conditions, and hypothetical simulation results.

### 8.2 Explanation contents

A transition explanation should include:

- Triggering event.
- Target node.
- Starting state.
- Candidate transitions.
- Transition selected, if any.
- Relevant deterministic operations and guards.
- Hierarchical constraints evaluated.
- Values used in those evaluations.
- Constraints satisfied.
- Constraints not satisfied.
- Final decision.
- Resulting state and permitted effects.

### 8.3 Hierarchical constraints

The debugger must explain constraints originating from any relevant level of the execution tree.

Examples include:

- A parent state preventing a child transition.
- A child aggregate preventing parent completion.
- An outstanding effect preventing a node from becoming terminal.
- A cancellation state suppressing a retry.
- A sibling-dependent condition preventing advancement.
- A failure policy allowing partial completion.

The explanation should identify the specific relationship responsible.

### 8.4 Blocked transitions

Blocked transitions should be visible as first-class debugging results.

The debugger should not merely report that an event is invalid.

It should explain which conditions prevent execution.

Where multiple conditions fail, all relevant failures should be presented.

### 8.5 Enabling conditions

The debugger should also support the inverse question:

> What conditions must be satisfied before this transition becomes valid?

This may include required ancestor states, child completion conditions, missing external events, or outstanding effects.

Where possible, the debugger should identify potential event paths that could satisfy the conditions.

Such paths are possibilities, not guarantees that the transition can eventually complete.

## 9. State Change Inspection

### 9.1 Semantic state differences

The debugger should display the changes caused by each committed transition.

Changes should be shown as differences between the state before and after the checkpoint.

### 9.2 Change categories

Changes should be grouped by their execution meaning:

- Local node state.
- Local node data.
- Ancestor state or aggregate counters.
- Descendant creation or lifecycle changes.
- Emitted events.
- Created effect intents.
- Created or updated runtime-owned records.
- Scheduled timeouts.
- Relevant hierarchical bookkeeping.

### 9.3 Explain changes, not just values

Where possible, each change should include its cause.

For example:

**Parent aggregate counter changed from 4 to 5 because a child entered a state included in the aggregate.**

This is more useful than displaying only the old and new counter values.

### 9.4 Atomicity visibility

The debugger should make clear which changes belonged to one committed transaction.

This helps distinguish an atomic state-machine transition from asynchronous consequences occurring afterward.

## 10. Effect Inspection

### 10.1 Purpose

Effects are fundamental to VOUCHA execution and require dedicated debugging capabilities.

The effect inspector should make external execution observable without confusing recorded local facts with external-system certainty.

### 10.2 Effect lifecycle

The debugger should present the effect lifecycle, including relevant stages such as:

- Created.
- Dispatch claimed.
- Dispatch attempted.
- Dispatched.
- Acknowledged.
- Completed.
- Failed.
- Timed out.
- Cancelled.
- Awaiting reconciliation.

Actual lifecycle states depend on the effect definition.

### 10.3 Effect details

For an effect, users should be able to inspect:

- Owning execution node.
- Transition that created the effect.
- Effect definition and version.
- Request information.
- Idempotency and correlation identifiers.
- Dispatch attempts.
- External identifiers.
- Acknowledgement and completion information.
- Retry decisions.
- Timeout conditions.
- Current uncertainty status.
- Completion events and resulting transitions.

### 10.4 External uncertainty

A central requirement is to distinguish between:

- An external request known not to have executed.
- A request attempted with unknown external outcome.
- A request acknowledged by the external system.
- A request confirmed as completed.
- A request confirmed as failed.

The debugger must not infer external success merely because dispatch occurred.

### 10.5 Retry explanation

The debugger should explain why an effect can or cannot be retried.

Examples:

- A stable idempotency key permits safe resubmission under the declared external contract.
- An acknowledged request must be resumed using its external identifier.
- An uncertain request requires a status query.
- A completed effect must not be dispatched again.
- A reconciliation policy requires operator intervention.

Retry and reconciliation decisions should be understandable as execution semantics rather than hidden adapter behavior.

### 10.6 Effect-to-state traceability

The debugger should link every effect to:

1. The transition that created it.
2. The node that owns it.
3. Its dispatch and completion history.
4. The events generated from its results.
5. The later transitions that consumed those events.

This provides end-to-end traceability across the deterministic runtime and external systems.

## 11. Historical Replay

### 11.1 Purpose

Historical replay allows users to investigate an execution as it occurred.

The debugger should support navigation through the recorded execution history without modifying the original execution.

### 11.2 Historical inspection

At each checkpoint, users should be able to inspect:

- Historical node states.
- Relevant historical ancestor and child states.
- Events and inputs.
- Transition decisions.
- State changes.
- Effect intents and known outcomes at that time.
- Artifact and rule versions.

### 11.3 Historical consistency

The debugger must preserve the historical relationship between nodes.

It must not combine state values from incompatible points in time and present the result as an actual historical execution state.

Where a complete historical view cannot be reconstructed, the limitation should be visible.

### 11.4 Deterministic replay verification

The debugger should support verifying recorded decisions by re-evaluating deterministic execution logic using the original inputs and version-pinned definitions.

It should compare the reproduced decisions with the recorded results.

Possible outcomes include:

- Match.
- Mismatch.
- Missing execution artifact.
- Missing recorded input.
- Incomplete historical context.
- Non-reproducible decision.

### 11.5 Replay differences

When verification finds a mismatch, the debugger should show:

- The first differing transition.
- The operation or decision involved.
- Original inputs and results.
- Replayed results.
- Field-level differences.
- Relevant artifact versions.

The goal is to isolate where and how deterministic reconstruction diverged.

### 11.6 Effect safety

Replay must never repeat external effects.

It may inspect recorded effect facts and reproduce deterministic decisions based on those facts.

## 12. Hypothetical Execution Exploration

### 12.1 Purpose

The debugger should allow users to investigate possible execution outcomes without modifying real execution state.

A user should be able to select a checkpoint and ask:

> What would happen if this event occurred here?

### 12.2 Exploration capabilities

Users should be able to explore:

- Alternative external responses.
- Effect failures.
- Timeouts.
- Retry exhaustion.
- Parent cancellation.
- Child failures.
- Events arriving in different orders.
- Missing acknowledgements.
- Late callbacks.
- Concurrent child completion.
- Manual intervention events.

### 12.3 Simulation context

Hypothetical exploration begins from an isolated execution state.

The debugger should preserve the distinction between recorded history and simulated execution.

Simulated transitions must remain clearly identifiable.

### 12.4 Simulation results

A simulation should show:

- Events introduced.
- Transitions evaluated.
- Constraints satisfied or violated.
- State changes.
- Effects that would be created.
- Resulting execution-tree state.
- Terminal outcomes.
- Blocking conditions.
- Invariant violations.

External effects should be represented through simulated or recorded outcomes, never through uncontrolled calls to real external systems.

### 12.5 Alternative futures

The debugger should support comparing multiple hypothetical futures originating from the same checkpoint.

For example, a developer might compare:

**Scenario A:** External acknowledgement arrives and completion succeeds.

**Scenario B:** The request times out with unknown external outcome.

**Scenario C:** The parent is cancelled before the callback arrives.

The debugger should make the behavioral and state differences between these outcomes visible.

## 13. Concurrent Execution and Event Ordering

### 13.1 Motivation

Hierarchical state machines may contain multiple independently progressing nodes.

Their events and effects can complete in different orders.

This creates behavior that is difficult to investigate using a purely sequential execution timeline.

### 13.2 Concurrency exploration

The debugger should allow users to investigate alternative event interleavings.

Examples include:

- Two child nodes completing simultaneously.
- A timeout racing with an acknowledgement.
- Cancellation arriving before completion.
- A retry becoming eligible while another effect is pending.
- A parent terminal transition competing with a child transition.

### 13.3 Causality

The debugger should distinguish:

- Events that causally depend on earlier events.
- Events that are independent.
- Events whose ordering is constrained by the execution model.
- Events that may be processed in different valid orders.

### 13.4 Invariant violations

Where an event ordering produces an invalid result, the debugger should identify the first violated invariant or execution constraint.

The relevant event sequence should be inspectable through the same checkpoint-navigation interface used for real execution history.

## 14. Formal Verification and Counterexample Inspection

### 14.1 Purpose

The debugger should bridge runtime debugging and formal or systematic execution verification.

Verification results should be inspectable as execution scenarios.

### 14.2 Counterexamples

When verification discovers an invalid execution path, the debugger should present the counterexample as a navigable sequence of state-machine transitions.

Users should be able to inspect:

- Initial conditions.
- Event sequence.
- Intermediate states.
- Hierarchical context.
- Constraint evaluations.
- Effects represented in the scenario.
- First invariant violation.
- Resulting invalid state.

### 14.3 Unified interaction model

Counterexample inspection should reuse the same interaction concepts as historical replay and hypothetical simulation.

The user should not need to learn a separate debugging model for verification results.

### 14.4 Verification explanations

The debugger should explain why an execution path violates a property and provide enough context to identify the responsible definition, transition, or missing constraint.

## 15. Execution Provenance

### 15.1 Purpose

The debugger should provide traceability from observed execution behavior to the version-pinned definitions and recorded facts that governed it.

### 15.2 Provenance information

The provenance of a transition may include:

- Execution artifact identity.
- State-machine definition.
- Node type.
- Transition definition.
- Deterministic operation versions.
- Guard and constraint definitions.
- Read snapshots.
- Effect declarations.
- Event origin.
- Related prior transitions.

### 15.3 Navigation to definitions

Users should be able to navigate from execution facts to their corresponding definitions.

This includes states, transitions, operations, effects, hierarchical constraints, and invariants.

The debugger should expose these relationships without requiring users to manually correlate identifiers across separate tools.

## 16. Production Inspection and Safe Intervention

### 16.1 Separation of responsibilities

Debugging and operational intervention are related but distinct capabilities.

The debugger should primarily observe, explain, and simulate.

Actual interventions must remain governed by VOUCHA's execution rules.

### 16.2 Read-only production inspection

Production inspection should be safe by default.

Viewing a checkpoint or examining a transition must not interrupt execution, hold transactional boundaries open, or create side effects.

### 16.3 Development breakpoints

Development environments may support pausing execution at selected event-processing boundaries.

Such breakpoints should operate at meaningful execution boundaries rather than depend on interactive suspension of live database transactions.

### 16.4 Operational intervention

Where permitted, operators may initiate declared interventions through validated events.

Examples include:

- Requesting a retry.
- Triggering reconciliation.
- Providing a manual completion result.
- Requesting cancellation.
- Initiating controlled reprocessing.

The debugger should explain the expected effect of an intervention before it is submitted.

### 16.5 Auditability

Actual interventions should remain attributable and auditable.

The debugger must not provide unrestricted state mutation as a shortcut around the state-machine execution model.

## 17. User Experience

### 17.1 Primary workspace

The debugger's primary workspace should combine three synchronized perspectives:

**Execution Tree**

Displays the hierarchy and the selected node.

**State Graph**

Displays the selected node's state-machine definition and transition possibilities.

**Execution Timeline**

Displays the recorded or simulated checkpoints through which execution has progressed.

Selecting an item in one perspective should update the relevant context in the others.

### 17.2 Contextual inspection

A selected checkpoint should expose contextual views for:

- Decision and constraint evaluation.
- State changes.
- Effect history.
- Events.
- Historical input data.
- Execution provenance.
- Replay verification.

### 17.3 Explanation-first presentation

The interface should prioritize meaningful explanations.

A developer should see:

**Blocked because parent node B1 has not entered a permitted state.**

Rather than only:

**Guard returned false.**

Detailed technical values should remain available for further inspection.

### 17.4 Visual distinctions

The interface should clearly distinguish:

- Actual versus simulated execution.
- Current versus historical state.
- Allowed versus blocked transitions.
- Completed versus outstanding effects.
- Known external outcomes versus uncertain outcomes.
- Verified versus non-reproducible replay results.

### 17.5 Efficient navigation

The debugger should make it easy to answer common questions without navigating through unrelated information.

Examples:

- Why is this node waiting?
- Which event is required next?
- Which child is preventing parent completion?
- Which effect is responsible for the delay?
- What changed during the last transition?
- Which rule rejected this event?
- Where did this external identifier originate?

## 18. Shared Decision Explanation Model

A central conceptual requirement is a common representation of deterministic execution decisions.

The representation should capture:

- The triggering event.
- The relevant state-machine context.
- Candidate transitions.
- Rules and guards evaluated.
- Inputs used by those evaluations.
- Constraints satisfied or failed.
- The selected or rejected transition.
- The resulting state changes and commands.
- The relevant execution artifact.

This common explanation should support historical inspection, blocked-transition analysis, deterministic replay, simulation, and verification.

The principle is:

> Every transition decision should be explainable using the same semantics that determined its validity.

The debugger must not independently reinterpret the execution rules.

## 19. Capability Prioritization

### 19.1 Initial capability set

The initial debugger should focus on:

1. Hierarchical execution-tree inspection.
2. Local state-machine visualization.
3. Transactional checkpoint navigation.
4. Transition and blocking-condition explanations.
5. Semantic state-change comparisons.
6. Effect lifecycle inspection.
7. Execution provenance.
8. Historical replay navigation.

These establish the foundation for understanding actual executions.

### 19.2 Advanced capability set

Later capabilities should include:

1. Deterministic replay verification within the debugger.
2. Hypothetical event injection.
3. Isolated execution branching.
4. Alternative future comparison.
5. Fault and timeout simulation.
6. Concurrent event-interleaving exploration.
7. Formal verification counterexample inspection.
8. Guided exploration of enabling conditions.

These extend the debugger from execution inspection into systematic behavioral investigation.

## 20. Success Criteria

The debugger should be considered successful when developers and operators can answer the following questions without manually reconstructing behavior from logs, source code, and database records.

**Execution state**

What is happening in this hierarchical state machine right now?

**Historical behavior**

What sequence of committed decisions produced the current state?

**Transition correctness**

Why was this transition valid, and which hierarchical constraints governed it?

**Blocking conditions**

Why can this node not advance?

**State mutation**

Exactly what changed during this transition, including relevant parent and child state?

**Effects**

Which external effects were created, what outcomes are known, and what remains uncertain?

**Replayability**

Can the recorded deterministic decision be reproduced using its pinned artifact and original inputs?

**Alternative behavior**

What would happen under a different event, failure, or ordering?

**Correctness**

Which rule or invariant prevents an invalid execution, or which missing constraint allowed one?

## 21. Non-Goals

The VOUCHA Debugger is not intended to replace a general-purpose programming-language debugger.

It should not attempt to provide:

- General instruction-level debugging.
- Arbitrary memory inspection.
- Unrestricted modification of execution state.
- Uncontrolled execution of external effects during replay.
- Interactive suspension of production transactions.
- A separate workflow interpretation layer.
- A second state-machine execution semantics.
- A general-purpose database administration interface.

Existing language debuggers remain useful for debugging deterministic operation implementations.

The VOUCHA Debugger focuses on how those implementations participate in hierarchical transactional execution.

## 22. Long-Term Vision

The VOUCHA Debugger should eventually become an environment in which a developer can explore both the recorded past and possible futures of a hierarchical execution.

A developer should be able to select any checkpoint and ask:

- Why did this happen?
- What other transitions were possible?
- Which conditions ruled them out?
- What would happen if the next external event were different?
- Could another ordering cause an invariant violation?
- Would the same deterministic decision be produced again?

This turns debugging from passive log inspection into systematic exploration of executable state-machine semantics.

The ability to understand an execution should be an intrinsic property of the execution model, not an afterthought.

## 23. Final Product Definition

> **The VOUCHA Debugger is an execution-semantic debugger for transactional hierarchical state machines. It enables developers to inspect, explain, replay, verify, and explore state-machine executions through their committed transitions, hierarchical constraints, durable effects, and deterministic decisions.**

Its defining principle is:

**Every execution should be understandable, every transition explainable, and every deterministic decision reproducible.**

This directly expresses the broader promise of VOUCHA:

*Execution you can vouch for.*
