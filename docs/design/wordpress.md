# Secure WordPress runtime on voucha

*Version 0.3, 30 November 2026. Replaces the 0.1 proposal in `wp.md`. The broker of sections 6 to 8 is
built and runs a site from PostgreSQL; `wordpress-broker-implementation.md` has the stage status and
`wordpress-feasibility-results.md` the evidence. The plugin isolation of section 13 was measured and does
not pay for itself; `wordpress-php-isolation-plan.md` records why.*

## 1. Objective

The goal has two levels. The far one is to **replatform** an existing WordPress site, painless for its owner and inexpensive for its host: the application, core, plugins, themes and the editor, stays as it is, and the platform under it, the database, the transaction, the effects, the execution model and in the end the runtime, is replaced by a sustainable and secure one. This is not a reimplementation of WordPress. Nothing in the application is rewritten by hand; where a plugin's code must change, a tool changes it mechanically and the verdict says whether it still behaves. The near one is a layer that makes the site safer today, with WordPress unchanged, and that is worth running even if the platform never goes further.

The layer runs an existing site, core and plugins unchanged, and enforces what the site today gets by convention. It keeps the shared transaction of the plugin hierarchy correct, confines each plugin's database access to what it was granted, records outbound calls as effects with a declared policy for unknown outcomes, and migrates the site's database from MySQL to PostgreSQL with a measured verdict. Each of these is a security or correctness gain on its own.

The same layer is the replatforming path. Once a site runs under it, every plugin is a described component: the tables and rows it touches, the statements it issues, the transactions it joins, the effects it requests. The platform then takes over one layer at a time under the unchanged application, the database first, the transaction and the effects next, the execution model last, with the differential verdict of section 9 as the test at each step. Section 14 says what the platform is and in what order it arrives.

The **site** is the unit. One install, its plugin set, its data. The project does not port WordPress. It migrates sites.

The site this design is for has transactions, a shop or a membership. A site that is only content has a cheaper exit, spidering it to static HTML, which ends its maintenance for good. The design does not compete with that exit.

WordPress is the first reference application outside the repository's examples. The voucha runtime runs as it is. The Elixir runtime of the 0.1 proposal is the last layer of the platform and is the subject of section 14.

## 2. What the investigation found

The design rests on five facts about WordPress as it stands in November 2026. The fifth is from the survey in `research/wordpress-status-2026-11.md`.

1. **The plugin hierarchy shares one transaction where WooCommerce opens one, and it is building a manager for it.** On trunk, unreleased, WooCommerce has a transaction manager, `DatabaseTransaction::run()`, written for its abilities write path after a deadlock there let a write report success after the database had rolled it back. One caller owns the transaction. A depth counter tracks nesting, each nested start becomes a named savepoint, and a filter on every query catches deadlocks, lock-wait timeouts and snapshot conflicts and turns them into a rollback and a 409 error. The class docblock warns that a raw START TRANSACTION, COMMIT, ROLLBACK or DDL statement from any participant ends the transaction implicitly. The span is real, nested, and defended by convention alone. The checkout is not in it, in any version. The released WooCommerce 11.3.1 opens no transaction during a checkout, the only caller of its transaction helper is the fulfilments store, and the manager on trunk is not on the checkout path, so an order is written in autocommit, one statement at a time (feasibility results, E4). WooCommerce's tracker carries the consequences as open issues: a checkout that is not atomic (#43770), orders with the right total and no line items after a failed retry (#70970), and duplicate orders from concurrent checkouts (#62659).
2. **The in-memory object cache is not rolled back.** A value cached during a span survives the span's rollback and is served for the rest of the request.
3. **Outbound calls run outside any transaction.** The checkout saves the order and then calls the payment gateway. A timeout at the gateway leaves no record of an unknown outcome, no idempotency key and no policy.
4. **A translation layer under WordPress is the only sanctioned route to another database.** Core decided so in 2007 and has not changed. Text-rewriting layers never finished, because they translate an open set. The 2025 SQLite driver finished, with a complete MySQL parser and a corpus of 70,000 queries, and its pipeline is built for further backends.
5. **Half the sites run PHP that loses support in January 2027, and that freezes their plugins.** On 28 November 2026, 53 percent of the sites reporting to WordPress.org ran a PHP version unsupported from 1 January, and 31 percent one already unsupported. WordPress refuses to update a plugin whose new version needs a newer PHP, so such a site keeps its last plugin versions and their vulnerabilities. Exploits come through plugins, not PHP. These sites sit on shared hosts, and the host operates them: it patches PHP after its end of life, isolates each site at the operating system level, blocks dangerous PHP functions, and hardens the install as if the web user were already compromised. What the host lacks is confinement inside the database.

The behaviours of MySQL, WordPress and PostgreSQL that the implementation has to match, one entry each
with the mechanism and where it is handled, are collected in `quirks.md`.

## 3. Why this is possible now

