# Design: Execution interception — testing & cross-cutting concerns

Named points in voucha's execution at which installed code can observe, transform, or (in testing)
crash/pause/block. One installation mechanism serves two needs — fault injection for tests, and
cross-cutting concerns (audit, tracing, authorization) in production — but the *capabilities* are tiered,
because voucha's two invariants bound what a hook may do:

- **Determinism & verifiable replay** (D9, §58): anything that alters a recorded computation must be
  deterministic and versioned into the artifact, or replay breaks.
- **No I/O inside the kernel transaction** (§26, §52): logging, an authorization service call, an audit
  sink — all I/O — must run *after* commit, as effects, never inside the transition.

Arbitrary imperative interceptors would violate both. Sorted by capability, the idea holds.

This complements the existing testing surface. `voucha.harness` builds trees and asserts on outcomes;
`voucha.fake` scripts adapter responses. Neither can reach inside a kernel transaction or pause one
thread mid-flight while another proceeds — which the F1, effect-cancellation, and double-processing tests
this session each hand-rolled with a `promise`/`CountDownLatch`. This facility makes that first-class.

## The core split: *where*, *what*, and *what it may do*

- A **point** is a named seam — "before the handler", "after the external call, before we record it".
  Points are fixed by the architecture; the set is small and enumerable.
- An **action** is what is attached — observe, transform, sleep, block, crash, fail-with.
- A **tier** governs *what an action may do and where it may run* — the safety envelope.

The three fault primitives from the brief (crash-after-N, sleep, block-until-signalled) and the "form
that rewrites input/output" are all actions; before/after-transition and before/after-step are points.

## Capability tiers

| Tier | Actions | Production? | Replay impact | Home |
|---|---|---|---|---|
| **Fault** | `:crash` (throw/kill), `:sleep`, `:block`, `:fail-with`, arbitrary `:transform` | dev/test only | crash leaves no checkpoint (a real crash); a transform that touched recorded data is **tagged** `debug_provenance` | `dev/`, unreachable from the prod classpath |
| **Observe** | `:observe` — pure read; may emit telemetry | yes | none: telemetry is a **post-commit effect**, never in-tx I/O | general-purpose |
| **Decide / Transform** | deterministic pure fn, **hashed into the artifact**, recorded in the read-set | yes, only when pinned | replays by construction (it's part of the pinned computation) | the artifact (D2's "named, versioned guard fns" path) |

The installation surface — the point catalog, the registry, `:match`/`:after-n` scoping — is shared
across all three. Only the capability differs.

### Execution zones (why a capability is allowed where it is)

The determinism and I/O constraints are not per-tier rules to memorise — they fall out of *where* a
point sits:

- **Deterministic zone** — the kernel transition points, inside the DB transaction. No I/O; anything
  that alters a recorded computation must be deterministic and artifact-pinned. Decide/Transform here
  are pinned.
- **I/O zone** — everything outside the transaction: ingress (event submission), the dispatcher, the
  loop. I/O and non-determinism are permitted, because results that re-enter the machine do so as events
  or effects, which already live outside replay.

Every design rule below is a consequence of which zone a point is in. The two authorization levels are
simply auth placed on each side of this line.

## Point catalog

Every point is a single `(intercept/hit! :point ctx)` call at an existing seam. voucha makes this clean:
all state change funnels through `persist-plan!`, all I/O through adapters, so points are few and local.

### Ingress points — the I/O zone, before the kernel (`kernel/submit-event!`, admin API)

| Point | Sits at | Primary use |
|---|---|---|
| `:event/before-submit` | before the event is persisted | **Level-1 edge auth: authenticate, resolve claims, reject or annotate** |

### Transition points — inside the kernel transaction (`kernel/process-event!`)

| Point | Sits at | Primary use |
|---|---|---|
| `:transition/routed` | after target node resolved | observe/force misrouting |
| `:transition/context-loaded` | after `load-context` (ancestors locked) | **block → the F1 parent-move race** |
| `:transition/constraints-checked` | after `constraint/evaluate-all` | **Decide: authorization/policy**; or force a verdict (test) |
| `:transition/before-handler` | before the deterministic handler | **before-transition: transform `(ctx,event)`** |
| `:transition/after-handler` | after the handler returns a plan | **after-transition: transform the plan** |
| `:transition/before-commit` | last statement before commit | **crash → atomicity/rollback**; **Observe: audit the committed intent** |

### Effect points — outside the transaction (`dispatcher`). This is the "step".

"Step" resolved to the **effect lifecycle stage** — the executable unit between transitions, and where
I/O crosses the boundary, so where before/after-with-transform is most useful. (Chain-view steps are
read-only projections and cannot host mutating hooks; `runtime/step!` turns are a test-loop convenience.)

