# Recipes: migration knowledge as an asset rather than an hour

*30 November 2026. **Speculative.** This document is a business and product idea, written in one sitting
from the measurements of a single test bed. Nothing in it has been built: the catalogue holds zero
implemented recipes, no recipe has ever been verified against a release, and no site has been migrated
with one. The numbers quoted are real and come from the bed; the conclusions drawn from them are not
tested. Read it as a direction to argue with, not as a plan of record. The plan of record is
`wordpress-broker-implementation.md` and the evidence is `wordpress-feasibility-results.md`.*

## 1. The problem a recipe solves

Every finding in a day's work on one site is a piece of knowledge about how a legacy system has to change.
Today that knowledge is prose in a results document. Prose does not compound. The tenth site costs what the
first one cost, the consultant's hour is the product, and nothing accumulates except experience in one
person's head.

OpenRewrite made the other choice for Java. A **recipe** is a named transformation with tests, versioned
and shared, so "how to migrate from JUnit 4 to JUnit 5" is written once and run by anyone. The catalogue is
the asset and the hour is the delivery. We want the same thing for legacy systems reaching a deadline.

## 2. What a recipe is here

A recipe is a named transformation with three properties stated, because the third is the one people forget.

**What it targets.** The site's own code, a third party's code, the schema, the data, or the policy.

**When it applies.** This is where our case differs from OpenRewrite's, and it matters more than the
transformation itself. The same knowledge can be applied at three times:

| Applied | Reach | Cost |
|---|---|---|
| on the source, before running | whatever the code names | a rewrite to review, reapplied when the source changes |
| in the engine, while running | everything, including a call assembled at runtime | an extension, and a stack we control |
| at the resource boundary | every statement that crosses it, whatever produced it | a driver, and nothing else |

The sixteen MySQL-to-PostgreSQL rules of the driver are the third kind, which is why they see every
statement a plugin builds by concatenation. The PHP upgrade fixes are the first kind. The hook policy is
the third kind applied to a different resource. A recipe should say which it is, because a rule on the
source cannot see `call_user_func` and a rule at the boundary cannot change a declaration.

**What it may assume.** A recipe that assumes the code is formatted a certain way, or that a function is
not redefined, has to say so, because the assumption is what breaks on site eleven.

## 3. The constraint OpenRewrite does not have

OpenRewrite rewrites code its user owns. We rewrite code the customer does not own and cannot maintain, and
the next plugin update overwrites our changes. That single fact decides which recipes may be source
rewrites at all.

- **The site's own code** is fair game: the theme, the must-use plugins, `wp-config.php`. Nobody else
  updates it, so a rewrite stays.
- **Third-party plugin source** may be rewritten only as a pipeline step that is reapplied to each new
  version, with the recipe's own tests as the gate. A one-time edit of a plugin's files is a silent fork
  and will be lost.
- **Anything that cannot survive that** belongs at the boundary or in the engine instead. This is why the
  SQL rules live in the driver: a plugin's statements change with every update, and the driver does not
  care.

## 4. The minimal-diff requirement

A consultant has to read the change and an owner has to accept it, so a recipe must not reformat what it
did not change. PHP has the tool: `nikic/PHP-Parser` is at 5.9.0, taken 40 million times a month, and its
printer has `printFormatPreserving`, which reprints only the nodes a visitor touched. That is OpenRewrite's
lossless tree property, available in the language we need it in.

## 5. The catalogue starts non-empty

Everything measured on the bed is already a recipe, written in prose and waiting to be made executable.

**At the resource boundary, already built.** The sixteen translator rules: identifier case, `LIKE` to
`ILIKE`, the offset comma in `LIMIT`, `IFNULL`, `RAND`, date extraction, `UNIX_TIMESTAMP`, date arithmetic,
`CONVERT_TZ` and the system variables, hex literals, `AES_ENCRYPT` through pgcrypto, `SHOW` and `DESCRIBE`
and `information_schema.TABLES` from the catalogue, the empty `IN` list, a `JOIN` with no `ON`, loose
`GROUP BY`, `DISTINCT` with an outside `ORDER BY`, the empty string in a numeric column, arithmetic on a
text column, MySQL column types in DDL, `AUTO_INCREMENT`, inline keys, and `FOUND_ROWS` as driver state.

