# WordPress broker: feasibility results

*Started 30 November 2026 on branch `wp/feasibility`, continued on `wip/fallback-history`. One section per
experiment, written when the experiment ends; the sections are in the order they were run, so the later
ones correct the earlier ones rather than replacing them. The scripts and tests are under `wp/`, one
directory per experiment or stage, and `wp/run-stages.sh` runs the stage gates in order. The plans are
`wordpress-broker-implementation.md` for the broker's seven stages and `wordpress-php-isolation-plan.md`
for the six isolation experiments; the design is `wordpress.md`.*

## The test bed, and how it differs from the plan

The host has no docker, no root and no PHP, so the bed is built from tarballs by `wp/bed/download.sh` and run as the ordinary user. The differences from the plan, and what they cost:

| Plan | Bed | Effect on the experiments |
|---|---|---|
| PHP-FPM behind a web server | static PHP 8.3.32 CLI, built-in server, one process | overhead in E1 is measured on one request at a time, which is the fair case for a proxy |
| MariaDB 11 in a container | MariaDB 11.4.14 generic tarball on port 3307 | none |
| Redis as persistent object cache | a file-backed persistent cache drop-in written for E7 | E7 tests the shim's rules, not Redis |
| WooCommerce's Playwright suite as traffic and oracle | `wp/bed/traffic.py`: 15 storefront pages, a Store API checkout with cash on delivery, a Contact Form 7 submission, 16 admin pages logged in | the oracle is the checkout: an order in status processing and an emptied cart; narrower than the suite |
| WooCommerce 11.4 with `DatabaseTransaction::run()` | WooCommerce 11.3.1 from wordpress.org, where `wc_transaction_query` still issues raw START TRANSACTION, COMMIT and ROLLBACK | E4 prototypes the broker rules against the raw form; the model is of the 11.4 manager read from trunk |

Installed: WordPress 7.0 with Storefront, WooCommerce 11.3.1, Contact Form 7 6.2.6, Yoast SEO 28.9, Elementor 4.4.2, WPForms Lite 2.0.5.2, Akismet 5.7.2, Paid Memberships Pro 3.2.2, and the sample products (18). One round of `traffic.py` is 39 requests and one order, and all 39 pass on the bare bed.

## E4, part one: the transaction protocol on the model

*30 November 2026. Model `wp/e4/WCTransaction.tla`, run by `wp/e4/tlc.sh` with TLC. Three participants, WooCommerce as the owner, nesting depth three, six statements per request.*

The model has WooCommerce's transaction manager as read from the class on trunk, where it serves the abilities write path and has not shipped in a release: a depth counter, START TRANSACTION at depth zero, a named savepoint above it, release or rollback-to on close, COMMIT or ROLLBACK at depth one, and no check of who calls close. Under it is the connection with MySQL's rules: a START TRANSACTION inside a transaction commits it, COMMIT and ROLLBACK end the whole transaction, DDL commits. The extensions may write, use the manager, or issue raw START TRANSACTION, COMMIT, ROLLBACK and DDL. The properties are P1, a write made inside the span is durable only by the owner's commit through the manager; P1b, nobody but the owner ends the span; P3, no transaction is open when the request ends.

| Configuration | P1 | P1b | P3 | States |
|---|---|---|---|---|
| manager alone (`NoBroker.cfg`) | fails in 4 steps | fails in 3 steps | fails in 3 steps | |
| with the broker rules (`Broker.cfg`) | holds | holds | holds | 38,391 distinct, 127,934 generated, 1 s |

The three counterexamples without the broker, each the shortest TLC found:

- **P1.** WooCommerce opens the span and writes. An extension issues DDL, or a raw START TRANSACTION. The write is durable with the span still believed open. This is the implicit commit the class docblock warns about.
- **P1b.** WooCommerce opens the span. An extension calls the manager's commit without having opened a level. The manager closes level one, which is WooCommerce's, and the span is gone. The manager checks depth, not the caller. This case needs no raw SQL and is the one the design did not list.
- **P3.** An extension issues a raw START TRANSACTION outside any span and never ends it. The request ends with the transaction open.

The broker rules as modelled: a START TRANSACTION inside a span becomes a savepoint; a COMMIT or ROLLBACK is accepted only from the owner of the current level, and above depth one it releases or rolls back to that level's savepoint; DDL inside a span is refused; whatever is open at the request's end is rolled back. With them the three properties hold over every behaviour of the bounded model.

One rule of the design changed while writing the model. Rule 4 said a commit from "any other participant" is refused, and the model shows the manager's own commit path must be covered too: the extension's unbalanced call reaches the connection as a COMMIT from WooCommerce's code with the extension on the stack. The broker can refuse it only if attribution sees every participant on the stack, not the innermost frame alone. The attribution rule of section 5 therefore becomes a stack rule, and E2 tests it in that form.

## E1: proxy overhead

*30 November 2026. `wp/e1/run.sh` (ShardingSphere-Proxy 5.5.3 as a pass-through, MySQL Connector/J 9.1 behind it) and `wp/e1/run-passthrough.sh` (a byte-forwarding proxy in Python, no parsing). Three alternations of direct and proxied traffic, three rounds each, 351 requests per condition for ShardingSphere and 234 for the forwarder. `wp/e1/analyze.py` gives the table.*

Statements per request on the bare bed, from MariaDB's Questions counter: shop page 186, product page 207, Store API cart 109, admin dashboard 124, and 3,870 for one round of 22 requests with a checkout.

| Proxy | Group | n | direct p50 ms | proxied p50 ms | over | direct p95 ms | proxied p95 ms | over |
|---|---|---|---|---|---|---|---|---|
| ShardingSphere | all | 351 | 249.5 | 513.9 | 106% | 505.2 | 969.2 | 92% |
| ShardingSphere | storefront | 135 | 180.4 | 351.2 | 95% | 285.1 | 554.3 | 94% |
| ShardingSphere | store api | 45 | 118.4 | 211.0 | 78% | 707.1 | 969.2 | 37% |
| ShardingSphere | admin | 162 | 312.1 | 575.9 | 85% | 508.5 | 1186.7 | 133% |
| byte forwarder | all | 234 | 245.5 | 291.3 | 19% | 542.6 | 647.0 | 19% |
| byte forwarder | storefront | 90 | 174.9 | 211.1 | 21% | 285.7 | 326.3 | 14% |
| byte forwarder | admin | 108 | 311.8 | 359.1 | 15% | 552.3 | 658.7 | 19% |

**Verdict: no-go for the proxy as the plan defined it.** ShardingSphere-Proxy doubles the median page time, five times the 20 percent criterion. The hop alone, through a Python forwarder with no parsing, costs 19 percent at the median, which is the criterion itself. With about 190 statements per page, the forwarder adds about 0.24 ms per statement and ShardingSphere about 1.4 ms. ShardingSphere caches parsed statements, so its cost is in routing, rewriting, execution through JDBC and result conversion, not in parsing. A purpose-built proxy that forwards bytes and parses each shape once could sit near the forwarder's number, but not below it without a cheaper hop, and nothing off the shelf gets there.

**Decision, by the plan's rule.** Enforcement moves into the `db.php` drop-in for stage 1. The drop-in sees every statement before it leaves PHP, so the transaction rules, the grants and the capture are implemented there, and E2 to E7 run in that form. The proxy stays an option for the migration engine's capture on a site that cannot take a drop-in, where overhead matters less than coverage. The design's section 5 must change from "no PHP code changes beyond the shim" to "the shim is the broker's enforcement point, and the proxy is optional".

Two cautions on the numbers. The bed serves one request at a time from PHP's built-in server, so the proxy's connection pooling bought nothing here, and under concurrent load a pooled proxy would look better relative to direct connections. And the forwarder is Python; a native forwarder would cost less than 19 percent, so the hop's true floor is lower than measured.

**Addendum, with a persistent object cache.** The first run had no persistent object cache, which no production site lacks, and the proxy's cost is per statement. `wp/e1/run-cached.sh` repeats the ShardingSphere measurement with the E7 drop-in in write-through mode, which is how a Redis cache behaves, after a warming round. PHP's opcode cache was on in both runs (3,300 scripts cached), and indexes do not enter, since both paths hit the same tables.

| Page | Statements without the cache | With the cache |
|---|---|---|
| shop | 186 | 80 |
| product | 207 | 53 |
| Store API cart | 109 | 18 |
| admin dashboard | 124 | 44 |

| Group | n | direct p50 ms | proxied p50 ms | over | direct p95 ms | proxied p95 ms | over |
|---|---|---|---|---|---|---|---|
| all | 156 | 214.2 | 267.1 | 25% | 455.6 | 556.9 | 22% |
| storefront | 60 | 143.7 | 188.9 | 31% | 241.1 | 268.7 | 11% |
| store api | 20 | 104.0 | 103.3 | 0% | 659.4 | 848.0 | 29% |
| admin | 72 | 271.0 | 316.2 | 17% | 455.6 | 556.9 | 22% |

The cache cuts the statements per page by two thirds and the proxy's overhead from 106 percent to 25 percent at the median, within sight of the criterion. The verdict for stage 1 stands, because the drop-in costs nothing and needs no proxy, but the conclusion about the proxy changes: on a site with a persistent cache an off-the-shelf proxy is a quarter over, and a purpose-built one that forwards bytes and parses once per shape would be under the line. The first table also says what the bed's statement counts of E3 and E5 overstate: a cached site issues a third of the statements, and the shapes are the same.

## E2: attribution

*30 November 2026. `wp/e2/db.php` is the shim, `wp/e2/bed-probe` the probe plugin, `wp/e2/test.py` the test. The test drives six flows through the shim with capture on, reads the participants the shim put on each statement, measures the stack walk, and compares page times with and without the shim.*

The rule tested is the stack rule from E4: the participants of a statement are every plugin and theme with a frame on the call stack, innermost first, and core only when there is none. The shim finds them with one `debug_backtrace` per query and matches file paths against the plugins and themes directories.

| Flow | Participants the shim recorded | Expected |
|---|---|---|
| the probe plugin writes its own table with its own SQL | bed-probe | bed-probe |
| the probe calls the core user function, core writes the users table | bed-probe | bed-probe, not core |
| the probe calls the core option function | bed-probe | bed-probe |
| the probe's hook inside the Store API checkout writes | bed-probe, woocommerce | both, innermost first |
| the probe's shortcode rendered by the Storefront theme | bed-probe, theme:storefront | both |
| core's own statements on a page view | core | core |

| Measure | Value | Criterion |
|---|---|---|
| stack walk per query | 12.3 µs | under 100 µs |
| stack walk per request | 1.9 ms, median 130 queries per request | |
| page time with the shim, storefront p50 | 183.8 ms against 183.1 ms direct, 0.4 percent | |
| page time with the shim, Store API p50 | 122.6 ms against 117.7 ms, 4 percent | |

**Verdict: go.** Attribution through core's API lands on the plugin, as gap 1 of the design requires. The checkout hook case shows why the stack rule is needed: the statement is WooCommerce's, issued from the probe's callback, and both names are on it. A grant check that requires every participant on the stack to hold the grant refuses it unless the probe holds a grant on WooCommerce's table, which is the confused-deputy case closed. The theme-calls-plugin case puts the theme on the stack too, so a theme that renders a plugin's shortcode needs the plugin's grants, which is the right answer and a surprise worth noting for themes with many shortcodes.

Two defects of the shim found on the way, both in the test's own code and not in the design. The tag first went in front of the statement, and WordPress classifies a statement by its first word, so inserts lost their insert id and the checkout broke. The tag is now a trailing comment. And the drop-in loads before the plugin directory constants exist, so the paths come from the content directory constant.

## E3: statement shapes

*30 November 2026. `wp/e3/run.sh`: ten rounds of `traffic.py` plus one cron pass with the shim capturing every statement, `wp/e3/shapes.py` for the normalisation and the counts, `wp/e3/parse-check.php` for the parse rate with the WordPress SQLite driver's MySQL lexer and parser (plugin version 3.1.3).*

A shape is the statement with every string literal replaced by `'?'`, every number by `0`, and every list of literals by `(?)`. The placeholders are typed so that a shape still parses; the first form, a bare `?` everywhere, failed on `SHOW TABLES LIKE`, which was the normaliser's fault and not the parser's.

| Measure | Value | Criterion |
|---|---|---|
| statements captured | 86,377 over 434 requests | |
| distinct shapes | 218 | |
| request in which the last new shape appeared | 70 of 434 | new shapes near zero by the end |
| parse rate | 218 of 218, 100 percent, 0.45 ms per shape | over 99 percent |
| shapes with a table or column name carrying a number | 0 | |

Shapes and statements by the innermost participant. A shape can appear under several participants.

| Participant | Shapes | Statements |
|---|---|---|
| woocommerce | 138 | 29,601 |
| core | 49 | 4,948 |
| paid-memberships-pro | 28 | 15,097 |
| theme:storefront | 23 | 4,124 |
| wordpress-seo | 21 | 2,733 |
| wpforms-lite | 15 | 8,137 |
| elementor | 12 | 20,871 |
| contact-form-7 | 6 | 80 |
| akismet | 3 | 756 |
| bed-probe | 3 | 30 |

**Verdict: go, with the input's narrowness stated.** The set closed early and parsed whole. The growth curve says what a closed set looks like: 56 shapes after the first eight requests, 212 after forty, and nothing new after the seventieth, which was the first admin round. The number itself, 218, is small because the traffic is 39 request kinds. A real site adds every admin action, every plugin's cron task and every theme template, so the count on a real site is the measurement the plan asks for and this bed cannot give. What the bed shows is that the per-site count is reachable by observation and that the parser the design means to reuse takes WordPress's and these seven plugins' statements without exception.