Ports of WordPress to PostgreSQL have been tried since 2007 and none finished. Nine things are different, and the feasibility experiments of 30 November 2026 (`wordpress-feasibility-results.md`) measured most of them.

1. **The whole dialect is parsed.** Statements are read into a syntax tree by a complete MySQL parser and regenerated, where the earlier ports rewrote text with patterns and could never finish.
2. **Automation is cheap.** A model writes and runs the capture, the classifier, the replay and the rules in a day, so the work that defeated volunteer maintainers is a script.
3. **The approach is iterative because of that.** Every disagreement the replay finds becomes a rule in the emulation layer with a test attached, the loop the invariant generator runs, and the corpus grows with each site.
4. **It is a migration, not an alternative backend.** The target is a site's data and semantics moved once, with the runtime layer as the safety net, not a second backend kept in step with core forever.
5. **A verdict per statement shape.** The replay against the site's own data gives every shape a yes, a no, or a named reason. The earlier ports found out in production.
6. **The set is small and closes.** A site's statements are a few hundred shapes, and the set stopped growing after seventy requests on the bed.
7. **Attribution.** The shim says which plugin issued which statement, so the residue is actionable per plugin: freeze it, rewrite its SQL strings, or replace it.
8. **The target stands still.** Old PHP freezes a site's plugin set, so the migrated set stops moving and the migration is one-shot.
9. **One site at a time.** The deliverable is a project run with a tool, with a work list and a done state, and not a ready-made replacement that promises compatibility for any site. A tool can refuse a site; a product cannot.

Two things outside the project changed too. PostgreSQL now answers the behaviours that defeated the first ports natively: ON CONFLICT for ON DUPLICATE KEY, nondeterministic ICU collations for case-insensitive comparison, transactional DDL, SET LOCAL ROLE, jsonb, and logical replication for the cut-over. And WordPress itself maintains a complete MySQL parser with a corpus of 70,000 queries and is merging it into core, so the parser is no longer the port's burden and the dialect has a reference to test against.

## 4. The customer

The site being rescued belongs to a small business. The person doing the rescue is the consultant it hires
occasionally, and only when something is unavoidable. The owner is never involved beyond paying, and the
consultant is the operator: the one who reads the residue list, approves the grants and decides the
cut-over.

That is a judgement about where the neglect sits and about who holds the budget. A host patches PHP, ships
WordPress's automatic updates and watches its own fleet, so a hosted site's core is usually current. What
goes stale is plugin code on a site nobody is paid to look after between emergencies. The owner spends
nothing until spending is forced, which means the product has to arrive at the moment of the emergency and
be finishable in one engagement.

**The two environments, which are not the same environment.** The engagement has a before and an after, and
only the before is somebody else's. Beforehand the tool reads the site where it stands, and the site stands
on whatever the owner bought years ago: no root, no control over the PHP pool, often no shell. The audit is
read-only and needs nothing but file access, and the capture needs a drop-in copied into place. That is the
whole of what has to work in a stranger's environment.

Afterwards the site runs on the stack the migration specifies, because it runs on voucha: the kernel beside
it, PostgreSQL under it, the PHP runtime one layer down. Whoever runs that stack chooses the PHP too. So
every mechanism that needs the stack is available after the cut-over and none of them is available before
it, which is a division of the work rather than a limit on it.

One engagement rather than a retainer is a constraint on both halves, and it is the real one. The
consultant is paid once, so the tool has to answer before it asks for commitment and finish inside a day.

**On MySQL the broker is a diagnostic, not a guarantee, and the difference is measured.** MariaDB 11.4 has
no row-level security: `CREATE POLICY` is a syntax error. Its `SET ROLE` works inside a transaction but is
scoped to the session, so it is still in force after a rollback, and `SET LOCAL ROLE` does not exist. So on
MySQL the policy has exactly one enforcement point, the drop-in. Section 8's property holds only while all
three of its parts hold, and the third is that the database is reached only through the broker. On MySQL
that part is an assumption with nothing behind it, and one plugin of the 27 on the bed already breaks it by
taking `wpdb`'s connection handle and calling `mysqli_real_query` on it. On PostgreSQL the same bypass
meets the participant's role and the row-level policy and is refused.

What the broker on MySQL does give is worth having and worth naming honestly: which plugin issued which
statement, one transaction per request, a refusal log, and the hook policy. That is a diagnostic a
consultant can show an owner. It is not the guarantee.

**So the product is the migration, and the security is what the migration buys.** That is not a harder
sell, because the move is already compulsory. The PHP version on 53 percent of installations loses support
on 1 January 2027, WordPress will not update a plugin whose new version needs newer PHP, and the sites that
matter here are therefore frozen. The owner will pay for exactly one thing: making the site supported again
without breaking it. The consultant's alternative is auditing twenty-seven frozen plugins by hand, which is
work without an end. Ours is a tool that moves the site with a verdict per statement shape and a rollback,
and leaves behind a database that can enforce what the plugins may write.