**On the schema and the data, already built.** Zero dates, implicit defaults for `NOT NULL` columns, the
NUL stand-in, binary columns as hex, a dumped row that spans lines, the unique index that becomes a
conflict target.

**On the source, found and not yet written.** `utf8_encode` and `utf8_decode`, `strftime`,
`get_magic_quotes_gpc` and its guard, `mysql_*` to `mysqli` or to `wpdb`, `${var}` interpolation, `$s{0}`
string offsets, an implicitly nullable parameter, `FILTER_SANITIZE_STRING`, `key_exists`, and the
return-type attribute on an internal interface.

**On the policy, already built.** The table and row grants from a capture, the hook grants from ownership
and a capture, and the PostgreSQL roles and row-level policies compiled from both.

## 6. What this does to the audit

The audit stops reporting a colour and starts reporting a quote. For each finding it says whether a recipe
covers it, so the report reads: of twenty-three findings, nineteen have recipes and run unattended, three
need a decision, one has no recipe and is the reason this site is yellow. A colour is an opinion. Coverage
against a tested catalogue is an estimate someone can be held to.

## 7. Beyond PHP

The structure has nothing PHP in it. A catalogue of tested transformations, each naming its target and its
application point; a report of coverage against it; a differential verdict per shape; and a rollback until
the residue is accepted. Changing the language changes the parser and the catalogue, not the method. That
is the claim the WordPress work is meant to validate, and it is the reason to build the catalogue as a
thing rather than as a folder of fixes.

## 8. Selling the missing recipe

When the audit says a finding has no recipe, that is where the work stops being estimable, and it is also
where the demand signal is loudest. So the report offers to have one made. The button is the order, the
order is the priority list, and nothing gets built that nobody asked for.

The economics are unusually good because a recipe is non-rival. The first buyer funds it and every later
site gets it at no cost, so the catalogue's value rises with use while its cost does not. WordPress plugin
usage follows a power law, so a few hundred recipes reach most sites and the long tail is bought on demand
rather than guessed at in advance.

**The unit is the construct, not the plugin.** On the bed's 27 plugins, the findings are 26 distinct
constructs across 73 plugin-and-construct pairs, which is 2.8 plugins per construct. One recipe for
`utf8_encode` settles it in seven plugins at once. One for an implicitly nullable parameter, seven again.
Nine of the 26 appear in a single plugin, and those are the per-plugin recipes: a plugin's own schema, its
encrypted column, its direct use of the connection handle. So the catalogue is keyed on constructs, with
per-plugin recipes as the exception rather than the shape.

**What is sold is the gate, not the patch.** A transformation written by an agent and accepted on trust is
worse than no transformation, because it changes a stranger's shop quietly. A recipe is deliverable when it
carries three things: fixtures that state the before and the after, a pass on the buyer's own site through
the differential verdict of section 9 of `wordpress.md`, and the rollback already in place. The agent
produces a candidate and the evidence; the operator accepts it and the reason is recorded, which is the
same division as the residue acceptance of the migration engine. The gate is the product and the
transformation is its contents.

**The licence is settled and worth stating.** WordPress plugins are GPL, so a transformation derived from
one is GPL too, and the recipe is published rather than owned. What is sold is the work of producing it,
the verdict on the buyer's site and the responsibility for the change, which is how most commerce in this
ecosystem already works. A recipe whose fix belongs upstream should go upstream, and then we stop shipping
it. The catalogue shrinking is a good outcome, not a loss.

## 9. Developed at cost, then resold

The first buyer pays what the recipe costs to make, and the catalogue keeps it. Their alternative is
consulting hours against an unbounded problem, so cost is already the cheap option for them, and every
later site gets the same fix for nothing. That is the right trade on both sides.

Two things about it need stating so the pricing lands on the right object.

