# Testing Guide

voucha has a first-class facility for interception: named seams in the execution that a test can crash,
pause, block, observe, or rewrite — and that production can use for logging, authorization, and audit.
The full design is `docs/design/testing-api.md`; this is how to use it.

## The one idea

Interception separates **where** (a named point the kernel or dispatcher already passes through) from
**what** (an action installed there). One mechanism, `voucha.intercept`, runs whatever is installed at a
point and threads the data through it. Everything else is an action.

```clojure
(require '[voucha.intercept :as intercept])

(intercept/install! {:point :transition/before-handler
                     :tier  :fault
                     :match (fn [d] (= "B1" (get-in d [:event :target-node-id])))  ; optional scope
                     :on-hit 2                                                      ; optional: only the 2nd hit
                     :action (fn [d] d)})                                           ; data -> data
(intercept/reset!)   ; drop everything — call between tests
```

An action is a function of data to data: a transform returns the rewritten value; a pure side effect
(crash, sleep, observe) returns its input. `hit!` is a no-op — one map lookup — when nothing is
installed, which is the production case, so the seams cost nothing until used.

## Tiers

A tier is what an action is *allowed* to do, bounded by two lines: the deterministic zone (inside the
kernel transaction, no I/O) versus the I/O zone (ingress, dispatcher), and whether an action alters the
recorded computation.

| Tier | What | Where it lives | In production? |
|---|---|---|---|
| **Fault** | crash / sleep / block / hard-kill / rewrite | `dev/voucha/debug.clj` | no — the classpath cannot load it |
| **Observe** | pure read → post-commit telemetry effect | `voucha.telemetry` (core) | yes |
| **Transform** | rewrite an effect *request* at dispatch (I/O zone) | `voucha.effect` (core) | yes |
| **Decide** | deterministic policy, pinned into the artifact | `voucha.policy` (core) | yes |

The tier is metadata on the interceptor; the guarantee is enforced by *where the action lives*. Fault
actions are only reachable from a `dev/` namespace, so a production build cannot install one.

## The points

Ingress (I/O zone, before the kernel):

| Point | When | Typical use |
|---|---|---|
| `:event/before-submit` | before an event is persisted | Level-1 auth: freeze claims onto the event |
| `:event/claimed` | a worker claimed an event to process | concurrency race seam |

Transition (inside the kernel transaction — deterministic, no I/O):

| Point | When | Typical use |
|---|---|---|
| `:transition/context-loaded` | ancestors loaded and locked | hold locks open to make a parent-move race deterministic |
| `:transition/constraints-checked` | after hierarchical constraints | **Decide: authorization**; or force a verdict (test) |
| `:transition/before-handler` | before the handler runs | rewrite the handler's input |
| `:transition/after-handler` | handler returned a plan | rewrite the plan (still validated against the artifact) |
| `:transition/before-commit` | everything written, not yet committed | crash to roll back; Observe enqueues telemetry on the tx connection |

Effect (I/O zone, in the dispatcher — outside the transaction):

| Point | When | Typical use |
|---|---|---|
| `:effect/before-dispatch` | before the request leaves | **Transform: annotate / redact**; or inject a fault |
| `:effect/after-call` | adapter returned, before recording | **crash → "sent but not recorded"** (the uncertainty-policy seam) |
| `:effect/before-apply` | before the outcome is recorded | fabricate an outcome (test) |

Scheduler / loop: `:timeout/before-fire`, `:outbox/before-drain`, `:worker/tick`.

## Fault tier (dev only)

`voucha.debug` builds the fault actions. A test installs them, drives the runtime, and asserts.

```clojure
(require '[voucha.debug :as debug])

(debug/crash!     :transition/before-commit)             ; throw, rolling the transaction back
(debug/crash!     :effect/after-call :on-hit 3)          ; crash on the 3rd hit
(debug/sleep!     :transition/after-handler 50)          ; widen a race window, ms
(debug/observe!   :transition/before-handler)            ; -> atom of every hit's data
(debug/transform! :transition/after-handler f)           ; rewrite the plan with f

;; Deterministic races, no hand-rolled latch:
(debug/block!  :transition/context-loaded :hold)         ; park here until released
(debug/signal  :hold)                                    ; release it (in-process, or over HTTP)

;; Effect faults with no bespoke adapter:
(debug/fail-effect!    :error "mainframe refused")       ; force :failed at :effect/before-apply
(debug/rewrite-outcome (fn [o] (assoc o :outcome :completed)))
```

`crash!` throws (the transaction rolls back like any real crash). `kill!` is different: it is
`Runtime.halt`, only meaningful in a subprocess — see the kill drill below.

## Production tiers

