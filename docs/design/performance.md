# Performance tests: finding the platform's bottlenecks

Design, 2026-10-31. Status: the instrumentation, S1, S1b and S2 implemented the same day
(`dev/voucha/perf.clj`); first findings in section 8.

## 1. Purpose

The benchmark gate (`dev/voucha/bench.clj`, test plan T6) answers one question: did a change
make the platform grossly slower. Its numbers say something else too: a single worker settles
about 36 events per second end to end, and drains a backlog at 15 cold, on an embedded
PostgreSQL. For a runtime whose unit of work is one row update under one transaction, that is
two orders of magnitude below what the database can do, so the time is going somewhere the gate
does not see. This design is the set of tests that says where: each isolates one suspected cost
and varies one parameter, so a bottleneck shows as the parameter whose growth the cost follows.
These are measurements, not gates; what they find becomes work in the kernel, and the gate then
keeps it.

## 2. What one event costs today

Read from the code, to know what to measure. Processing one event is two transactions: the
claim (`event/claim-pending`, one row, `FOR UPDATE SKIP LOCKED` behind a correlated `NOT
EXISTS` that enforces per-node order), then the kernel transaction: lock the event row, fetch
the tree, fetch the artifact (cached since 2026-10-25), `SELECT now()`, resolve the target node,
load and lock the ancestor chain root first (one query for the chain, one lock statement per
ancestor named by a constraint, the parent always), count outstanding effects when a constraint
asks, run the plan, update the node under its optimistic lock, insert each child, each effect
and each emitted event, fold counter deltas into the parent, write the transition checkpoint,
write the telemetry outbox row, mark the event. Ten to twenty statements, each a round trip.
`drain!` claims one event per pass, so a backlog is paid one claim transaction per event. The
dispatcher ticks every 200 ms and runs five scans per tick (stranded, ready, two timeout
tables, outbox), each a `SKIP LOCKED` claim. The worker loops sleep between passes.

Suspects, in the order the code suggests: round trips per event; the claim query's correlated
subquery against the whole pending set; the parent's `FOR UPDATE` serialising siblings under
fan-out; polling intervals as a latency floor; the JSONB rewrite of `local_data` on every
transition; and JIT warm-up, which the budgets file already names (15 events per second cold,
50 warm).

## 3. Instrumentation

Three things the tests need that the code lacks, all small:

- **Statement accounting in `voucha.db`.** A dynamic var holding an atom; when bound, every
  `execute!` records the statement's first keyword (SELECT, UPDATE, INSERT, ...), the table it
  names, and its wall time. A transaction's count and time per class is then one `deref`. Off
  when unbound, so the kernel pays nothing in production.
- **Lock waits.** PostgreSQL's `log_lock_waits` with `deadlock_timeout` at 10 ms makes every
  wait longer than that a log line with the waiting and holding transactions; the embedded
  database can be started with both. A sampler thread reading `pg_stat_activity` every 20 ms
  during a scenario gives the share of time workers spend in `Lock` waits versus running.
- **Event latency from the rows.** `event_log` has `received_at`; the transition checkpoint
  has its time. Their difference per event is the latency distribution, p50 and p99, without a
  clock in the test.

`pg_stat_statements` would give per-statement totals for free, but the embedded binary does
not ship it; the accounting above is the substitute and is portable to a real server.

## 4. The scenarios

Each is a function in `dev/voucha/perf.clj`, run on demand with `clojure -X:dev
voucha.perf/run! :scenario <name>` against the embedded database, after the same warm-up the
gate uses. Each varies one parameter over a short series and reports the cost per unit and
the derived figure that names the bottleneck. Sizes are the smallest that make the trend
visible; a run of all scenarios should fit in half an hour.

| Scenario | Varies | Measures | Bottleneck shows as |
|---|---|---|---|
| **S1 Event anatomy** | nothing: one transaction's worth of SEPA events, every transition kind | statements per event by class and table, ms per statement class | the class that dominates; round trips above ten per event |
| **S2 Claim cost** | pending events: 10³, 10⁴, 10⁵, all for distinct nodes | ms per claim, with and without the pending-order index | claim time growing with the backlog (the correlated subquery) |
| **S3 Fan-out contention** | workers 1, 2, 4, 8 on one batch of 200 transactions | events per second, lock-wait share, parent lock hold time | throughput flat or falling past two workers; lock waits above a third of worker time |
| **S4 Width scaling** | workers 1, 2, 4, 8 on 8 independent batches | events per second, scaling efficiency (speedup over workers) | efficiency under 0.7 with no shared row, which means the claim or the pool, not the data |
| **S5 Depth** | tree depth 2 to 6 (the SEPA profile with a synthetic deeper type chain) | ms per event, statements per event | cost growing per level beyond the one chain query plus one lock per named ancestor |
| **S6 Dispatcher tick** | live effects 0, 10², 10³, 10⁴; poll interval 200, 50, 10 ms | ms per tick, effects dispatched per second, event-to-dispatch latency | tick cost growing with the live set; latency floor equal to the interval |
| **S7 Data size** | `local_data` of 1, 10², 10³ lines on the order example | ms per transition, bytes written per transition | linear cost in the document size, the JSONB rewrite |
| **S8 Artifact size** | a generated profile of 10, 10², 10³ transitions | ms per event, artifact fetch and decode time | per-event cost growing with the artifact: the cache miss or the decode |
| **S9 Warm-up** | the throughput scenario run three times in one JVM | events per second per run | the cold-to-warm ratio; how many events the JIT needs |
| **S10 Backlog recovery** | 10⁵ queued events, workers started after | time to drain, oldest-event age over time | starvation of old trees; drain rate below the warm throughput |

