# The WordPress broker on PostgreSQL: implementation plan

*30 November 2026. Assumes PostgreSQL as the site's database, which is the form in which the broker has its
full mechanism: a row-level backstop and a role per participant, neither of which MariaDB can express
(section 8.3 of `wordpress.md`). The stages, the measurements they rest on, and the gate each must pass are
below. Everything measured is in `wordpress-feasibility-results.md`; nothing here repeats a number without
its conditions.*

## What is being built, and where each piece runs

Seven components. The request path is PHP without exception; the JVM appears only in a worker beside the
fleet.

1. **The drop-in** (`wp-content/db.php`, PHP). Attribution, the policy check, the transaction protocol, the
   request span, the statement capture and the cache rules. Measured cost: 12 µs per query for the stack
   walk, page time within noise (E2).
2. **The driver** (PHP). MySQL to PostgreSQL from the parse tree, a sibling of WordPress's MySQL-on-SQLite.
   The largest component and the one on the critical path.
3. **The schema translator** (PHP or script). The site's MySQL schema to PostgreSQL, plus enough
   `information_schema` emulation for WordPress's own schema updater, which parses `SHOW COLUMNS` output.
4. **The policy toolchain** (PHP and scripts). Capture, propose, operator approval, enforce; the policy is a
   file, auditable without running the site.
5. **The database-side backstop** (SQL). A role per participant, `SET LOCAL ROLE` per statement inside the
   one shared transaction, and row-level security policies for the control rows.
6. **The kernel bridge** (one WordPress plugin plus SQL). Intents recorded in the site's transaction through
   the kernel's SQL interface; the voucha runtime dispatches after the commit. No kernel change needed (E8).
7. **Operation** (WP-CLI and host integration). Learning and enforcing modes, the refusal log, the residue
   report, and the host's switch.

## Stages, each with its gate

A stage is not done until its gate passes. The gates reuse the harnesses that exist.

### S1. The driver's core: parse tree to PostgreSQL

Fork the translation structure of MySQL-on-SQLite, keep its lexer and parser unchanged, and replace the
emission. The nine emulation rules are already verified against data (driver increment 1) and become tree
rewrites rather than text rewrites. The residue named by #3 is the work: `DISTINCT` with an `ORDER BY`
expression outside the select list, `GROUP BY` not grouped by a key, `CASE` with mixed types, and the MySQL
function set beginning with `FORMAT`.

*Gate.* Every shape of the captured corpora translates and agrees row for row: 317 shapes from the wide
capture and 373 from the 27-plugin bed, against a PostgreSQL copy with row parity. The parser already takes
all of them, so a failure here is a generator failure, not a parse failure.

### S2. The schema translator and the information schema

Type mapping, identifier case folding, the zero-date rewrite, and the four-byte-safe path for serialised PHP
objects that carry NUL bytes, which PostgreSQL's text type refuses. Then enough of MySQL's
`information_schema`, `SHOW COLUMNS` and `SHOW CREATE TABLE` that WordPress's schema updater and the plugins
that install their own tables work unchanged.

*Gate.* A site loads with row parity on every table; WordPress's own schema upgrade runs clean; the plugins
of the 27-plugin bed install their tables, which is where the bed found a `CREATE TABLE` the capture had
mangled and the real statement must be re-checked.

### S3. The drop-in on PostgreSQL

Point the existing drop-in at the driver. The transaction protocol's eight rules and the request span already
hold a checkout whole against a plugin that commits, opens, alters or throws inside it (E4). On PostgreSQL
the DDL rule relaxes, because PostgreSQL's DDL is transactional, so a plugin creating a table inside a span
no longer has to be refused.

*Gate.* The traffic oracle passes with nothing wrongly refused, the hostile-plugin cases behave as in E4, and
`utf8mb4` on the application side maps to `UTF8` end to end, the connection charset being the silent
corruption the harder bed found.

### S4. The policy and the database backstop together

The policy file keeps the table grants, the row scopes and the control grants. On PostgreSQL the same policy
compiles down: a role per participant for the table grants, and a row-level security policy for each control
row, the capability keys and the control option names. The drop-in issues `SET LOCAL ROLE` for each
participant's statements inside the shared transaction and resets at the statement's end.