The host is neither the customer nor the enemy. It is a later channel for the same broker across a fleet,
and the likely buyer of the fleet version. Hosts can solve their own problems, or build on this one.

## 4a. The front door: point it at a site and get an answer

The first thing the tool does is tell the consultant whether the job is worth quoting. Point it at an
installation and it reports one of four answers with the reasons behind each.

| | meaning |
|---|---|
| GREEN | every construct found is one the driver handles and the schema carries over: convert it |
| YELLOW | convert it after named work: remove a plugin, turn off a database cache, re-encrypt a column |
| RED | something here cannot be carried, and the report says what |
| UNKNOWN | the code holds something that may or may not run, and only watching the site will say |

The fourth answer is the one that makes the other three honest. A scan of the code cannot decide, and two
rounds of being wrong taught the rule. A pattern over the source read the English word "handler" in a
comment as MySQL's HANDLER statement. Reading only string literals, with PHP's own tokeniser, still read
the sentence "because a handler can read that spelling" inside an error message. And a string that does
look like a statement still proves nothing, because Wordfence carries SQL fragments as test data inside its
own injection parser. So the static phase proposes questions and the capture answers them: every statement
in the capture went to the database, so it is SQL by definition and it is attributed to the participant that
issued it.

That is also why the broker on MySQL earns its place without being the product. Learning mode is the
instrument that turns the scan's questions into a verdict, and it runs on the site as it stands, with no
migration and no risk.

## 4b. What can be mediated, and why that is a fact about PHP

The broker works by standing where the application reaches a resource. It is worth knowing how many such
places exist, because the answer bounds the architecture and it is a property of the language rather than of
our effort.

A door can be mediated when the application reaches the resource by calling a method on an object the host
can replace. PHP lets that be intercepted completely. WordPress has three such doors, and all three are
now in hand: `$wpdb` for the database, `$wp_object_cache` for the cache, and the hook table, which core
reaches as `$wp_filter[$tag]->add_filter(...)` and duck-types, so it takes any object with those methods.

Everything else WordPress shares is reached in ways PHP cannot intercept, measured on PHP 8.3.32:

| attempt | result |
|---|---|
| assign an object to `$GLOBALS` | compile-time fatal: `$GLOBALS` can only be modified as `$GLOBALS[$name] = $value` |
| bind `$GLOBALS` by reference, assign an array, unset it | the same fatal, and it is not catchable |
| pass `$GLOBALS` to a function by reference | `Error`, it cannot be passed |
| read a declared public property | read directly, `__get` never fires |
| read it after `unset`, so `__get` can fire | intercepted, so interception costs the declared property |
| take a reference to an intercepted property | notice, indirect modification has no effect, the write is lost |
| write an element of an intercepted array | the same notice, the same silent loss |

Two consequences. A host-backed object injected as `$GLOBALS` is not possible, and would be bypassed if it
were, because WordPress reaches shared state with `global $wpdb;`, which binds the symbol table slot
directly rather than going through `$GLOBALS`. And a proxy for WordPress's own objects would fail silently
on exactly the patterns WordPress uses most, `$post->post_title` and `$wp_query->posts[3]` and the `&$this`
of a filter.

So the boundary of this architecture is three doors, and the reason is that PHP intercepts a method call
completely, a property access partly, and a reference not at all. The database door is the one that
matters, because the state behind it is the state that outlives the request.

## 5. Principles

- **Enforce, do not trust.** The broker decides what a statement may do. A plugin's discipline is not an input.
- **The site is the unit of migration and the statement shape is the unit of work.** Every shape gets a verdict. Coverage is measured, never promised.
- **One request, one declared span, intents inside it.** What must cross the request boundary is an effect, recorded in the same transaction and run after the commit.
- **Keep voucha as it is.** The kernel gains one feature, the participant that runs statements inside an event's transaction under its own identity. Nothing else in the runtime changes for WordPress.
- **Deliver the database confinement first.** Process-level isolation of PHP is a feasibility experiment, not a 1.0 deliverable.

## 6. Architecture

Five components. Three are new.

**WordPress, unchanged.** PHP-FPM runs core and plugins as today. The one configuration change points the database host at the broker.

**The attribution shim.** A small `db.php` drop-in. It tags every statement with the **participant**, found from the call stack. The participants are every plugin and theme with a frame on the stack, innermost first, and core only when there is none. A grant check passes only if every participant on the stack holds the grant. A plugin rarely writes the users table with its own SQL. It calls a core function, and core issues the statement. If the participant were the frame that issued the query, every such write would be core's and the grants would protect nothing. Under the stack rule a plugin that calls the core user functions writes users under its own name, and a plugin whose callback runs inside another plugin's flow is on that statement too, which closes the confused-deputy case. The shim adds the request id and the nesting depth WordPress believes it is at. The tags travel as a trailing SQL comment, because WordPress classifies a statement by its first word. The stack walk costs 12 µs per query (E2).

