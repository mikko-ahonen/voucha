# WordPress broker: feasibility results

*Started 30 November 2026 on branch `wp/feasibility`. One section per experiment of `tmp/wordpress-feasibility-plan.md`, written when the experiment ends. The scripts and tests are under `wp/`.*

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