| Point | Sits at | Primary use |
|---|---|---|
| `:effect/before-dispatch` | before the adapter call | **before-step: transform request; inject fault** |
| `:effect/after-call` | adapter returned, before `apply-outcome!` commits | **crash → "sent but not recorded" (the uncertainty-policy seam, D8)** |
| `:effect/before-apply` | before the outcome is written | **after-step: transform the outcome** |
| `:store/before-write` / `:store/after-write` | store-effect analogues | store-effect faults/observation |

### Scheduler & loop points

| Point | Sits at | Primary use |
|---|---|---|
| `:event/claimed` | between `claim-pending` and `process-event!` | **the double-processing race seam** |
| `:timeout/before-fire` | before a due timeout becomes an event | timeout ordering |
| `:outbox/before-drain` | before the outbox is marked dispatched | crash-after-commit-before-outbox |
| `:worker/tick` | each worker loop iteration | pace or stall a worker |

## How production cross-cutting concerns map

- **Audit / logging / tracing / metrics** → **Observe** tier. A hook at `:transition/before-commit` (or
  any point) that emits a structured event. It does no in-transaction I/O: the event rides the outbox and
  is dispatched after commit, exactly like an effect. This is the genuinely general-purpose, always-on,
  production-safe use — and it composes with the existing metrics and transition log rather than
  replacing them.
- **Authorization / validation / policy** → two levels, split across the determinism boundary. See
  *Authorization* below; it is the worked example of the whole facility.
- **Anything non-deterministic, or that needs I/O in the transition** → not a hook. It is an effect or a
  precondition. The interceptor surface does not create an exception to §52.

## The determinism boundary (the load-bearing rule)

A `:transform` alters a recorded computation. The rule that keeps replay honest:

- **Production transforms must be Decide-tier**: deterministic, versioned into the artifact, replay-stable
  by construction. If it can't meet that bar, it doesn't run in production.
- **Testing transforms (Fault tier) are dev-only and never silent**: the transition log always records
  what actually ran (non-negotiable for a verifiable system), and any row a debug transform touched is
  tagged `debug_provenance` naming the point and action. An auditor sees "this value was debug-injected",
  never a fabricated-but-plausible log.
- Fault actions that touch only timing/control flow (crash/sleep/block) have no data footprint by
  construction — a crashed transition leaves no checkpoint, which is what a real crash does.

## Authorization: two levels, contrib-delivered

Authorization is the worked example of the model: **no built-ins** — core owns only the mechanism and the
contracts — and backends ship as versioned contrib. It divides across the two zones.

**Level 1 — Edge (authenticate + resolve claims).** Runs at `:event/before-submit`, in the I/O zone.
Validates a token or binds a directory, resolves the actor's claims, and either rejects the event or
**freezes the claims onto it** — extending the `operator_id`/`operator_reason` convention D11 already
records. Non-deterministic and I/O-bound, which is precisely why it must sit here and not in a
transition. Contrib backends: `voucha.contrib.auth.{jwt,oauth2,ldap,mtls}`.

