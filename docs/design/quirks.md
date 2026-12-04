# Quirks: what MySQL, WordPress and PostgreSQL actually do

Every entry here cost time to find. Most were found by running something somebody else wrote — WordPress
core's test suite, a recorded oracle against the bed, a plugin doing its ordinary work — and not by reading
code. They are collected here because the same quirk bites twice: once in the translator and again in the
broker, or once on the bed and again in the laboratory.

Each entry says what the software does, why it matters, and where this project deals with it. The
measurements and the story of how each was found are in `verification-notes.md`; this file is the index.

A note on naming. "MySQL" below means the behaviour of MySQL and MariaDB together, which agree on
everything here. Where they differ, the entry says which.

## MySQL and MariaDB

**An UPDATE reports the rows it changed, not the rows it matched.** Setting a column to the value it
already holds counts nothing, because the client library does not ask for `CLIENT_FOUND_ROWS`.
PostgreSQL's count is rows matched. WordPress branches on the number, so this is not cosmetic: see
`update_option` below. Handled in `Bed_PG_Translator::update_changed_rows`.

**The zero date is a value.** `0000-00-00 00:00:00` is what MySQL stores for an unset date, and
WordPress's schema uses it as the default for `post_date_gmt` and six other columns. PostgreSQL cannot
hold it. It is stored as `0001-01-01` and read back as the zero date, in `Bed_PG_DB::date_fields`, because
xmlrpc compares a date against the zero string and a plugin writes the string back.

**A NOT NULL column with no default gets one anyway.** In the non-strict mode WordPress runs in, MySQL
behaves as if a NOT NULL integer defaulted to 0, a string to the empty string, and a date to the zero
date. An INSERT that omits the column succeeds. So does one that sends NULL. Declared at CREATE TABLE
time by `not_null_defaults`, and repaired per statement by `null_to_implicit_default`.

**A date MySQL cannot read becomes what it can make of it, or the zero date.** The parse takes the digit
groups in order as year, month, day, hour, minute and second and pads the rest with zero, so
`'2012-01-01 0'` is stored as `2012-01-01 00:00:00`. Fourteen digits and eight digits are its own
shorthand. Anything that will not make a date — `'not a date'`, the empty string, `'2012-13-01'`,
`'2012-01-01 25:00:00'` — is stored as `0000-00-00 00:00:00`, with a warning and no error. Note that
`CAST` answers NULL for those where an insert stores the zero date; the column's coercion and the
function do not agree.

PostgreSQL refuses all of them, with "date/time field value out of range" for a well-formed impossible
date and "invalid input syntax" for a malformed string. Repaired in the driver rather than the translator:
PostgreSQL quotes the value it refused, so only a literal already rejected as a date is replaced, and a
post title that reads like an impossible date is left alone.

**A value too long is truncated, not refused.** MySQL in non-strict mode writes the first 255 bytes and
warns. PostgreSQL answers "value too long for type character varying(20)" and the statement fails.

**Identifier case does not matter, and the result keeps the case the statement wrote.** `SELECT ID FROM
wp_posts` and `SELECT id FROM WP_POSTS` are the same query, and the first returns a column named `ID`.
PostgreSQL folds an unquoted identifier to lower case. WordPress reads result rows by name, so the case
has to be put back: `Bed_PG_DB::case_map`.

**There is no boolean type, and the operators return strings.** `1 = 1` is the string `'1'`. WordPress
compares the result with `==` against `1` and with `===` against `'1'` in different places. PostgreSQL
returns `t` and `f`, which satisfy neither. Converted in `Bed_PG_DB::bool_fields`.

**An integer stands for a truth value.** `WHERE post_type = 'post' AND 0` is valid MySQL. PostgreSQL
requires a boolean. Handled in `boolean_operand`.

**DISTINCT and GROUP BY together are accepted.** `get_terms()` writes both. PostgreSQL accepts them too,
but then requires every ORDER BY expression to appear in the select list, which the aggregates a GROUP BY
repair introduces do not. Where every grouping term appears in the select list the grouped rows are already
unique and the DISTINCT asks for nothing, so it is dropped -- a proof rather than a guess, and the case
WordPress produces.

**GROUP BY is loose.** A column in the select list or the ORDER BY that the grouping does not name takes
its value from one row of the group, chosen by the engine. PostgreSQL refuses the query. Repaired by
`group_by_select` and `group_by_order`, which wrap the ungrouped column in `min()`.

**A select-list alias may be used in HAVING.** `SELECT COUNT(*) AS n ... HAVING n > 1` works in MySQL.
PostgreSQL evaluates HAVING before the select list exists. `alias_in_having` substitutes the expression.

**A text column is coerced for arithmetic and for aggregates.** `meta_value + 0` is how WordPress sorts a
meta value numerically, and `SUM(meta_value)` is how a plugin totals one. PostgreSQL answers "function
sum(character varying) does not exist". The empty string coerces to something zero-ish in MySQL, so the
cast treats it as null: `NULLIF(meta_value, '')::numeric`. In `text_arithmetic`.

**A text column compared to a number needs opposite treatment in its two forms.** For equality the number
is quoted, because the column holds digits and a value MySQL coerces to zero — `spam` in
`comment_approved` — must not stop the statement. For an ordering comparison the column is read as a
number instead, because `'9' >= '10'` is true lexically and false as arithmetic. Getting this backwards
would have been worse than leaving it alone. In `text_compared_to_number`.

**ROUND reads a string through a double.** `ROUND('12.345', 2)` is 12.34 in MariaDB and 12.35 as exact
numeric, because the double nearest 12.345 sits a shade below it. Only a value exactly on the rounding
digit differs. The exact answer is given, and the difference is recorded as residue rather than emulated.

**FIELD answers 0 for "not found", and 0 sorts first.** It is how WordPress keeps a list of posts in the
order it asked for. PostgreSQL's `array_position` answers NULL, and NULL sorts last. The translation is
`COALESCE(array_position(ARRAY[...]::text[], (x)::text), 0)`, and everything is compared as text because
the array needs one type while FIELD is handed a bigint column and integer literals.

**WEEK takes a mode.** The second argument says which day starts a week and whether a partial first week
counts. `EXTRACT(WEEK)` is ISO-8601 only, which is MySQL's mode 3. Any other mode is answered with the ISO
week and recorded, because refusing would refuse a query WordPress uses for archive links.

**MySQL's own two weekday functions disagree with each other.** `WEEKDAY` is 0 for Monday. `DAYOFWEEK` is
1 for Sunday. PostgreSQL's `DOW` is 0 for Sunday. Each needs its own arithmetic.

**RAND takes a seed and is then repeatable.** PostgreSQL seeds with `setseed()` in a statement of its own
and has no way to do it inside an expression. The seed is dropped and recorded: `ORDER BY RAND(5)` is
still random, but not the same random twice.