S1 is the one to run first: its table of statements per event is the map the others refine.
S3 and S4 together separate contention on data (S3) from contention on the mechanism (S4).

## 5. The report

`tmp/perf/<date>/<scenario>.md`, one table per series, plus the raw samples as EDN beside it.
Each report ends with one line per suspect: confirmed, not a factor, or not tested here, with
the number that decided it. A finding that reaches outside this repository, an embedded
PostgreSQL limit or a JDBC driver behaviour, is also a brain observation.

The bottleneck criteria, fixed in advance so the reports do not argue:

- a cost that grows faster than its parameter (claim versus backlog, tick versus live effects);
- more than ten round trips per event, or any statement class above a third of event time;
- scaling efficiency under 0.7 where no row is shared, or under 0.4 where one is;
- a latency p99 above three times the poll interval;
- a warm-to-cold ratio above 2, which says the cold number is the JIT, not the platform.

## 6. What the findings would lead to

Not part of this design, listed so the measurements are read with the remedies in mind:
fewer round trips per event by batching the inserts and folding the checkpoint, the outbox
row and the mark into one statement; claiming a batch of eligible events per pass instead of
one; the pending-order guard kept in the index rather than the correlated subquery; `LISTEN`
and `NOTIFY` in place of the sleeps; a smaller dispatcher tick that scans only the tables with
work. Each is a change to the kernel or the dispatcher and keeps the one-event, one-transaction
rule and the locking order of design 54; none is justified before S1 to S4 have run.

## 7. Implementation order

1. The statement accounting in `voucha.db` and the latency query, with a test that a known
   transition produces the expected statement classes.
2. S1 and S2, since they need no concurrency and their reports shape the rest.
3. The sampler and the lock-wait logging; S3 and S4.
4. S5 to S10.
5. Budgets for the new figures that prove stable, into `budgets.edn`, so the gate keeps what
   the measurements won.

## 8. Findings so far

**The harness, not the kernel.** S1b, the transaction anatomy, put 4 ms of a 5.3 ms
transaction outside its statements, and the pieces timed alone put 3.2 ms in the pool checkout
and return. The benchmark harness and the test fixture took their datasource straight from the
embedded PostgreSQL, which opens a connection per request; production goes through the Hikari
pool. Behind the pool a checkout costs 0.02 ms, and the gate's scenarios moved from 37 to 107
events per second end to end, 36 to 132 under fan-out, and 15 to 267 draining a backlog. The
2026-10-25 baselines measured connection setup, two per event. The fixture, the dev server and
the scaffold's generated test are behind the pool now, and the budgets are reset.