The shim also owns two cache rules. On a rollback it flushes the in-request object cache. It holds writes to the persistent object cache until the span commits, which also stops a concurrent request from reading, out of the shared cache, a value the open span has not committed and may roll back.

**The database broker.** The enforcement point is the shim. It sees every statement before it leaves PHP, so the grants, the transaction protocol of section 7, the capture and the cache rules are implemented there, in the drop-in, at a cost within noise of the page time (E2). A proxy in front of the database was the first design and is now optional: ShardingSphere-Proxy doubled the median page time on a bed with no persistent object cache, and cost 25 percent with one, against a one-request-at-a-time server (E1), so the proxy is kept for the capture on a site that cannot take a drop-in, for the migration engine's replay, and as the later form of the broker once a purpose-built one is measured under the line. The translation to PostgreSQL after a site's migration runs where the parser runs; the shim can call it in PHP, where the WordPress MySQL parser already lives, or hand statements to a JVM process beside the voucha runtime that embeds the kernel as a library. The backend is MariaDB before a site's migration and PostgreSQL after it, which is what makes the migration incremental.

**The voucha runtime.** The process layer for what crosses the request. Outbound effects with policies, durable scheduled work, and long-lived processes such as an order. Its tables live in the site's PostgreSQL database under the voucha role, which no participant holds.

**The migration engine.** A per-site pipeline that turns the site's statements into shapes, gives each shape a verdict, and cuts the site over when the residue is empty or accepted. Section 9.

## 7. The transaction protocol

Terms. A **span** is the interval between a START TRANSACTION the broker accepts and the matching COMMIT or ROLLBACK. The **owner** of a span is the participant that opened it at depth zero. A **nested start** is a START TRANSACTION issued while a span is open. Outside a span the connection is in autocommit, as WordPress expects. The **request span** is the one the shim opens itself at a request's first write and ends at shutdown, committing when WordPress answered with a status below 400 and rolling back otherwise. Because the checkout opens no span of its own, the request span is what gives an order atomicity at all, and the prototype runs the full traffic under it (E4). Whether it is the default on a commerce site is a matter of lock hold time, to be measured on a real site. Two things the prototype learned about its ends: the span's end must run after WordPress's own shutdown hook, on which WooCommerce saves the session, and the response status is read from the status_header filter, not from PHP at shutdown.

The broker applies these rules.

1. A START TRANSACTION at depth zero opens a span and records its owner.
2. A nested start becomes a savepoint named by depth. The issuing participant becomes the owner of that level.
3. A COMMIT or ROLLBACK from the owner of the current level releases or rolls back to that level's savepoint. At depth one it commits or rolls back the span.
4. A COMMIT or ROLLBACK from any other participant is refused with an error to the issuer and logged. The span is unchanged.
5. A DDL statement inside a span runs inside the transaction on PostgreSQL. On MariaDB it is refused, because it would commit the span.
6. A statement the parser rejects is refused and logged with its shape.
7. At the end of the request every open level is rolled back and logged with its owner.
8. A deadlock, lock-wait timeout or snapshot conflict marks the span lost. Every later statement in the span is refused, and the owner's commit becomes a rollback with an error.

Four properties follow, and they are what the model checks.

- **P1.** A write made inside a span is durable only if the span's owner committed it.
- **P2.** Every statement a participant runs touches only tables in its grant.
- **P3.** No span is open after the request ends.
- **P4.** No value derived from a rolled-back write is served from a cache after the rollback.

The first proof experiment models the protocol in TLA+ with participants that may issue any statement, including raw commits and DDL, and checks P1 to P3. The model is small, the protocol was written by someone else, and each counterexample is a sequence the broker must refuse.

## 8. Grants

A **grant** is the set of tables a participant may read and the set it may write. Defaults: core may read and write every WordPress table; a plugin may read and write the tables that carry its own prefix; the voucha tables belong to no participant. Everything else a plugin needs is observed during capture (section 9) and proposed as a list the site operator approves.

A table is too coarse a unit for most plugins. Their data lives in the shared core tables, as post types in the posts table, as keys in the post metadata, user metadata and options tables. A plugin that stores invoices as a post type keeps private records in a table every plugin reads. A grant on the shared tables therefore carries a **row scope**: the participant's post types, its option name prefixes and its meta key prefixes. The broker enforces the scope from the statement itself, from the values of an insert or update and the WHERE clause of an update or delete, which a database role cannot do. Learning mode observes the scopes the same way it observes the tables.

The scope confines writes and deletes, and not reads. The ordinary queries on the posts table do not constrain the post type, and rendering a page reads everything, so the broker cannot hide one plugin's rows from another without breaking the site. The invoice exposure above is a read by core, and the row scope does not close it. Read isolation on the shared tables is a matter for the new core of section 14.