**REGEXP ignores case for a non-binary collation.** So `~*` is the honest translation, not `~`. A `NOT`
already emitted has to be taken back, because PostgreSQL spells the negation in the operator.

**CAST(x AS BINARY) asks for a case-sensitive comparison, not for bytes.** WordPress uses it that way.
Translating it to `bytea` loses every operator the comparison then needs, so it becomes `text` and the
case sensitivity moves into the operator: `REGEXP BINARY` becomes `~`, and `LIKE BINARY` stays `LIKE`
rather than becoming `ILIKE`.

**YEAR and its relatives take a string as readily as a date.** WordPress hands them a text column often
enough that PostgreSQL answered "function pg_catalog.extract(unknown, text) does not exist". The source is
cast to `::timestamp`, which costs nothing on a column that is already one.

**X'4142' is a binary string.** The columns it is compared against are `bytea` after the load, so
`decode()` is the translation. A hex literal compared against a text column is recorded as residue.

**A JOIN may carry its condition in the WHERE clause.** PostgreSQL requires `ON`, `USING`, or the word
`CROSS`. The join becomes a cross join and the WHERE still restricts it.

**INSERT IGNORE means more than "skip a duplicate".** It also turns some other errors into warnings, a
value too long among them. `ON CONFLICT DO NOTHING` covers the duplicate and nothing else. The duplicate
is what WordPress and six plugins use it for — Jetpack, MailPoet, WooCommerce, Wordfence, UpdraftPlus and
Yoast.

**ON DUPLICATE KEY UPDATE means any unique key.** PostgreSQL needs one named. The right one is the unique
index whose columns the insert actually supplies: a primary key the statement never writes, an identity,
can never conflict, so choosing it would turn a duplicate into an error. In `conflict_target`.

**REPLACE INTO deletes the colliding row and inserts the new one**, and answers 2 where a plain insert
answers 1. PostgreSQL has no such statement. An upsert is close but not the same: REPLACE removes the old
row, so a column the statement does not name reverts to its default where `DO UPDATE` leaves it as it was.
The row count is recovered by asking the statement which it did -- `xmax` is non-zero on a row an upsert
updated rather than inserted.

**DELETE may name several tables before the FROM.** PostgreSQL has no such form. It becomes one
data-modifying CTE keyed on `ctid`, in `multi_delete`. It was recorded as untranslatable first, which was
wrong.

**LIMIT takes its arguments the other way round.** `LIMIT a, b` is `LIMIT b OFFSET a`.

**SQL_CALC_FOUND_ROWS and FOUND_ROWS() are a server-side memory.** The count of the preceding query, taken
without its window. PostgreSQL has no such memory, so the driver keeps it: the count is taken when the
query runs and handed back when `FOUND_ROWS()` is asked for. The expression that strips the LIMIT has to
tolerate the broker's trailing tag, which it did not at first — WooCommerce's shop then reported "Showing
all 16 results" where MySQL said "1-16 of 17", with no error anywhere.

**A statement with no ORDER BY comes back in primary-key order, and callers rely on it.** InnoDB answers
a simple lookup by walking the key, so MySQL's callers get used to the result. `get_term()` reads a shared
term with `SELECT t.*, tt.* FROM wp_terms AS t INNER JOIN wp_term_taxonomy AS tt ON t.term_id = tt.term_id
WHERE t.term_id IN (1085)` — two rows, because a shared term has one per taxonomy — and takes the first.
PostgreSQL's join order put the other first, so the wrong taxonomy came back and a term split silently did
not happen.

One table's key does not break a tie across a join: both rows carry the same `term_id`, and it is
`term_taxonomy`'s own key that decides. So every joined table's key is appended, in the order the statement
names them, which is the order a nested loop produces. Under `BED_PG_TIEBREAK`.

**Only when the statement looks the table up by that key**, which is the narrow case where MySQL's order is
knowable. InnoDB walks the primary key for a key lookup, so the rows arrive in it. Under any other
restriction MySQL uses whichever index suits — a `meta_key` lookup follows that index — and ordering by the
primary key invents an order MySQL did not use. `Tests_Image_Header::test_check_get_previous_crop` found
that: ordering an unrelated lookup by the key changed which attachment came back, and the test saw a crop
that is not there. A bare aggregate is skipped too — it returns one row, and PostgreSQL will not order by a
column it does not group.

**Ties in an ORDER BY come back in descending primary-key order.** That is InnoDB reading an index
backwards, not a promise. PostgreSQL returns the order the rows sit in the heap, which after a fresh
insert is ascending. Core's suite asserts the MySQL order. Reproduced only when
`BED_PG_TIEBREAK=1`, because it changes what a site shows.

**SET is both a keyword and a column type.** Mapping the type name `SET` to `text` without checking for a
value list after it corrupted every `ALTER COLUMN ... SET DEFAULT` the translator emitted. The same holds
for `ENUM`.

**Equality on a string column ignores case.** Every column in WordPress's schema is declared
`utf8mb4_unicode_ci` or `utf8mb4_general_ci`, and those collations compare without regard to case. So
`WHERE user_email = 'Alice@Example.com'` finds `alice@example.com`, and so does an option name, a post
slug, a term slug and a meta key. PostgreSQL's `=` on `text` compares bytes.

This is why the translator maps `LIKE` to `ILIKE`, and `=` is the same quirk wearing a different operator.
It is not translated. Doing it faithfully means `lower(col) = lower(literal)` wherever one side is a text
column, which costs every index on such a column unless a functional index is added beside it, and it
changes equality for every plugin table as well as core's. The one test that depends on it,
`WP_Test_REST_Users_Controller::test_update_item_existing_email_case_not_own`, checks that an email
differing only in case is refused as a duplicate. It is a switch, like the ORDER BY tie-break:
`BED_PG_CI=1` rewrites equality and `IN` against a text column as `lower(col) = lower(literal)`. Off by
default, because it changes what a site finds and because `lower(col)` cannot use an ordinary index on
`col`, so a site that turns it on wants a matching expression index beside each one that matters.

Measured: it closes `Tests_Term_Cache::test_get_term_by_name_cache_update`, which asks for `'burrito'` and
must find `'Burrito'`, and `WP_Test_REST_Users_Controller::test_update_item_existing_email_case_not_own`,
and changes nothing in `post`, `option`, `canonical` or `comment`.

Two things had to be got right. The pass applies from the `WHERE` clause onwards and no earlier: an
assignment is an equals sign too, and applied to the whole statement it turned `SET slug = 'taco'` into
`SET lower(slug) = lower('taco')`, which PostgreSQL refuses, so the update silently did not happen and 58
of the term unit's tests failed where 2 had. And it has to cover `IN`, because that is how
`WP_Term_Query` asks for a term by name.

