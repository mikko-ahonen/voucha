# SDK Guide

Write a process in Clojure or Java. Either way you produce the same artifact, and the kernel cannot
tell which you used.

## The rule

A transition handler receives context and an event, and returns a **plan**. A plan says what should
happen. It never makes it happen.

```clojure
(defn submit [ctx event]
  (-> (plan/plan)
      (plan/state "SUBMISSION_PENDING")
      (plan/call "mainframe.submitBatch" {:batch-id (get-in ctx [:node :node-id])})
      (plan/await* "MainframeBatchAcknowledged")
      (plan/timeout-after (* 15 60 1000) "MainframeBatchTimedOut")))
```

`plan/call` does not call the mainframe. It creates a durable effect intent that the kernel persists
and a dispatcher executes after the transaction commits.

## Commands

| Command | Meaning |
|---|---|
| `state` | target local state |
| `patch` | mutate runtime-owned node data |
| `emit` | create an internal event |
| `call` | create an external effect intent |
| `store` | create a database/storage effect intent |
| `child` | create a child node |
| `await*` | declare the expected next event |
| `timeout-after` | arm a timeout policy |

## Patches

Patches are s-expressions over a closed vocabulary. Arguments are literals — a function cannot be
smuggled in, because a function cannot be replayed.

```clojure
(plan/patch p
  (list 'assoc-in [:mainframe-request-id] request-id)
  (list 'inc-in   [:retry-count] 1)
  (list 'conj-in  [:errors] {:code "E17"})
  (list 'dissoc-in [:scratch]))
```

## Determinism

A handler may not read a clock, generate a random number, touch a database, call a service, start a
thread, or read the environment. When it needs one of those:

| Instead of | Ask |
|---|---|
| `(Instant/now)` | `(facts/transaction-time (:facts ctx))` |
| `(random-uuid)` | `(facts/next-id (:facts ctx))` |
| a database read | pass it in the event payload, or model a store effect |
| an HTTP call | `plan/call` |

Both facts are derived from values fixed at commit time, so replaying the event reproduces them
exactly. `voucha.lint` reports forbidden constructs; deterministic replay is the authoritative check.

## Reading the hierarchy

Constraints declare what a transition reads, and the kernel loads only that. A handler sees the result:

```clojure
(get-in ctx [:node :local-data :counters :tx-enriched])  ; aggregate counter
(get-in ctx [:parent :local-state])                      ; parent state
```

Counters are maintained by the kernel. Do not increment them yourself.

## Defining a process

A definition is data: node types with their states, terminal states and counters; transitions;
effects; events; routing; chain views. The compiler validates it and emits a content-addressed
artifact.

Compiler errors are specific. A terminal parent state that permits a non-terminal child produces:

```
[terminal-parent-allows-nonterminal-child] Batch.COMPLETED is terminal, but allows
child Transaction state(s) POSTING, which are not terminal.

Either:
  - disallow Batch.COMPLETED while children are POSTING
  - mark POSTING as terminal under this parent state
  - define a cancellation/completion aggregation rule
```

## Java

The Java SDK is an authoring surface over the same core. `@Transition` annotations are read once at
compile time into the same transition specs; `Plan.build()` returns the same data.

```java
@Transition(nodeType = "Batch", from = "ENRICHMENT_STORED", on = "BatchReadyForSubmission",
            to = "SUBMISSION_PENDING",
            effects = {"mainframe.submitBatch"}, await = {"MainframeBatchAcknowledged"})
public IPersistentMap submit(NodeContext ctx, Event event) {
    return ctx.plan()
        .state("SUBMISSION_PENDING")
        .call(Mainframe.submitBatch(ctx.nodeId(), (String) ctx.data("enrichment-ref")))
        .await(MainframeBatchAcknowledged.class)
        .timeoutAfter(Duration.ofMinutes(15), "MainframeBatchTimedOut")
        .build();
}
```

Compile with `clojure -T:build javac`, then scan:

```clojure
(jsdk/scan example.BatchTransitions)  ; => {:transitions [..] :handlers {..}}
```

## Testing

The harness builds a tree in whatever state you need, sends an event, and asserts. It derives parent
counters from the tree you describe, so a test cannot pass against counters the kernel would never
have produced.

```clojure
(-> (h/for-artifact ds definition {:handlers handlers})
    (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                   {:id "B1" :type "Batch" :state "VALIDATING" :parent "F1"}
                   {:id "TX1" :type "Transaction" :state "ENRICHED" :parent "B1"}])
    (h/when-event "TX1" "TransactionReadyForPosting")
    (h/expect-rejected-transition #"parent is VALIDATING, must be one of")
    (h/expect-state "TX1" "ENRICHED"))
```

Fake adapters are scripted, including how they misbehave:

```clojure
(fake/effect-adapter [{:throw "socket timeout after send"}]     ; dispatch outcomes
                     {:outcome :acknowledged :external-request-id "MF-9"})  ; status query
```

For crashing, pausing, blocking, or rewriting a transition or effect at a named seam — and for the
production-side hooks (audit telemetry, effect-request transforms, authorization policy) that ride the
same mechanism — see the **[Testing Guide](testing-guide.md)**.

## Writing an adapter

An adapter reports an outcome; it never touches node state. The outcome decides how far the effect
moves through its lifecycle.

| Return | Meaning | Effect status |
|---|---|---|
| `{:outcome :completed}` | the work is done | `COMPLETED` |
| `{:outcome :acknowledged :external-request-id id}` | accepted, not finished | `ACKNOWLEDGED` |
| `{:outcome :dispatched}` | sent; nothing came back | `DISPATCHED` |
| `{:outcome :failed}` | a definite refusal | `FAILED` |
| *throws* | **unknown** — it may or may not have landed | per uncertainty policy |

That last row is the one to get right. Throw when the request left your process and you cannot say
what happened to it — a socket timeout, a 5xx, a lost connection. Return `:failed` only when the other
side gave you a definite answer. The two are not interchangeable: `:failed` fails the node, while an
unknown outcome is resolved by the effect's declared policy.

For an asynchronous system, deliver the later outcome back through the dispatcher:

```clojure
(dispatcher/deliver-callback! ds {:tree-id tree-id
                                  :correlation-key attempt-id      ; or :external-request-id
                                  :effect-name "ledger.postInstruction"
                                  :outcome :completed
                                  :payload {:posting-id "L1"}})
```

`voucha.example.integrations` has a worked REST service and a message broker with a queue processor
that does exactly this.