Two rows get a rule of their own. Only core, and plugins granted it by name, may write rows of the users table, the `wp_capabilities` and `wp_user_level` keys of user metadata, and the active-plugins option. The rule is on those keys and not on the user metadata table, because WooCommerce, Yoast SEO and the membership plugin all write their own keys there in ordinary use, each under its own prefix (E5), and the prefix scope covers them. A SQL injection in a vulnerable plugin then cannot create an administrator or activate a plugin, which are the two steps of most published takeovers. The rule has a known hole. Membership, profile and registration plugins hold the users grant by name, because their work is writing users, and a privilege escalation inside one of them is not stopped by the broker. The broker stops the writes a plugin was never granted. That covers injection in a plugin's own queries and takeovers through the majority of plugins, which have no business with users.

The broker runs in one of two modes per site. In **learning mode** a statement outside the grant runs and is logged. In **enforcing mode** it is refused. A site starts in learning mode and the operator switches it when the log is empty for a chosen period. Only enforcing mode has the property of 8.3; learning mode is a configuration step, and a site left in it is unprotected.

### 8.1 What the grants protect

The grants exist for one set of writes, and the design names it rather than naming attacks. A **control write** is a write that changes who may act on the site or what code the site runs. There are six:

| Control write | Where it lands |
|---|---|
| a user is created, or a user's identity fields change | rows of the users table |
| a user's role or capabilities change | the `wp_capabilities` and `wp_user_level` keys of user metadata |
| a plugin or theme is activated or switched | the `active_plugins`, `stylesheet` and `template` options |
| the site's addresses change | the `siteurl` and `home` options |
| anyone may register, or the role new users get | the `users_can_register` and `default_role` options |

Everything the site does for a living, posts, orders, metadata, sessions, caches, is outside this set and governed by the ordinary grants and row scopes. The set is small, it is the same on every WordPress site, and in the capture of E9 no plugin wrote any member of it in ordinary use. That is what makes a default possible: no participant holds a control grant unless the operator names it, and the sites that need the product most are the ones whose operator never will.

**A sixth write is not protectable here, and the design says so.** Scheduled code is the `cron` option, and WordPress keeps every schedule on the site in that one row. Three of the bed's plugins write it in ordinary use, because every call to schedule an event rewrites the whole array (E9). A row-level mechanism cannot separate a plugin adding its own schedule from a plugin planting someone else's, so the option is shared between participants and the mechanism makes no claim about it. Protecting it would mean reading the serialised array and requiring that a participant only add and remove hooks it owns, which is a check on a value rather than on a row, and is not in this design.

The claim the design makes is therefore about the mechanism and not about a sample: **in enforcing mode, a statement that performs a control write runs only if every participant on its call stack holds the grant for that write.** The model of E9 checks exactly that sentence over every sequence of statements the architecture admits, and finds it false when any one of the three parts of 8.3 is removed. What follows from that about any particular vulnerability depends on whether the vulnerability's write path goes through a participant, which 8.3 states.

### 8.2 The policy is a file, not a habit

A site's **policy** is a file: for each participant, the tables and row scopes it may write, and the control grants it holds. The capture proposes it, the operator approves it, and the shim reads it. Three consequences follow from its being data rather than a judgment made per statement:

- A participant the policy does not mention has no grants. A plugin installed after the policy was written cannot write anything until the policy says so.
- The policy is auditable without running the site, and diffable between versions of it.
- The same file is what the model of section 9 is checked against, so the thing proven and the thing enforced are one artifact.

### 8.3 Complete mediation, and what is outside it

The property of 8.1 holds only if every statement that reaches the site's data passes the check. That is a property of the architecture, and it rests on three parts, two built and one the host must supply.

**One door in the application.** WordPress has a single database object, and the drop-in replaces it. Core, every plugin and every theme in the bed issue every statement through it: a search of core, the admin and nine plugins for a connection opened outside that object found none (E9), and the shim's own capture of 86,377 statements accounts for every statement the site ran. The design does not assume this of code it has not seen. A plugin that opens its own connection is a participant the shim cannot see, and the backstop below is the answer to it.

**Fail closed in the shim.** Four decisions, each the refusing side:

1. A statement the parser cannot read is refused in enforcing mode, not passed through.
2. A write whose table or row scope the shim cannot determine is refused.
3. A participant absent from the policy holds no grants.
4. A control write is refused unless the policy names the participant for that write. Core is named for all six by default; a plugin for none.

**One door to the database.** The site's database user must be reachable only through the broker. On a host, that is a unix socket or address the PHP worker cannot use directly, with the credentials the application holds valid only there. Without it, code running as the site with the site's credentials opens its own connection and the grants say nothing; with it, an unattributed connection is refused at the database and the grants hold for every path. This is the one part of the mechanism the project does not implement, and the design states it as a requirement on the host rather than an assumption about plugins.