The obvious alternative does not work. PostgreSQL 12 and later can give a column a non-deterministic ICU
collation, under which `=` ignores case exactly as MySQL's `_ci` collations do, and indexes keep working.
But `LIKE` is not supported on a non-deterministic collation at all — "nondeterministic collations are not
supported for LIKE" — and WordPress matches patterns against the same columns it compares for equality, so
the collation that would fix the one breaks the other.

**LIKE escaping differs.** A backslash in a pattern means something different to each engine.
`test_like_query` fails on ten of its data sets for this reason, and the difference is stated rather than
closed.

**A string literal is an acceptable column alias.** `SELECT TABLE_NAME AS 'table'` is MySQL, and it is
core's own SQL in `WP_Site_Health::should_suggest_persistent_object_cache()`. PostgreSQL answers "syntax
error at or near 'table'", so the whole statement fails, the caller reads an empty array by table name, and
the Site Health page breaks on a key it was sure would be there. The lexer says it is a string; the emitter
writes it as an identifier.

**`information_schema.TABLES.TABLE_ROWS` is an estimate but never negative.** PostgreSQL's `reltuples` is
`-1` for a table it has never analysed, meaning unknown, and WordPress compares the value against a
threshold — so `-1` answered "fewer than a thousand rows" for every table on a fresh database. Unknown
becomes 0, which is what MySQL reports for an empty table.

**`information_schema.TABLES` carries the next AUTO_INCREMENT value.** WordPress reads it to find out
what the next user's id will be before that user exists — `count_user_posts()` is tested on exactly that.
PostgreSQL keeps the number in the sequence behind the identity column, where `last_value` is NULL until
the sequence is first used and the next value is one past it otherwise.

**information_schema names its columns in upper case.** A query over it has to keep that case, which is
why `information_schema` is a separate pass rather than part of the identifier rule.

**The spatial types are binary blobs with functions over them.** `geometry`, `geometrycollection`,
`point`, `polygon` and the rest are stored as bytes; PostgreSQL has real geometry only with PostGIS, which
is not in every build. Mapping them to `bytea` makes a schema declaring one work, and recording the
declared name keeps dbDelta from altering the column. The functions are a different problem and are not
translated.

**All four TEXT types are one PostgreSQL type, and the length goes with them.** `tinytext` holds 255
bytes, `longtext` four gigabytes, and both become `text`, which is unbounded. WordPress needs the length:
it reads it out of `SHOW FULL COLUMNS` and raises its own error before the statement runs, which is how a
too-long comment author becomes a `WP_Error` rather than a database failure. The declared type is recorded
in a comment on the PostgreSQL column — `COMMENT ON COLUMN "t"."c" IS 'mysql:tinytext'` — appended to the
DDL and read back by `SHOW FULL COLUMNS`. The loader records the same thing, so a migrated site keeps the
check a freshly installed one has.

**`@@SESSION.sql_mode` answers an empty string, never NULL.** An engine with no modes set returns `''`.
A driver that answers NULL gives a third answer neither engine gives, and a caller that does
`explode( ',', $modes )` on it gets a deprecation rather than an empty list.

**There are no transaction-scoped roles.** MySQL has no way to change the acting role for the duration of
a transaction and put it back. An isolation design that assumed one would not work, which is why the hook
policy answers the isolation question instead.

**`DUAL` is a table that exists so a SELECT can have a WHERE clause.** MySQL requires a FROM clause on a
SELECT with a WHERE clause, so a statement that computes a row and tests a condition names `DUAL` to
satisfy the grammar. PostgreSQL has no such table and does not need one: a SELECT with no FROM clause is
one row. Action Scheduler writes `INSERT INTO ... SELECT ... FROM DUAL WHERE (SELECT NULL FROM DUAL) IS
NULL`, which is how it inserts an action only if no identical one is pending. On PostgreSQL that was
"relation dual does not exist", so the insert never happened and the job was never scheduled. Handled by
`Bed_PG_Translator::from_dual`, which takes the two words out.

**A DELETE can name its table before the FROM clause, and with one name as readily as several.** `DELETE t
FROM t LEFT JOIN u ON ... WHERE u.id IS NULL` is MySQL's way of deleting the rows of `t` an outer join
fails to match. PostgreSQL's `USING` does not stand in for it: `USING` joins inwards, so a `USING` rewrite
of that statement deletes nothing. Both forms become one data-modifying CTE that selects the target rows'
`ctid`, in `Bed_PG_Translator::multi_delete`. The single-target form was found by WooCommerce's
`uninstall.php`, which deletes its orphaned rows with five of them.

**MySQL locks the rows an aggregate reads; PostgreSQL will not aggregate and lock in one SELECT.**
"FOR UPDATE is not allowed with aggregate functions". WooCommerce holds a coupon against its usage limit
by counting the holds other requests have taken and locking what it counted, in one statement, so two
checkouts cannot both pass the limit. The count refused, so the insert refused, so the hold was never
taken and every checkout with a limited coupon failed. The lock moves into a subquery, where PostgreSQL
allows it and the rows are still locked where they are read: `Bed_PG_Translator::aggregate_for_update`.

**MySQL coerces a text-returning subquery in arithmetic.** `(SELECT meta_value ...) + (SELECT COUNT(...))`
is "operator does not exist: text + bigint" in PostgreSQL. The same coercion as a text column next to a
number, one level up, in `Bed_PG_Translator::text_subquery_arithmetic`.

**MySQL has no boolean, so a CASE can return 1 in one branch and an EXISTS in another and be a WHERE
term.** PostgreSQL refuses twice over: "CASE types boolean and integer cannot be matched", and even
matched it would not take an integer as a condition. Reading the numbers as what MySQL means by them --
THEN 1 is true, THEN 0 is false -- makes the whole CASE boolean and a condition.
`Bed_PG_Translator::case_as_condition`. WooCommerce's Analytics decides whether an order counts towards a
customer this way; 380 statements of two units are it.

**`IF(cond, a, b)` is a function in MySQL and a CASE in PostgreSQL.** WooCommerce decrements a download
allowance with it, and WooCommerce's rate limiter nests three of them in one upsert. In FUNCS_SPEC.

**`INTO` is optional after `INSERT`.** Action Scheduler leaves it out, and PostgreSQL answers "syntax
error at or near" the table name -- so no log of a cancelled action was ever written. The word goes in
before anything else reads the statement, because every rule for an insert and the driver's `RETURNING`
look for `INSERT INTO`. Watch the regular expression: letting the modifier group backtrack turns
`INSERT IGNORE INTO t` into `INSERT INTO IGNORE INTO t`, which is 48 statements of the bed's own traffic.

