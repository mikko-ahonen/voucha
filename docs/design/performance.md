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

Not tested yet: contention (S3, S4), depth, the dispatcher tick, data and artifact size,
warm-up, backlog recovery.