**What is resold is not the file.** A transformation derived from a GPL plugin is GPL, so the recipe is
published. That costs nothing, because what the buyer is paying for is not the text. It is the verified
application: the capture on their site, the differential verdict on their data, the cut-over, the rollback
and the responsibility for the change. That part is not zero-marginal, it is the repeatable sale, and it is
where the margin lives. Selling the artefact would be both unenforceable and beside the point.

**The catalogue is an obligation as well as an asset.** A recipe a hundred sites depend on has to survive
the next PHP release, the next plugin version and the bug found on site a hundred and one. That cost scales
with the size of the catalogue, not with the number of sales, which argues for keeping the catalogue small:
upstream what the plugin's author will take, and stop shipping it.

## 10. Triage before the button

A recipe that faithfully migrates a plugin nobody uses is money spent preserving a liability, and it enters
the catalogue with its maintenance attached. So the audit should offer three verdicts per plugin and not
one: fix it, remove it, or replace it.

The honest difficulty is that the signals for "remove it" are weak, measured on the bed:

| signal | what it found | what it means |
|---|---|---|
| issued no statement in a full traffic round | 1 real plugin, the importer | an importer correctly does nothing until someone imports |
| has tables of its own with no rows in them | 3 plugins, Elementor among them | Elementor is in heavy use and the empty table is its telemetry, switched off |
| has no tables at all | 18 of 30 | says nothing either way |

So a single round of traffic cannot tell a dead plugin from one that waits to be asked, and an empty table
can mean a feature is off rather than a plugin unused. The audit may therefore list candidates and must not
recommend a deletion. What would settle it is a capture over days, the timestamps in the plugin's own data,
and the owner's answer, which is the one piece of evidence no scan has.

## 11. What a recipe is priced on, measured

A recipe is identified by a construct, a plugin, and the version range it has been verified against. The
range matters more than the version, and the bed says why. Three versions of WP-Optimize, scanned for a
target of PHP 8.4:

| version | PHP files | distinct findings |
|---|---|---|
| 4.7.1, the installed one | 597 | 6 |
| 4.7.0, one release back | 592 | 6, the same labels with the same file counts |
| 3.6.0, older | 540 | 10 |

**The test is owed on every release, whatever it concludes.** Between 4.7.0 and 4.7.1 the plugin gained
five PHP files and the finding set did not move. That is a result of testing, not a reason to skip it: the
deliverable in the cheap case is a line of metadata saying the recipe now covers 4.7.1, and the only way to
earn that line is to run the verification. So the recurring cost is one verification per recipe per
release, forever, and it does not depend on the answer.

That cost is measurable, and it is the operating cost of the whole business. Releases per year, from the
plugin directory's own history:

| plugin | releases | per year |
|---|---|---|
| MailPoet | 552 | 54.7 |
| Elementor | 464 | 44.2 |
| WooCommerce | 661 | 43.6 |
| Jetpack | 482 | 30.4 |
| Site Kit | 196 | 27.7 |
| UpdraftPlus | 378 | 26.0 |
| Wordfence | 305 | 20.9 |
| WPForms | 205 | 19.1 |
| Contact Form 7 | 212 | 11.0 |
| Yoast SEO | 132 | 8.2 |
| W3 Total Cache | 136 | 7.8 |
| WP-Optimize | 111 | 6.2 |

The mean over sixteen of the bed's plugins is 19.2 releases a year, and holding one recipe against each of
those sixteen would cost 308 verification runs a year. A catalogue of a few hundred recipes over the
popular plugins is therefore in the thousands of runs a year, which decides the architecture rather than
merely informing it: the verification has to be a pipeline that fetches the release, runs the recipe's
fixtures, re-runs the scan, diffs the finding set, and extends the metadata by itself. A human may be
called when the set changes and at no other time. If a person has to look at each run, the catalogue
cannot grow past a few dozen recipes.

The rate of human attention is therefore the rate at which a finding set changes between releases, not the
release rate. One data point so far: it did not change between WP-Optimize 4.7.0 and 4.7.1. That rate is
worth measuring properly across a dozen plugins, because it is the number the staffing depends on.