**MySQL takes a string literal where an identifier belongs, with the AS left out as readily as with it.**
`round((data_length/1024/1024), 2) 'data'` is WooCommerce's system status report. PostgreSQL answers
`type "round" does not exist`, because without the AS it reads the literal as a type name applied to the
expression. The neighbours make it knowable: a literal that follows an expression and precedes a comma or
the FROM is an alias; one that follows a SELECT or a comma is a value.

**MySQL allows LIMIT on a DELETE.** Action Scheduler trims its log with it and UpdraftPlus clears its
stale locks with `LIMIT 1000`. PostgreSQL has no such form, so neither happened. Rewritten as a subquery
that chooses the rows and a delete by `ctid`, in `Bed_PG_Translator::delete_limit`.

**`%x` and `%v` are the ISO week-year and week number**, which `to_char` has exactly as `IYYY` and `IW`.
Checked against both engines on the 2026 boundaries: `DATE_FORMAT('2026-01-01','%x-%v')` and
`to_char('2026-01-01'::timestamp,'IYYY-IW')` both answer `2026-01`, and both answer `2026-53` for
2026-12-31. WooCommerce's Analytics groups by week with these. `%U`, `%u`, `%V` and `%X` are still absent
on purpose: they number weeks from Sunday or from zero and `to_char` has no template for those.

**MySQL compares a text column to a numeric column by coercing the text.**
`itemmeta.meta_value = order_tax_lookup.tax_rate_id` is "operator does not exist: text = bigint" in
PostgreSQL. Not yet handled: the faithful direction is text to number, and MySQL's coercion keeps the
numeric prefix (`'12abc'` is 12, `'abc'` is 0), so a plain `::numeric` would error where MySQL answers.
40 statements of the Analytics units.

**MySQL marks a temporary table's DROP as well as its CREATE.** `DROP TEMPORARY TABLE IF EXISTS t` is a
syntax error in PostgreSQL, which drops a temporary table with a plain `DROP TABLE` -- the name resolves
to the session's temporary schema first. WooCommerce's installer drops 39 of its tables this way before
recreating them.

**MySQL drops an index and a primary key through ALTER TABLE.** PostgreSQL does neither that way: an index
is its own object, dropped by `DROP INDEX` under the name this translator gave it when it created it (the
table's name then MySQL's, because MySQL's index names are unique per table and PostgreSQL's per schema),
and a primary key is a constraint dropped by name. The constraint's name is read out of `pg_constraint`
rather than assumed to be `<table>_pkey`: a table restored from a dump may carry any name, and dropping
the wrong one leaves two primary keys and an error on the ADD. `Bed_PG_Translator::alter_drop`.

**`information_schema.STATISTICS` is one row per column per index**, and a plugin puts a WHERE clause on
it where it would otherwise read `SHOW INDEX`. WooCommerce's installer counts the columns of a table's
PRIMARY index to decide whether to re-key it. With no such view the count came back as a *failed
statement*, which reads as "fewer than two", so the installer re-keyed two lookup tables on every install
-- and the ALTER was then blamed on whichever test happened to be running, through the suite's
DDL-in-transaction guard. The impersonation answers 2 for a two-column primary key and 0 for a table that
is not there, which is what MariaDB answers.

**`DATABASE()` is the current schema**, because MySQL's schema is its database. In FUNCS_SPEC as
`current_database()`.

**`LAST_INSERT_ID` is two different things.** `LAST_INSERT_ID()` reads MySQL's session value;
`LAST_INSERT_ID(expr)` *writes* it and returns expr, which is how a statement carries a flag out to its
caller. WooCommerce's QR-login rate limiter assigns
`rate_limit_id = IF(not limited, LAST_INSERT_ID(rate_limit_id), LAST_INSERT_ID(0) + rate_limit_id)` and
then asks `SELECT LAST_INSERT_ID() > 0` in a separate query, so a zero means "limited". `set_config` is
the exact PostgreSQL equivalent of the writing form -- it stores a session value and returns its argument
-- and the reading form is substituted as a literal from the driver, the same arrangement as `@@sql_mode`.
One difference stays: a PostgreSQL session value is undone by a ROLLBACK where MySQL's survives one.

**`SUBSTRING_INDEX(str, delim, count)`** has no PostgreSQL function. It is built from the array of fields,
and the count's sign decides the direction. Checked against MariaDB on eight cases including a count
larger than the number of fields, a negative count and zero. The count is a literal in every call
WordPress and its plugins make, and knowing the sign halves the expression -- which matters, because these
calls nest: WooCommerce's tax report wraps one in another, and the sign-agnostic form repeated the inner
expression six times.

**MySQL rounds a decimal written into an integer column.** `'4.000000'` into an `int(11)` stores 4;
`'4.5'` stores 5 and `'-4.5'` stores -5. PostgreSQL answers `invalid input syntax for type bigint:
"4.000000"` and loses the row. PHP's `round()` is the same rule -- half away from zero -- where `sprintf`'s
`%.0F` is not, so the rounding is done by `round()` and `sprintf` only formats the result. WooCommerce
keeps a product's total sales as a PHP float and writes it into a bigint column; 150 statements of one
unit.

**MySQL's MIN and MAX over a text column are lexicographic, and COALESCE will mix that with a number.**
`COALESCE(MAX(meta_value), 0)` is "COALESCE types text and integer cannot be matched" in PostgreSQL.
WooCommerce's reserved-stock check -- its guard against overselling -- reads a product's stock out of
postmeta, where it is text, defaults it with a zero, subtracts the quantity already reserved and compares
the difference to the quantity wanted. So the text side is coerced rather than the zero quoted: quoting
would only have moved the failure one operator along. MIN and MAX keep their text semantics and the
*result* is read as a number, which is the order MySQL does it in.

**A lock on a joined query has to name its table.** PostgreSQL refuses a bare `FOR SHARE` or `FOR UPDATE`
on the nullable side of an outer join. The reserved-stock check is exactly that shape -- its own rows,
joined outwards to the orders table only to read a status -- so the lock becomes `FOR SHARE OF
<its own alias>`, which is also the table whose rows the query is protecting.

**MySQL's tie order under DESC depends on whether there is a LIMIT.** Measured on MariaDB with three
rows that tie on the sort column and an index on it:

| statement | order returned |
|---|---|
| `ORDER BY mo ASC` | 1, 2, 3 |
| `ORDER BY mo DESC` | 1, 2, 3 |
| `ORDER BY mo ASC LIMIT 3` | 1, 2, 3 |
| `ORDER BY mo DESC LIMIT 3` | 3, 2, 1 |

So a DESC sort does not reverse the tie order -- unless a LIMIT turns the sort into a priority queue, and
then it does. This is a limit of the tie-break rule rather than a fault in it: `order_tiebreak` appends the
primary key in the last sort term's direction, which matches the DESC-with-LIMIT case and not the one
without. Nothing in WordPress core's suite distinguishes the two; two of WooCommerce's REST variation
tests may, and that is not yet measured.