*Gate.* The mediation property holds with the database enforcing it, not only the broker: with the drop-in
bypassed, a connection using the site's credentials still cannot write a control row. That is the test
MariaDB cannot pass at all, and it is the reason this stage waits for PostgreSQL. The model of E9 is extended
with the database as a second enforcer and rechecked.

### S5. The migration engine

Per site: capture, normalise to shapes, classify, replay against a copy, a verdict per shape, a residue list,
and a cut-over. The loop exists; what S5 adds is the operator's workflow and the resume, so a site can be
migrated in stages and rolled back to MariaDB until the cut-over.

*Gate.* A site migrates end to end with an empty residue, or a residue the operator accepts, and the coverage
figure is reported as the share of a day's statements hitting a verdicted shape.

### S6. The bridge and the processes

Intents recorded in the span, the voucha runtime dispatching after the commit, outcomes returned as events.
Then the first definitions: the order, and scheduled work replacing the page-load cron.

*Gate.* A payment call that times out under test leaves one intent, one outcome record and one charge, and
the site's write and the intent are atomic across a kill at either side of the commit (E8's result, now in
the request path).

### S7. Operation and the host

Learning mode by default, the grant proposal, the switch to enforcing, the refusal log, and the WP-CLI
surface. The host turns it on per site with no action by the owner.

*Gate.* A host switches a site to enforcing with proposed grants and the site serves with nothing refused;
the acceptance criteria of `wordpress.md` section 12 pass.

## What the stages found (30 November 2026)

All seven stages are built. The evidence is in `wordpress-feasibility-results.md`; this is the status.

| Stage | State | What its gate showed |
|---|---|---|
| S1 driver core | built | 88 to 93 percent of the 232 SELECT shapes return identical rows across the day's runs, 10 of them fail; the figure moves as rules take statements out of the error column |
| S2 schema and data | gate passed | 151 of 151 tables load with 24,292 rows on each side; `SHOW`, `DESCRIBE` and `information_schema.TABLES` answered from the catalogue |
| S3 drop-in on PostgreSQL | gate passed | the oracle passes as it does on MariaDB, 39 requests and one order; 50 spans opened and 50 committed; nothing untranslated; the span costs 1.2 percent at the median |
| S4 policy and database backstop | gate passed | ten roles, row-level security on the three control tables; a control write refused loudly or silently and in no case taking effect |
| S5 migration engine | gate passed | the site migrates end to end: 96.8 percent of statements hit a verdicted shape, 151 tables with equal rows, the cut-over refused until the residue was accepted, and the rollback serves |
| S6 bridge and processes | gate passed | the site's write and the intent commit together or not at all across a kill on either side; a payment whose answer is lost leaves one charge, resolved by the declared policy |
| S7 operation | gate passed | the host switches the site to enforcing with proposed grants and the oracle passes with nothing refused |

The broker is one class behind both drivers, so the rules are the same rules on either database; the single
rule that genuinely differs is a method a driver overrides.

A third tool came out of it, and it is the one worth keeping: `wp/s3/diffrequest.py` replays every
statement of a traced request against MariaDB and reports the ones whose row count differs. An error count
cannot see a statement that succeeds with the wrong answer, and the first thing this found was three tables
that were empty on PostgreSQL because MariaDB's dump writes a binary column's bytes as themselves and
`COPY` wants hex.

Three findings changed the plan rather than filling it in.

A statement that fails inside the request span aborts a PostgreSQL transaction, where MySQL leaves it
usable, so each statement inside the span runs behind a re-used savepoint. That in turn settles a question
the protocol left open: a failed statement need not end the span where the driver can undo it, and
WordPress needs that rather than merely benefiting from it, because a plugin issues a statement it expects
to fail on nearly every request.

The escaping has to be MySQL's, not PostgreSQL's, because the statement is read by MySQL's lexer before it
is translated. PostgreSQL's escaper leaves a backslash alone, the lexer then eats it, and every value
holding a backslash is silently corrupted: serialised objects lose the markers around their private
property names, and JSON loses its escapes.

A plugin that uses `wpdb`'s connection handle instead of `wpdb` cannot be served at all; one of the bed's
27 does, on every admin page load.

## What the customer change means for these stages (30 November 2026)

The customer is the small shop that maintains other people's sites, not the host, and the first product is
the broker on MySQL with no migration. The seven stages were ordered for a host with root. Two consequences
for the work already built.