**Event anatomy, behind the pool (S1).** 16.2 statements per event, 63% of elapsed time in
statements, latency p50 52 ms and p99 117 ms over a small file settled in-process (the latency
includes the driver's own pauses). No statement class stands out: reads of `state_node` 20%,
of `event_log` 18%, the ancestor chain 12%, each under half a millisecond. The cost is the
count of round trips, not any one of them, which is the first remedy of section 6.

**Claim cost (S2).** Under a millisecond at 10³, 10⁴ and 10⁵ pending events for distinct
nodes, with or without the pending-order index; the planner takes an incremental sort over the
status index either way. The correlated subquery is not a factor for a spread backlog. The
case the index was made for, a backlog aimed at one node, is the T6 backlog scenario and is
not re-measured here.

**The round trips, one by one (S1 behind the pool).** Per event, with the kernel's own cost
in parentheses where the statement answers a question the transaction already has:

| per event | statement | where, and whether it has to be a round trip |
|---|---|---|
| 1.07 | claim: `event_log` with the per-node order probe, `SKIP LOCKED` | `drain!`, its own transaction, released at once and taken again below |
| 1.00 | `event_log ... FOR UPDATE` by id | the kernel transaction's first statement, re-locking what the claim just released |
| 1.04 | the tree row | per event; the tree's artifact is cached, the row is not |
| 1.00 | `SELECT now()` | one clock reading; could ride on the event lock |
| 2.23 | `state_node` by id | the target (resolve-target), then again in `fire-auto!`, and children |
| 1.41 | the recursive ancestor chain | load-context, from the target up; the target itself was just read |
| 0.95 | the parent `FOR SHARE` | load-context, a second read of a row the chain returned |
| 1.23 | `UPDATE state_node` | the node, and the parent's counters |
| 1.23 | checkpoint insert | one per transition, the parent's aggregation included |
| 0.99 | emitted events insert | one statement per event emitted |
| 0.88 | `UPDATE timeout_schedule` | `cancel-for-node!` on every transition, whether or not a timeout exists |
| 1.00 | mark the event processed | the last statement |
| 0.23 each | effect insert, outbox insert and update, attempt insert, parent `FOR UPDATE` | per effect, and per counter fold |

Sixteen statements, of which about six answer nothing new: the second lock of the event, the
clock, the tree row, the second read of the target, the parent re-read after the chain, and
the timeout cancel where the definition says the state has no timeout. The claim being a
separate transaction costs a transaction's fixed 1.25 ms as well. Folding the claim into the
kernel transaction (claim one eligible event `FOR UPDATE SKIP LOCKED` and process it under
that lock; a failure still rolls back one event's work and records the failure apart) and the
five redundant reads into their neighbours takes an event from 16 round trips and two
transactions to about 10 and one, keeping the one-event, one-transaction rule and the
root-first locking order of design 54. On this host, at a third of a millisecond a round trip,
that is a quarter of the event's cost; over a network link it is most of it. That is the
first change to make, measured by S1 before and after.

**After the fold (S1, same day).** The claim is the kernel transaction's first statement and
carries the tree's artifact and the clock; the auto decisions read the rows the transaction
wrote instead of reading them back. The timeout cancel on leaving a state stays unconditional:
its contract is about whatever armed a timeout, not only the artifact's timed transitions,
and a test that arms one directly showed the skip would have left it to fire. About 12
statements per event, from 16.2; the small file settles in 816 ms,
from 1089; latency p50 41 ms and p99 78 ms, from 52 and 117. The gate's throughput scenario
went from 107 to 228 events per second, fan-out from 132 to 153, the backlog drain stayed at
about 260, which says the drain is now bound by something other than round trips, the next
thing to look at. The two reads that remain redundant, the target read before the chain and
the parent re-read after it, are kept: the chain is read without locks and the lock must
re-read the row as it stands, root first, which design 54 requires.

**The backlog drain was quadratic (S2 for one node, the same day).** With the backlog aimed at
one node, the claim cost 3 ms at 100 pending events, 25 at 1,000 and 113 at 5,000: linear per
claim, quadratic to drain. The analysed plan said why. Ordered by the status index, which
lacks the event id, the planner added an incremental sort on the event id and needed a second
eligible row to close the sort group; but only one pending event per node is eligible, so the
anti-join probed every candidate, 5,001 index probes per claim, before the first row came out.
An index in the claim's full order, `(status, received_at, event_id)`, makes the scan the
order and the limit stops at the first eligible row: 0.9 ms at 5,000 pending, the drain from
148 to 678 events per second in the scenario and from 262 to 772 in the gate, fan-out from
153 to 205. The oldest pending event in the table is always eligible, so a claim is one
probe; a worker skipping an event another holds pays a probe per candidate it passes over,
which S4 will measure.

**The writes as one call (S1, the same day).** The persist step became
`voucha.commit_transition` (docs/design/kernel-procedures.md): the node, the children, the
cancellations, the effects and their outbox rows, the timeout, the events, the parent's
counters, the checkpoints and the processed mark, one round trip taking the computed records
as JSON arrays per table. The claim became `voucha.claim_event`. 7.3 statements per event,
from 12.1; the small file settles in 757 ms, from 860; latency p50 40 ms and p99 61 ms, from
48 and 78. The call costs 0.8 ms for what was six statements at about 0.3 ms each, so the fold
saved the round trips and not the work, which is what was expected. One thing learned on the
way: a SQL-language function that cannot be inlined, and `FOR UPDATE` forbids inlining, is
planned on every call, and the claim as such a function cost twice the direct query; as a
PL/pgSQL function its plan is cached and it costs what the query did. The reads are now the
majority of the statements, the target and its ancestor chain above all, and are the next
thing to fold.

**Every access as a function (S1, the same day).** With the reads and the single-row writes
also behind PL/pgSQL functions (kernel-procedures.md §2), the statement count and the cost
per statement are unchanged: the ancestor chain 0.40 ms as a function against 0.39 as a
query, the node read 0.32 against 0.30, the lock 0.34 against 0.30; 7.3 calls per event,
p50 40 ms. A PL/pgSQL function's plan is cached per session, so a read through one costs the
query plus a few microseconds of call overhead, which the pool's long-lived sessions amortise.

Not tested yet: contention (S3, S4), depth, the dispatcher tick, data and artifact size,
warm-up, backlog recovery.