**PostgreSQL's `SET TRANSACTION` must come before any query in the transaction; MySQL's need not.** The
broker has already opened a span and taken a savepoint by the time a plugin asks, so the statement arrives
too late: "SET TRANSACTION ISOLATION LEVEL must be called before any query". `SET SESSION CHARACTERISTICS
AS TRANSACTION ...` may be issued at any time and applies to the transactions that follow, which is also
what MySQL's unscoped `SET TRANSACTION` means. Verified inside an open transaction for READ COMMITTED and
SERIALIZABLE alike. WooCommerce's HPOS migration asks for READ UNCOMMITTED before each batch; PostgreSQL
has no dirty-read level and treats the request as READ COMMITTED, which is the stronger guarantee, so the
only thing lost is a read MySQL would have let see an uncommitted row. One difference stays: MySQL's
unscoped form applies to the next transaction only, where SET SESSION CHARACTERISTICS applies to all of
them until changed.

**MySQL's `TRUE` and `FALSE` are names for 1 and 0, not a type.** So they go wherever an integer goes,
including into an integer column: WooCommerce's Analytics writes
`SET returning_customer = CASE WHEN order_id = 121 THEN false ELSE true END` into a smallint. PostgreSQL's
booleans are a type of their own and cannot be assigned to one. The cast goes at the assignment, where the
column's declared type says what is wanted. Rewriting every `TRUE` and `FALSE` to 1 and 0 was tried first
and broke a statement of WordPress's own -- core counts users per role with
`COUNT(NULLIF(meta_value LIKE '...', FALSE))`, and on PostgreSQL that first argument really is a boolean,
so the second one has to be. The corpus diff caught it before the suite did.

**A boolean-valued expression inside an aggregate is 1 and 0 to MySQL.** `MAX(x IS NULL)` is an ordinary
aggregate over numbers there and "function max(boolean) does not exist" in PostgreSQL. WooCommerce's tax
report asks exactly that to find whether any row in a group is missing its amount. Checked on both
engines: `MAX(x IS NULL), MIN(x IS NOT NULL), SUM(y > 0)` answers 1, 0, 1 on each. `COUNT` is left alone --
PostgreSQL's counts any type, and counting a boolean counts the same rows.

**A CASE can be the condition of another CASE.** `CASE WHEN (CASE ... END) THEN ...` is how WooCommerce's
Analytics decides whether an order counts towards a customer, and the inner CASE mixes integers with an
`EXISTS`. `WHEN` is a condition's place just as `WHERE` and `AND` are, and leaving it out of that list left
48 statements of two units failing on "CASE types boolean and integer cannot be matched".

**A multi-table DELETE can write its targets as `alias.*`.** `DELETE n.*, a.* FROM wc_admin_notes n JOIN
wc_admin_note_actions a ON ...` names the same two tables as `DELETE n, a FROM ...` would.

**Division by zero is NULL in MySQL and an error in PostgreSQL.** Measured on both: `1/0`, `5 DIV 0`,
`7 % 0` and `SUM(1)/SUM(0)` are all NULL on MariaDB; PostgreSQL raises "division by zero" and loses the
whole statement. `x / NULLIF(y, 0)` is NULL on PostgreSQL, which is the same answer by the same route.

This is not a corner in a report, where every average is a sum over a count. WooCommerce computes
`avg_items_per_order` as `SUM(...) / SUM(CASE WHEN parent_id = 0 THEN 1 ELSE 0 END)`, so an interval with
no orders in it divided by zero, the query died, the report came back empty, and the test failed on a
missing array key three steps from the cause. WPForms' payments dashboard has it too -- it computes
percentage deltas as `(a - b) / a * 100`, so a period with no payments loses the dashboard.
`Bed_PG_Translator::divide_by_zero`.

**MySQL's `BINARY` operator asks for the comparison PostgreSQL makes anyway.** It is how a caller opts out
of MySQL's case-insensitive collation. PostgreSQL needs no such operator, so the word comes off -- and the
operand is parenthesised, which is the point: the case-insensitive equality rule matches a bare column
against a literal, and a parenthesised operand is not that. Without the parentheses this project did the
opposite of what the statement asked, turning `BINARY meta_value = '...'` into
`lower(meta_value) = lower('...')`. The untranslated keyword was the only reason that wrong comparison
never ran.

**MySQL's `GROUP_CONCAT` is `string_agg` with its parts in a different order**: MySQL writes the separator
inside the call after the word SEPARATOR and defaults it to a comma, PostgreSQL takes it as the second
argument and insists on one. An ORDER BY inside the call means the same thing in both but goes after the
separator. Checked on both engines: `GROUP_CONCAT(location_code SEPARATOR ';')` grouped by type answers
`postcode 99` / `state AB;CD` on each.

**MySQL renames tables with a statement of its own**, and several at once: `RENAME TABLE a TO b, c TO d`.
PostgreSQL renames one at a time through `ALTER TABLE`.

**A subquery's GROUP BY is not the statement's.** This project found both with `stripos`, so a grouped
subquery anywhere before the outer ORDER BY counted as the outer query's own grouping and its sort columns
were aggregated -- which turns a plain SELECT into an aggregate query and makes PostgreSQL refuse the
select list it had been happy with. WooCommerce's order search is that shape: it sorts by date and id and
tests three OR'd subqueries, one of which groups by `order_id`. The search returned nothing at all, and 30
tests across two units asserted on what it returned. Both positions are read at the top level now.

**MySQL answers a bare column in an aggregate select list with no GROUP BY from some row of the set.**
`SELECT SUM(a), SUM(b), COALESCE(c, 0) FROM ...` with no grouping is WooCommerce's order statistics
query -- a dozen sums over a period plus one bare column from a joined derived table. PostgreSQL refuses
it. The repair aggregates the bare column, guarded on the select list containing an aggregate: without
that guard an ordinary query's columns would be wrapped in `min()` and many rows become one.

**MySQL sorts NULL below every value; PostgreSQL sorts it above.** The defaults differ in both
directions, measured on three rows with one NULL sort value:

| | MariaDB | PostgreSQL |
|---|---|---|
| `ORDER BY v ASC` | A B C (the NULL first) | B C A (the NULL last) |
| `ORDER BY v DESC` | C B A (the NULL last) | A C B (the NULL first) |

`NULLS FIRST` on an ascending term and `NULLS LAST` on a descending one restores MySQL's order exactly,
checked against the same rows. Any ordering over a nullable column has this, and WordPress orders by meta
values constantly: WooCommerce sorts product categories by an `order` meta a category need not have, so a
category without one came last on PostgreSQL and first on MySQL. A term list in the wrong order is the
kind of difference a site notices and a test rarely catches.