The broker reads sixteen environment variables, and that is fine after the cut-over, because the stack the
site lands on is the one the migration specifies. It is not fine for the two things that run before it: the
audit, which is read-only and already needs nothing, and the capture, which needs a drop-in in a stranger's
installation where the pool's environment is not ours to set. So the configuration needs a second source,
a file beside the drop-in or a constant in `wp-config.php`, for the learning phase alone. The environment
stays the way the target is configured.

S1 to S3 and S5 are the migration, which is the second product. They stay built and stay gated, and they
stop being the critical path. The critical path is S4 and S7 on MySQL: the policy, the refusals, the grant
proposal and the operator's surface, on the database the client site already has. S6's bridge follows the
migration rather than preceding it, since an intent has nowhere useful to go until the runtime is beside
the site.

## What is measured and what is believed (30 November 2026)

Every number in these documents comes from one test bed that we assembled ourselves. That is worth stating
plainly, because a day of work produced a stack of documents that read like a product.

**Measured, on that bed.** A WordPress site with 27 plugins serves every page from PostgreSQL through the
driver, and the traffic oracle passes as it does on MariaDB: 39 requests, no failures, one order. Fifty
request spans opened and fifty committed. 151 of 151 tables load with equal row counts. The policy
compiles into PostgreSQL roles and row-level security, and a control write is refused. The migration engine
runs capture to cut-over and refuses the cut-over until the residue is accepted, with 96.8 percent of
statements hitting a verdicted shape. A site write and an intent commit together or not at all across a
kill on either side, and a payment whose answer is lost leaves one charge. Learning mode to enforcing mode
with nothing refused. The hook policy governs 161 hooks and refuses a declined registration for 230
microseconds a request. The request span costs 1.2 percent of page time.

**Believed, not proven.** All of it is one site. We built that site, a day ago, with current plugin
versions, clean data and 24,292 rows, served one request at a time by PHP's built-in server on an idle
machine. A real target is a site nobody has maintained: plugins frozen two to four years back, a theme
nobody documented, years of accumulated rows, and real concurrency. No site we did not build has ever been
audited. No site at all has been migrated outside the bed. No consultant has used any of it.

**The specific gaps, in the order they would change the answer.**

1. **A site we did not build.** Everything above is one specimen, and it is the easy specimen. One real
   neglected site would test the audit, the loader, the driver, the coverage figure and the residue at once,
   and it is the cheapest way to convert the most belief into fact.
2. **Concurrency.** The request span, the per-statement savepoints and the role switching were all measured
   with one request in flight. PHP's built-in server cannot do better. None of the protocol's behaviour
   under parallel requests is known, and enforcing mode cannot be a default until it is.
3. **Data at scale.** 24,292 rows is not a shop. The loader, the differential verdict and the span's lock
   hold time are all sensitive to volume, and none has seen any.
4. **One recipe, implemented.** The catalogue is prose. Until a single recipe exists with fixtures and a
   verification run against a real release, the claim that migration knowledge compounds is an assertion.

## The known obstacles, and what each costs

- **The single `wp-content/db.php` slot.** A database-cache plugin, W3 Total Cache being the clear case,
  wants the same slot. The broker must subsume its function or the operator must not run one. This is a
  deployment question with a product answer, not an engineering unknown, and it is in the design's open
  questions.
- **The tree rewrites.** `DISTINCT` and `GROUP BY` under PostgreSQL's stricter rules need the parse tree and
  the column types. This is the bulk of S1 and the reason S1 is first.
- **Statement volume.** The 27-plugin bed issues 584 statements per request against 199 on seven. The driver
  runs on every one, so a per-shape translation cache is not an optimisation but a requirement, and the
  measurement to watch is page time at the median and the 95th percentile.
- **Concurrency and the request span.** Lock hold time under the span has not been measured; the bed serves
  one request at a time. S3's gate must be re-run behind PHP-FPM with real concurrency before enforcing mode
  is a default.
- **The information schema.** WordPress parses the output of MySQL statements, so an output format is an
  interface. S2 is where a shortfall shows up, and the SQLite driver's experience says this is substantial.

## What this plan does not include

The PHP process isolation of plugins from each other, which is an open feasibility question with its own
gate. The new CMS core and the Elixir runtime, which are the later layers of section 14 and depend on
nothing here. And the CVE-based validation of the mechanism's assumptions, which waits on a properly
isolated and reviewed laboratory and is governed by the research proposal, not by this plan.
