# Choreographed Distributed State Machines

## Idea

A **Choreographed Distributed State Machine (CDSM)** combines choreographic programming with distributed state-machine execution.

The system is specified once as a **global state-transition protocol** describing:

- the participants, or roles;
- the valid global protocol states;
- which participant initiates each transition;
- which messages are exchanged;
- which branches or guards determine the next state.

The global specification is then compiled through **endpoint projection** into one local state machine for each participant.

```text
Global protocol
      |
      | endpoint projection
      v
+-----------+-----------+-----------+
|           |           |           |
v           v           v
Buyer FSM   Shop FSM    Bank FSM
```

## Runtime Model

The global state machine is primarily a **design and verification model**, not necessarily a centralized runtime component.

At runtime, each participant executes and persists its own local state machine and communicates through messages or events.

The effective global state is therefore represented by the combination of:

```text
Global configuration =
    local participant states
    + messages in transit
```

The collective execution of the projected machines realizes the behavior defined by the global protocol.

## Example

```text
Start
  |
  | Buyer -> Shop: Order
  v
Ordered
  |
  | Shop -> Bank: Authorize
  v
Authorizing
  |\
  | \ rejected
  |  \
approved \
  |       v
  v     Failed
 Paid
  |
  | Shop -> Buyer: Receipt
  v
 Done
```

Projection would generate separate machines for Buyer, Shop, and Bank containing only the transitions relevant to each role.

## Desired Properties

The compiler should verify global properties before projection, such as:

- communication compatibility;
- absence of protocol deadlocks;
- valid ordering of transitions;
- branch consistency;
- unreachable or invalid states;
- safety invariants;
- progress or completion properties.

Projection should preserve these guarantees in the generated local machines.

## Important Design Problems

A practical implementation must define semantics for:

- asynchronous message delivery;
- retries and duplicate messages;
- message reordering;
- participant crashes and recovery;
- durable local state;
- timeouts;
- concurrent transitions;
- distributed branch knowledge;
- compensation and rollback;
- changing or unavailable participants.

Branch knowledge is especially important: if one participant makes a decision, every participant whose behavior depends on that decision must eventually learn enough information to choose the correct local transition.

## Possible Programming Model

```text
protocol Purchase(Buyer, Shop, Bank) {

    state Start {
        Buyer -> Shop: Order
        goto Authorizing
    }

    state Authorizing {
        Shop -> Bank: Authorize

        choice at Bank {
            approved ->
                Bank -> Shop: Approved
                goto Paid

            rejected ->
                Bank -> Shop: Rejected
                goto Failed
        }
    }

    state Paid {
        Shop -> Buyer: Receipt
        goto Done
    }
}
```

The compiler would produce durable local machines such as:

```text
Purchase.Buyer
Purchase.Shop
Purchase.Bank
```

## Core Principle

The model can be summarized as:

```text
global state-machine specification
        +
role-aware communication transitions
        +
endpoint projection
        =
coordinated distributed state machines
```

Instead of running one centralized workflow engine, the system **compiles the global workflow into distributed participants whose collective behavior implements that workflow**.

The main conceptual benefit is combining two complementary abstractions:

**State machines describe what states and transitions are valid.**

**Choreographies describe who must communicate with whom to perform those transitions.**

A Choreographed Distributed State Machine therefore specifies **who knows what, who communicates what, and how those communications advance the distributed protocol**.