It is also the broadest rewrite in this translator -- 13,876 of the bed's 56,089 statements -- and most of
that is a no-op: the volume is the tie-break key and other non-nullable columns, where NULLS FIRST changes
nothing. Core's 30,482 tests do not notice it. `Bed_PG_Translator::null_ordering`.

## WordPress core

**`wpdb::prepare` leaves a sentinel in the statement, and `wpdb::query` removes it.** Every literal
percent sign becomes `{sha256}` so that a later `prepare` cannot read it as a placeholder.
`wpdb::query` puts them back through the `query` filter at priority 0. A driver that overrides the
execution and never calls `wpdb::query` never reaches that line, and the sentinel goes to the database.
`DATE_FORMAT(d, '%H.%i')` arrives as `DATE_FORMAT(d, '{hash}H.{hash}i')`, and so does every `LIKE`
pattern, and so does the permalink structure, which is nothing but percent signs. That one fault accounted
for 85 of the 88 failures in core's `canonical` unit. Undone in the broker.

**The filter that removes it is registered lazily.** `wpdb::placeholder_escape()` adds it the first time a
`prepare` builds a placeholder. Statements before that would pass unfiltered, so the broker also calls
`remove_placeholder_escape` directly.

**`mysqli_real_escape_string` escapes seven bytes**: NUL, newline, carriage return, backslash, single
quote, double quote and Control-Z. A double quote needs no escaping inside a single-quoted literal and
MySQL escapes it anyway. That does not change what is stored, but it changes `prepare()`'s output, which
core's tests compare and a plugin filtering the query reads.

**`wpdb` reconnects on the next statement after the connection goes.** `check_connection()` is why
WordPress survives a database that drops connections. A driver without it fails every statement for the
rest of the request. Reconnecting is only safe outside a transaction, though: the writes were on the
connection that went, so a span must be failed rather than continued on a fresh one.

**`wpdb::determine_charset()` gives up unless the handle is a mysqli instance.** So the utf8-to-utf8mb4
upgrade never happens on another driver, and a site configured for utf8 stays there. The logic has to be
applied where wpdb declines to — and the disconnected case still has to return its arguments untouched,
which core tests separately.

**`wpdb::_real_escape` ends with `add_placeholder_escape()`.** The sentinel replaces every literal
percent sign in an escaped value so that a later `prepare()` cannot read the value's own percent as one of
its placeholders. An override that drops it lets an escaped value carrying `%s` be substituted into:
`esc_sql(' SQLi -- -')` interpolated into a query that then goes through `prepare()` comes back with the
injected text in place, where WordPress refuses the query and returns null. Core's test for exactly that
is `test_escape_and_prepare`.

**`wpdb::query` refuses a statement whose bytes are not valid in the column's character set**, before
sending it, and answers WordPress's own error. A driver that overrides the execution lets the database
answer instead -- a different error, at a later point, after the statement has gone.

**`wpdb::query` applies the `query` filter, and an overriding driver skips it.** Plugins rewrite statements
through that filter, Query Monitor and the debug bar collect them through it, and core's own transient
tests read them through it. Skipping it made the site quietly different from the one the plugin was written
for. The broker applies it once now, asking the subclass whether anything downstream will.

**`$wpdb->queries` is filled by `wpdb::log_query` under SAVEQUERIES, not by the driver.** Same cause, same
shape: a driver that runs the statement itself has to do the bookkeeping `wpdb::query` would have done.

**`update_option` branches on affected rows, and caches its own sanitised value.** It returns false when
the count is zero, which is how it tells "nothing to do" from "written", and only then leaves the options
cache alone. With PostgreSQL's matched-row count every no-op write looked like a write, so `update_option`
put the value it had just sanitised into the cache: an integer, where the database holds a string.

**Callers compare an option with `===`.** `check_comment` tests `'1' === get_option( 'comment_previously_approved' )`
and falls through to its default answer of true when that is false. So an integer in the cache turned a
site set to hold comments into one that approved them, with no error and no failing statement anywhere.

**`strip_invalid_text_for_column` is how WordPress raises its own error for a too-long value.**
`sanitize_option()` and `wp_handle_comment_submission()` call it, and it reads the column's length out of
`SHOW FULL COLUMNS`. It returns a non-string unchanged and bails when `$wpdb->is_mysql` is false, which is
why the PostgreSQL driver declares `is_mysql = true`: the checks are the behaviour a plugin was written
against, and they run before the statement rather than after it fails.

**`wp_insert_post` validates no date and expects the database to fix it.** It takes `post_date_gmt`
from the caller and writes it, and core's own test asserts that an impossible day comes back as the zero
date. On PostgreSQL the insert failed, `wp_insert_post` returned "Could not insert post into the
database", and the post was never written.

**`is_blog_installed()` runs DESCRIBE over every core table and dies if one exists while the options table
does not.** So a unit that fails halfway through creating its schema leaves every later install aborting
before it starts. Two of core's units reported zero tests for an hour and read as a parity that had not
been earned. The suite harness now drops and recreates the database for each leg.

**There is exactly one `wp-content/db.php` slot.** Two drivers cannot both be wired, so anything added to
one file is absent from the other. Shared behaviour belongs in `Bed_Attribution_DB`, and twice it did not:
a rule added to the MySQL driver was simply missing from the PostgreSQL one.

**The drop-in loads before plugins, but `add_filter` already exists.** A code comment here once claimed the
opposite and used it to justify not registering hooks. The claim was false; the mistake was editing the
drop-in source without reinstalling it.

**`wp_ob_end_flush_all` runs on shutdown at priority 1.** The broker removes it, because it owns the output
buffer while a span is open: a request whose writes were all rolled back must not have already sent a 200
and a page.

**`wpdb::__set()` silently refuses four properties.** `col_meta`, `table_charset`,
`check_current_query` and `allow_unsafe_unquoted_parameters` are in a `$protected_members` list and the
setter returns without writing. They are readable through `__get()` and not writable through anything, so
the only way to change one is reflection on a private member — which means a driver cannot be expected to
honour an outside change to them, because WordPress does not permit one.

**Reflection on a `wpdb` subclass cannot see the parent's private members.** Twelve of core's `db.php`
tests reach for `$allow_unsafe_unquoted_parameters` by reflection and fail for any subclass, the SQLite
integration plugin included. Not a data fault, and worth knowing before someone reports it as one.

**Plugins treat `$wpdb->dbh` as a mysqli handle.** The audit lists this for eight of them. Core's own
`test_get_col_info` calls `mysqli_num_fields()` on it. Code that does this breaks on any non-mysqli driver,
and that is a finding rather than a fault to fix.

**`db_server_info()` is parsed, not read.** MailPoet hands it to Doctrine, which requires
major.minor.patch and dies on anything else. The driver answers `8.0.0` and names the real server in the
broker's status.