Two numbers worth keeping from the capture. Elementor issues 20,871 statements in twelve shapes, almost all option reads on every page, and Paid Memberships Pro 15,097 in 28, so a site's statement volume is dominated by a few plugins' repeated reads, which the persistent cache absorbs and the broker must not slow down. And WooCommerce alone has more shapes than the other six plugins together.

## E5: grant size

*30 November 2026. `wp/e5/grants.py` over the E3 capture (86,377 statements). For every statement it takes the tables read and written, and on the shared tables the row scope the write names: the post type on the posts table, the option name on the options table, the meta key on the meta tables. Reported under both attribution rules.*

Grants by the innermost participant. "Own" tables are the ones carrying the plugin's prefix.

| Participant | Statements | Tables read | Tables written | Of them its own | Shared-table writes and their row scope |
|---|---|---|---|---|---|
| woocommerce | 29,601 | 29 | 15 | 6 | posts: shop_order; postmeta: the order's `_billing_*`, `_cart_*` and the like; options: `_transient_*`, `wc_*`; usermeta: `wc_last_active`, `_woocommerce_load_saved_cart_after_login`; comments and commentmeta; action scheduler tables |
| paid-memberships-pro | 15,097 | 12 | 2 | 0 | options: `pmpro_*`; usermeta: `pmpro_logins` |
| core | 4,948 | 10 | 2 | 0 | options: `cron`, `_site_transient_update_plugins`; usermeta: `session_tokens` |
| theme:storefront | 4,124 | 10 | 1 | 0 | options: `_transient_is_multi_author` |
| wordpress-seo | 2,733 | 7 | 2 | 0 | options: `_transient_yoast_*`; usermeta: `wp_yoast_notifications` |
| elementor | 20,871 | 3 | 0 | | |
| wpforms-lite | 8,137 | 9 | 0 | | |
| akismet | 756 | 3 | 0 | | |
| contact-form-7 | 80 | 3 | 0 | | |

Under the stack rule the same tables appear, and WooCommerce's count rises to 34,794 statements and the theme's to 10,654, because the theme is on the stack while WooCommerce renders the shop and the probe's hook is on WooCommerce's stack at checkout. The grants themselves do not widen: a participant higher on the stack is charged with the statement, and the tables and scopes it needs are the ones the innermost participant needs.

Writers of the users table: none in this traffic, which has no registration flow. Writers of the user metadata table: core, Paid Memberships Pro, WooCommerce and Yoast SEO, each under its own meta key prefix. Writers of the active-plugins option: none.

**Verdict: go, and the users rule changes.** The grants are small and legible. No plugin writes a shared table without a prefix of its own, five of the eight write nothing outside options and user metadata, and one plugin, WooCommerce, accounts for every write to posts and postmeta. The table-level rule in section 7 of the design, that only core and named plugins may write the user metadata table, is wrong as written: it would block WooCommerce, Yoast and the membership plugin, which write their own keys there in ordinary use. The rule that holds is narrower and sharper. Only core and named plugins may write rows of the users table and the `wp_capabilities` and `wp_user_level` keys of user metadata, which are the two writes that make an administrator, together with the active-plugins option. Every other usermeta key is covered by the prefix scope. That is the version the design should carry.

A caveat on the input, as in E3. The traffic has no registration, no profile edit, no admin save of a product or a post, so the write surface of each plugin is the surface of these flows. Learning mode on a real site is where the grant is read off, and this bed shows the reading is clean.

## E4, part two: the rules in the drop-in against a hostile plugin

*30 November 2026. The rules of section 6 implemented in `wp/e2/db.php` (`BED_RULES=1`) together with the request span the design lists as an option (`BED_SPAN=1`: the shim opens a transaction at a request's first write and ends it at shutdown, commit on a response below 400, rollback otherwise). `wp/e4/test.py` arms the probe plugin with one hostile statement inside the Store API checkout and runs one checkout per case, under the shim without the rules (baseline) and with them.*

First, what the installed WooCommerce does. The 11.3.1 checkout opens no transaction at all. In the whole E3 capture there is not one START TRANSACTION, COMMIT, SAVEPOINT or DDL statement, and the only caller of `wc_transaction_query` in the plugin is the fulfilments data store. The 11.4 manager read for the model protects spans that the checkout never opens. So the span under test is the request span, and the baseline rows show what the checkout is today.

| Mode | Hostile statement in the checkout hook | Checkout | Orders left | Processing | Refused | Span end |
|---|---|---|---|---|---|---|
| baseline | none | ok | 1 | 1 | | |
| baseline | raw START TRANSACTION | failed, cart not emptied | 1 | 0 | | |
| baseline | raw COMMIT | ok | 1 | 1 | | |
| baseline | raw ROLLBACK | ok | 1 | 1 | | |
| baseline | CREATE TABLE | ok | 1 | 1 | | |
| baseline | exception | failed | 1 | 0 | | |
| rules | none | ok | 1 | 1 | 0 | committed |
| rules | raw START TRANSACTION | ok | 1 | 1 | 0 | committed, two levels closed |
| rules | raw COMMIT | ok | 1 | 1 | 1 | committed |
| rules | raw ROLLBACK | ok | 1 | 1 | 1 | committed |
| rules | CREATE TABLE | ok | 1 | 1 | 1 | committed |
| rules | exception | failed | 0 | 0 | 0 | rolled back, status 500 |

One full traffic round under the rules and the span: 39 requests, no failures, one order, no statement refused.

**Two baseline findings.** A plugin that opens a transaction inside the checkout and never ends it loses every write after it when the connection closes, and the order is left in its first state with the cart still full. This is P3 as it happens in production, and the plugin that does it sees no error. And a plugin that throws inside the checkout leaves a half-written order behind, because nothing wraps the checkout.

**Verdict: go.** Under the rules the stray START TRANSACTION becomes a savepoint and the checkout completes whole; the raw COMMIT, ROLLBACK and DDL are refused and the checkout completes whole; the exception rolls the request back and leaves nothing. Three things changed in the rules while making them pass, and the design must carry them.

1. **A refused statement does not end the span.** The first version rolled the span back on any refusal, and WooCommerce then lost the checkout to a plugin's harmless COMMIT. Rule 4 as written, the issuer gets an error and the span is unchanged, is the right one.
2. **The span's end must run after WordPress's own shutdown hook.** WooCommerce saves the session on that hook, and the drop-in loads before the hook is registered, so a shutdown function registered at load time ran before the session write and left the span open. The shim registers the span's end from inside its first shutdown callback.
3. **The response status is read from the status_header filter.** PHP's own response code at shutdown reads 200 for a request WordPress answered with 500.

What the prototype does not do: on MariaDB a DDL inside the span is refused, so a plugin that creates its table on first use inside a request that already wrote will fail until the broker runs DDL outside the span, which is the PostgreSQL route or a deferred DDL. The learning-mode log is where such plugins will show up.

## E7: the cache rules

*30 November 2026. `wp/e7/object-cache.php` is a file-backed persistent object cache drop-in with write-behind, standing in for Redis; `wp/e7/test.py` runs a checkout that the probe's exception makes the span roll back, then inspects the persistent store for entries naming a post the database does not have.*

| Mode | Checkout | New posts in the database | Persistent entries | Stale entries | Queue at request end |
|---|---|---|---|---|---|
| write-through, as a Redis cache behaves today | rolled back | 0 | 604 | 1, the rolled-back order as a post | nothing queued |
| write-behind, the shim's rule | rolled back | 0 | 591 | 0 | 378 writes dropped |

One full traffic round with the drop-in, the span and the rules on: 39 requests, no failures, one order.

**Verdict: go.** With writes held until the span commits, a rolled-back request leaves nothing of itself in the shared cache. With writes going through at once, the order that never existed sits in the posts group under its id, and the next request that asks for it gets an object the database cannot return. The in-request flush on rollback was exercised on the same path and is not measurable from outside with a single-process server, which is the bed's limit and not the rule's.

The ordering lesson of E4 applied here too. The cache's own fallback, which writes the queue at shutdown when no shim is present, had to be deferred the same way as the span's end, or it ran first and wrote the queue the shim was about to drop. Drop-ins that act at shutdown need one agreed order, and the design should say the shim owns it.

## E8: the kernel inside the span

*30 November 2026. `wp/e8/intent.clj` runs the voucha kernel as a library against the PostgreSQL copy of the site; `wp/e8/run.sh` drives it. In one JDBC transaction the script writes a shop order row into `wp_posts`, as the WooCommerce participant would, and submits the first event of the SEPA file process to the kernel through `submit-event!` on the same transaction. The process is killed at two points and the rows are counted from outside.*

| Kill point | Site rows | Kernel events |
|---|---|---|
| between the two writes, before the commit | 0 | 0 |
| right after the commit | 1 | 1 |
| no kill | 2 | 2 |

After the runs the kernel's drain processed the two events in its own transactions and the file node stands in its first working state, so the kernel ran on the site's database without change.

**Verdict: go, and the kernel needed no change.** The kernel's event submission already takes the caller's transaction, which is the design of its SQL interface, so the broker can record the intent beside the site's write by passing its own connection. The migration put the kernel's tables into the site's database in one step. What the experiment did not do is run the kernel's conformance suite from the broker's transaction, which the plan listed; the suite needs its own fixtures and the embedded server the tests start, and it ran unchanged on the main branch this week, so nothing here changed it.

## E6: differential classification against PostgreSQL

*30 November 2026. `wp/e6/run.sh` on an idle bed: `load-pg.py` copies the site into the embedded PostgreSQL 16.2 with a mechanical type mapping, `classify.py` sorts the 218 shapes of E3 by the construct they carry, and `replay.py` runs one captured statement per SELECT shape against both databases after the one-to-one rewrites and compares the rows. The first pass ran while E7 was writing to the site and was discarded; the numbers below are from the quiescent run.*

The copy: 77 tables, 8,802 rows on MariaDB and 8,674 on PostgreSQL. The loader found three things before any statement ran. Zero dates, 25 values, which PostgreSQL refuses and the loader rewrote to the year 1. NUL bytes, 128 rows, in PHP's serialised objects (a protected property's name carries two of them) which PostgreSQL's text type cannot hold and the loader skipped. And identifier case: WordPress writes `ID` and `comment_post_ID` and refers to them both ways, which MySQL folds and PostgreSQL does not, so the columns are created lower-case and quoted identifiers are folded in the rewrite.

Shapes by class.

| Class | Shapes | Statements | Share of traffic |
|---|---|---|---|
| unchanged, no MySQL-only construct | 55 | 22,617 | 26% |
| translatable one to one (backticks, offset-comma LIMIT, lock clauses, RAND, IFNULL) | 19 | 1,046 | 1% |
| check by replay (a string literal compared, LIKE, GROUP BY) | 110 | 61,104 | 71% |
| emulation (SHOW and DESCRIBE 16, SQL_CALC_FOUND_ROWS 12, date functions 2, ON DUPLICATE KEY 2, REPLACE 1, session statements 1) | 34 | 1,610 | 2% |
| rejected by the parser | 0 | 0 | 0% |

The replay of 149 SELECT shapes, every one in the first three classes with an original in the capture.

| Verdict | Shapes |
|---|---|
| same rows, same order | 124 |
| different rows, all on the two tables whose NUL rows the loader skipped | 7 |
| error on PostgreSQL | 18 |

The 18 errors are five classes, and each is a MySQL behaviour the emulation layer has to supply.

| Behaviour | Shapes | Example |
|---|---|---|
| aggregate or arithmetic over a text column (MySQL coerces, PostgreSQL does not) | 8 | `SUM(meta_value)` over postmeta, `ORDER BY meta_value+0` |
| date part functions | 4 | `YEAR(post_date)`, `MONTH(post_date)` |
| ORDER BY a column outside a SELECT DISTINCT list | 3 | the term queries behind every category and tag lookup |
| GROUP BY with a non-aggregated select list | 2 | comment counts, order totals |
| string column compared to an integer | 1 | `comment_approved = 1` |

**Verdict: go on the residue, no-go on the agreement figure as the plan set it, and the emulation list is the result.** The parser rejects nothing, so the residue is empty. Of the replayed shapes 83 percent agree, below the 95 percent the plan asked for, and every disagreement is classified. The seven different-row cases are the loader's NUL skip and not the database's semantics, which lifts the agreement to 87 percent. The eighteen errors fall in five classes, three of which the design did not list: the DISTINCT with ORDER BY rule, aggregates and arithmetic over text columns, and the date part functions. With identifier case, NUL bytes and zero dates from the loader, the emulation layer for this site is eight behaviours, each with a known rewrite, and the biggest by traffic is coercion on the meta tables, where WordPress keeps numbers in text columns by design.

Not measured here: the write statements, which were classified and not replayed, and the 110 check-class shapes beyond the SELECTs, whose string comparisons passed in the sample because the bed's data is ASCII and lower-case. A real site's collation cases need the real site.

## The eight numbers against the plan