**The backstop is coarse on MariaDB and precise on PostgreSQL, because the control writes are row-level.** The control-write rule distinguishes rows within a table: `wp_usermeta` may be written except the `wp_capabilities` and `wp_user_level` keys, `wp_options` except `active_plugins`, `siteurl` and the rest. A database grant that can express that must be row-level. MariaDB has no row-level security; its grants are table and column only, so it cannot enforce the rule at the database at all, with any role. On MariaDB the backstop is therefore only connection-level: the site's credentials accept the broker's connection and no other, and a plugin that nonetheless opens its own connection with those credentials is stopped by nothing below the broker. PostgreSQL has row-level security and `SET LOCAL ROLE`, transaction-scoped, so each participant's statements run under its own role inside the one shared transaction and a row-level policy refuses a control write even on a connection the broker did not make (measured on MariaDB 11.4 and PostgreSQL 16.2, 30 November 2026). The row-level backstop is thus a reason the migration targets PostgreSQL, not only a preference. A per-participant database role, each participant's statements running under its own role, is likewise a capability the migration to PostgreSQL brings, not one stage 1 has.

**What is outside, stated plainly.** Three classes of compromise the mechanism does not address, and saying so is part of the claim:

- **A session that is already an administrator's.** An authentication bypass anywhere, in core or in a login plugin, gives the attacker core's own grants, and every control write after it is core's by attribution and permitted by policy. The mechanism confines participants, not principals; it has nothing to say about who holds a cookie.
- **Code execution as the site's user.** A webshell can read the site's files, including its credentials, and write to the filesystem. The database part of that is closed by the single door above, and the filesystem part is not closed at all.
- **Reads.** The grants confine writes and deletes. Any participant can read any table, so a compromise that only exfiltrates is unaffected (8.0, the row scope paragraph).

The honest summary is that the mechanism removes one step from a chain: a participant that was never granted control cannot take control, however it is made to misbehave. It does not remove the chain.

Grants for large plugins converge on most of the WordPress tables. The value is not in what such a plugin may read. It is in what no plugin may write without a name on the list.

A failed statement need not end the span where the driver can undo it. Rule 7 rolls the span back when a
statement inside it fails, because on MySQL the broker cannot undo that statement and cannot know what the
participant did next. Where each statement runs behind a savepoint of its own, the failure is already
undone and the rest of the request is sound, so the span still commits. WordPress needs this rather than
merely benefiting from it: a plugin issues a statement it expects to fail on nearly every request, dbDelta
and Elementor's table check among them, and ending the request over it loses the visitor's cart.

A statement that fails costs more on PostgreSQL than on MySQL, and the span has to pay for it. MySQL leaves
a transaction usable after a statement fails, and WordPress relies on that: a plugin issues a statement it
expects to fail, reads the error and carries on. PostgreSQL aborts the transaction instead, and refuses
every statement after it. Inside the request span each statement therefore runs behind a savepoint of its
own, re-used rather than accumulated, so a failure costs that statement alone. Re-use is not a detail: a
savepoint per statement, kept, would leave hundreds of open subtransactions on a page view, and
PostgreSQL's performance falls off past sixty-four of them. The cost belongs in the overhead measurement of
section 12.

## 9. Migration per site

The input is the site's own statements, which make a closed set. The pipeline has five steps.

1. **Capture.** The broker, on the MariaDB backend, logs every statement for a chosen period. Each statement is normalised by replacing literals with placeholders. The result is the site's set of **statement shapes**. The count of shapes is the work list, and it is the first number the project produces.
2. **Classify.** Each shape is parsed. It is marked translatable, needing emulation of a MySQL behaviour, or rejected by the parser. The behaviours known to need emulation are zero dates, case-insensitive comparison and LIKE, string-to-number coercion, GROUP BY over non-aggregated columns, SQL_CALC_FOUND_ROWS, INSERT ON DUPLICATE KEY, REPLACE, the offset-comma LIMIT, and the output format of SHOW COLUMNS that the schema updater parses. The replay on the bed added four (E6): identifier case, which MySQL folds and PostgreSQL does not; NUL bytes inside PHP's serialised objects, which PostgreSQL's text type refuses; ORDER BY a column outside a SELECT DISTINCT list, which every term lookup does; and aggregates, arithmetic and the date part functions over the meta tables, where WordPress keeps numbers and dates in text columns.
3. **Differential run.** Each shape is replayed with its captured arguments against a MariaDB copy and a PostgreSQL copy of the site. Result sets are compared row by row, and write statements by the rows they change.
4. **Verdict.** A shape that agrees is migrated. A shape that differs is a finding, with the statement and the differing row in hand. A shape the parser rejects goes on the **residue** list.
5. **Cut-over.** The site moves to PostgreSQL when the residue is empty or the operator accepts it. The runtime layer stays, and its coverage is reported as the share of the day's statements that hit a verdicted shape.

An optional sixth step rewrites the SQL strings in the plugin source from the same syntax tree. A plugin update overwrites the rewrite, so the step is for sites whose plugin set is frozen. On old PHP that is every site, because WordPress stops updating plugins whose new version needs a newer PHP. The runtime layer remains the safety net for what the rewrite missed.