**`dbDelta` restates its ADD KEY and ADD PRIMARY KEY.** PostgreSQL will not take either twice, so
`ADD PRIMARY KEY` is wrapped in a `DO` block that checks `pg_constraint` and `ADD KEY` becomes
`CREATE INDEX IF NOT EXISTS`.

**Every core table indexes a varchar(255) column with a prefix length.** `KEY meta_key (meta_key(191))`.
The rule that strips an inline index matched a column list with no nested parentheses, so the prefix
length's own parentheses defeated it and PostgreSQL read `KEY` as a column of type `meta_key`. WordPress
installed five of twelve tables and stopped. This is the fault that justified running core's suite at all:
the bed could not find it, because the bed's tables come from a MySQL dump and `dbDelta`'s CREATE TABLE
never ran against the translator.

**`redirect_canonical` returns early when the query is a 404.** So an empty page 2 silently stops a
canonical redirect, and the test sees the original URL rather than a wrong one. Two of core's `canonical`
tests fail this way on PostgreSQL. The reason page 2 is empty is still open.

**WordPress reads result rows by column name.** A statement that returns two columns of the same name —
`count_users` builds one — loses the first. The driver reads rows by position and renames the duplicates,
which is what MySQL's own client does.

**A plugin issues a statement it expects to fail on nearly every request.** `dbDelta` does, and Elementor's
table check does. Ending the request over one would lose the visitor's cart, which is why a failed
statement inside a span is contained by a per-statement savepoint rather than ending the span.

## WordPress's test suite, and PHPUnit

**PHPUnit takes one path argument and ignores the rest.** A six-file run looked like six and was one.

**A directory needs `--test-suffix .php`.** PHPUnit looks for `*Test.php` and WordPress names its files
without that, so a directory passed on its own reports "No tests executed!" and reads as a unit with
nothing in it. Seventy-two of core's units were counted clean that way.

**A single file passed on the command line must contain a class named after the file.** A directory need
not. A scratch probe fails with "Class probe-option could not be found" until it is put in a directory of
its own.

**The suite reinstalls WordPress before each run.** That is what puts the install through the driver, and
it is why `tests/db.php` found a defect the stage gates had passed over.

**`admin` is dirty on MariaDB itself**: 14 errors and 23 failures with no driver involved. A test that
fails on both engines says something about the suite or the host, not about the translation. The only
number that means anything is the difference between the two engines.

**Some tests assert MySQL the product.** `test_set_sql_mode` and two relatives read `@@SESSION.sql_mode`.
`Tests_DB_Charset` constructs its own `wpdb` and tests mysqli. `test_mysqli_flush_sync`, `test_close`,
`test_has_cap` and the collation tests ask about charsets and the handle. These cannot pass against
another database and are stated rather than closed.

**Core's transient tests read statements through the `query` filter**, by adding their own filter, and not
through `$wpdb->queries`. Filling the one does not satisfy the other.

**The post factory gives every post in a `create_many` the same `post_date`.** Five posts created in one
second have no order of their own, and the test then asserts the order MySQL happens to return.

## PostgreSQL

**`pg_affected_rows` counts matched rows.** The counterpart of the MySQL entry above.

**A row comparison between a text column and a numeric expression is an error.** "operator does not exist:
text = numeric". So the UPDATE guard reads both sides as text, which always resolves because every type
has a text output form.

**`ROW(...) IS DISTINCT FROM ROW(...)` is null-safe.** The UPDATE guard needs that: setting a column to
NULL that is already NULL is one of the writes MySQL counts as nothing.

**DISTINCT requires every ORDER BY expression in the select list.** A `SELECT DISTINCT` that sorts by a
column it does not select is wrapped as a subquery, in `wrap_distinct_order_by`.

**An identity column may not also have a default.** "both default and identity specified". The rule that
declares MySQL's implicit defaults gave one to the identity column and broke the install; it now excludes
`GENERATED`, `IDENTITY`, `SERIAL` and `AUTO_INCREMENT`. The clause also has to be stripped before an
`ALTER COLUMN` is parsed, because it contains the word DEFAULT.

**An index name is unique per table in MySQL and per schema in PostgreSQL.** Two plugins each with a
`KEY post_id` on their own table collide, and the second `CREATE INDEX IF NOT EXISTS` silently does
nothing. The PostgreSQL name therefore carries the table, and the MySQL name is recorded in a comment on
the index so `SHOW INDEX` can report the name dbDelta looks for.

**A temporary table lives in `pg_temp_N`, not in `current_schema()`.** A catalogue answer filtered on the
current schema cannot see one, and WordPress's test suite makes every table temporary. `to_regclass`
resolves a name the way PostgreSQL itself does, honouring the search path, so the session's temporary
table wins over a permanent one of the same name.

**`lastval()` is a property of the session, not of the table.** It returns the last value taken from any
sequence, so after an insert into a table with no sequence of its own it still answers with whichever table
used one most recently. Reading `$wpdb->insert_id` from it gave `wp_insert_post` a number belonging to
another table: three of ten category assignments in core's canonical fixture named object ids that
belonged to no post, and five of ten posts silently lost their category. `RETURNING` asks the statement
what it wrote, and nothing else in the session can change that answer.

**AUTO_INCREMENT advances past a value written by an UPDATE, not only by an INSERT.** Core's shared-term
tests renumber a row with `UPDATE wptests_term_taxonomy SET term_taxonomy_id = 100004 WHERE
term_taxonomy_id = 32`, and MySQL's next identifier jumps past it. A sequence left where it was then hands
out an identifier the table already holds.

**And it never goes backwards.** `setval` moves a PostgreSQL sequence either way, and the table's maximum
can be lower than where the sequence has reached — a rolled-back insert leaves the sequence advanced,
because neither engine rolls one back, while the maximum goes back with the rollback. Setting the sequence
to that maximum hands out an identifier already given away.

**A sequence does not advance when an insert supplies the identifier.** MySQL moves an AUTO_INCREMENT past
a value that arrives with the row; PostgreSQL leaves the sequence where it was, and the next insert
collides. `advance_identity` calls `setval` after an insert that names the identity column.

**A failed statement poisons the transaction.** Everything after it fails with "current transaction is
aborted" until a rollback. Each statement runs behind a savepoint named `bed_stmt` so a failure undoes
itself. The guard was at first conditioned on the broker's own span, which meant no other transaction was
protected; `in_transaction()` now reads `pg_transaction_status` and covers any open transaction, INTRANS
or INERROR.

**A type modifier must be a simple constant.** The GROUP BY repair wrapped the `10` inside
`DECIMAL(10, 2)` as `max(10)` and PostgreSQL answered "type modifiers must be simple constants". A numeric
literal is now left alone.

**Error text carries newlines.** PostgreSQL puts `DETAIL:` on its own line, which split one record of the
driver's error log across two and left a duplicate-key error reading as having no statement at all. Every
separator is flattened in every field now, tabs included.