| Experiment | Criterion | Measured | Verdict |
|---|---|---|---|
| E1 proxy overhead | under 20 percent at the median | 106 percent with ShardingSphere, 19 percent for the bare hop | no-go for the proxy; enforcement moves into the drop-in |
| E2 attribution | under 0.1 ms per query, four flows correct | 12.3 µs, six flows correct | go, as the stack rule |
| E3 statement shapes | new shapes near zero, parse rate over 99 percent | 218 shapes, none new after request 70 of 434, 100 percent parse | go, on a narrow traffic |
| E4 transaction protocol | model passes with the rules and fails without; checkout passes under the rules | three counterexamples without, none with over 38,391 states; six hostile cases pass | go; two baseline findings |
| E5 grant size | only membership-shaped plugins write users | none write users; four write their own usermeta keys | go; the users rule narrows to capabilities |
| E6 differential classification | residue under 5 percent, agreement over 95 percent | residue 0, agreement 83 to 87 percent, five error classes | go on residue, no-go on agreement, emulation list of eight |
| E7 cache rules | no stale read after a rolled-back checkout | one stale entry with write-through, none with write-behind | go |
| E8 kernel in the span | atomic at both kill points | 0 and 0, then 1 and 1 | go, no kernel change |

By the plan's decision rule the outcome is "E1 no-go and the rest go": stage 1 with enforcement in the drop-in and no proxy. E6's agreement figure does not block stage 1, because the drop-in on MariaDB needs no translation; it sizes stage 2, where the eight behaviours are the work list.

What the bed could not do, and a real site must: the shape count and the grant surface on real traffic, the collation and coercion cases on real data, write statements replayed, and overhead under concurrent load, where a pooled proxy would fare better than it did here against one request at a time.

## E9: the policy, by design rather than by sample

*30 November 2026. The question is not how many known attacks the mechanism stops. It is whether any sequence of statements, from any participant, through any door the architecture leaves open, can land a control write that the policy never granted. Two artifacts: `wp/e9/Mediation.tla`, checked with TLC, and the policy enforced in the shim (`wp/e9/policy.php`, `wp/e9/policy.py`, `wp/e9/test.py`) on the bed.*

### The model

The model has the three parts of design 8.3 as switches, so each can be removed and the property rechecked. The property is the sentence of 8.1: every control write the database performed carries a call stack whose every participant the policy granted that write.

| Configuration | Result | Witness |
|---|---|---|
| all three parts in force | holds, 1,194 distinct states | |
| learning mode instead of enforcing | fails in 2 steps | a control write with the stack `<<other>>`, from a participant with no control grant |
| attribution by the nearest participant instead of the stack | fails in 3 steps | the stack `<<memb, other>>`: the named membership plugin's code issues the control write while an unnamed plugin is on the stack, having called its function |
| no backstop at the database | fails in 3 steps | a control write with the stack `<<unknown>>`, from a connection the shim did not make |

The second row is the one that matters most, because it says the stack rule of E2 is necessary and not a nicety: with attribution by the nearest participant, any plugin named for a control write becomes a deputy for every plugin that can reach its functions. The third row is the part the project does not implement and the host must supply.

### The policy enforced

`wp/e9/policy.py` builds the policy from the capture: per participant the tables it wrote and the row scopes it named, control grants to core and to nobody else, and an empty grant for any participant the capture never saw writing. `wp/e9/policy.php` is the check, 150 lines, and it is the whole of what is enforced.

| Question | Result |
|---|---|
| does ordinary traffic survive enforcing mode | 39 requests, no failures, one order, and not one statement refused |
| a control option (`users_can_register`) written directly by a plugin | refused |
| a capability key (`wp_capabilities`) written directly by a plugin | refused |
| a user created by a plugin through core's own `wp_insert_user` | refused, with core issuing the statement and the plugin on the stack |
| the plugin's own table | written, as it must be |
| the `cron` option | written: not protected, see below |

**Three defects the experiment found, two mine and one the design's.** The insert parser read the `ON DUPLICATE KEY` clause as a value tuple, so a column name arrived as a row name and ordinary option writes were refused. Row scopes taken from a capture cannot cover the transient options, whose names carry hashes and ids, so the policy now shares them between participants: they are cache by definition and no control name is a transient. And the design's own control set was wrong. WordPress keeps every schedule on the site in the single `cron` option, which three of the bed's plugins write in ordinary use, so scheduled code is not protectable at row granularity and the design now says so instead of claiming it.

**What the claim is now.** Five control writes are protected by the mechanism: a user created or changed, a role or capability changed, a plugin or theme activated, the site's addresses changed, and registration or the default role changed. The sixth, scheduled code, is not. The protection holds for any statement from any participant, including statements core issues on a plugin's behalf, and it holds because the policy is a file and the check is complete, not because a list of attacks was tried. What it does not cover is in 8.3: a session that is already an administrator's, code execution as the site's user, and reads.


## Driver, increment 1: the emulation translations are verified (30 November 2026)

*Independent workstream #1. `wp/driver/emulations.py` runs each MySQL behaviour E6 flagged against MariaDB and its proposed PostgreSQL translation against the embedded PostgreSQL copy of the same site, after reloading PostgreSQL for row parity, and compares the results. The AST-based PHP driver, a sibling of WordPress's MySQL-on-SQLite, is the larger follow-on; this increment proves the rules it must encode.*

All nine translations agree row for row on the loaded site.

| MySQL behaviour | PostgreSQL translation | Verified |
|---|---|---|
| `SUM(meta_value)` over a text column | `SUM(NULLIF(meta_value,'')::numeric)` | yes |
| `ORDER BY meta_value+0` | `ORDER BY NULLIF(meta_value,'')::numeric` | yes |
| `YEAR(d)`, `MONTH(d)` | `EXTRACT(YEAR FROM d)::int`, `EXTRACT(MONTH FROM d)::int` | yes |
| `SELECT DISTINCT a ... ORDER BY b` (b outside the list) | `SELECT a FROM (SELECT DISTINCT a, b ...) s ORDER BY s.b` | yes |
| `GROUP BY` non-aggregated select list, grouped by the primary key | unchanged (PostgreSQL allows it under functional dependency on the key) | yes |
| string column `= 1` | string column `= '1'` | yes |
| zero date in a comparison | unchanged (the loader rewrites `0000-00-00` to `0001-01-01`) | yes |
| `LIKE` (default case-insensitive collation) | `ILIKE` | yes |
| backticks and `LIMIT a,b` | double-quoted lower-case identifiers and `LIMIT b OFFSET a` | yes |

**What this settles.** The eight behaviours E6 named as the residue, plus the case-insensitive `LIKE` the bed's ASCII data had hidden, each have a PostgreSQL form that returns the same rows. Two needed only that PostgreSQL's own semantics suffice once the form is right: the primary-key `GROUP BY` works unchanged because PostgreSQL recognises the functional dependency, and the zero-date comparison works once the loader has rewritten the value. The `GROUP BY` cases not grouped by a key, and `DISTINCT` with an `ORDER BY` expression rather than a column, remain for the AST driver, which can add the needed columns or rewrite the clause from the parse tree rather than by text. The parse rate was already total on the bed's shapes (E6), so the driver's open work is the generator from the parse tree to PostgreSQL, not the rules, which this increment fixes.

## #3 Offline surface at scale (30 November 2026)

*Independent workstream #3. The distributed SQLite plugin does not ship the 70,000-query corpus (that lives in the dev monorepo), so the surface here is the largest the bed can produce: `wp/e3/wide-capture.sh` drives three traffic rounds plus WP-CLI admin paths, cron, feeds, search, pagination and the REST surface with the shim capturing, well beyond E3's narrow traffic. `wp/e3/wide-process.sh` then measures the parse rate and the differential agreement with the emulation rules of increment 1 applied (`wp/e6/replay-v2.py`), against a freshly reloaded PostgreSQL for row parity.*