The parser is not written here. The WordPress SQLite driver's parser is pure PHP and carries the corpus. For the JVM broker, Apache ShardingSphere's grammars parse MySQL and PostgreSQL and are maintained. The project writes a PostgreSQL generator and the emulations of step 2, and inherits the tests.

Two faults in copying the data were found by running it, and both are silent rather than loud. MariaDB's
dump writes a binary column's bytes as themselves, which PostgreSQL's `COPY` refuses, so a table is skipped
and the site reads it as empty instead of failing: three tables of 151 on the bed, one of them holding a
plugin's settings. And a dumped value that holds a newline is written as a backslash and a real newline, so
a row spans several lines and splitting the dump on the newline cuts a row in half. A migration must count
the rows it loaded against the rows it read, per table, and refuse to cut over on a mismatch.

## 10. Effects and processes

The bridge is a WordPress plugin with one function. A plugin calls it with an effect specification, the arguments, and an idempotency key. The call records an **intent** in the voucha tables inside the current span, through the broker, under the voucha role. The site's data and the intent commit together or not at all. After the commit the voucha runtime dispatches the effect and applies the policy its specification declares, retry-safe replay, a status query, or an operator's decision, when the outcome does not arrive. The outcome returns to WordPress as an event on a hook, delivered over HTTP to the site.

On a site still on MariaDB the intent travels over HTTP and is not atomic with the site's data. The effects feature therefore follows the migration, and the order of stages in section 11 says so.

The first definition is the WooCommerce order. Created, paid, stock reduced, shipped, with the gateway's webhook arriving late and the refund as compensation. It is a process written by someone else, in the shape the paper's seventh research question asks for. The second is scheduled work, which replaces the page-load trigger of WP-Cron with a timeout the runtime keeps.

## 11. Development strategy

Each stage ends with a number or a verdict.

**Stage 0, measurements.** Count the statement shapes of one real commerce site over seven days. Model the transaction protocol and check P1 to P3. Run a page view through a pass-through MySQL-protocol proxy and measure the overhead. These three numbers decide whether the plan survives.

**Stage 1, the broker on MariaDB.** Attribution, grants in learning mode, the transaction protocol, request-end cleanup, the cache rules. Deliverable: a site runs through the broker, and the capture corpus exists.

**Stage 2, the product the consultant buys.** The migration in one engagement: shapes, differential verdicts, residue, cut-over to PostgreSQL, rollback, then enforcing mode with the policy the capture proposed. Configured without the environment and installed by copying files. Deliverable: a frozen client site moved onto supported PHP and a database that enforces what each plugin may write, done in a day.

**Stage 4, the bridge.** Intents inside the span, the order definition, scheduled work. Deliverable: a gateway timeout under test leaves an unknown outcome that the declared policy resolves, with no duplicate charge.

**Stage 5, the frozen plugin set.** Enforcing mode by default, the user-table rule, the code rewrite for frozen plugin sets.

**Later.** The PHP process isolation experiment and the platform vision, both in section 13.

## 12. Acceptance criteria

- P1 to P3 pass on the model, and P1 to P4 pass on the broker under scripts that play a hostile participant.
- On the reference site, every statement over seven days hits a verdicted shape, and the residue is listed with a reason per shape.
- A plugin with a planted SQL injection cannot write the users table or activate a plugin through the broker.
- Page view overhead on the reference site is measured and published. The target is under twenty percent at the median.
- A gateway call that times out leaves one intent, one outcome record, and one charge.
- A consultant reads a client's site where it stands, runs the capture there, migrates it onto the stack the migration specifies, and switches to enforcing. The site serves its pages with no action by the owner, and the whole sequence fits one engagement.
- The two things that run before the move, the audit and the capture, need nothing from the environment, because that environment is the one being left behind.

## 13. Open questions and what stays outside

- Which plugins break when writes to the persistent object cache are held until the commit.
- Whether a request-scoped transaction is viable on a commerce site, measured by lock hold time.
- Statement shapes with table names built at runtime, and how far normalisation carries them.
- The single `wp-content/db.php` slot, which is sharper now that the customer is a shop rather than a host. A host can decide what runs on its machines. A shop arrives at a client site and finds whatever is already there, with no power to change the stack, so the broker has to detect a drop-in it did not install and say what it found rather than overwrite it. WordPress allows one database drop-in, and the broker takes it. A database-cache plugin, W3 Total Cache being the clear case, installs its own `wp-content/db.php` when its database cache is turned on, and WordPress serves only one. The broker must subsume the cache plugin's function or the operator must not run a database-cache plugin; the same contest holds for `object-cache.php` (W3 Total Cache, LiteSpeed) and `advanced-cache.php` (W3 Total Cache, WP Super Cache). Measured on a 27-plugin bed (feasibility results, #2).
- Isolating a plugin for a reason that is not security, which is new on 30 November 2026 and reopens the
  question from a different side. Plugins vendor the same libraries at different versions in plain
  directories, so the class name goes to whichever loaded first. On the 27-plugin bed, seven plugins carry
  a Composer record declaring 88 distinct libraries, ten of which more than one plugin brings, and in all
  ten at least one copy is unprefixed. Eight are at differing versions, Guzzle and its four companions
  between UpdraftPlus and W3 Total Cache among them, and the Jetpack autoloader exists because Automattic
  had to build a runtime version-picker to survive it. A per-plugin runtime removes the collision outright.
  That is a plainer argument than confinement, it is measurable on any site before anything is built, and
  it is a pain a consultant has already met. The cost side is unchanged and still bounded by I8: about
  thirty functions to proxy for a small plugin, with calls per request still unmeasured.