**Observe — audit / telemetry** (`voucha.telemetry`). An observer at `:transition/before-commit` enqueues
a telemetry row on the transition's *own* connection — atomic with the transition — and the dispatcher
ships it to the runtime's `:telemetry-sink` only after commit. Never in-transaction I/O.

```clojure
(telemetry/install-audit!)
;; runtime: {:telemetry-sink (fn [record] ...)}
```

**Transform — effect request rewrites** (`voucha.effect`). Dispatch-time, in the I/O zone, so no artifact
change is needed. Must be idempotent, and they change the wire, not `effect_instance`'s recorded request.

```clojure
(effect/annotate-requests! {:trace-id trace} :match #(= "external" (:effect-kind %)))
(effect/redact-requests!   [:ssn :pan])
```

**Decide — authorization policy** (`voucha.policy`). Deterministic, pinned into the artifact, over the
claims Level-1 froze onto the event. A profile declares the policy; the application registers the guard.

```clojure
;; in the profile definition:
:policies {"approver-only" {:version "v1" :guard "actor-in-role" :params {:role "approver"}}}
;; on a transition:  :policies ["approver-only"]

;; at runtime:
(policy/register! "actor-in-role" "v1"
  (fn [{:keys [event params]}]
    (if (contains? (set (:roles (:claims event))) (:role params))
      {:ok? true  :read-set {:actor (:actor event)}}
      {:ok? false :reason (str (:actor event) " lacks role " (:role params))})))
(policy/install-enforcer!)
```

A denial is recorded on the rejected event; a grant leaves its evidence in the checkpoint read-set. If
the pinned guard version is not registered, the decision **fails closed** — a version-pinned replay is
honest rather than silently running whatever guard is loaded. `inspect/why-stuck` takes an optional
actor-context and explains a denial through the very guard the kernel runs.

## Authorization, two levels

The determinism boundary is the reason there are two:

- **Level 1 — edge** (`voucha.auth`, `:event/before-submit`, I/O zone): authenticate a token or bind a
  directory, resolve the actor's claims, and freeze them onto the event. Non-deterministic, so it must
  sit here, not in a transition. Backends (JWT, OAuth2, LDAP, mTLS) are contrib.
- **Level 2 — transition** (`voucha.policy`, `:transition/constraints-checked`, deterministic zone): pure
  policy over the frozen claims. Because Level 1 froze the inputs and Level 2 is deterministic over them,
  an authorization *verdict* replays like any hierarchical constraint.

## Provenance: a Fault transform is never silent

The transition log always records what actually ran. When a dev-only Fault-tier transform rewrites a
transition's input or plan, the committed checkpoint is tagged `debug_provenance` naming the seam:

```clojure
(:debug-provenance (last (inspect/history conn tree-id node-id)))
;; => [{:point "transition/before-handler" :interceptor "icept/G__1234"}]
```

Control-flow faults (crash/sleep/block) and non-Fault interceptors leave no mark — a crash writes no
checkpoint at all, and a sleep alters no recorded value. An auditor replaying the log can always tell an
injected value from a genuine one.

## Capability gating

One codebase, no forked builds. `intercept/hit!` is always compiled into the kernel; the Fault *actions*
live under `dev/`, which the production classpath does not include. The admin HTTP installer resolves the
dev namespace through `requiring-resolve`, so on a production classpath it simply is not there. The thing
you test is the thing that runs.

## HTTP API (dev mode)

Same registry, a network driver — the language-agnostic debug mode, and the only way to run the
block/signal primitive across processes (one runtime parks at a point while an external driver releases
it).

```
POST /debug/install   {"point": "...", "action": "block|sleep|crash|observe", ...}
POST /debug/signal    {"sig": "..."}
POST /debug/reset
GET  /debug/hits
```

Declarative actions only (block/sleep/crash/observe) with a JSON match spec; an arbitrary transform is a
function and stays in-process.

## The kill / restart drill

The strongest crash a test can stage is a `Runtime.halt` in a subprocess: no shutdown hooks, no
`finally`, no in-process exception a fresh thread could paper over. It proves the runtime keeps no
correctness-critical state in memory.

`voucha.killdrill` (dev) connects to the test's database, commits one event, then arms `debug/kill!` at
`:transition/before-commit` and drives a second event into it — the JVM dies mid-transaction and the
server rolls that transaction back. The parent then asserts the committed work survived, the in-flight
work rolled back, and a fresh runtime resumes from the checkpoint without re-executing anything. See
`tests/voucha/kill_drill_test.clj`.
```clojure
(kernel/drain! ds rt)                          ; commit event 1
(debug/kill! :transition/before-commit)        ; arm the hard kill
;; submit event 2 and drain -> the JVM halts mid-transaction
;; restart: (kernel/drain! ds rt) resumes and completes; event 1 is never redone
```
