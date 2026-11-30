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

The model has WooCommerce 11.4's transaction manager as read from the class on trunk: a depth counter, START TRANSACTION at depth zero, a named savepoint above it, release or rollback-to on close, COMMIT or ROLLBACK at depth one, and no check of who calls close. Under it is the connection with MySQL's rules: a START TRANSACTION inside a transaction commits it, COMMIT and ROLLBACK end the whole transaction, DDL commits. The extensions may write, use the manager, or issue raw START TRANSACTION, COMMIT, ROLLBACK and DDL. The properties are P1, a write made inside the span is durable only by the owner's commit through the manager; P1b, nobody but the owner ends the span; P3, no transaction is open when the request ends.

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