- Confining a plugin from another plugin inside one process: answered on 30 November 2026 by governing the
  registration rather than the memory. A plugin changes another plugin's behaviour by registering a callback
  on a hook that plugin declares, and that is one choke point with attribution available, a small nameable
  protected set and a policy that can be observed, which is the same shape as the database door. On the bed
  that is 161 hooks needing a guard against 22,443 cross-participant calls a page view, and the guard costs
  230 microseconds a request. The policy gains a second half: a hook belongs to whoever fires it, and a
  registration by anyone else needs a grant. See `wordpress-php-isolation-plan.md` section I7.
- Isolating plugins across PHP *processes*: measured on 30 November 2026, and closed. A page view makes 22,443
  cross-participant hook calls, which prices a boundary at the hook out of reach. A boundary around
  out-of-band execution, which was the likely answer, covers 15 percent of statement shapes at 2.9 seconds
  a crossing in a cold process. The interference that memory isolation would stop is real, and the broker
  cannot see any of it, but three of its four classes need a capability boundary whose cost nobody has
  measured. The one runtime that offers that boundary is PHP compiled to wasm, and it belongs
  to WordPress Playground, which built it to make WordPress accessible without a server rather than to
  confine anything. Taking it on would mean owning a security boundary inside another project's runtime,
  and we are not doing that. So the isolation delivered is the database confinement of section 8, with the means a host can
  already deploy around PHP beside it: a pool per site, a file-system root per site, an egress allowlist,
  and a hardening extension such as snuffleupagus to deny a participant the functions it has no business
  calling. `wordpress-php-isolation-plan.md` keeps the numbers and the reasoning.
- Whether a patched and an unpatched PHP of the same version need telling apart. They report the same version number inside WordPress. The broker protects the database regardless of the PHP version, and that is the argument to a host.

Outside this document: a general platform for legacy applications, and the rewriting of plugins beyond their SQL strings. The principle of the 0.1 proposal stands and is now a property. Shared transactional state without shared privileges is P1 and P2 together, enforced by the broker and checked on the model.

## 14. The platform

The far goal is a platform under WordPress, not a replacement for it. The application is kept whole, and the layers beneath it are replaced one at a time, each behind the same drop-ins and the same database, each tested by the differential verdict of section 9 before the next. Elixir is the intended runtime for the last layer. It is past 2.0, and nothing in sections 1 to 13 depends on it.

1. **The data platform.** PostgreSQL under the site through the driver, with the schema the broker knows statement by statement. This is the migration of section 9, and the first layer a site moves to.
2. **The transaction and effects platform.** The request span and the protocol of section 7, intents recorded in the span and run by the voucha runtime beside the site, outcomes returned as events. The application keeps calling the functions it calls today; the platform decides what commits together and what runs after.
3. **The execution platform.** The process model under the PHP code: a worker per site today, and the per-plugin isolation of section 13's open question when it is shown to work, whether by processes, by wasm instances in the way WordPress Playground runs PHP, or by the platform's own hosting of the PHP runtime. The code does not change; what runs it does.
4. **The runtime.** The Elixir platform hosting the three layers above, with the PHP application still the application, served by a PHP runtime the platform embeds and supervises. What of core's own part the platform then absorbs, posts, users, options and the hook dispatch, is decided layer by layer against the description the broker has of it, never by rewriting it first.

What the earlier sections put in place for this:

- **The boundary is drawn.** The attribution of section 6 and the grants of section 8 say which participant owns which tables, rows, option prefixes and post types; the capture says which statements each plugin issues; the bridge of section 10 says which effects it requests. A plugin's description is what each layer is tested against.
- **The protocol holds across layers.** Whatever the platform takes over joins the same spans through the same broker, under its own role, and the properties P1 to P4 hold across old and new alike.
- **The cut-over is per site and per layer.** A site moves at its host's pace, and a layer that fails its verdict on a site is not applied to that site.

The block editor, the themes and the plugins are the application, and they stay. The failure mode this section guards against is the one the 0.1 proposal invited, a new CMS core written first and the sites asked to move to it afterward. The platform arrives under the sites that are already running on it.