**A bad date is an error, in two forms, and both quote the value.** "date/time field value out of range"
for a well-formed impossible date and "invalid input syntax for type timestamp" for a malformed string.
The quoted value is what makes the repair for MySQL's lenient parse safe rather than a guess.

**The escaper throws on two values MySQL accepts**: a NUL byte, which a text column cannot hold, and a byte
sequence that is not valid UTF-8.

**HashAggregate returns DISTINCT rows in hash order.** MySQL reports each distinct value the first time
it meets it while scanning, and a scan in primary-key order is insertion order:
`get_available_post_mime_types()` returns the types in upload order and core's test asserts it. The
first-seen position is computable rather than lost — group by the selected columns, take the smallest
primary key in each group, order by that — and on an append-only table, which every WordPress table is,
the smallest key is the first row inserted. So this is MySQL's answer and not an approximation of it. Under
`BED_PG_TIEBREAK`, with the rest of the ordering decisions.

**Inside `ON CONFLICT DO UPDATE`, a bare column name is ambiguous.** Both rows are in scope: the stored
one under the table's name and the proposed one under `EXCLUDED`. MySQL's `ON DUPLICATE KEY UPDATE` reads
a bare name as the stored row and `VALUES(col)` as the proposed one, so qualifying with the table says
what MySQL meant. The left of each SET stays bare -- PostgreSQL does not accept a qualified assignment
target. WooCommerce's rate limiter reads the stored row six times in one SET list; 169 statements of one
unit are it. `Bed_PG_Translator::qualify_conflict_set`.

## Plugins

**Elementor runs a bare `CREATE TABLE` that MySQL also errors on.** Twenty-five of the PostgreSQL errors in
the S3 gate are this one statement. It is parity, not a fault, and counting it as a fault once made the
gate look worse than it was.

**Akismet compares `comment_approved` to an integer.** Eight statements in the gate, and the reason the
text-compared-to-number rule has to quote the number for equality rather than cast the column.

**The bed carries three page caches**, which defeat a byte-for-byte oracle: the same request returns a
different body depending on which cache answered. That is what made a recorded oracle need token-boundary
anchors rather than a diff.

**Direct calls across plugins are concentrated, not spread.** WooCommerce takes 290 inbound function calls
from 12 plugins. contact-form-7 takes 5 class uses from 1. classic-editor and duplicate-post take none.
The first measurement of this credited MailPoet with 8,115 calls and Jetpack with 1,931, both false: the
counter attributed a vendored name to the plugin that declared it and a core-declared name to whichever
plugin mentioned it. Ownership has to be unique and non-self, and core has to be scanned first.

## WooCommerce, and running its suite

**WooCommerce's suite does not run from a git checkout alone.** Three things have to be built first, and
each one stops the bootstrap with an error that names something else. `composer install` must run *with*
its plugins: the Jetpack autoloader writes `vendor/autoload_packages.php`, and without it WooCommerce logs
"your installation is incomplete" and then dies on `Call to undefined function wc_maybe_define_constant()`.
`includes/react-admin/feature-config.php` is generated from `client/admin/config/core.json` by
`bin/generate-feature-config.php`, and without it the bootstrap dies in `FeaturePlugin->init()`. And the
bootstrap takes core's suite from `WP_TESTS_DIR`, defaulting to `sys_get_temp_dir()`, so it has to be told
where the develop checkout is. `wp/suites/run-woo.sh` does all three and says so when one is missing.

**WooCommerce's test files are named `class-wc-*-test.php`,** so a directory passed to PHPUnit without
`--test-suffix .php` reports "No tests executed!" and looks like a unit with nothing in it. The same trap
as core's suite, for the same reason.

**The core schema map is not enough.** The translator reads its conflict targets for `ON DUPLICATE KEY`
from a dump of the database's unique indexes. WooCommerce keeps its own tables, so with core's map
`REPLACE INTO wc_product_meta_lookup` had no conflict target and arrived at PostgreSQL still in MySQL.
`wp/s1/dump-schema.py` has to be run against a database where WooCommerce is installed; `woo-schema.json`
is that dump.

**A trailing semicolon inside the statement breaks any rule that appends to it.** WooCommerce writes
`"UPDATE $wpdb->postmeta SET meta_value = meta_value + 1 WHERE ... post_id = %d;"` — the semicolon is in
the PHP string. The changed-rows guard wraps the WHERE clause and put its `AND ROW(...)` after the
semicolon, so the coupon usage count never incremented and `get_usage_count()` stayed 0. Stripped in
`Bed_PG_Translator::translate` before any rule reads the statement.

**One test file's base class is declared where nothing requires it.**
`tests/php/src/Internal/StockNotifications/Admin/SettingsControllerTests.php` extends
`WC_Settings_Unit_Test_Case`, which lives under `tests/php/includes/settings/`. When the whole
`wc-phpunit-main` suite runs, PHPUnit loads every file under `tests/php` and the class happens to be there
in time. Running one directory does not, so `tests/php/src/Internal` -- 7,168 tests, the largest unit in
the suite -- died at load time on both engines with "Class WC_Settings_Unit_Test_Case not found".
`wp/suites/woo-bootstrap.php` loads the class for it; the accident is upstream's and not ours to fix in
their tree.

**`tests/php/src/Blocks` fails on MariaDB too** -- 256 errors and 182 failures of 1,874 tests, mostly
"Undefined array key postId" out of `src/Blocks/BlockTypes/SingleProduct.php`. An unbuilt checkout has no
block assets. It is not a translation fault, and the comparison is still meaningful because it is measured
against MariaDB's own result rather than against zero.

**PostgreSQL is slow enough to need its own timeout.** `tests/php/includes` ran 4,557 tests on MariaDB and
reached 1,890 of them in 900 seconds on PostgreSQL. A unit that does not finish records as zeros, which
the report reads as "died" -- worse than failing. The runner's default timeout is an hour for that reason.

**The GROUP BY repair could break the statement it repaired.** MySQL returns an ungrouped column from
some row of the group, so the driver aggregates such a column with `min()` once PostgreSQL has refused the
statement. But the repair aggregated the select item that *declares* the name the GROUP BY uses, which
made the grouping term an aggregate: "aggregate functions are not allowed in GROUP BY". WooCommerce's
Analytics groups by `time_interval`, a `DATE_FORMAT` under an alias, so 54 statements failed in the repair
rather than in the original — the worst place to break, because the first error is then not the one you
read. Fixed by checking the alias against the grouping terms in the expression branch as the column
branch already did.

## Where to look next

`verification-notes.md` has the measurements and the order these were found in. `wordpress.md` and
`wordpress-broker-implementation.md` have the design the broker implements. `validation-lab.md` has the
laboratory the unpatched-version work needs.