**Level 2 — Transition (enforce policy).** A Decide-tier hook at `:transition/constraints-checked`, in
the deterministic zone. Pure policy over the frozen claims plus tree context — four-eyes /
segregation-of-duties, amount thresholds, role gates. Deterministic, recorded in the read-set,
replay-explainable through `inspect/why-stuck`, and **pinned into the artifact** so the policy that
governed a tree replays with it. Contrib backends: `voucha.contrib.auth.{policy,foureyes}`, compiling
onto the declarative constraint vocabulary (D2's reserved "named, versioned guard fns" path).

The payoff of the split: an authorization *decision* becomes as auditable and replayable as any
hierarchical constraint. "Why was this denied in March?" reconstructs from the recorded event plus the
pinned artifact, because Level 1 froze the inputs and Level 2 was deterministic over them. A live
directory lookup inside a transition would forfeit that — which is the whole reason the levels are two.

**Core owns** (mechanism, never policy): the two contracts — `authenticator: event → claims | reject`
and `policy: (ctx, event) → allow | deny` — the claims-on-event field, and the ingress/Decide points.
Core ships no crypto, no LDAP client, no built-in policy. This is also the concrete driver for the
D12/F8 "profiles, and now backends, as versioned libraries" packaging work.

## Capability gating (replaces "production exclusion")

- **Fault tier** lives in a `dev/` namespace like `voucha.dev`; the production classpath cannot load it.
  At each call site `intercept/hit!` reads one indirection var, `nil` in production → a no-op, one
  identity check. One codebase, no macro-forked builds: the thing you test is the thing that runs.
- **Observe / Decide tiers** are ordinary runtime components, installed through the runtime map, available
  in production. Observe emits post-commit effects; Decide is resolved from the pinned artifact.

## API surface (HTTP from day one)

Same registry, two drivers:

- **In-process (Clojure):** `intercept/install!`, `signal`, `reset!`, `calls` — same-JVM kernel/harness
  tests; wired into the harness as `with-intercept` / `expect-hit`.
- **Over the admin HTTP API (dev mode):** `POST /debug/install`, `POST /debug/signal`,
  `GET /debug/calls` — a language-agnostic network testing API, the network debug mode that inspired
  this. Required for the block/signal primitive across processes: one runtime parks at a point while an
  external driver releases it. In scope for v1.

## Other hooks worth having (answering "any combination")

Beyond the transition/step hooks named, these each catch a distinct bug class and are one call site each:

- `:transition/context-loaded`, `:event/claimed` — the two concurrency seams this session's races lived
  at. Without them, race tests stay hand-rolled.
- `:effect/after-call` — the highest-value fault point: crash between external send and its recording is
  the exact failure the uncertainty-policy machinery (D8) exists to survive.
- `:outbox/before-drain` — separates crash-after-commit from crash-before-commit.
- `:transition/constraints-checked` — force or supply a verdict without constructing the tree state that
  would produce it (test), and the production authorization seam (Decide).

---

## Implementation plan

All four phases are v1. They are a build order, not a priority ranking, and only A is a hard prerequisite
for the rest: **C (the Decide tier) depends on A, not B**, so effect transforms (B) and policy (C) are
independent and may proceed in either order or in parallel. Each phase is runnable and proves itself by
replacing something currently hand-rolled.

**Status** (branch `feature/interception-testing-api`): **all four phases (A–D) complete** (187 tests,
712 assertions, green and stable). Landed —

- The mechanism (`voucha.intercept`), the Fault actions (`dev/voucha.debug`:
  observe/transform/sleep/block/crash), and **every hot-file seam** — transition (context-loaded,
  constraints-checked, before/after-handler, before-commit), ingress (before-submit), event (claimed),
  effect (before-dispatch, after-call, before-apply), timeout/outbox/worker. All no-ops with an empty
  registry.
- The **HTTP driver** (`POST /debug/install|signal|reset`, `GET /debug/hits`), dev-mode only: the
  action builder lives in `dev/voucha.debug` and admin resolves it via `requiring-resolve`, so a
  production classpath cannot install a fault. Declarative actions (block/sleep/crash/observe) with a
  JSON match spec; arbitrary transforms stay in-process (a fn is not JSON).
- The **Level-1 auth mechanism** (`voucha.auth`, core): the `authenticator` contract, `reject!` (with an
  HTTP status), the claims-on-event field (migration `20260715120000`, persisted `actor`/`claims`, raw
  credential never stored), and the admin `Authorization`-header passthrough. No backends — those are
  contrib.

- The **Observe tier** (`voucha.telemetry`, core): an audit observer at `:transition/before-commit`
  enqueues a telemetry row on the transition's own connection — atomic with the transition — and the
  dispatcher's `drain-outbox!` ships it to the runtime's `:telemetry-sink` only after commit. The
  production-safe cross-cutting path for logging/tracing/audit, with no in-transaction external I/O.

- The **effect-transform layer** — production and fault, both on the already-wired effect seams, neither
  needing a bespoke adapter. `voucha.effect` (core, I/O zone) offers `annotate-requests!` and
  `redact-requests!` at `:effect/before-dispatch`: idempotent request rewrites for the everyday
  cross-cutting concerns (trace propagation, PII redaction), scoped by `:match`, with the audit-divergence
  and idempotency-key caveats documented in the namespace. `voucha.debug` (dev) adds `rewrite-outcome!`
  and `fail-effect!` (the `:fail-with` action) at `:effect/before-apply`: outcome fabrication, to exercise
  a completion or failure path without a misbehaving adapter.

Proven: the F1 race via `block!`/`signal` with no hand-rolled latch; a dispatch-time request transform;
Level-1 reject-and-freeze-claims; the HTTP block/signal round-trip parking and releasing a live worker
from outside the process; telemetry emitted atomically with a transition, delivered only after commit,
and rolled back when the transition rolls back; production annotate/redact reaching the wire through the
fake adapter; a fabricated failure driving the owner node down its failure transition though the adapter
succeeded; and a crash at `:effect/after-call` leaving the effect DISPATCHING with the node unmoved — the
"sent but not recorded" fault, injected with no throwing adapter.

- The **Level-2 Decide tier** (`voucha.policy`, core): a version-pinned authorization policy at
  `:transition/constraints-checked`, deciding over the claims Level-1 froze onto the event. A denial is
  recorded on the rejected event; a grant leaves its evidence in the checkpoint read-set; the pinned guard
  version must be registered or the decision fails closed. `inspect/why-stuck` gained an actor-context
  arity that explains a denial through the very guard the kernel runs.

- The **hard-kill/restart drill and replay provenance** (Phase D): a subprocess `Runtime.halt`
  (`debug/kill!` + `voucha.killdrill`) proves a killed runtime resumes from its checkpoint without redoing
  committed work; and any Fault-tier transform that rewrites a transition is stamped into
  `node_transition_log.debug_provenance`, so an injected value can never masquerade as genuine. Documented
  in `docs/testing-guide.md`.

The facility is complete. Remaining follow-ons are contrib backends (JWT/OAuth2/LDAP/mTLS for Level 1,
policy/foureyes for Level 2), delivered as separate versioned libraries against the now-landed contracts.

### Phase A — mechanism, transition points, Fault + Observe tiers, in-process **and** HTTP

- `voucha.intercept` (core: registry, `hit!`, tier gating, `:match`/`:after-n`) + `voucha.debug` (under
  `dev/`: the Fault-tier actions and install helpers, prod-unreachable).
- Actions: `:observe`, `:transform`, `:sleep`, `:block`, `:crash {:throw}`.
- Wire `:transition/before-handler`, `:transition/after-handler`, `:transition/context-loaded`,
  `:transition/before-commit`, `:event/claimed`, and the `:event/before-submit` ingress point.
- Observe tier: a hook that emits a post-commit telemetry effect (proves the production-safe path).
- Level-1 auth *mechanism* (core, not a backend): the `authenticator` contract, the claims-on-event
  field (extending `operator_id`/`operator_reason`), and reject-at-ingress. No crypto in core.
- HTTP: `POST /debug/install`, `POST /debug/signal`, `GET /debug/calls` in `voucha.admin`, dev-mode only.
- Prove it: rewrite `concurrency_test` (F1), the effect-cancel race, and the double-processing race on
  `block`+`signal`, deleting the ad-hoc promises; drive one race from an out-of-process HTTP signal.

Exit: the three race tests pass with zero hand-rolled synchronisation, one driven over HTTP; a
production-shaped audit observer emits an after-commit effect; prod classpath cannot load `voucha.debug`.

### Phase B — effect/step points, transforms, scheduler/loop points ✅

- Effect, timeout, outbox and worker seams: wired in Phase A (all no-ops with an empty registry).
- Production transforms (`voucha.effect`, core): `annotate-requests!` / `redact-requests!` at
  `:effect/before-dispatch`. A `store/*` split proved unnecessary — `:match` on `:effect-kind` scopes a
  before-dispatch/after-call action to store vs external, so one pair of seams covers both.
- Fault actions (`voucha.debug`, dev): `rewrite-outcome!` and `fail-effect!` (`:fail-with`) at
  `:effect/before-apply`.
- Proven (`effect_transform_test`): annotate/redact reach the wire and non-matching transforms don't;
  `fail-effect!` drives the node down its failure path though the adapter succeeded; a crash at
  `:effect/after-call` leaves the effect DISPATCHING and the node unmoved — all with no custom adapter.

Exit met: any effect-seam fault or data rewrite is injectable without a custom adapter.

**Observation surfaced, not fixed (out of Phase B scope):** a crash *between* the adapter call and the
outcome-recording commit leaves the effect in DISPATCHING, and nothing re-claims DISPATCHING —
`claim-dispatchable!` takes CREATED/DISPATCH_FAILED, `claim-reconcilable!` takes DISPATCHED, `claim-timed-out!`
takes DISPATCHED/ACKNOWLEDGED. So a dispatcher that dies mid-dispatch strands the effect until an operator
acts. The node makes no false progress (the guarantee that matters), but auto-recovery of a stranded
DISPATCHING effect is a real gap for Phase D's hard-kill drills.

*Resolved (2026-10-25, test plan T0):* `effect/claim-stranded!` treats `updated_at` as a lease on
DISPATCHING rows; `dispatcher/reclaim-stranded!` records the lost call as an ERROR attempt and hands the
effect to the same uncertainty-policy resolution an adapter throw gets. Oracle invariant I5 detects a
stranded effect; `stranded_effect_test` proves reclaim for all three policies and that a row within its
lease is left alone.

### Phase C — Level-2 Decide tier (deterministic policy in the kernel) ✅

- The `policy` contract (`voucha.policy`, core): a profile *declares* a policy by name, version and
  `:guard`, and attaches it to a transition (`:policies [..]`); an application *registers* the guard fn
  under that name+version. Core ships no policy. The declaration rides in the transition and top-level
  `:policies` map, so it is hashed into the artifact by the existing `content-hash` — no separate hashing
  path was needed. This is D2's "named guard fns" extension, surfaced through the point mechanism.
- The enforcer is one Decide interceptor at `:transition/constraints-checked`. The seam was enriched to
  carry the transition, specs, event and ctx, and its verdict is threaded back into `ok?`/`failures`/`read-set`
  — so a denial merges with the hierarchical verdict and the policy's evidence lands in the checkpoint's
  read-set on a grant. `evaluate-policies` is a pure fn shared by the enforcer and `inspect`, so an
  explanation can never drift from the decision.
- The compiler validates a policy is declared and versioned, and that a transition guards only on declared
  policies (`validate-policies` + a reference check in `validate-transitions`).
- Proven (`policy_test`): an authorized actor passes and the grant's evidence (actor, roles, `allow`) is in
  the transition-log read-set; an unauthorized actor is denied and the rejected event records the reason
  (`inspect/why-stuck` with an actor-context reproduces it via the same guard); a version the artifact
  pins but that is not registered **fails closed** naming the version (the honest version-pinned replay);
  the verdict is a pure function of frozen claims + artifact; an unguarded transition is untouched; and the
  policy declaration changes the artifact id (pinning).

Exit met: a deterministic production authorization rule blocks a transition, is explainable, and replays.

### Contrib backends (layered on the contracts, not core phases)

Separate versioned libraries, delivered once their contract exists — Level 1 after Phase A, Level 2
after Phase C: `voucha.contrib.auth.{jwt,oauth2,ldap,mtls}` (Level 1) and `.{policy,foureyes}`
(Level 2). None touches the kernel; each installs at a point.

### Phase D — hard-crash drills, replay provenance, docs ✅

- The hard-kill drill (`debug/kill!` = `Runtime.halt`, dev): a real JVM subprocess (`voucha.killdrill`)
  connects to the test database, commits one event, then halts mid-transaction while processing the next.
  The parent asserts the committed work survived, the in-flight transaction rolled back, and a fresh
  in-process runtime resumes from the checkpoint and finishes without re-executing the committed work
  (`kill_drill_test`). `Runtime.halt` — not an exception, not `System/exit` — proves the runtime keeps no
  correctness-critical state in memory.
- Replay provenance: `intercept/hit!` records the footprint of any **Fault-tier** interceptor that
  actually *rewrote* the data into a thread-bound collector (`*provenance*`); the kernel binds it around
  `process-event!` and writes it to the new `node_transition_log.debug_provenance` column (migration
  `20260716120000`), surfaced by `inspect/history`. Control-flow faults (crash/sleep/block) and non-Fault
  interceptors leave no mark — a crash writes no checkpoint, a sleep rewrites no value (`provenance_test`).
- Docs: `docs/testing-guide.md` (the whole facility, A–D), a pointer from `docs/sdk-guide.md`, and the
  capability-gating guarantee written up (`dev/` + `requiring-resolve`, one codebase, no forked builds).

Exit met: a killed runtime restarts and completes correctly; a transform-touched checkpoint is honestly
tagged; documented.

## Decisions

All confirmed; **all four phases are v1.**

- Step = effect lifecycle stage.
- Transforms recorded-and-tagged (Fault) or artifact-pinned (Decide).
- HTTP from day one.
- Authorization is two-level — edge auth with I/O at ingress, deterministic policy in the kernel — with
  no built-ins, backends shipped as contrib.
- **Level-2 Decide tier is in v1**, not a later increment. Rationale: (1) the
  `:transition/constraints-checked` seam that enforces policy is also the testing lever that forces a
  verdict, so policy-allowed and policy-blocked branches are drivable deterministically without building
  the state that would produce each — the exhaustive branch coverage a data-integrity system needs; (2)
  it makes the authorization layer itself testable with the replay/fault machinery (a denial must replay
  to the same denial; a maker-checker rule must be unbypassable), which for a product selling verifiable
  integrity is the gap that matters most. Cost accepted: the compiler/artifact-hashing work Level-2
  requires. That work is not sunk — it is the *named, versioned, deterministic, artifact-hashed,
  read-set-recorded computation unit* that the deferred F3 (versioned Operations) also needs, so it is
  built once and reused.