**Upgrading the plugin is often the cheapest recipe, and the audit should say so.** From 3.6.0 to 4.7.1 the
author removed `mhash`, `MHASH_MD5` and `create_function` outright and cut `${var}` interpolation from five
files to one. Four of the ten findings are answered by an update that costs the owner nothing. That belongs
in the report before any button: of your findings, these go away if you update, these do not.

**And these do not.** `utf8_encode` in three files, an implicitly nullable parameter in six, `E_STRICT`,
`key_exists`, and an unguarded `get_magic_quotes_gpc` all survive into the current release of a maintained
plugin. That residue is the market.

**Lines are the wrong unit to price on.** The rule for `utf8_encode` is one rule whether it fires in three
files or three hundred, so occurrences scale the review of the diff and not the writing of the rule. What
the cost actually tracks is the number of distinct syntactic shapes the rule has to handle, plus the
judgement each site needs where the transformation is not purely mechanical. Occurrences belong in the
quote as a review multiplier, not as the basis.

**The comparison that sells it.** A consultant doing this by hand reads 597 PHP files to find six findings
in sixteen of them, for one plugin of twenty-seven, and has to do it again for every version and every
site. The scan takes seconds and the result is reusable. That is the whole argument, and it does not depend
on the recipe being clever.

## 11a. A rewrite must fail closed, which demotes it

A transformation that is also an enforcement mechanism has a property worth naming before anyone relies on
it: when the rewrite cannot mediate a construct, the code still runs, and it runs unprotected while the
report says it is protected. That is fail-open, and it is the worst behaviour a security mechanism can
have. The broker fails closed everywhere else, by design and by the model of section 8, and a rewrite must
not be the exception.

Failing closed at the granularity of a file is not available. A strict rule, that a file holding a
construct the rewrite cannot follow is not emitted, would reject every plugin on the bed: 5,360 dynamic
constructs across 28 participants and not one of them clean.

Failing closed at the granularity of a call site is available, and it is what a rewrite should do. The
construct it cannot mediate is replaced by a call that throws, so the path that reaches it fails loudly and
every other path is protected. Nothing unmediated ever executes, and the failure arrives as an error in a
log rather than as a silent hole.

That changes what a rewrite is for. It is a way to open doors the language keeps shut, chiefly the `global`
accessor, and it is deployable before the cut-over when nothing else is. It is not where enforcement
belongs. Enforcement belongs where there is no gap to fall through, which is the VM or the boundary, and
both of those see `eval` and dynamic dispatch as ordinary code.

## 12. Three axes, one of which is real

A recipe's identity is PHP version, WordPress version and plugin version, which looks like a combinatorial
problem and mostly is not. The three axes behave differently, and the bed's own findings show how.

**PHP is a threshold, not a dimension.** Every finding carries the version at which it starts to matter:
across the fifteen constructs found on the bed the thresholds in play are 7.0, 8.0, 8.1, 8.2 and 8.4. Five
numbers, each attached to a construct, and a target version either passes a threshold or does not. There is
no matrix to fill.

**WordPress applies to a minority.** Of those fifteen constructs, twelve are fixed with PHP alone, so the
WordPress version is irrelevant to them. Three go through a WordPress API, and all three are the same case:
code reaching for the `mysql` extension that went in PHP 7.0, whose fix is `wpdb`. A recipe can say whether
it names a WordPress API, so the axis applies only where it is declared.

**Plugin version is the real axis, and it is a set rather than a space.** It is never enumerated. The
recipe's metadata records the versions it has been verified against, which grows one release at a time
because somebody paid for that release to be checked. Everything outside that set is unknown, and unknown
is the yellow light.

So the product never claims coverage it has not earned. Green means this exact combination was verified.
Yellow means a recipe exists and this combination was not, with the price of verifying it. The consultant
decides whether that is worth buying, which is the correct person to be deciding and also the signal that
tells us which combination to verify next. The space is sampled by paying customers rather than enumerated
in advance, which is the only affordable way to sample it.