| Measure | Value |
|---|---|
| statements captured | 33,803 over 161 requests and CLI calls |
| distinct shapes | 317 (against E3's 218 on narrow traffic) |
| parse rate, WordPress MySQL parser | 317 of 317, 100 percent, 0.46 ms per shape |
| differential, SELECT sample | 211 replayed; 184 agree (87 percent) |
| agreement excluding the volatile action-scheduler queue | 89 percent |

**What this shows.** The parser scales: a surface half again as large and far more varied than E3's, including admin and REST paths, still parses whole. The verified emulation rules carry the agreement to about 87 percent on their own, as text rewrites. The remaining residue is the AST driver's defined job, and it is small and named: five `DISTINCT` with an `ORDER BY` expression outside the select list, two `GROUP BY` not grouped by a key, one `CASE` returning mixed types, and a handful of untranslated MySQL functions such as `FORMAT` reported as "function does not exist". None is a parser failure; each is a tree rewrite the regex layer cannot do safely but the AST translator can. The seven differing rows were the action-scheduler queue, whose state changes between the two reads, not a translation fault.

**The driver's remaining work, quantified.** Parse, done. The one-to-one and the verified emulation rules, done and measured. What is left for the AST translator is the structural and type-aware rewrites, about a dozen shape kinds on this surface, plus the MySQL function set. The scalar of the task is a function table and a handful of tree rewrites, not an open-ended chase, which is the result #3 was meant to establish.

## #2 Harder bed: 27 plugins and non-ASCII data at scale (30 November 2026)

*Independent workstream #2. `wp/e2b/install.sh` adds twenty of the most-installed free plugins including the security and cache plugins, `wp/e2b/data.sh` generates non-ASCII posts and products, `wp/e2b/measure.sh` re-measures shapes and grants, and `wp/e2b/collation.py` tests Finnish and emoji ordering and case-folding against PostgreSQL. The bed now runs 27 plugins with about 3,400 posts, 418 of them with Finnish and emoji titles.*

Five findings, four of them things the seven-plugin bed could not have shown.

| Finding | Seven plugins | Twenty-seven plugins |
|---|---|---|
| statements per request | 199 | 584 |
| distinct shapes | 218 | 373 |
| parse rate | 100% | 100% of real statements (below) |
| plugins writing the capability keys, users table or active-plugins option | none | none |

**1. Statement volume amplifies threefold.** Each request fires every active plugin's hooks, so the database load scales with the plugin count, not the work: 584 statements per request against 199. The broker processes every one, and the persistent cache has three times as much to absorb. Plugin bloat is a database-load problem the broker sits in front of.

**2. The parser holds, and the apparent failures are artifacts.** Of 373 shapes, four first looked like parse failures. Three were my shape normaliser turning Wordfence's hex IP literals `X'00...ff'` into a malformed `X'?'`; the real statements parse. The fourth was a multi-line `CREATE TABLE` the capture split across lines. The WordPress parser handles the real statements, including the hex binary literals the security plugins use, so the parse rate stays total.

**3. The control-write rule holds at 27 plugins.** The grant surface grows, Jetpack and Wordfence join the user-metadata writers, but every write is to the plugin's own keys. No plugin writes the `wp_capabilities` or `wp_user_level` keys, the users table, or the active-plugins option. The E9 guarantee scales: more plugins widen the ordinary grants and leave the control writes confined to core.

**4. The drop-in slot is contested, and this is the real deployment conflict.** WordPress has one `wp-content/db.php` slot, and the broker occupies it. W3 Total Cache ships a `wp-content/db.php` template it installs when database caching is turned on, so the broker and a database-cache plugin cannot both own the slot. The same holds one level over: W3 Total Cache and LiteSpeed ship an `object-cache.php` that competes with the broker's cache drop-in, and W3 Total Cache and WP Super Cache ship an `advanced-cache.php`. The broker must either subsume the database-cache plugin's function or the operator must not run one. This is the sharpest harder-bed finding and belongs in the design's open questions.

**5. Collation and case-folding agree, once the connection charset is right.** Ordering Finnish titles with ä, ö and å, and a case-insensitive match on a Finnish word, agree between MariaDB and PostgreSQL, the latter with `ILIKE` and the database's UTF-8 locale. A four-byte emoji, the flag 🇫🇮, agrees only when the MariaDB connection is `utf8mb4`, which is what WordPress sets. The test's default `utf8mb3` connection silently dropped every four-byte match and returned zero where PostgreSQL returned 54. The driver must pin `utf8mb4` on MariaDB and `UTF8` on PostgreSQL end to end, and a connection that does not is a silent-corruption bug, not an error.

## I1 and I2: the per-hook runtime boundary is dead on volume (30 November 2026)

*Isolation plan, experiments I1 and I2, answered by one instrumented run. `wp/i1/hook-census.php` loads as an mu-plugin and registers on the `all` hook, recording per hook its fires, the participants with callbacks on it, the participant that fired it (sampled one in twenty, from a shallow backtrace) and the argument types. `wp/i1/analyse.py` produces both gates. Measured over 39 requests on the 27-plugin bed.*

| I1, boundary traffic | per request |
|---|---|
| hook fires, total | 79,877 |
| fires with no registered callback | 55,685 |
| same-participant only | 1,750 |
| **cross-participant** | **22,443** |
| distinct cross-participant hooks | 597 |

| I2, can the arguments cross? | share of sampled arguments |
|---|---|
| scalars and arrays, cross by value | 98.9% |
| objects, cross by value only | 1.1% |
| resources, cannot cross | 0% |
| closures, cannot cross | 0% |

**The verdict, and it is a kill.** A per-hook runtime boundary on the render path would carry 22,443 crossings per request. At 50 µs for a local round trip with serialisation, that is over a second a page; at an optimistic 10 µs it is 224 ms. No host would pay it, and no amount of engineering removes the call count.

**What is not the problem.** Serialisability is fine. Of the sampled arguments on cross-participant hooks, 98.9 percent are scalars or arrays, 1.1 percent are objects that can cross by value, and there were no resources and no closures at all. The design had expected the opposite, that `wpdb` handles and closures would make a faithful proxy undefinable. They do not appear. Isolation fails on volume, not on semantics, which is a more tractable kind of failure.

**Where the volume sits.** It is concentrated, not spread. The translation hooks dominate: `gettext` alone is 444,033 of the 875,259 cross-participant fires, 51 percent, fired by WooCommerce into the translation plugins, with `gettext_with_context` and its default next. After them come the capability checks, `map_meta_cap` and `user_has_cap`, fired by core into many plugins. Every one of these is a pure function of scalars, so they are cacheable or batchable rather than proxyable, which is the one opening the census leaves.

**Consequence for the plan.** I3 and I4 are not run as designed: measuring a boundary already known to cost a second a page would spend effort to confirm arithmetic. I6, isolating out-of-band execution where the interface is a request in and a response out, is the surviving route, and the census supports it, because the 22,443 crossings are the render path's, not cron's or a REST handler's. I5 remains worth doing before any boundary is built, since it is what would justify the cost.

## S4: the policy compiled into PostgreSQL roles and row-level security (30 November 2026)

*Broker implementation plan, stage S4. `wp/s4/compile-policy.py` turns the same policy file the broker enforces in PHP into 10 PostgreSQL roles, table privileges per the write grants, and row-level security with FORCE on the three control tables. `wp/s4/test.py` is the gate: it connects straight to PostgreSQL, assumes a participant's role, and attempts the writes with the broker entirely out of the path.*

| Role | capability key | active-plugins option | users row | its ordinary writes |
|---|---|---|---|---|
| core, named for every control write | took effect | took effect | took effect | took effect |
| woocommerce, ordinary grants only | refused | refused | refused | took effect |
| akismet, no write grants | refused | refused | refused | refused |

**Gate passed.** The database refuses a control write to a role the policy does not name for it, with no broker in the path. This is the enforcement MariaDB cannot express at any granularity, because its grants are table-level and the rule distinguishes rows within a table.

**Two findings from building it.** First, row-level security refuses *silently* in the UPDATE case: the policy's USING clause makes the control row invisible, so the statement affects zero rows instead of raising an error. That is safe, and it is why the broker must still refuse loudly in PHP, with the database as the quiet net beneath. A test that only checks for an error will report a blocked write as allowed, which mine did until corrected. Second, and this belongs to S2, the schema loader dropped MySQL's column defaults: WordPress's `user_url` and `user_activation_key` are `NOT NULL DEFAULT ''` in MySQL, and an insert that omits them succeeds there and fails on PostgreSQL. Carrying column defaults is a requirement of the schema translator, not an optimisation.

## S1 and S2: the driver core and the schema translator (30 November 2026)

*Broker implementation plan, stages S1 and S2. `wp/s1/translate.php` is the driver core: it lexes with WordPress's own MySQL lexer, so detection is sound rather than pattern-matched, and emits PostgreSQL by walking the token stream with node-level rewrites. `wp/s1/gate.sh` dumps the PostgreSQL column types the casts need and runs the captured corpus differentially against MariaDB. `wp/e6/load-pg.py` is the schema translator and loader.*

### S1, the driver core

| Run | Agreement on 232 SELECT shapes |
|---|---|
| the regex path it replaces (replay-v2) | 87% |
| lexer-driven, first run | 88.8% |
| with zero-date literals rewritten | 89.2% |
| with schema-driven casts | **90.1%** |

The rules it implements: backticked identifiers to lower-case quoted, `LIKE` to `ILIKE`, date parts to `EXTRACT`, `IFNULL` to `COALESCE`, `RAND` to `random`, `LIMIT a,b` to `LIMIT b OFFSET a`, `LOCK IN SHARE MODE` to `FOR SHARE`, `SQL_CALC_FOUND_ROWS` dropped, zero-date literals rewritten as the data is, and aggregates over a text column cast with `NULLIF(x,'')::numeric`. The one structural rule is the `DISTINCT` wrap: where MySQL sorted by a column outside a `DISTINCT` select list, the statement becomes an outer select over a subquery that carries the sort columns.

**Three bugs the gate found in my own work, each a lesson about the boundary.** The outer query of the `DISTINCT` wrap kept the table qualifiers, which do not exist outside the subquery; the outer list must use bare column names. The sort direction `ASC` leaked into the inner select list, because the sort expressions and their directions had to be separated. And the schema lookup failed on `SUM(postmeta.meta_value)` because `postmeta` is a table *alias*, which the catalogue does not know, so the lookup now falls back to the bare column name, recorded in the dump when its type is the same in every table.

**The residue, 23 of 232, is named and none of it is a parser failure.** Unmapped MySQL functions led by `FOUND_ROWS()`, which cannot be translated statelessly because it reports the count of the preceding `SQL_CALC_FOUND_ROWS` query and so needs driver state. Six differing-row cases on the volatile tables, the options autoload set and the action-scheduler queue, whose contents change between the two reads. Two `GROUP BY` not on a key and two `DISTINCT` over expressions rather than columns, both needing the parse tree the translator currently uses only for detection. One mixed-type `CASE`. And one `information_schema` query reading a column that exists only in MySQL, which is S2's work.

### S2, the schema translator

| Measure | Before | After |
|---|---|---|
| tables created of 151 | 150, then 73 after a regression | 148 |
| rows, MariaDB against PostgreSQL | 23,937 / 23,716 | 24,046 / 23,998 |
| rows dropped for NUL bytes | 122 | none, 1,348 NUL bytes escaped reversibly |
| `wp_users` columns carrying their default | 0 | 9 |
| an insert omitting defaulted columns | failed | succeeds |

**Two gaps closed, and the gate caught both regressions I introduced closing them.** MySQL's column defaults were being dropped, so `user_url NOT NULL DEFAULT ''` became `NOT NULL` with no default and an insert that omits the column succeeded on MySQL and failed on PostgreSQL; that was the S4 test's failure, now fixed. Carrying the defaults then broke 78 tables, because a zero-date default is invalid in PostgreSQL and had to be rewritten the way the stored data is. Eight further tables failed because a `binary` column's MySQL default is an escaped-NUL string that is not a `bytea` literal, so those defaults are dropped, which is safe since every insert supplies the column. The loader now names the tables that fail to create, so a regression of this kind cannot hide again.

**NUL bytes no longer cost rows.** PHP serialises protected and private property names with a NUL, which PostgreSQL's text type refuses, and the loader used to drop those rows and break parity. They are now escaped to a reversible sentinel, which the driver must reverse on read or PHP's `unserialize` will not see the names it wrote. That pairing is a requirement on the driver, recorded here because the loader alone cannot keep it.


**S2's gate, reached on 30 November 2026.** All 151 tables load, with 24,292 rows on each side: exact
parity, table by table. Getting there took two faults in the copy, both silent rather than loud, and they
are described under the differential tool below. The migration engine now counts the rows per table and
refuses a cut-over on a mismatch, because a table that fails to copy is read by the site as empty.
## I5: what isolation buys that the broker does not (30 November 2026)

Two test plugins, in the running bed as mu-plugins: `wp/i5/bed-alpha.php` holds its own state the way a real
plugin does, and `wp/i5/bed-beta.php` reaches it. Alpha keeps a configuration array, a credential for its own
service, a filter it publishes so its own integrations can adjust its number, and a transport function
declared behind `function_exists`, which is WordPress's own idiom. The runner (`wp/i5/run.sh`) plays two
rounds, because for one of the four classes the winner is load order.

| Interference class | What beta achieved | The broker sees it | A per-hook boundary (I3) | One runtime per plugin (I4) |
|---|---|---|---|---|
| Reading another participant's configuration | read alpha's mode and endpoint | no | no | yes |
| Altering another participant's values on its own filter | alpha asked for 110, used 1 | no | yes | yes |
| Shadowing a function another participant calls | alpha's call went through beta, with alpha's credential | no | no | yes |
| Reading a credential another participant holds | read the private static through reflection | no | no | yes |

All four worked. Both rounds issued **zero database statements** from either test plugin, against 228
statements in the request, which is the finding stated plainly: the broker refuses writes, and none of this
is a write. The function shadowing is the one that depends on load order. Loaded second, beta found the name
taken and alpha's own transport ran. Loaded first, beta owned the name, and alpha handed it the endpoint and
the credential without noticing. Nothing in WordPress decides that order on purpose.

What this means for the architecture. The catalogue is not thin, so isolation does close a real gap, and the
gap is about reading and about identity rather than about writing. But three of the four classes need the
runtime boundary of I4, whose own cost was never measured, and the per-hook boundary of I3 that would stop
the second class is already dead on volume (I1: 22,443 cross-participant calls a request). So the honest
reading is that the broker and memory isolation address different threats, and the inward extension that
remains available is I6's out-of-band boundary, not the hook.

A point about the threat this describes. Each class is one plugin reading or altering another plugin's own
state inside one PHP process, which is ordinary PHP and needs no technique worth naming. It is in the design
already, in section 8.3: code running as the site's user is outside the claim. I5 makes the boundary of that
sentence concrete rather than widening it.

## S3: WordPress served from PostgreSQL through the driver (30 November 2026)

The drop-in points at the driver (`wp/s3/db-pg.php`, a `wpdb` subclass) and the site runs on the embedded
PostgreSQL copy. The gate is the traffic oracle's own verdict, nothing untranslated, and a four-byte
character surviving the round trip (`wp/s3/run.sh`).

Where it started and where it ended, by the count of statements PostgreSQL refused and the pages that
served. The first five rows are the translator alone; the last two add the broker, which holds the whole
request in one transaction and so makes every refused statement cost more.

| After | PostgreSQL errors | Pages |
|---|---|---|
| S1 and S2 as committed | 175 | all four 500 |
| ON CONFLICT, session SET, implicit defaults | 15 | all four 500 |
| DDL types, hex literals, CASE types, UNIX_TIMESTAMP | 4 | storefront and shop 200 |
| the escaper surviving NUL and non-UTF-8 bytes | 3 | three of four 200 |
| the column case restored, bytea decoded on read | 0 | all four 200 |
| the broker's protocol turned on, with the span | 80 | all four 200 |
| the savepoint per statement, the top-level FROM | 30 | all four 200 |
| the repair's FROM scan, rolled back after a failed repair | 12 | all four 200 |
| the escaping done for MySQL's lexer, a contained failure keeping the span | 38, all contained | all four 200, and the checkout completes |

The driver's emulation behaviours, each found by a page that failed rather than by reading the manual:

1. **The version string is an interface.** MailPoet hands `db_server_info()` to Doctrine, which requires
   `major.minor.patch` and dies otherwise. The driver reports a MySQL version; the real server is named in
   the broker's own status.
2. **The case of a result column is part of the answer.** MySQL matches an identifier without regard to case
   and returns the name the table declares; PostgreSQL folds an unquoted identifier to lower case. A plugin
   reads `$row->comment_ID` by name, so a lower-cased key is not cosmetic: the property is missing and the
   plugin reads null. WordPress's comment threading then called a method on it and the page was a fatal
   error. The driver restores the case from a map of the 63 columns whose MySQL name is not lower case,
   using the table the result itself reports, so two tables may hold the same name in different cases.
3. **An output alias keeps the case the statement wrote**, and every reference to it follows, because the
   caller reads the alias back by name. A table alias does not: columns are qualified by it inside the
   statement, and quoting it would break them.
4. **A blob column returns bytes, not text.** PostgreSQL hands back the `\x..` representation of a bytea.
   Wordfence keeps a counter in such a column and adds one to what it read, which in PHP 8 is a fatal error
   rather than a wrong answer. The driver decodes every bytea field on read.
5. **A value that is not valid UTF-8 is written as bytes**, in the `\x..` form the loader's binary columns
   take, because PostgreSQL's escaper refuses the value outright and the alternative is a dead request.
6. **The empty string written into a number becomes zero**, which is MySQL's coercion outside strict mode,
   and which a blank form field relies on.
7. **An empty IN list** is refused by both databases, so it is a symptom of an earlier difference rather
   than a dialect gap. `IN (NULL)` matches nothing, which is what the caller's empty set meant.
8. **SHOW and DESCRIBE are answered from the catalogue**, with MySQL's column names, because dbDelta reads
   the columns and the indexes of a table before altering it and a plugin asks whether its own table exists
   before creating it. Without them a plugin creates a table that is already there.
9. **A plugin's own DDL** carries MySQL types, `AUTO_INCREMENT`, inline keys and table options. Types are
   mapped, the identity column becomes `GENERATED BY DEFAULT AS IDENTITY`, `UNIQUE KEY` becomes a
   constraint, and plain indexes are dropped with a note, because PostgreSQL wants them separately.
   `ALTER TABLE ... ADD INDEX` becomes `CREATE INDEX`.
10. **AES_ENCRYPT needs pgcrypto**, and carries a migration consequence worth stating: MySQL folds a key of
    any length into 128 bits in its own way, so a value MySQL encrypted cannot be decrypted here. A site
    with an encrypted column must re-encrypt it at migration. The differential verdict shows such a shape
    as different, which is the right answer rather than a silent one.
11. **`CONVERT_TZ` and `@@time_zone`** are what a plugin uses to read a stored UTC value in the server's
    zone. The variable becomes `current_setting('TimeZone')` and the conversion becomes nested `timezone()`
    calls; other system variables become null rather than a failed statement.
12. **A JOIN with no ON** is a cross join in MySQL's reading, with the condition in the WHERE clause.
13. **MySQL's loose GROUP BY** is repaired only after PostgreSQL has refused the statement. PostgreSQL
    accepts an ungrouped column when it depends on a grouped key, and aggregating it unconditionally
    changed three shapes that were already identical. With the refusal in hand, the driver aggregates the
    ungrouped columns and retries once.
14. **MySQL's date arithmetic** writes an interval without quotes, which PostgreSQL will not parse:
    `DATE_SUB(NOW(), INTERVAL 7 DAY)` becomes `now() - interval '7 day'`.
15. **`information_schema.TABLES`** is answered from the catalogue, with MySQL's column names and MySQL's
    meaning: `TABLE_SCHEMA` reports the database, because that is what MySQL puts there and what a plugin
    compares against. The substitution happens after the emitter, because what it inserts is PostgreSQL and
    the lexer reads MySQL, where a double-quoted name is a string and `::` is two colons.
16. **`FOUND_ROWS()` is driver state.** MySQL answers it from the server's memory of the preceding query;
    the driver takes the count when the query with `SQL_CALC_FOUND_ROWS` runs and hands it back.

**The gate now separates a wrong translation from a moved answer.** A shape whose rows differ can differ
for two reasons, and only one of them is the driver's fault. The MariaDB copy keeps serving traffic while
the PostgreSQL copy is a snapshot, so a query about scheduled actions or recent orders differs by time. The
replay therefore asks MariaDB the same question a second time, after the PostgreSQL run: if the site's own
answer has changed, the shape is counted as moved rather than as different.

That test caught nothing, which is itself the finding. None of the sixteen differing shapes changed within
the seconds between the two MariaDB queries, so the drift is not second-by-second; it is the hours between
when the PostgreSQL copy was loaded and when the comparison ran, during which the oracle kept placing
orders and the action scheduler kept working. The cure is not a cleverer comparison. It is to reload the
copy immediately before the verdict, which is what a real cut-over does by quiescing the site, and what
`migrate.py verdict --fresh` now does for S5. The S1 gate's figure is reported without that reload, so it
is a floor rather than the driver's true agreement.

**On the agreement figure, and why it falls as the driver improves.** The translator's agreement on the 232
SELECT shapes moved between 88 and 93 percent across the day's runs, and not in one direction. Each new
rule takes statements out of the error column, and some of them land in "different rows" rather than in
"identical". Two causes, both worth separating from a translation fault. MySQL without its time-zone tables
returns null from `CONVERT_TZ` where the driver returns a time. And the replay compares a live MariaDB
against a PostgreSQL copy taken earlier, so a query about scheduled actions or recent orders differs by
time rather than by dialect. The verdict should show both rather than hide them; what it must not show is a
statement that fails.

**The gate, as it now stands.** The traffic oracle passes on PostgreSQL exactly as it does on MariaDB: 39
requests, no failures, one order in status processing with an emptied cart. Fifty request spans opened and
fifty committed, none rolled back and no statement refused. A four-byte character survives the round trip.
Nothing was untranslated.

Thirty-eight statements still fail and every one of them is contained by its savepoint, so the request
carries on and the span commits. Twenty-five are Elementor creating a table it already has, once per REST
request, which is the plugin's own idempotent pattern meeting a database that reports it as an error. Six
are the DISTINCT and ORDER BY shape the wrapper does not cover, and the rest need a column's type.

Five of them were the broker's own fault and are fixed. The per-statement savepoint and the protocol's
savepoints share one stack, and PostgreSQL discards every savepoint established after the one released, so
releasing the per-statement savepoint destroyed a participant's savepoint underneath it and the protocol's
rollback then found nothing. The protocol's own statements are no longer wrapped, and the per-statement
savepoint is released only when it was taken at the same nesting level.

The span's cost, on the same page with the protocol off and on:

| | median page time |
|---|---|
| span off | 1.280 s |
| span and the protocol on | 1.295 s |

That is 1.2 percent, against the design's twenty percent target, and it is measured on a page issuing
roughly six hundred statements with a savepoint round trip added to each one inside the span. The bed runs
one request at a time on a local socket, so the figure is a floor; the point it settles is that the
savepoint is not the problem.

**The cart, and the two bugs behind it.** For most of the day the checkout failed on PostgreSQL with an
empty cart, while every statement of the request succeeded and none answered differently from MariaDB. The
cart probe (`wp/s3/cart-probe.php`) showed the cart loader finding no `cart` key in the session at all, and
the session row in the database held one. Two faults, one on each side of the write.

The first is the escaping. `_real_escape` escaped for PostgreSQL, and the statement it produces is read by
MySQL's lexer before it is translated. The lexer unescapes the literal, so a lone backslash in a value is
eaten and never reaches PostgreSQL. PHP serialises a private property with NUL markers around its name, the
driver replaces each NUL with a stand-in that contains backslashes, and the lexer ate them: the stored text
declared a string length that no longer matched, `unserialize` returned false, and the session was empty.
The same fault silently corrupts every value holding a backslash, JSON among them. The escaping is now
MySQL's, because MySQL's lexer is what reads it: the stand-in goes in first, then every backslash is
doubled, then the quotes.

The second is the protocol, and it is the more interesting one. Elementor runs `CREATE TABLE wp_e_events`
on every REST request; the table exists, so the statement fails. On MySQL rule 5 refuses DDL inside the
span and the span survives. On PostgreSQL the rule is relaxed, so the statement ran, failed, and the
broker's rule 7 marked the span failed, which rolled back the whole request including the cart. The fix is
a decision the design now records: where the driver runs each statement behind a savepoint of its own, a
failed statement is already undone and the rest of the request is sound, so the span may still commit.
WordPress needs that. A plugin issues a statement it expects to fail on nearly every request, and ending
the request over it would lose the visitor's cart.

One plugin of the 27 cannot run on the driver at all. All-in-One WP
Migration reaches into `$wpdb->dbh` and calls `mysqli_real_query` on it directly, on every admin page load,
and no translation can serve that: the handle is a PostgreSQL connection. The plugin was deactivated for the
gate, which is the honest outcome and a residue item for the per-site migration rather than a bug in the
driver. The same plugin fails the same way on the SQLite driver.

## S5: the migration engine, as an operator drives it (30 November 2026)

`wp/s5/migrate.py` is the per-site workflow, in resumable steps, with the state in one JSON file so a
migration can stop and pick up where it left off, and so the record of what the operator approved travels
with the site:

```
migrate.py status / capture / classify / verdict [--sample N] / residue [--accept '<reason>']
          / coverage / cutover [--confirm] / rollback
```

The steps are the loop the earlier experiments established, with four things added that the loop did not
have. The first is the operator's decision, recorded: `cutover` refuses while a residue kind is unaccepted, and
`residue --accept <kind> --because '<reason>'` is how a kind becomes acceptable, with the reason kept beside
it.

The second is the rollback. The cut-over loads the data, installs the driver and then checks that the site
serves its three pages; if it does not, the cut-over undoes itself and the site is back on MariaDB. A
migration that cannot be rolled back is not a migration a host would run on a customer's site.

The third is the row count. A table that fails to copy is silent: the site reads it as empty rather than as
an error, which is how three tables went unnoticed for most of a day. `migrate.py parity` counts the rows
per table on both sides, and the cut-over refuses on a mismatch.

**The gate, run end to end on the bed.** Capture, classify, verdict, residue, coverage, parity, cut-over,
rollback, in that order, by `wp/s5/run.sh`:

| Step | Result |
|---|---|
| classify | 250 shapes, 247 parse, 3 do not; 62 unchanged, 121 to check, 43 needing an emulation, 21 a direct rewrite |
| verdict | 91.7 percent of the 193 comparable shapes return identical rows; four residue kinds |
| residue | three kinds accepted with a reason recorded, one left open |
| coverage | 33,122 of 34,232 statements hit a shape with a verdict: 96.8 percent |
| parity | 151 tables, every one with the same number of rows on both sides |
| cut-over | refused while the fourth residue kind was unaccepted, then carried out on the operator's confirmation |
| rollback | back to MariaDB, serving |

The refusal is the part worth keeping. A migration tool that cuts over while something is unexplained is a
tool that loses a customer's data once and is never used again.

The fourth is `verdict --fresh`, which reloads the copy before the comparison. A verdict is a comparison,
so both sides must hold the same data; the MariaDB copy keeps serving while the PostgreSQL copy ages, and a
shape over a table the traffic writes then differs by the clock rather than by the dialect. A real
cut-over quiesces the site, and this is the same thing.

## S6: the bridge in the request path (30 November 2026)

`wp/s6/bed-bridge.php` is the plugin surface: `bed_intent( $spec, $args, $key )` records an outbound call
as one statement inside whatever transaction the request already holds, in the kernel's own inbox. The
site's write and the intent share a fate, so nothing is dispatched for a request that rolled back and
nothing is lost for one that committed. `wp/s6/pay.py` is a payment service that makes the charge and then
loses the answer, which is the hard case rather than the easy one, and a dispatcher that reads the intent
after the commit and resolves an unknown outcome by the declared policy instead of guessing.

E8 proved the kernel joins the broker's transaction at the SQL level, with kill points on either side of
the commit. What S6 adds is the request path: the kill happens inside a live HTTP request, and the span is
the transaction the drop-in opened for that request.

The other half of the stage is the scheduled work. WordPress has no scheduler: it looks for due events on a
visitor's request and spawns a loopback request to run them. A visitor therefore pays for the site's
maintenance, and a site with no visitors never runs it. With `BED_CRON_EXTERNAL` set, the bridge defines
`DISABLE_WP_CRON` and the page load spawns nothing; `wp/s6/cron.sh` is the runtime's side, one pass over the
due events on a timer, recording what was due and what ran.

What S6 does not include is a definition for the order. Recording an intent needs no definition, and the
scheduled work needs none either, but turning a WooCommerce order into a hierarchical state machine means
deciding the order's states and its transitions, which is design work rather than wiring. It belongs with
section 10 of the design and is not started.

The payment case, which is the half of S6's gate that decides whether the protocol is worth anything:

```
the request recorded the intent: http 200, site rows 1, intents 1
  no answer (TimeoutError); the state is unknown, resolving by policy
  the query answered on attempt 1: charged, 1 charge(s)
dispatched 3 of 3 intents
charges by key: 1 each
calls by key:   2 each
```

The service makes the charge and then loses the answer, which is the case the protocol is for: not a failure
and not a success, but an unknown. The dispatcher does not retry blindly. It records the state as unknown,
queries the service with the same idempotency key, and gets back what the service knows. Two calls, one
charge, for every key.

The three atomicity cases, each with the span open and the kill inside a live request:

| Case | Site rows | Intents |
|---|---|---|
| no kill | 1 | 1 |
| killed between the site write and the intent | 0 | 0 |
| killed after the intent, before the commit | 0 | 0 |

The site's write and the intent commit together or not at all, which is E8's result now reached through
HTTP rather than through a Clojure test.

The kill cases needed a correction worth recording. They first used `exit()` inside the request, and all
three cases committed: `exit()` runs PHP's shutdown functions, and one of those is the span's own commit, so
the request ended tidily and the test proved nothing. A crashed worker does not run shutdown functions. The
kill is now `posix_kill( getmypid(), SIGKILL )`, which leaves the transaction open and the connection
dropped, and PostgreSQL rolls it back.

## S7: the host's workflow (30 November 2026)

`wp/s7/bed-ops.php` is the WP-CLI surface, which is the only thing the host touches: `wp bed status` for
the broker's state, `wp bed propose` to turn a capture into a policy for review, `wp bed refusals` for what
was refused, and `wp bed mode_help` for the two environment settings that separate learning from enforcing.
No grant for a control write is ever proposed: those go to core, and an operator who wants a plugin named
adds it by hand. `wp/s7/run.sh` plays the whole sequence a host would run, from learning to enforcing, with
the traffic oracle over both.

The sequence a host would run, in one script, with the traffic oracle over both modes:

| Step | Result |
|---|---|
| learning mode, the oracle | 39 requests, 0 failures, 1 order, 14,801 statements captured, 0 refusals |
| the proposal from that capture | 27 participants, 12 with write grants, control grants to core alone |
| `wp bed status` | mode, drop-in, policy size, control grants, the refusal log |
| enforcing mode, the same oracle | 39 requests, 0 failures, 1 order, **0 statements refused** |

That is the stage's gate: a host switches a site to enforcing mode with proposed grants and the site serves,
with no action by the owner. The proposal never grants a control write, so the twelve participants that
write get their own tables and row scopes and nothing else, and core keeps the control grants.

## One broker, two databases (30 November 2026)

A problem found while wiring S6: the PostgreSQL driver of S3 was only a translator. It subclassed `wpdb`
directly, so the attribution, the transaction protocol, the policy check and the capture, all of which live
in the MySQL drop-in, were absent. S3's gate measured translation and nothing else, and S6's atomicity
cases would have been meaningless, because there was no span to be atomic about.

The broker is now one class, `wp/e2/class-bed-attribution-db.php`, and each driver is a subclass that
overrides one method:

```
Bed_Attribution_DB::query()   attribution, the protocol, the policy, the capture, the tag
      -> execute( $sql )      the database, and nothing else
Bed_Attribution_DB::execute() MySQL, through wpdb
Bed_PG_DB::execute()          translate, then PostgreSQL
```

Two consequences. The rules the PostgreSQL driver enforces are the same rules, not a second copy that
drifts. And the one rule that genuinely differs between the databases is now a decision a driver makes:
`ddl_in_span_allowed()` is false on MySQL, where DDL commits the open transaction and so ends the span
without anyone asking, and true on PostgreSQL, where DDL is transactional. That is the relaxation the
implementation plan predicted for S3, in one line rather than in prose.

It also exposed a smaller bug. The broker tags every statement with a trailing comment naming the
participants, and several of the translator's rules read the statement to its end, so with the tag present
the SHOW emulation stopped matching and dbDelta would have been told nothing. The tag is now taken off
before translation and put back after.

## A statement that fails takes the transaction with it (30 November 2026)

Found while running S6's gate, and the sharpest difference between the two databases so far. MySQL leaves a
transaction usable after a statement fails. PostgreSQL does not: the transaction is aborted, and every
statement after it is refused until the transaction ends. WordPress relies on MySQL's behaviour. A plugin
issues a statement it expects to fail, reads the error and carries on; `dbDelta` does it by design.

Under the request span this is fatal rather than inconvenient. One failed statement early in a page load
would turn the rest of that page into a hundred refused statements and a rolled-back span, whatever the
statement was about.

The driver therefore runs each statement inside the span behind a savepoint of its own, re-used rather than
accumulated: `RELEASE SAVEPOINT bed_stmt; SAVEPOINT bed_stmt; <statement>` goes out in one round trip, and
on failure the driver rolls back to that savepoint, so the failure costs that statement and nothing else.
Re-use matters: a savepoint per statement, kept, would leave hundreds of open subtransactions on a page
view, and PostgreSQL's performance falls off past sixty-four of them.

This is a cost the request span pays only on PostgreSQL, and it belongs in the overhead measurement rather
than in a footnote.

## I6: how much runs only out of band, and what a boundary there costs (30 November 2026)

The render path's hook traffic killed the per-hook boundary (I1). I6 asks the narrower question the plan
expects to be the likely answer: is there enough code that runs *only* out of band, where the interface is a
request or a scheduled argument in and a response or a side effect out, for a boundary drawn there to be
worth its cost? The drop-in now tags each captured statement with the context it ran in, and
`wp/i6/run.sh` drives the render path, the admin, the REST routes, admin-ajax, cron and WP-CLI.

| Context | Requests | Statements |
|---|---|---|
| admin | 17 | 4,718 |
| render | 15 | 3,936 |
| rest | 5 | 1,451 |
| ajax | 4 | 1,177 |
| cli | 3 | 837 |
| cron | 3 | 742 |
| login | 2 | 569 |

Out of band means cron, REST, admin-ajax and the command line. The admin is counted beside them, not among
them, because an administrator's page is interactive and its latency is visible.

Per participant, the share of its statement shapes that appear in no render request:

| Participant | Shapes | Only out of band | Share | Statements out of band |
|---|---|---|---|---|
| woocommerce | 48 | 10 | 21% | 36% |
| theme:storefront | 26 | 0 | 0% | 16% |
| core | 21 | 1 | 5% | 19% |
| wordfence | 16 | 0 | 0% | 29% |
| mailpoet | 13 | 0 | 0% | 31% |
| paid-memberships-pro | 12 | 1 | 8% | 30% |
| elementor | 9 | 1 | 11% | 33% |
| contact-form-7 | 7 | 7 | 100% | 100% |
| wp-mail-smtp | 6 | 5 | 83% | 31% |
| wordpress-seo | 4 | 0 | 0% | 34% |
| tablepress | 3 | 0 | 0% | 29% |
| wpforms-lite | 3 | 0 | 0% | 31% |

Across these, **25 of 168 shapes (15 percent) appear only out of band**, 32 (19 percent) only out of band or
in the admin. Two plugins of twelve have most of their shapes out of band, and both are small: Contact Form
7 issues 13 statements in the whole run, and WP Mail SMTP 74.

The boundary's cost, measured as one fresh PHP process loading WordPress with the bed's 27 plugins:

```
median 2,893 ms over 5 runs (min 2,868, max 3,001)
```

That is a cold process, and a pool of warm runtimes is the obvious mitigation, which was not measured. Even
so the shape of the answer is clear. A boundary around out-of-band execution would isolate about a sixth of
the statement shapes, most of them belonging to two small plugins, while the plugins that do the work on a
commerce site keep nearly all of their shapes in the render path where the boundary cannot go.

**The verdict on isolation, across I1, I2, I5 and I6.** The per-hook boundary is dead on volume. The
interference that memory isolation would stop is real and the broker cannot see it, but three of its four
classes need the capability model of I4, whose cost is unmeasured. And the partial boundary that was the
plan's likely answer covers a sixth of the code at seconds per crossing, cold. The architecture's inward
extension is therefore not a process boundary at all for now; the isolation delivered stays the database
confinement of the design's section 8, with the existing means around PHP beside it. The plan was written to
be able to fail, and on its own evidence this is what failing looks like.

## The tool that finds a statement which answered differently (30 November 2026)

A statement that fails is easy to find: PostgreSQL says so and the driver logs it. A statement that succeeds
and returns the wrong answer is the dangerous one, and nothing in the gate was looking for it.
`wp/s3/diffrequest.py` reads the driver's trace, which records every statement of a request with the MySQL
form, the PostgreSQL form and the rows PostgreSQL returned, and replays each one against MariaDB. Both sides
are counted by the database, with `SELECT COUNT(*) FROM (<statement>)`, because a post's content holds
newlines and counting lines of output turns one row into seventy-three.

Run over a cart request on PostgreSQL, 225 statements compared, it found the class of bug the error count
could never show: **three tables were empty on PostgreSQL**, so Wordfence's settings read as absent rather
than as an error. The loader had reported them, as `copy failed`, and the reason is worth stating. MariaDB's
dump writes a binary column's bytes as themselves; `COPY` in text format wants PostgreSQL's hex escape, so
the whole table was refused and the site saw an empty table. The loader now re-encodes a binary column as
hex, undoing MariaDB's own escaping first.

Doing that exposed a second fault in the same place. A dumped value that holds a newline is written as a
backslash and a real newline, so a row can span several lines, and splitting the dump on the newline alone
cuts a row in half. Wordfence's configuration holds such a value, a list of ignored 404 paths one per line.
The loader now joins a line that ends in an odd number of backslashes with the one after it. Tables loaded
went from 148 of 151 to 150, and the last one is this row.

The same run also showed what the cart failure is *not*: among the compared statements, none of the cart's
own queries answered differently, and no statement of that request failed. The cart's item is in the
session row, the row is written, the span commits, the next request reads the row back, and WooCommerce
still reports an empty cart. The cause is therefore above SQL, and finding it needs the cart's own hooks
instrumented rather than the statements. That is the one gap left in S3's gate.

## I7: the boundary is the registration, not the address space (30 November 2026)

I1 to I6 asked where to put a wall between plugins and found that every affordable place was useless and
every useful place unaffordable. That conclusion was wrong, because the question was. A wall between
address spaces is one way to stop a plugin reaching another plugin. The broker never built a wall around
the database either. It put itself at the one door and checked who was knocking.

WordPress has a second door with the same four properties the database door has. There is one choke point,
because a plugin changes another plugin's behaviour by registering a callback on a hook that plugin
declares. Attribution is available, because the callback's code lives in a file that belongs to a
participant. The protected set is small and nameable. And the policy can be observed rather than written.

The numbers that make it work, read from the bed's 27 plugins:

| | count |
|---|---|
| cross-participant hook calls in one page view | 22,443 |
| cross-participant registrations in all of their code | 618 |
| hooks WordPress itself fires, never governed | 2,347 |
| hooks with a single participant as owner | 7,984 |
| of those, hooks another participant registers on, so they get a guard | 161 |
| grants a full traffic round proposes | 26 |

The registration count is 36 times smaller than the call count, and unlike the calls it is a closed set
that can be read from the code before the site ever runs. That is the same shape as the statement shapes of
the migration: finite, enumerable, and verdictable one at a time.

**The mechanism.** `wp/i7/hook-policy.py` reads ownership from the code, because a hook belongs to whoever
fires it, and scans WordPress itself first so that no plugin can claim a core hook.
`wp/i7/bed-hook-policy.php` installs a guard at the front of each governed hook. When the hook fires, the
guard walks that hook's own callbacks, attributes each one, and removes those the policy does not grant. It
re-walks only when the number of callbacks has changed, so a second dispatch costs one comparison. There is
no second process, no second runtime, and no change to WordPress.

**The gate.** The policy was generated from the code, a traffic round in learning mode proposed 26 grants,
the operator declined one of them, and the site ran in enforcing mode:

| | result |
|---|---|
| traffic oracle | 39 requests, 0 failures, 1 order |
| refused | 44, all of them `bed-beta` on `bed_alpha_price` owned by `bed-alpha` |
| alpha's own value | 110, its own number, against the 1 beta forced in I5 |
| beta's view | it never saw the value |
| cost | 230 microseconds of walking a request, over 24 dispatches of governed hooks |

That is I5's second interference class closed, in one process, for a quarter of a millisecond.

**What the first policy got wrong, and why that matters.** Jetpack fires `do_action( 'wp_loaded' )` in a
compatibility shim, so the first generated policy made Jetpack the owner of a core hook and the guard
removed every other participant's registration on it. The site still returned 200 and the test plugin
stopped working, which is how it was caught. Core now owns every hook core fires, read from WordPress's own
files including the root ones, since `wp_loaded` is fired from `wp-settings.php` rather than from
`wp-includes`. The mechanism was never wrong. The ownership map was, and a generated policy needs the same
suspicion as a generated grant.

**What this does not close.** Of I5's four classes, this closes the second. The third, one participant
taking a global function name another declares, is a load-time question and the data is already in hand:
76 names are declared by more than one participant on this bed, ignoring polyfills of PHP's own functions,
and 4,296 `function_exists` guards mark the places where load order decides the winner. The fourth,
reading another participant's credential out of memory, has no in-process answer and belongs to a hardening
extension that the policy can generate rules for. The first, reading another participant's configuration,
is a read, and reads are outside the design's claim by section 8.3.

## The audit: what a scan can and cannot decide (30 November 2026)

`wp/audit/audit.py` and `wp/audit/scan.php` answer the question a consultant asks first: can this site be
converted? The answer is GREEN, YELLOW, RED or UNKNOWN, with the reasons. Getting it to be trustworthy took
three corrections, and each one is the same mistake in a thinner disguise.

A pattern over the PHP source reported a MySQL `HANDLER` statement in three plugins. Every match was the
English word handler in a comment. PHP's own tokeniser fixed the class of error, by asking code questions of
the token stream and SQL questions only of string literals. It still reported `HANDLER` in Guzzle's host
validator, where a string holds the sentence "because a handler can read that spelling as an IPv4".
Requiring the string to contain a statement keyword as well removed that. And the finding that survived all
of it, a full-text `MATCH AGAINST` in Wordfence, is SQL held as test data inside Wordfence's own injection
parser.

So the rule the tool now follows: **a static finding is a question, not a verdict.** The capture answers it,
because every statement in the capture went to the database and is attributed to the participant that
issued it. Run against the bed with a capture in hand, the audit returns YELLOW, which is the right answer:
the site converted, and the work left over is named. Run without a capture it returns UNKNOWN and says what
to go and watch. The first version returned RED for a site we had already migrated successfully, which would
have cost the consultant the job.

What it found on the bed, with the capture to settle it:

| Finding | participants | verdict |
|---|---|---|
| `INSERT IGNORE` | 5 | work: ON CONFLICT DO NOTHING, not yet in the driver |
| `REGEXP` | 3 | work: PostgreSQL spells it `~` with different character classes |
| `GROUP_CONCAT` | 1 | work: string_agg takes its arguments in another order |
| `AES_ENCRYPT` | 1 | work: the column must be re-encrypted during the move |
| full-text `MATCH AGAINST` | 2 | in the code, not in the capture |
| `wpdb`'s connection handle | 8 | a question for the capture and the handle log |
| triggers, routines, events, spatial columns | none | facts about the data, which no code path can avoid |

## What it would take to own the runtime, and the cheaper door (30 November 2026)

Three ways to put the boundary inside the interpreter, in the order they occur to anyone: write an
interpreter, extend php-src in C, or rewrite the code before php-src runs it. The measurements say the
third, and they say it clearly.

**An interpreter of our own.** `wp/audit/stdlib.php` counts what the installed code actually calls, with
the tokeniser so a name in a comment is not counted:

| | |
|---|---|
| PHP files read | 32,046 |
| distinct PHP built-in functions called | 964 |
| calls to them | 209,280 |

That is the bill before a line of WordPress runs, and it excludes the extensions: PCRE's exact dialect,
libxml's quirks, ICU, the serialisation byte format, destructor timing tied to reference counting. The
history is unambiguous. Facebook built a PHP implementation with a large team, ran their own site on it,
and then dropped PHP support because tracking php-src was unsustainable for them. Quercus is dead.
PeachPie survives as a small team with a long compatibility tail. The implementation that works,
Playground's php-wasm, compiles php-src rather than reimplementing it.

It is also the wrong shape for this project twice over. Our customer cannot install a PHP extension, let
alone a runtime, on shared hosting. And the method's own claim is that the application is kept whole while
what is under it is replaced; owning the language the application is written in is the opposite of that.

**Rewriting the code before it runs.** php-src stays the runtime, so the 964 functions stay PHP's and there
is no compatibility tail to maintain. The rewrite happens once per plugin version, offline and cached, so a
request pays nothing. nikic/PHP-Parser is the mature tool for it. And it reaches the doors PHP refuses at
runtime: `global $wpdb;` becomes a mediated accessor, which is the `$GLOBALS` interception the language
forbids; `ReflectionProperty::setAccessible` becomes a checked call, which closes I5's fourth class; a
direct call into another participant's function becomes a checked call, which closes the third; and a check
inserted in a loop header gives the timeout per participant that the BEAM has and PHP does not.

What bounds it is the code the rewrite cannot follow, because a call assembled at runtime goes around it.
`wp/audit/dynamic.php` counts that, and the first version of this count was wrong in the instructive way:
it reported 12,362 unfollowable constructs by treating `Foo::$bar`, an ordinary static property read, as
dynamic dispatch. Corrected:

| construct | occurrences |
|---|---|
| a function named by a variable, `$f(...)` | 2,465 |
| `call_user_func` and `call_user_func_array` | 947 |
| a class named by a variable, `$cls::...` | 704 |
| a method or property named by a variable | 572 |
| `new $class` | 553 |
| a variable variable | 92 |
| `eval` | 27 |

Five thousand three hundred and sixty in all, across 28 participants, and none of them is clean. So the
rewrite is sound only if the dynamic dispatch is mediated too, which is possible: `call_user_func` and
`$f(...)` can be rewritten into a checked dispatcher that applies the same policy at the moment the name
becomes known. `eval` cannot, and 27 occurrences is a tail small enough to treat as a policy failure and
report. That is a verdict the audit should carry.

**Patching php-src rather than replacing it.** This is a different proposition from the one above and a
much better one: take the engine and change the few lines that make `$GLOBALS` special, rather than owe 964
functions. Two things are worth knowing before anyone tries.

The patch is small for `$GLOBALS` and large for the door that is actually used. WordPress and its plugins
reach shared state with the keyword, not the array:

| | occurrences in 32,082 files |
|---|---|
| `global $x;` | 6,774 |
| `$GLOBALS` | 1,011 |

The keyword compiles to a bind against the engine's symbol table and never touches `$GLOBALS`, so
intercepting it means making the symbol table itself interceptable. That is a hash table the engine
touches from everywhere, and putting a handler in front of lookups costs something on every global access.
Freeing `$GLOBALS` alone would catch one access in seven.

Where it belongs is after the cut-over, which is most of the product's life. The site lands on the stack
the migration specifies, with the kernel beside it and PostgreSQL under it, so whoever runs that stack
chooses the PHP as well. The only place a stranger's environment binds us is the audit and the capture,
which run before the move and need no engine of their own.

That makes the stronger mechanism the right one, and it is an extension rather than a fork. A C extension
loads into an unmodified PHP, so there is no divergence from upstream to carry and no security release to
chase, only a rebuild per minor version. It can hook the compiler's AST, which is the on-disk rewrite done
inside the engine with nothing rewritten on disk, and it can install VM-level checks, which see a call
assembled at runtime and `eval` alike. That is the tail the rewrite cannot reach: 5,360 dynamic constructs
and 27 `eval`s. A fork buys one thing an extension cannot, the compiler's `$GLOBALS` restriction itself,
and the keyword count says that is worth one access in seven.

So the order is: rewrite the files to prove the mechanism, then move the same rules into an extension once
the target stack is ours, and fork only if the `$GLOBALS` restriction turns out to matter.

**Targeting a PHP before 8.1, where `$GLOBALS` was still replaceable.** No, and for the product's own
reason. The engagement exists because a PHP version loses support on 1 January 2027. A mechanism that
needed the expiring version would depend on the condition it is sold to cure, could not run on the PHP the
site is moving to, and would arrive with its own expiry date. The restriction also landed because the old
`$GLOBALS` blocked engine optimisations, so the language is moving away from it. Rewriting the code makes
the question moot: the `global` door opens on 8.3 and later, by changing the code that walks through it
rather than by asking the language for a key.

## The audit was measuring the wrong axis (30 November 2026)

January forces one question and the audit was answering another. PHP 8.2's security fixes end on 1 January
2027 and 53 percent of reporting sites are at or below it, so what the owner is told is "move to a
supported PHP", and what the consultant is paid to answer is what that breaks. The audit measured whether
the site's SQL survives a move to PostgreSQL, which is our question rather than theirs.

`wp/audit/phpcompat.php` answers theirs, on the same tokeniser. It takes a target version and reports what
the installed code does that the target has removed or deprecated, with the plugin's own `Requires PHP`
header beside it. Two corrections were needed before the output was worth reading, and both are the same
mistake as the earlier ones.

Severity has to be relative to the target. The first run reported `utf8_encode` as "removed in PHP 9.0",
which is true and irrelevant to a move to 8.4. And a call has to be checked for its guard, because
`if ( function_exists( 'get_magic_quotes_gpc' ) )` is the standard idiom and reporting the call inside it as
a break is crying wolf for the fourth time in a day.

With both corrected, on the bed, for a target of PHP 8.4:

| finding | participants |
|---|---|
| `utf8_encode`, deprecated in 8.2 | 7 |
| an implicitly nullable parameter, deprecated in 8.4 | 7 |
| `key_exists`, deprecated in 8.4 | 3 |
| `strftime`, deprecated in 8.1 | 2 |
| `${var}` interpolation, deprecated in 8.2 | 2 |
| `mysql_query` and friends, removed in 7.0 | 2 |
| `get_magic_quotes_gpc`, removed in 8.0, unguarded | 2 |
| the same call behind a guard | 1 |

Four participants call something the target has removed, with no guard: All-In-One WP Migration and
UpdraftPlus reach for the `mysql` extension that went in PHP 7.0, and Loco Translate and WP-Optimize call
`get_magic_quotes_gpc`, which went in 8.0. Each is a fatal error if the line executes, and whether it
executes is the same question the SQL findings raise.

**The verdict instrument for this axis exists and is cheaper than the SQL one.** Run the site on the target
PHP with `E_ALL` and collect what fires, attributed to the file that caused it. That is the exact analogue
of the capture, and it is definitive rather than suggestive.

**And the bed is the wrong specimen to prove it on.** Its plugins are current versions, installed a day
ago, so the traffic produced no deprecation notices at all on PHP 8.3. A real target has plugins frozen two
to four years back, which is where the findings live. Testing the PHP axis properly needs a bed built from
old plugin versions, which wordpress.org still serves. That is the same move as the harder bed of
experiment #2, applied to the PHP axis rather than to the data.

## I8: the outbound surface, which is what decides quarantine (30 November 2026)

Every argument about isolation so far counted traffic *into* a plugin. Nothing counted traffic out, and
that is the half that decides whether a boundary is affordable, because a quarantined plugin still calls
`get_option` and `add_action` and every one of those has to come back. `wp/i8/outbound.php` counts it, and
`wp/i8/surface.php` splits it by whether the call needs WordPress at all.

WordPress defines 4,593 functions of its own. What the plugins actually call:

| plugin | files | distinct WP functions | call sites |
|---|---|---|---|
| classic-editor | 1 | 53 | 186 |
| duplicate-post | 51 | 62 | 181 |
| wordpress-importer | 237 | 88 | 299 |
| contact-form-7 | 171 | 155 | 1,686 |
| akismet | 29 | 126 | 1,090 |
| wp-mail-smtp | 738 | 241 | 6,824 |
| wordfence | 475 | 226 | 7,712 |
| elementor | 2,268 | 480 | 12,139 |
| woocommerce | 3,660 | 825 | 46,976 |
| jetpack | 2,365 | 873 | 34,394 |

Then the split that matters. Contact Form 7's five most frequent calls are `__()`, `esc_html()`,
`apply_filters()`, `add_action()` and `wp_parse_args()`, and three of the five touch no state: they
translate, escape and merge arrays. A function with no state can live inside the quarantined runtime and
cost nothing. Classifying by the file WordPress defines each function in, which is WordPress's own division
of labour rather than a list we invented:

| plugin | pure | hook | state | unclassified | must cross |
|---|---|---|---|---|---|
| classic-editor | 8 | 6 | 21 | 18 | 27 of 53 distinct, 120 of 186 sites |
| duplicate-post | 11 | 5 | 33 | 13 | 38 of 62 distinct, 109 of 181 sites |
| wordpress-importer | 23 | 4 | 37 | 24 | 41 of 88 distinct, 82 of 299 sites |
| contact-form-7 | 54 | 6 | 44 | 51 | 50 of 155 distinct, 426 of 1,686 sites |
| woocommerce | 174 | 9 | 281 | 361 | 290 of 825 distinct, 12,298 of 46,976 sites |

**So a quarantine boundary for a small plugin is about thirty functions wide.** Twenty-seven for Classic
Editor, thirty-eight for Duplicate Post. Put the pure helpers inside the runtime, proxy the rest. Against
the inbound figure from I1, where nine of twenty-nine participants receive under a hundred crossings a page
view, that is a finite and small engineering problem rather than an argument.

**And the state accessors are not a new boundary.** A quarantined plugin's `get_option` is a request for the
site's state, which is exactly what the broker already mediates at the database door with a policy
attached. Quarantine does not add a layer; it moves a participant to the far side of the layer that exists.
That is why the surface is small: the hook door and the database door are already built, and the third
bucket is a library to copy rather than a boundary to cross.

**What this does not settle.** The unclassified column is 18 to 51 functions wide and some of it will have
to cross; classifying by defining file is coarse. Call sites in the source are not calls per request, and
the per-request volume is still unmeasured. The correctness risk of I2 is untouched: 1.1 percent of
crossings carry objects, and a filter that mutates one in place and expects the caller to see it will fail
silently whatever the cost turns out to be. And this is one bed.

### What `eval` actually is on a real site

`eval` is the construct that defeats a source rewrite, so its frequency decides how leaky that approach
is. `wp/i8/evaluse.php` finds every site with the tokeniser and separates a plugin's own code from the
libraries it vendors.

| | |
|---|---|
| sites matched in all | 269 |
| of those, `assert()` with an expression | 242 |
| genuine `eval` | 27 |
| `eval` in a plugin's own code | 1 |
| plugins with any `eval` at all | 7 of 30 |

The 242 `assert()` calls are not `eval` and should not have been counted as a risk: every one takes an
expression, which modern PHP compiles as an ordinary call and can remove entirely with
`zend.assertions=-1`. Only `assert('a string')` is `eval` wearing a hat, and that form has been deprecated
since PHP 7.2. None of the 242 uses it.

The 27 real ones sit in five vendored libraries and one plugin:

| where | what it does | avoidable |
|---|---|---|
| Twig, in Elementor and MailPoet | `eval('?>' . $content)`, compiling a template | yes, Twig's file cache compiles to disk instead |
| phpseclib, in Site Kit and UpdraftPlus | generating specialised big-integer arithmetic | yes, it has slower non-generating engines |
| Doctrine, in MailPoet | generating proxy classes | yes, Doctrine can write proxies to files |
| Carbon, in MailPoet | an anonymous class for a trait | no |
| HTMLPurifier, in WPForms | reading its own configuration | no |
| TablePress's EvalMath | evaluating a table formula | no, and it does not need to be |

**The one case in a plugin's own code is the easy one.** TablePress evaluates arithmetic for spreadsheet
formulas, `eval( '$stack->push( ' . $function_name . '( $op1 ) );' )`. What it evaluates is a maths
expression built from its own parser, never a WordPress call, so a rewrite that mediates WordPress access
loses nothing by not seeing inside it.

**And `eval` defeats a rewrite, not a boundary.** This is the part that matters for the argument. Rewriting
the source cannot see the string that `eval` is handed. A quarantined runtime, or checks installed in the
VM by an extension, see it exactly as they see everything else, because the compiler compiles the string
and the VM runs the result inside the same sandbox with the same imports and the same policy. So the
leakiest part of the cheapest mechanism is free in the stronger one, and the measurement says the leak is
27 sites in five libraries, three of which can be configured not to do it.

### Which libraries belong to WordPress and which the plugins bring

A vendored library belongs to the runtime that uses it, so for isolation it travels with its plugin. That
turns out to matter for a reason that has nothing to do with security. `wp/i8/libraries.php` reads
WordPress's own bundled directories and the plugins' Composer records.

**WordPress ships ten libraries of its own**, the largest being php-ai-client at 146 files, sodium_compat
at 108, SimplePie at 82 and Requests at 65, then ID3, IXR, Text_Diff, PHPMailer, pomo and the abilities
API. Those are shared by every participant through WordPress, so a quarantined plugin that calls into them
is calling shared code, which has to be copied in or crossed like anything else.

**Seven of the thirty plugins carry a Composer record**, declaring 99 package entries over 88 distinct
libraries. Ten of those libraries are brought by more than one plugin, and in every one of the ten at least
one copy sits in a plain `vendor/` directory rather than a prefixed one, so the class names are contested
and load order decides the winner:

| library | plugins | versions |
|---|---|---|
| guzzlehttp/guzzle, promises, psr7, psr/http-message, getallheaders | UpdraftPlus, W3 Total Cache | two each |
| automattic/jetpack-autoloader | Elementor, Really Simple SSL, WooCommerce | three |
| symfony/polyfill-mbstring | Contact Form 7, UpdraftPlus | two |
| team-updraft/common-libs, lib-onboarding-wizard | UpdraftPlus, WP-Optimize | two |
| psr/log | UpdraftPlus, WP-Optimize | one, so no contest |

Eight libraries at differing versions on one ordinary site, with the winner decided by whichever plugin
loaded first. The Jetpack autoloader is the exception that proves the pain: it exists because Automattic
had to build a runtime version-picker to survive this.

**So isolation solves a problem that is not security, and the problem is a daily one.** Two plugins in two
runtimes each get their own Guzzle, and the collision stops existing. That is a plainer argument for
quarantine than confinement is, it is measurable on any site before anything is built, and it is the kind
of thing a consultant has already been bitten by.

**It also raises the leverage of a recipe.** A construct found inside `guzzlehttp/guzzle` is a finding about
Guzzle at a version, not about the plugin, so one recipe covers every plugin that ships it. The earlier
figure of 2.8 plugins per construct was measured per plugin; keyed on library versions the multiplier is
larger, and the catalogue gets a second index.

**The undercount is worth stating.** Twenty-three of the thirty plugins vendor code without a Composer
record, so 88 distinct libraries is a floor rather than a count. Detecting those needs namespace roots and
known file signatures rather than a manifest, which is more work and would only make the collision figure
worse.

## I9: the risk every boundary shares, tested without building one (30 November 2026)

Every surviving isolation option is a boundary, and every boundary copies values rather than sharing them.
They therefore share one risk, which I2 named and nothing had tested: WordPress passes the post, the query
and the cart by reference, so a callback that mutates an object in place and expects the caller to see it
breaks across any boundary that copies, silently and without an error.

That risk can be tested without building a boundary. `wp/i9/copy-boundary.php` brackets every hook a chosen
participant listens on with a serialise and unserialise, at the front and the back of the dispatch, so the
callbacks see copies exactly as they would across a process or a runtime. Nothing crosses a socket, so what
is measured is the semantics alone.

Run against Contact Form 7, with 51 of its hooks bracketed:

| | baseline | with the copy |
|---|---|---|
| traffic oracle | 39 requests, 0 failures, 1 order | 39 requests, 0 failures, 1 order |
| the home page | 67,171 bytes | 67,171 bytes, 6 of them different |
| the shop page | 92,404 bytes | 92,404 bytes, 6 of them different |
| copies made in one admin request | | 3,694 |
| values that could not be copied | | 0 on those hooks |

The six differing bytes are a timestamp inside LiteSpeed Cache's HTML comment, `20:57:26` against
`20:58:12`. Everything else is byte for byte.

**So the objection did not materialise, for this plugin.** The semantics of a copying boundary survived a
full traffic round including a checkout, which is the thing I had been treating as the blocker for
quarantine and for wasm alike.

**One value could not be copied, and it is instructive.** `WP_REST_Server`, handed to `rest_api_init`,
eight times. A REST server holds route handlers, which are closures, and closures have no serialisation. So
a quarantined plugin that registers REST routes needs that object mediated rather than copied, which is the
same answer as for `wpdb`: a handle to a thing on the other side, not a copy of it.

**What this does not settle.** One plugin, 51 hooks, one traffic round. The plugins whose hooks are richest
in objects and references are the large ones, WooCommerce above all, and they are not quarantine candidates
but they are where this test would fail if it fails. Running it against WooCommerce's hooks is the next
measurement, and it is now an afternoon's work rather than a project, because the instrument exists.

### What a wasm build of PHP cannot run, measured

The reason recorded for setting the wasm route aside was ownership: php-wasm belongs to Playground, which
built it to make WordPress reachable without a server rather than to confine anything. The other objection
raised in discussion was that it does not support every plugin. That one is measurable, so here it is.

`wp/i8/extensions.php` asks PHP which extension owns each function and then counts the calls the installed
code makes. Playground's build configuration comes from the Dockerfile in its own repository.

Forty extensions are called. The ones Playground's build does not include:

| extension | plugins calling it | calls behind a `function_exists` or `extension_loaded` guard | calls with no guard nearby |
|---|---|---|---|
| apcu | 15 | 2 | 48 |
| posix | 11 | 21 | 11 |
| sodium | 8 | | |
| intl | 7 | | |
| bz2 | 3 | 2 | 7 |
| sockets | 3 | 4 | 13 |
| pcntl | 3 | 24 | 0 |
| gmp | 3 | 6 | 53 |
| ftp | 2 | 2 | 50 |
| shmop, sysvsem, sysvshm, readline | 1 each | 1 | 17 |

Everything else the plugins call is in the build, including curl, openssl, mbstring, iconv, libxml,
SimpleXML, gd, mysqli, zlib, session, bcmath and fileinfo. So the gap is narrower than "wasm cannot run
WordPress plugins" and wider than nothing.

**The unguarded counts overstate it, and the file names say why.** The 48 bare apcu calls are in Composer's
`ClassLoader.php`, which is its APCu-accelerated autoloader and is only used when that mode is chosen. The
53 bare gmp calls are in phpseclib's `GMP.php`, one of several maths engines it selects between at runtime.
The 50 bare ftp calls are UpdraftPlus's FTP storage backend, used if the user configured FTP. The shmop
calls are WooCommerce's shared-memory GeoIP reader. In each case the guard is structural, one level above
the call: the class is never instantiated unless the extension is there. A token-window check cannot see
that, which is a limit of the measurement rather than a finding about the code.

**What a wasm build genuinely cannot have is the process and socket class**, because there are no processes
and no raw sockets to have. `pcntl` is fully guarded, 24 calls to 0. `posix` has eleven unguarded calls, in
an SFTP implementation and Jetpack's block scanner. `sockets` has thirteen, all in one UDP client in Site
Kit, which is telemetry.

**So the honest form of the objection.** Features degrade rather than plugins failing: backups over FTP,
shared-memory caches, a telemetry socket, a faster maths engine. That is a real cost and it is not the same
as a plugin refusing to load. The decision not to build on php-wasm still rests on the ownership argument
and on the architectural one, that Playground compiles PHP to run a whole WordPress rather than one plugin
inside a larger site, and splitting a request across instances is not something it does.

## I3: quarantine built and measured (30 November 2026)

The experiment the isolation plan listed and nobody had run. One plugin in a PHP worker of its own, the
rest of the site unchanged, the oracle over both, and the pages compared byte for byte.

The pieces are in `wp/i3/`. `shimgen.php` generates the guest's shim from what the plugin actually calls,
so the function list is read rather than guessed. `guest.php` is the worker: it holds the plugin, its
vendored libraries and the shim, and does not load WordPress. `bed-quarantine.php` is the host side: it
removes the plugin from the active list so WordPress never loads it in process, asks the worker which hooks
it registered on, installs a proxy for each, and answers the worker's calls into WordPress while it waits.

| | classic-editor | duplicate-post |
|---|---|---|
| functions the shim forwards | 46, of which 4 pure | 57, of which 8 pure |
| WordPress globals the plugin reads | 6 | 9 |
| traffic oracle, in process | 39 requests, 0 failures, 1 order | the same |
| traffic oracle, quarantined | 39 requests, 0 failures, 1 order | the same |
| median page time, in process | 0.697 s | 0.692 s |
| median page time, quarantined | 0.698 s | 0.688 s |
| dispatches out, per request | 1 | 1 |
| calls back in, per request | 6 | 21 |
| cost of the crossings, per request | 1.5 ms | 5.2 ms |
| failures, and functions the host could not supply | 0 and 0 | 0 and 0 |

Over 53 requests of the second run: 89 dispatches out and 2,104 calls back, none of them failing.

The pages are identical apart from two plugins' own timestamps. The home and shop pages differ in six
bytes, which is LiteSpeed Cache's HTML comment. The post page differs in one byte of length, which is
Akismet's `ak_js` field holding `132` in one run and `45` in the other; `cmp` reports 13,648 differing
bytes because the length change shifts everything after it, which is an artefact of comparing shifted
files rather than a difference in the page.

**So the gate passes for the smallest cases.** But the page-time figures above are below this bed's noise
floor and should not be read as a cost. Twenty samples of the same page, with and without the boundary:

| | in process | quarantined |
|---|---|---|
| median | 696.8 ms | 699.1 ms |
| min to max | 678.5 to 761.3 | 674.4 to 801.7 |
| standard deviation | 19.1 ms | 25.6 ms |

The medians differ by 2.3 ms against a standard deviation of 19 to 26 ms, so page time cannot see the
boundary at all. The cost is nonetheless real and measured directly inside the request, where the worker's
log reports 5.1 to 5.3 milliseconds of dispatch and 0.3 of serving. That the directly measured 5.5 ms is
larger than the observed 2.3 ms difference is itself the evidence that the page-time instrument is not
resolving anything here.

Two things follow. The honest claim is that the boundary costs about 5.5 milliseconds a request for this
plugin and that this bed cannot distinguish that from zero in page time, not that it is free. And the page
is 697 milliseconds, which is slow; the same 5.5 milliseconds on a tuned fifty-millisecond page would be
eleven percent.

The per-crossing cost is also my framing rather than the kernel's. A JSON envelope around a base64 of a PHP
serialisation, read with `fgets`, costs about 0.2 milliseconds where a bare socket round trip is 5 to 20
microseconds. There is an order of magnitude of slack in that if it ever matters, and the number that
decides a real plugin is crossings per request, which scales linearly: a hundred crossings is twenty
milliseconds at this framing and two at a tuned one.

**Building it found two things the arithmetic had not.**

A long-lived worker carries one request's plugin state into the next. The first request reported one hook
registration and the second reported five, because the first request's dispatches had added more. The
worker now loads the plugin once in a parent and forks per connection, which is the pre-fork model and
also pays the 1.63 second load cost once rather than per request.

And the plugin reads WordPress globals directly. Classic Editor compares `$wp_version` before deciding what
to register, and in a guest that variable is simply absent, so `version_compare` received null and the
plugin registered the wrong hooks. This is the door measured earlier at 6,774 uses of the `global` keyword
against 1,011 of `$GLOBALS`, arriving exactly where that measurement said it would. The handshake now
carries the globals the plugin reads, scanned out of its code: six for Classic Editor, nine for Duplicate
Post.

**What this does not show.** Both plugins are admin-facing, so the front-end pages barely exercise them;
one dispatch a request is the floor rather than the typical case. A plugin that works on the pages being
served, Contact Form 7 with its 155 forwarded functions, is the next specimen. The globals are copied one
way at the handshake, so a plugin that writes a global the host should see is unhandled and undetected. And
everything here is one request at a time.

### I3 against a plugin that works on the page

Classic Editor and Duplicate Post are admin plugins, so one dispatch a request was the floor rather than
the case. Contact Form 7 renders a form on the page and registers REST routes, and it has 147 functions to
forward against their 46 and 57. Running the same gate against it produced the numbers I wanted and three
more faults, each of which only appears when the thing is built.

| | classic-editor | duplicate-post | contact-form-7 |
|---|---|---|---|
| functions forwarded | 46 | 57 | 147, of which 33 pure |
| hook registrations proxied | 1 | 1 | 19 |
| dispatches out, per request | 1 | 1 | 67 to 125 |
| calls back in, per request | 6 | 21 | 178 to 312 |
| cost of the crossings | 1.5 ms | 5.2 ms | 27 to 40 ms |
| page time, in process | 0.697 s | 0.692 s | 0.685 s |
| page time, quarantined | 0.698 s | 0.688 s | 0.727 s |
| oracle | passes | passes | **two failures** |
| pages | identical but timestamps | identical but timestamps | **156 bytes different** |

Over 53 requests of the Contact Form 7 run: 35,805 dispatches out and 43,978 calls back, at about 0.09
milliseconds a crossing. That is a real cost this time: 40 milliseconds against a noise floor of 20, so
roughly six percent of a page that is already slow.

**And the run is not correct, so that cost is an overestimate.** The inline configuration Contact Form 7
emits appears twice in the quarantined page, and the `cached` key it normally carries is missing. A
callback is running more than once.

**The four faults, in the order they appeared.**

*A long-lived worker carries plugin state between requests.* The first request reported one hook
registration and the second five. Fixed by loading the plugin in a parent and forking per connection,
which also pays the 1.63 second load once.

*The plugin reads WordPress globals, and a guest has no symbol table of WordPress's.* Classic Editor
compares `$wp_version` before registering anything, got null, and registered the wrong hooks. Fixed by
scanning the globals each plugin reads and carrying them at the handshake: six for Classic Editor, nine for
Duplicate Post, five for Contact Form 7.

*The protocol must be re-entrant in both directions.* WordPress's dispatch is re-entrant: a plugin's
callback fires a hook, the host runs everyone listening, and one of those is another callback of the same
plugin, which arrives at the guest while its own call is still outstanding. A request-and-answer protocol
deadlocks there, and did: every page stalled for exactly the five-second socket timeout whatever the
crossing count, which is why the first Contact Form 7 run showed fifteen seconds a page. Fixed by having
the guest serve dispatches while it waits.

*Re-entrancy then needs identity on the dispatch, which it does not yet have.* The guard that stops a loop
keys on the hook's name, so a callback reached twice by two different routes runs twice. That is the
duplicated inline configuration, and it is unfixed. The guard needs to name the dispatch, not the hook.

*And the host needs the guest's constants when it serves on the guest's behalf.* `register_block_type`
threw `Undefined constant "WPCF7_VERSION"` in the host, because the plugin defines that constant and the
plugin is not loaded there. The dependency is not one-way: the host executing a function for the guest can
need things that exist only in the guest. Unfixed.

**What this adds up to.** Quarantine is buildable and the cost for a plugin that does front-end work is
about six percent of page time at this framing, with an order of magnitude of slack in the framing itself.
Correctness is not there: two of five faults are open, and both are in the protocol rather than in the
idea. The arithmetic of I8 and I9 predicted none of the five, which is the argument for building a thing
before costing it.
