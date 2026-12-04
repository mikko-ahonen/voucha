<?php
/**
 * S3: the drop-in on PostgreSQL. A wpdb driver that keeps WordPress sending MySQL and runs it on
 * PostgreSQL through the S1 translator, so the application's code does not change.
 *
 * What it must reconcile, beyond translating the statement:
 *   - the insert id, which MySQL reports from the connection and PostgreSQL reports per sequence;
 *   - the row and affected-row counts, which wpdb reads from driver fields;
 *   - the NUL sentinel the loader writes in place of a byte PostgreSQL's text type refuses, reversed here
 *     so PHP's unserialize sees the property names it wrote (S2);
 *   - escaping, which is the connection's job and not sprintf's.
 *
 * Installed as wp-content/db.php with BED_PG=1 and BED_PG_DSN set. This is a first increment: it serves
 * reads and ordinary writes, and reports what it cannot translate rather than failing silently.
 */
defined( 'ABSPATH' ) || exit;

// the policy check and the broker, the same ones the MySQL drop-in loads
if ( file_exists( WP_CONTENT_DIR . '/bed-policy.php' ) ) require_once WP_CONTENT_DIR . '/bed-policy.php';
require_once ( file_exists( WP_CONTENT_DIR . '/class-bed-attribution-db.php' )
    ? WP_CONTENT_DIR . '/class-bed-attribution-db.php'
    : '/src/wp/e2/class-bed-attribution-db.php' );
require_once ABSPATH . WPINC . '/class-wpdb.php';

$bed_sdi = getenv( 'BED_SDI' ) ?: '/src/tmp/wpbed/sqlite-di/sqlite-database-integration';
foreach ( [ 'parser/class-wp-parser-token.php','parser/class-wp-parser-grammar.php','parser/class-wp-parser-node.php','parser/class-wp-parser.php',
            'mysql/class-wp-mysql-token.php','mysql/class-wp-mysql-lexer.php','mysql/class-wp-mysql-parser.php' ] as $f ) {
    require_once "$bed_sdi/wp-includes/database/$f";
}
// The translator, from BED_PG_TRANSLATOR when a run has snapshotted it. A suite run takes two hours and
// the drop-in loads this file live, so editing it mid-run measured two translators and reported one
// number. The runners now copy the translator, this driver and the broker aside at launch and point here
// at the copy, which also leaves the log directory holding exactly the code that produced it.
require_once ( getenv( 'BED_PG_TRANSLATOR' ) ?: '/src/wp/s1/class-bed-pg-translator.php' );

class Bed_PG_DB extends Bed_Attribution_DB {
    /** @var resource|null */ private $pg;
    public static $untranslated = 0;
    public static $pg_errors = 0;
    private const NUL_SENTINEL = '\x01NUL\x01';
    /** The MySQL case of every column whose name is not lower case, from the schema dump. */
    private static $case = [];

    public function db_connect( $allow_bail = true ) {
        $dsn = getenv( 'BED_PG_DSN' ) ?: 'host=127.0.0.1 port=5433 dbname=wordpress user=postgres';
        $this->pg = @pg_connect( $dsn );
        if ( ! $this->pg ) { if ( $allow_bail ) wp_die( 'bed: cannot connect to PostgreSQL' ); return false; }
        // wpdb keeps the connection in dbh and a plugin reads it to find out whether there is one. This
        // driver kept it only in its own property, so $wpdb->dbh was null and anything checking it
        // concluded the database was not there. It is not a mysqli handle and nothing can make it one --
        // the tests that call mysqli functions on it still fail, and should -- but it is a connection, and
        // saying so is better than saying nothing.
        $this->dbh = $this->pg;
        $this->has_connected = true;
        $this->ready = true;
        $this->set_charset( null );
        // Both on unless the environment says otherwise, which is what a drop-in replacement for MySQL
        // should default to: these rules reproduce MySQL's ordering and its case-insensitive comparison,
        // and a site that wants PostgreSQL's own behaviour asks for it with BED_PG_TIEBREAK=0 or
        // BED_PG_CI=0.
        Bed_PG_Translator::$tiebreak = self::switch_on( 'BED_PG_TIEBREAK' );
        Bed_PG_Translator::$ci_equality = self::switch_on( 'BED_PG_CI' );
        if ( $schema = getenv( 'BED_PG_SCHEMA' ) ) {
            $j = json_decode( (string) file_get_contents( $schema ), true );
            if ( is_array( $j ) ) {
                Bed_PG_Translator::$schema = $j;
                self::$case = array_filter( $j, fn( $k ) => str_starts_with( $k, '@case:' ), ARRAY_FILTER_USE_KEY );
            }
        }
        return true;
    }
    public function set_charset( $dbh, $charset = null, $collate = null ) { /* PostgreSQL is UTF8 here */ }

    /**
     * The charset and collation WordPress should use, which wpdb will not work out for a non-mysqli handle.
     *
     * wpdb::determine_charset() returns its arguments untouched unless $this->dbh is a mysqli instance, so
     * on this driver the utf8-to-utf8mb4 upgrade never happened: a site configured for utf8 stayed there
     * and every table was created announcing a charset WordPress had decided against years ago. The logic
     * is wpdb's, applied where wpdb declines to.
     */
    public function determine_charset( $charset, $collate ) {
        // Not when there is no connection. wpdb returns its arguments untouched then, and core tests that
        // it does: an installer asking before connecting must get back what it passed in.
        if ( ! $this->pg ) return compact( 'charset', 'collate' );
        if ( 'utf8' === $charset ) $charset = 'utf8mb4';
        if ( 'utf8mb4' === $charset ) {
            // _general_ is outdated, so it is upgraded to _unicode_ as wpdb does.
            $collate = ( ! $collate || 'utf8_general_ci' === $collate )
                ? 'utf8mb4_unicode_ci' : str_replace( 'utf8_', 'utf8mb4_', $collate );
        }
        if ( $this->has_cap( 'utf8mb4_520' ) && 'utf8mb4_unicode_ci' === $collate ) {
            $collate = 'utf8mb4_unicode_520_ci';
        }
        return compact( 'charset', 'collate' );
    }
    public function select( $db, $dbh = null ) { /* the dsn names the database */ }
    public function has_cap( $db_cap ) {
        // identifier_placeholders is prepare()'s %i, which needs nothing of the database beyond quoting an
        // identifier, and this driver does that. It was missing, so WordPress would have avoided %i and
        // core's own test for the capability list failed on it.
        return in_array( strtolower( $db_cap ),
            [ 'collation', 'group_concat', 'subqueries', 'set_charset', 'utf8mb4', 'identifier_placeholders' ],
            true );
    }
    /** A switch that is on unless the environment turns it off. Unset means on. */
    private static function switch_on( string $name ): bool {
        $v = getenv( $name );
        if ( $v === false ) return true;
        return ! in_array( strtolower( trim( $v ) ), [ '0', '', 'off', 'no', 'false' ], true );
    }

    public function db_version() { return '8.0.0'; }   // what WordPress's checks expect to see

    /**
     * MySQL's session sql_mode, which has no PostgreSQL equivalent and is not emulated.
     *
     * Holding the value so that a read of @@SESSION.sql_mode returns it was tried: it makes three of
     * core's tests pass and tells the caller something untrue, because the modes would not be enforced.
     * This driver behaves as MySQL's non-strict mode throughout -- that is what every other rule here
     * reproduces -- and answering "STRICT_TRANS_TABLES" while truncating silently is worse than
     * answering nothing. wpdb's own list treats that mode as incompatible with WordPress anyway.
     */
    /**
     * Set the session's sql_mode, keeping the modes this driver actually exhibits.
     *
     * wpdb filters out the modes it knows break WordPress and then writes the rest with mysqli_query, so
     * this never reached the driver and the value was lost. The filtering is wpdb's; the second filter is
     * this driver's, and it drops any mode whose behaviour is not here rather than report it. What comes
     * back from @@SESSION.sql_mode is then true of the database the caller is talking to.
     */
    public function set_sql_mode( $modes = array() ) {
        if ( empty( $modes ) ) {
            $modes = Bed_PG_Translator::$sql_mode === '' ? [] : explode( ',', Bed_PG_Translator::$sql_mode );
        }
        $modes = array_change_key_case( (array) $modes, CASE_UPPER );
        $incompatible = array_map( 'strtoupper', (array) apply_filters( 'incompatible_sql_modes', $this->incompatible_modes ) );
        foreach ( $modes as $i => $mode ) {
            if ( in_array( strtoupper( (string) $mode ), $incompatible, true ) ) unset( $modes[ $i ] );
        }
        $res = [];
        Bed_PG_Translator::$sql_mode = Bed_PG_Translator::vouched_modes( $modes, $res );
        foreach ( array_keys( $res ) as $why ) $this->note( 'SQLMODE', $why );
    }

    /**
     * WordPress asks whether it is talking to MySQL before it will check a value's length or charset.
     *
     * With this false, get_col_length and get_table_charset return early, so WordPress sends a value
     * longer than its column and PostgreSQL answers "value too long for type character varying(20)"
     * where MySQL would have answered WordPress's own "Processing the value for the following field
     * failed". The checks are the ones we want: they are the behaviour a plugin was written against, and
     * they run before the statement rather than after it fails.
     */
    public $is_mysql = true;
    /**
     * A MySQL version string, because plugins parse this one rather than read it. MailPoet hands it to
     * Doctrine, which requires major.minor.patch and dies on anything else. The real server is named in
     * the broker's own status, not here.
     */
    public function db_server_info() { return '8.0.0'; }
    /**
     * Escape a value for a literal. Two values MySQL accepts make PostgreSQL's escaper throw: a NUL byte,
     * which a text column cannot hold, and a byte sequence that is not valid UTF-8. The NUL becomes the
     * same sentinel the loader stored, and anything the escaper refuses is escaped by hand, so a plugin
     * that writes binary into a text column still gets its row rather than a fatal error.
     */
    public function _real_escape( $str ) {
        if ( ! is_scalar( $str ) && null !== $str ) return '';
        $str = (string) $str;
        // Bytes first, before anything rewrites them. A value that is not text in this connection's
        // encoding belongs in a binary column, which the loader made bytea, and PostgreSQL reads the
        // '\x..' form as bytea. The doubled backslash survives the lexer, which unescapes the literal.
        if ( $str !== '' && ! mb_check_encoding( $str, 'UTF-8' ) ) {
            $this->note( 'ESCAPE', 'value is not UTF-8: written as bytes' );
            return '\\\\x' . bin2hex( $str );
        }
        // The escaping here is MySQL's, not PostgreSQL's, because the statement this value goes into is
        // read by MySQL's lexer before it is translated. The lexer unescapes the literal, so a lone
        // backslash in the value is eaten and never reaches PostgreSQL: serialised objects lose the NUL
        // markers of their private properties, and JSON loses its escapes. PostgreSQL's own escaper does
        // not double a backslash, because for PostgreSQL a backslash is not an escape.
        //
        // The order is fixed. The NUL stand-in goes in first, since a text column cannot hold a NUL, and
        // the backslashes it contains are then doubled along with the value's own.
        $str = str_replace( "\0", self::NUL_SENTINEL, $str );
        $str = str_replace( '\\', '\\\\', $str );
        // A quote is escaped MySQL's way, with a backslash, and not doubled. The whole statement is read
        // by MySQL's lexer before it is translated, and emit() re-quotes every literal in PostgreSQL's
        // form, so 'O\'Brien' leaves here and arrives as 'O''Brien'. Doubling it here instead was not
        // wrong on the wire but it was wrong in wpdb::prepare's output, which five of core's own tests
        // compare against MySQL's text and which a plugin filtering the query reads.
        // The set mysqli_real_escape_string escapes, which is what prepare()'s output is compared against:
        // NUL, newline, carriage return, backslash, single quote, double quote and Control-Z. The
        // backslash is already doubled above; the rest follow. A double quote needs no escaping inside a
        // single-quoted literal and MySQL escapes it anyway, and core's own captures differ on that byte.
        $str = str_replace(
            [ "'",    '"',    "\n",   "\r",   chr( 26 ) ],
            [ "\\'", '\\"', '\\n', '\\r', '\\Z' ],
            $str );
        // And the placeholder escape, which wpdb::_real_escape ends with and this override had dropped.
        //
        // It replaces every literal percent sign in the escaped value with a {sha256} sentinel, so that a
        // later prepare() cannot read the value's own percent as one of its placeholders. Without it an
        // escaped value carrying "%s" was substituted into: esc_sql(' SQLi -- -') interpolated into a
        // query that then went through prepare() came back with the injected text in place, where
        // WordPress refuses the query and returns null. Core's test for exactly that passed on MariaDB
        // and failed here, which is the shape of a security fault rather than a cosmetic one.
        //
        // The broker removes the sentinel again at the top of query(), which is what wpdb::query does.
        return method_exists( $this, 'add_placeholder_escape' ) ? $this->add_placeholder_escape( $str ) : $str;
    }
    private function note( $kind, $what ) {
        if ( $log = getenv( 'BED_PG_LOG' ) ) file_put_contents( $log, "$kind\t$what\n", FILE_APPEND );
    }
    /**
     * The result's column names, back in the case MySQL would have returned. MySQL matches an identifier
     * without regard to case and names the column as the table declares it; PostgreSQL folds an unquoted
     * identifier to lower case. A plugin reads $row->comment_ID by name, so a lower-cased key is not a
     * cosmetic difference: the property is missing and the plugin reads null. The column's own table
     * decides, which the result itself reports, so two tables may hold the same name in different cases.
     * @return array<string,string> the lower-cased name to the name the caller expects
     */
    private function case_map( $res ): array {
        $map = [];
        $n = pg_num_fields( $res );
        for ( $i = 0; $i < $n; $i++ ) {
            $name = pg_field_name( $res, $i );
            if ( $name !== strtolower( $name ) ) continue;         // an alias already carries its case
            // A lower-case alias carries its case too, and the result cannot say so: PostgreSQL reports
            // the source table of an aliased column exactly as it does an unaliased one. WooCommerce asks
            // for "SELECT posts.ID as id, posts.post_parent as parent_id", and this restored ID from the
            // table's declaration, so wp_list_pluck($rows, 'id') read a property that was not there and
            // every on-sale product was lost. The statement's own aliases settle it.
            if ( isset( Bed_PG_Translator::declared_aliases()[ $name ] ) ) continue;
            $tbl = @pg_field_table( $res, $i );
            if ( ! is_string( $tbl ) ) continue;                    // a computed column has no table
            $orig = self::$case[ '@case:' . strtolower( $tbl ) . '.' . $name ] ?? null;
            if ( $orig !== null ) $map[ $name ] = $orig;
        }
        return $map;
    }

    /**
     * The result's bytea columns. MySQL hands back the bytes of a blob column; PostgreSQL hands back the
     * '\x..' text that represents them. A plugin that keeps a number in a blob column then adds one to
     * what it read, and in PHP 8 that is a fatal error rather than a wrong answer, so the bytes have to
     * be restored before the row reaches the caller.
     * @return array<string,true> the field names to decode
     */
    /**
     * The boolean columns in a result, which MySQL never has.
     *
     * MySQL's comparison operators and its boolean functions answer 1 and 0, as strings, and WordPress
     * reads them that way: "SELECT %s LIKE %s" is expected to give "1". PostgreSQL answers true and false,
     * which pg_fetch_assoc renders as "t" and "f", so a caller comparing the value to 1 gets nothing and
     * one comparing it to "" gets a truthy string. Every boolean in a result is turned back into the digit
     * MySQL would have sent.
     */
    private function bool_fields( $res ): array {
        $out = [];
        $n = pg_num_fields( $res );
        for ( $i = 0; $i < $n; $i++ ) {
            if ( pg_field_type( $res, $i ) === 'bool' ) $out[ pg_field_name( $res, $i ) ] = true;
        }
        return $out;
    }

    /**
     * The date and timestamp columns in a result.
     *
     * MySQL's zero date, 0000-00-00 00:00:00, is a value PostgreSQL cannot hold, so the loader, the
     * emitter and the DDL all write it as 0001-01-01 instead. Nothing read it back. WordPress compares
     * against the zero date as a string to decide whether a date is set at all, so a draft whose
     * post_date_gmt came back as 0001-01-01 looked like a real date and four of the XML-RPC date tests
     * disagreed with MariaDB over it.
     */
    private function date_fields( $res ): array {
        $out = [];
        $n = pg_num_fields( $res );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = pg_field_type( $res, $i );
            if ( $t === 'timestamp' || $t === 'timestamptz' || $t === 'date' ) $out[ pg_field_name( $res, $i ) ] = true;
        }
        return $out;
    }

    private function bytea_fields( $res ): array {
        $out = [];
        $n = pg_num_fields( $res );
        for ( $i = 0; $i < $n; $i++ ) {
            if ( pg_field_type( $res, $i ) === 'bytea' ) $out[ pg_field_name( $res, $i ) ] = true;
        }
        return $out;
    }

    /** Reverse the loader's NUL sentinel so unserialize sees what PHP wrote. */
    private function unsentinel( $v ) { return is_string( $v ) && str_contains( $v, self::NUL_SENTINEL ) ? str_replace( self::NUL_SENTINEL, "\0", $v ) : $v; }

    /** The row count of the last SQL_CALC_FOUND_ROWS query, which the next FOUND_ROWS() asks for. */
    private $found_rows = 0;
    /** Is the per-statement savepoint established, and at which nesting level was it taken? */
    private $sp_live = false;
    private $sp_level = -1;

    /**
     * Which column of a table is its identity, or false. Read once per table per request.
     *
     * MySQL moves an AUTO_INCREMENT past a value that arrives with the row, so after inserting id 7 into
     * an empty table the next generated id is 8. PostgreSQL leaves its IDENTITY where it was, so the next
     * row asks the sequence and is given 1, and the insert fails on the primary key. The loader already
     * knows this and runs a setval for every such column after copying a site, which is why a migrated
     * site works; this is the same correction for the rows WordPress inserts itself.
     *
     * It is not a corner. Core chooses its own identifiers through wp_insert_post with import_id, which
     * is how the importer restores a site, and a plugin that keeps its own numbering does the same. In
     * core's own test suite one such insert failed and took 88 assertions of tests/canonical with it,
     * while every request answered normally.
     */
    private $identity = [];

    /** Is the request span open, so that a failed statement would take the whole transaction with it? */
    private function span_open() { return (bool) self::$levels; }

    /**
     * Is a transaction open, whoever opened it?
     *
     * The per-statement savepoint used to depend on the broker's own span, so a transaction anybody else
     * began got no protection at all: one failed statement aborted it and every statement after it failed
     * for a reason that was not its own. WordPress's test suite wraps each test in a transaction, and a
     * plugin that calls $wpdb->query('START TRANSACTION') does the same, so this is not a corner. It also
     * made the GROUP BY repair useless outside a span, because the retry ran inside a transaction the
     * first attempt had already killed.
     */
    private function in_transaction() {
        if ( $this->span_open() ) return true;
        $st = pg_transaction_status( $this->pg );
        return $st === PGSQL_TRANSACTION_INTRANS || $st === PGSQL_TRANSACTION_INERROR;
    }

    /** This driver runs the statement itself and never reaches wpdb::query(), so the broker filters. */
    protected static function execute_applies_query_filter(): bool { return false; }

    protected function execute( $query ) {
        if ( ! $this->reconnect_if_gone() ) return false;
        if ( ! $this->ready ) return false;
        $this->flush();
        $this->func_call = "\$db->query(\"$query\")";
        // The broker's tag is the broker's, not the caller's. It was reaching last_query, where a query
        // monitor or a debug bar reads it and where core's own tests compare it against what they asked
        // for, so it is taken off again here.
        // Exactly the tag the broker appended, and not the whitespace in front of it. The pattern used
        // to eat that too, which took the trailing space off "UPDATE t SET c = 'x' WHERE " -- the SQL
        // wpdb builds for an update with an empty where clause, and the string one of core's tests
        // compares against.
        $this->last_query = preg_replace( '{ /\* bed [^*]*\*/$}', '', $query );
        $this->timer_start();
        // MySQL answers FOUND_ROWS() from the server's memory of the preceding query. PostgreSQL has no
        // such memory, so the driver keeps it: the count is taken when the query runs, and handed back here.
        // the broker's tag is a trailing comment, so the statement has to be read without it
        $bare = preg_replace( '{\s*/\*\s*bed\s.*?\*/\s*$}s', '', $query );
        if ( preg_match( '/^\s*SELECT\s+FOUND_ROWS\s*\(\s*\)\s*;?\s*$/i', $bare ) ) {
            $query = 'SELECT ' . (int) $this->found_rows . ' AS found_rows';
        }
        $calc = (bool) preg_match( '/\bSQL_CALC_FOUND_ROWS\b/i', $bare );
        // translate, and report rather than hide what cannot be translated
        try {
            [ $pg_sql, $residue ] = Bed_PG_Translator::translate( $query );
        } catch ( Throwable $e ) {
            self::$untranslated++;
            $this->last_error = 'bed: untranslated statement';
            if ( $log = getenv( 'BED_PG_LOG' ) ) file_put_contents( $log, "UNTRANSLATED\t" . str_replace( [ "\r", "\n", "\t" ], ' ', $query ) . "\n", FILE_APPEND );
            return false;
        }
        // One failed statement aborts a PostgreSQL transaction, and every statement after it is refused
        // until the transaction ends. MySQL leaves the transaction usable, and WordPress relies on that:
        // a plugin issues a statement it expects to fail and carries on. Inside the request span each
        // statement therefore runs behind a savepoint of its own, re-used rather than accumulated, so a
        // failure costs that statement and nothing else. The savepoint rides along in the same round trip.
        // A statement that is itself a savepoint, or that ends one, is the protocol's own and is not
        // wrapped: PostgreSQL discards every savepoint established after the one released, so a
        // per-statement savepoint taken around it would take the protocol's savepoint with it.
        $boundary = (bool) preg_match( '/^\s*(SAVEPOINT|RELEASE|ROLLBACK|COMMIT|START|BEGIN)\b/i', $pg_sql );
        $guard = $this->in_transaction() && ! $boundary;
        $err = '';
        if ( $boundary ) { $this->sp_live = false; $this->sp_level = -1; }
        if ( $guard ) {
            // The savepoint goes out on its own. Sent in the same batch as the statement it guards, it is
            // rolled back with it when the statement fails, and then there is nothing to roll back to.
            // Release only a savepoint taken at this nesting level. Releasing one taken before a
            // participant's own savepoint would release that too, and the protocol's rollback to it would
            // then find nothing: PostgreSQL discards every savepoint established after the one released.
            $same_level = $this->sp_live && $this->sp_level === count( self::$levels );
            $sp = @pg_query( $this->pg, ( $same_level ? 'RELEASE SAVEPOINT bed_stmt; ' : '' ) . 'SAVEPOINT bed_stmt' );
            if ( false === $sp ) {
                // The guard itself failed, which was silent until now and is the whole reason an ordinary
                // request was running statements inside an aborted transaction. Either the transaction is
                // already aborted, or the savepoint this one meant to replace is gone: PostgreSQL discards
                // every savepoint established after one that is released or rolled back to, so the
                // protocol's own savepoints can take this one with them.
                $this->note( 'SPFAIL', trim( pg_last_error( $this->pg ) ) );
                @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );   // clears the abort when it is still there
                $sp = @pg_query( $this->pg, 'SAVEPOINT bed_stmt' );
                if ( false === $sp ) {
                    // Nothing left to stand on. The statement would run unguarded inside a transaction
                    // whose state is not known, so the span is no longer sound and rule 7 has to end it.
                    self::$span_failed = true;
                    $this->note( 'SPLOST', trim( pg_last_error( $this->pg ) ) );
                }
            }
            $this->sp_live = ( false !== $sp );
            $this->sp_level = count( self::$levels );
            $pg_sql = $this->ask_for_the_identity( $pg_sql );
            $res = @pg_query( $this->pg, $pg_sql );
            $this->num_queries++;
            if ( false === $res ) {
                // the error text has to be kept: the rollback that follows clears it
                $err = pg_last_error( $this->pg );
                @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                $this->sp_live = true;
                $this->last_error = $err;
            }
        } else {
            $this->sp_live = false; $this->sp_level = -1;
            $pg_sql = $this->ask_for_the_identity( $pg_sql );
            $res = @pg_query( $this->pg, $pg_sql );
            $this->num_queries++;
            if ( false === $res ) {
                $err = pg_last_error( $this->pg );
                // Unguarded and failed. Outside a span that is only this statement's problem; inside one
                // the transaction is now aborted with nothing to roll back to, and every statement after
                // it would fail for a reason that has nothing to do with it.
                if ( $this->span_open() ) { self::$span_failed = true; $this->note( 'BOUNDARYFAIL', trim( $err ) ); }
            }
        }
        if ( false === $res && str_contains( $err, 'must appear in the GROUP BY clause' )
             && ! in_array( 'ONLY_FULL_GROUP_BY', explode( ',', Bed_PG_Translator::$sql_mode ), true ) ) {
            // MySQL returns a column from one row of the group; PostgreSQL refuses it unless it depends on
            // a grouped key. Only now, with the refusal in hand, is it worth aggregating the column: doing
            // it to every statement would change answers PostgreSQL was willing to give.
            //
            // Unless the session asked for ONLY_FULL_GROUP_BY, in which case refusing is the answer. That
            // mode is PostgreSQL's own behaviour, so honouring it costs nothing but this check -- and it
            // is what lets the driver report the mode truthfully when a caller sets it.
            Bed_PG_Translator::$repair_group_by = true;
            try { [ $repaired, $r2 ] = Bed_PG_Translator::translate( $query ); } catch ( Throwable $e ) { $repaired = null; }
            Bed_PG_Translator::$repair_group_by = false;
            if ( $repaired !== null && $repaired !== $pg_sql ) {
                if ( $guard ) @pg_query( $this->pg, 'SAVEPOINT bed_stmt' );
                $retry = @pg_query( $this->pg, $repaired );
                if ( $retry !== false ) {
                    $this->note( 'GROUPBY', 'repaired by aggregating the ungrouped columns' );
                    $res = $retry; $pg_sql = $repaired;
                } else {
                    // A repair that fails has to say so whether or not a span is open. It was recorded
                    // only inside one, so a failed repair outside a span left nothing in the log but the
                    // original statement's error, and the attempt itself was invisible.
                    $retry_err = pg_last_error( $this->pg );
                    $this->note( 'GROUPBYFAIL', trim( str_replace( [ "\r", "\n", "\t" ], ' ', $retry_err ) )
                        . ' || ' . str_replace( [ "\r", "\n", "\t" ], ' ', $repaired ) );
                    if ( $guard ) {
                        // a failure left unrolled takes every later statement of the request with it
                        $err = $retry_err;
                        @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                    }
                }
            }
        }
        // MySQL's non-strict mode stores the type's zero value where an insert sent NULL to a NOT NULL
        // column, and WordPress counts on it: wp_insert_post sends no post_content. PostgreSQL names the
        // column it refused, so the repair does not have to guess which value to replace.
        if ( false === $res && preg_match( '/null value in column "([^"]+)" of relation "([^"]+)"/', (string) $err, $nm ) ) {
            $fixed = Bed_PG_Translator::null_to_implicit_default( $pg_sql, $nm[2], $nm[1] );
            if ( $fixed !== null && $fixed !== $pg_sql ) {
                if ( $guard ) @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                $again = @pg_query( $this->pg, $fixed );
                if ( $again !== false ) {
                    $this->note( 'NOTNULL', "a NULL in {$nm[2]}.{$nm[1]} replaced by what MySQL would have stored" );
                    $res = $again; $pg_sql = $fixed;
                } else {
                    $this->note( 'NOTNULLFAIL', trim( str_replace( [ "\r", "\n", "\t" ], ' ', pg_last_error( $this->pg ) ) ) );
                    if ( $guard ) @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                }
            }
        }

        // MySQL's non-strict mode takes a date it cannot read and stores what it can make of it, and
        // WordPress counts on that too: wp_insert_post takes a post_date_gmt from the caller, checks
        // nothing, and expects the database to answer 0000-00-00 for a day that does not exist.
        // PostgreSQL refuses the statement, so wp_insert_post reported "Could not insert post into the
        // database" and the post was never written.
        //
        // The error quotes the value it refused, which is what makes the repair safe: only a literal
        // PostgreSQL has already rejected as a date is replaced, so a post title that happens to read
        // like an impossible date is left alone. A text column cannot raise this error.
        if ( false === $res && preg_match(
                '/(?:date\/time field value out of range|invalid input syntax for type (?:timestamp|date|time)(?: with time zone)?): "([^"]*)"/',
                (string) $err, $dm ) ) {
            $fixed = str_replace( "'" . str_replace( "'", "''", $dm[1] ) . "'",
                                  "'" . $this->as_mysql_reads_a_date( $dm[1] ) . "'", $pg_sql );
            if ( $fixed !== $pg_sql ) {
                if ( $guard ) @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                $again = @pg_query( $this->pg, $fixed );
                if ( $again !== false ) {
                    $this->note( 'ZERODATE', "the date {$dm[1]} stored as MySQL reads it" );
                    $res = $again; $pg_sql = $fixed;
                } else {
                    $this->note( 'ZERODATEFAIL', trim( str_replace( [ "\r", "\n", "\t" ], ' ', pg_last_error( $this->pg ) ) ) );
                    if ( $guard ) @pg_query( $this->pg, 'ROLLBACK TO SAVEPOINT bed_stmt' );
                }
            }
        }

        if ( false === $res ) {
            self::$pg_errors++;
            $this->last_error = $err !== '' ? $err : pg_last_error( $this->pg );
            // Every separator is neutralised in every field, the error text included. PostgreSQL puts its DETAIL
            // line after a newline, which split one record across two lines and left the statement on a line
            // of its own: a duplicate-key error read as having no statement at all, and an hour went into
            // looking for it. The capture had the same fault with tabs.
            if ( $log = getenv( 'BED_PG_LOG' ) ) {
                $flat = static fn( $v ) => str_replace( [ "\r", "\n", "\t" ], ' ', (string) $v );
                file_put_contents( $log, "PGERROR\t" . trim( $flat( $this->last_error ) ) . "\t"
                    . $flat( $query ) . "\t" . $flat( $pg_sql ) . "\n", FILE_APPEND );
            }
            return false;
        }
        // num_queries counts the statement where it was sent, not here, because wpdb counts the attempt
        // and not the success: it increments straight after mysqli_query whatever came back. Counting
        // successes instead made every failed statement invisible to get_num_queries(), and a test that
        // counts the queries a page costs then disagreed by one. A repair that re-runs a statement does
        // not count again -- one call, one query, which is what the caller asked for.
        //
        // The query log wpdb keeps under SAVEQUERIES. The driver runs the statement itself and so never
        // reaches wpdb's own logging, which left $wpdb->queries empty: a query monitor or a debug bar
        // showed a page with no queries on it, and any test or tool that counts what a page costs read
        // zero.
        //
        // What goes in is the statement the caller wrote, not the PostgreSQL it became. Everything that
        // reads this array reads MySQL -- core's tests compare against the SQL they asked for -- and the
        // translation is already in the trace log for anyone who wants it.
        if ( defined( 'SAVEQUERIES' ) && SAVEQUERIES ) {
            $this->log_query( $this->last_query, $this->timer_stop(), $this->get_caller(),
                              $this->time_start, [] );
        }
        if ( $trace = getenv( 'BED_PG_TRACE' ) ) {
            // Every statement with the rows it returned or touched, for comparing a page against MySQL.
            // Every separator is flattened in every field, not just the newline: WordPress formats its SQL
            // with tabs as well, and a tab split the record across fields, so the main posts query of a
            // REST request read as having no translation at all. The capture and the error log had the
            // same fault and the same fix; this was the third copy of it.
            $flat = static fn( $v ) => str_replace( [ "\r", "\n", "\t" ], ' ', (string) $v );
            file_put_contents( $trace, pg_affected_rows( $res ) . "\t" . ( @pg_num_rows( $res ) ?: 0 ) . "\t"
                . $flat( $query ) . "\t" . $flat( $pg_sql ) . "\n", FILE_APPEND );
        }
        if ( $calc ) {
            // The same query without its window: how many rows the page is a part of. The broker's tag
            // sits after the LIMIT, so an expression anchored at the end of the statement never matched
            // it and the count was taken over the limited query. WooCommerce's shop then reported
            // "Showing all 16 results" where MySQL said "1-16 of 17", and the seventeenth product had no
            // page to be on. Nothing errored: a wrong count is a wrong answer, not a failure.
            $body = preg_replace( '/\s+LIMIT\s+\d+(\s+OFFSET\s+\d+)?\s*(\/\*.*?\*\/)?\s*$/is', '', $pg_sql );
            $cnt = @pg_query( $this->pg, 'SELECT count(*) AS c FROM (' . $body . ') "bed_calc"' );
            $this->found_rows = $cnt ? (int) ( pg_fetch_assoc( $cnt )['c'] ?? 0 ) : 0;
            if ( ! $cnt ) $this->note( 'FOUNDROWS', 'the count for SQL_CALC_FOUND_ROWS could not be taken' );
        }
        $upper = strtoupper( ltrim( $query ) );
        if ( str_starts_with( $upper, 'SELECT' ) || str_starts_with( $upper, 'SHOW' ) || str_starts_with( $upper, 'DESC' ) || str_starts_with( $upper, 'WITH' ) ) {
            $this->last_result = [];
            $rename = $this->case_map( $res );
            // The column metadata wpdb exposes through get_col_info(), which a plugin uses to find out
            // what it just selected. wpdb fills this from mysqli_fetch_field, which this driver can never
            // reach, so it was empty and get_col_info() answered nothing. Filled here from the result
            // itself: the name in the case the caller asked for, and the table the column came from.
            // load_col_info() returns early when it is already set, so wpdb's own path is not entered.
            $this->col_info = [];
            $nf = pg_num_fields( $res );
            for ( $i = 0; $i < $nf; $i++ ) {
                $nm = pg_field_name( $res, $i );
                $this->col_info[ $i ] = (object) [
                    'name'       => $rename[ $nm ] ?? $nm,
                    'table'      => (string) @pg_field_table( $res, $i ),
                    'type'       => pg_field_type( $res, $i ),
                    'max_length' => max( 0, (int) pg_field_size( $res, $i ) ),
                    'not_null'   => 0,
                    'def'        => '',
                ];
            }
            $bytes = $this->bytea_fields( $res );
            $bools = $this->bool_fields( $res );
            $dates = $this->date_fields( $res );
            // Rows are read by position, not by name. PostgreSQL names every unaliased expression column
            // "count", and MySQL names each one after the expression text, so count_users' query of eleven
            // COUNT(NULLIF(...)) columns arrives from pg_fetch_assoc as one. WordPress reads that row by
            // position and asked for key 1 of an array with a single element.
            //
            // A name that repeats keeps the plain spelling on its last occurrence and gets a suffix on the
            // earlier ones, which is what mysqli does: fetch_object overwrites, so the last column wins the
            // name. The count and the order are then both right.
            $names = [];
            $n = pg_num_fields( $res );
            for ( $i = 0; $i < $n; $i++ ) $names[ $i ] = pg_field_name( $res, $i );
            $seen = array_count_values( $names );
            $used = [];
            foreach ( $names as $i => $nm ) {
                if ( ( $seen[ $nm ] ?? 1 ) < 2 ) continue;
                $used[ $nm ] = ( $used[ $nm ] ?? 0 ) + 1;
                if ( $used[ $nm ] < $seen[ $nm ] ) $names[ $i ] = $nm . '_' . $used[ $nm ];
            }
            while ( $row = pg_fetch_row( $res ) ) {
                $out = [];
                foreach ( $row as $i => $v ) {
                    $k = $names[ $i ];
                    if ( $v !== null && isset( $bytes[ $k ] ) ) $v = pg_unescape_bytea( $v );
                    if ( $v !== null && isset( $bools[ $k ] ) ) $v = ( $v === 't' ? '1' : '0' );
                    if ( $v !== null && isset( $dates[ $k ] ) && str_starts_with( $v, '0001-01-01' ) ) {
                        $v = $v === '0001-01-01' ? '0000-00-00' : '0000-00-00' . substr( $v, 10 );
                    }
                    $out[ $rename[ $k ] ?? $k ] = $this->unsentinel( $v );
                }
                $this->last_result[] = (object) $out;
            }
            $this->num_rows = count( $this->last_result );
            return $this->num_rows;
        }
        $this->rows_affected = pg_affected_rows( $res );
        if ( str_starts_with( $upper, 'UPDATE' ) ) $this->advance_identity( $pg_sql );
        if ( str_starts_with( $upper, 'INSERT' ) || str_starts_with( $upper, 'REPLACE' ) ) {
            // The identity the statement itself returned. This was lastval(), which is the last value
            // taken from ANY sequence in the session and so belongs to whichever table used one most
            // recently. An insert into a table with no identity of its own -- term_relationships, which
            // has a composite key and no sequence -- left the previous table's value standing, and
            // wp_insert_post then handed that number on as the new post's id.
            //
            // The damage was silent and it was data. In core's canonical fixture three of ten category
            // assignments were written against object ids that belonged to no post, and five of the ten
            // posts lost their category: the archive's second page was empty, so the canonical redirect
            // for /category/uncategorized/?paged=2 never happened and four tests failed two steps away
            // from the cause.
            //
            // RETURNING asks the statement what it wrote. Nothing else in the session can affect it. A
            // table with no identity gets no RETURNING and reports zero, which is what MySQL reports for
            // a table with no AUTO_INCREMENT; an ON CONFLICT DO NOTHING that skipped the row returns no
            // row and reports zero, which is what MySQL's INSERT IGNORE reports. A multi-row insert
            // returns one row per insert and the first is taken, as MySQL takes the first of a batch.
            $this->insert_id = 0;
            if ( $res && @pg_num_fields( $res ) > 0 && @pg_num_rows( $res ) > 0 ) {
                $row = pg_fetch_row( $res, 0 );
                $this->insert_id = (int) ( $row[0] ?? 0 );
                // A replace that found a row to replace counts two, as MySQL counts it: one for the row
                // it removed and one for the row it wrote.
                if ( isset( $row[1] ) && (int) $row[1] === 1 && str_starts_with( $upper, 'REPLACE' ) ) {
                    $this->rows_affected = 2;
                }
            }
            $this->advance_identity( $pg_sql );
        }
        // MySQL keeps one session value for LAST_INSERT_ID, written either by an auto-increment or by
        // LAST_INSERT_ID(expr), and read back by LAST_INSERT_ID() in a later statement. The translator
        // substitutes that read as a literal, so the value has to be kept here. The round trip is only
        // paid by a statement that actually used the function with an argument, which is rare: the
        // ordinary insert takes its value from the RETURNING above and nothing else.
        if ( Bed_PG_Translator::$used_last_insert_id ) {
            $r = @pg_query( $this->pg, "SELECT current_setting('bed.last_insert_id', true)" );
            $v = $r ? ( pg_fetch_row( $r, 0 )[0] ?? null ) : null;
            if ( $v !== null && $v !== '' ) $this->insert_id = (int) $v;
        }
        if ( str_starts_with( $upper, 'INSERT' ) || str_starts_with( $upper, 'REPLACE' )
             || Bed_PG_Translator::$used_last_insert_id ) {
            Bed_PG_Translator::$last_insert_id = (int) $this->insert_id;
        }
        return $this->rows_affected;
    }
    /**
     * Move a table's sequence past an identifier that arrived with the row.
     *
     * Only an insert that names the identity column pays for this, which is the rare one: wpdb lists its
     * columns, and the ordinary insert leaves the identifier to the database and never reaches the second
     * statement here. The setval selects from the table rather than taking the inserted value on trust,
     * so a batch that supplies several identifiers is handled by the largest of them, and the WHERE means
     * an empty table produces no setval rather than an error.
     */
    private function advance_identity( $pg_sql ) {
        // An UPDATE counts as well as an INSERT. MySQL moves an AUTO_INCREMENT past any value written to
        // the column, however it was written, and core's shared-term tests renumber a row with
        // "UPDATE wptests_term_taxonomy SET term_taxonomy_id = 100004 WHERE term_taxonomy_id = 32".
        // MariaDB's next identifier was then 100226 where ours was still 254, so a later insert handed
        // out an identifier the table already held. That made one test's outcome depend on which other
        // tests had run before it, and adding or removing any one of them changed the answer -- which is
        // what a drifting sequence looks like from the outside.
        if ( preg_match( '/^\s*INSERT\s+INTO\s+"?([\w$]+)"?\s*(\(([^()]*)\))?/i', $pg_sql, $m ) ) {
            $table = $m[1];
            $col = $this->identity_column( $table );
            if ( ! $col ) return;
            if ( ! empty( $m[3] ) ) {
                $named = false;
                foreach ( explode( ',', $m[3] ) as $c ) {
                    if ( strcasecmp( trim( $c, " \t\r\n\"" ), $col ) === 0 ) { $named = true; break; }
                }
                if ( ! $named ) return;
            }
        } elseif ( preg_match( '/^\s*UPDATE\s+"?([\w$]+)"?\s+SET\s+(.*)$/is', $pg_sql, $m ) ) {
            $table = $m[1];
            $col = $this->identity_column( $table );
            if ( ! $col ) return;
            // The identity has to be one of the columns the statement assigns, not merely mentioned: the
            // guard this driver appends to every UPDATE names every assigned column on both sides of an
            // IS DISTINCT FROM, so looking anywhere in the statement would match far too much.
            $set_end = strlen( $m[2] );
            foreach ( [ 'WHERE', 'FROM', 'RETURNING' ] as $kw ) {
                if ( preg_match( '/\b' . $kw . '\b/i', $m[2], $km, PREG_OFFSET_CAPTURE )
                     && $km[0][1] < $set_end ) $set_end = $km[0][1];
            }
            if ( ! preg_match( '/(?:^|,)\s*"?' . preg_quote( $col, '/' ) . '"?\s*=/i',
                               substr( $m[2], 0, $set_end ) ) ) return;
        } else {
            return;
        }
        // No column list at all means the values are positional and the identifier is among them.
        $seq = pg_escape_literal( $this->pg, '"' . $table . '"' );
        $colname = pg_escape_literal( $this->pg, $col );
        // Forward only. setval moves a sequence either way, and MAX(col) can be lower than where the
        // sequence already is: a rolled-back insert leaves the sequence advanced -- PostgreSQL never rolls
        // one back, and neither does MySQL's AUTO_INCREMENT -- while the table's maximum goes back with
        // the rollback. Setting the sequence to that maximum hands out an identifier the sequence has
        // already given away, so a later insert collides or, worse, succeeds against the wrong row.
        //
        // WordPress's test suite rolls back after every test, which is how this surfaced: whether a test
        // passed depended on which other tests had run before it in the same process, and adding or
        // removing any one of them changed the answer.
        $q = 'SELECT setval(sq, m, true) FROM (SELECT pg_get_serial_sequence(' . $seq . ', ' . $colname . ') AS sq, '
           . 'MAX("' . $col . '") AS m FROM "' . $table . '") s '
           . 'WHERE m IS NOT NULL AND sq IS NOT NULL AND m > COALESCE(pg_sequence_last_value(sq::regclass), 0)';
        if ( @pg_query( $this->pg, $q ) === false ) {
            $this->note( 'IDENTITY', "could not move the sequence for $table.$col: " . trim( pg_last_error( $this->pg ) ) );
        }
    }

    /**
     * A date string as MySQL reads it, for a value PostgreSQL refused.
     *
     * MySQL's datetime parse is lenient in a specific way: it takes the digit groups in order as year,
     * month, day, hour, minute and second, pads the ones that are missing with zero, and stores the zero
     * date when what is left is not a date at all. So '2012-01-01 0' is one o'clock short of midnight on
     * the first -- 2012-01-01 00:00:00 -- and 'not a date' is 0000-00-00 00:00:00. PostgreSQL refuses
     * both, with "invalid input syntax" for the first and nothing to offer for the second.
     *
     * Two all-digit forms are MySQL's own shorthand and have to be split rather than read as one number:
     * 14 digits are a full datetime and 8 are a date. Anything else that will not make a valid date
     * becomes the zero date, which is the answer MySQL gives when it gives up.
     *
     * The zero date is written in the form the rest of the driver uses, 0001-01-01, and read back out as
     * 0000-00-00 by date_fields().
     */
    private function as_mysql_reads_a_date( string $v ): string {
        $zero = '0001-01-01 00:00:00';
        if ( preg_match( '/^\s*(\d{4})(\d\d)(\d\d)(?:(\d\d)(\d\d)(\d\d))?\s*$/', $v, $m ) ) {
            $p = [ $m[1], $m[2], $m[3], $m[4] ?? '0', $m[5] ?? '0', $m[6] ?? '0' ];
        } else {
            preg_match_all( '/\d+/', $v, $g );
            if ( ! $g[0] ) return $zero;
            $p = array_slice( $g[0], 0, 6 );
            while ( count( $p ) < 6 ) $p[] = '0';
        }
        [ $y, $mo, $d, $h, $mi, $sec ] = array_map( 'intval', $p );
        if ( $y < 1 || $mo < 1 || $d < 1 || ! checkdate( $mo, $d, $y ) ) return $zero;
        if ( $h > 23 || $mi > 59 || $sec > 59 ) return $zero;
        return sprintf( '%04d-%02d-%02d %02d:%02d:%02d', $y, $mo, $d, $h, $mi, $sec );
    }

    /**
     * Append RETURNING <identity> to an insert, so the statement reports the row it made.
     *
     * Only an INSERT, only a table that has an identity column, and only when the caller has not asked
     * for something back already. The clause goes before the broker's tag, so the tag stays trailing and
     * everything that strips it from the end still finds it there.
     */
    private function ask_for_the_identity( string $pg_sql ): string {
        if ( ! preg_match( '/^\s*INSERT\s+INTO\s+"?([\w$]+)"?/i', $pg_sql, $m ) ) return $pg_sql;
        if ( preg_match( '/\bRETURNING\b/i', $pg_sql ) ) return $pg_sql;
        $col = $this->identity_column( $m[1] );
        if ( ! $col ) return $pg_sql;
        // A statement that ends with a semicolon needs it taken off first, or the clause lands after the
        // end of the statement and PostgreSQL refuses the whole thing. WordPress writes none, but a
        // plugin writing its own SQL may, and the cost of getting it wrong is the insert, not the id.
        // The broker's tag is a trailing comment, so the semicolon to look for is the one before it.
        $tag = '';
        if ( preg_match( '{\s*/\*\s*bed\s.*?\*/\s*$}s', $pg_sql, $tm ) ) {
            $tag = $tm[0];
            $pg_sql = substr( $pg_sql, 0, strlen( $pg_sql ) - strlen( $tag ) );
        }
        // For a REPLACE, whether the row was already there. MySQL answers 2 for a replace and 1 for a
        // plain insert, and WordPress hands that number back from $wpdb->replace(). PostgreSQL's upsert
        // reports one row either way, so the statement is asked which it did: xmax is non-zero on a row
        // the statement updated rather than inserted.
        $also = preg_match( '/^\s*REPLACE\s/i', (string) $this->last_query ) ? ', (xmax <> 0)::int' : '';
        return rtrim( rtrim( $pg_sql ), ';' ) . ' RETURNING "' . $col . '"' . $also . $tag;
    }

    /** The table's identity column, asked of the catalogue once and remembered. */
    private function identity_column( $table ) {
        // Lower-cased here rather than at each caller, so the two of them cannot disagree and cache the
        // same table under two keys with different answers. PostgreSQL folds an unquoted name anyway.
        $table = strtolower( $table );
        if ( array_key_exists( $table, $this->identity ) ) return $this->identity[ $table ];
        // The table PostgreSQL would resolve the name to, not whatever sits in public. This was pinned to
        // 'public', so a temporary table -- which lives in pg_temp_N, and which WordPress's test suite
        // makes every table into -- had no identity as far as this driver was concerned. advance_identity
        // never fired for one, so a renumbering UPDATE left the sequence where it was: MySQL's next
        // identifier went to 100005 where ours stayed at 4, measured step by step.
        $r = @pg_query_params( $this->pg,
            'SELECT a.attname FROM pg_attribute a WHERE a.attrelid = to_regclass($1) AND a.attnum > 0 '
            . "AND NOT a.attisdropped AND a.attidentity <> '' LIMIT 1", [ $table ] );
        $col = ( $r && pg_num_rows( $r ) ) ? pg_fetch_row( $r )[0] : false;
        return $this->identity[ $table ] = $col;
    }

    /** PostgreSQL's DDL is transactional, so a plugin creating its own table inside the span is allowed. */
    protected static function ddl_in_span_allowed() { return true; }
    /** Each statement inside the span runs behind its own savepoint, so a failure is already undone. */
    protected static function contains_failed_statements() { return true; }

    /**
     * Close the connection.
     *
     * Deliberately still answers true whether or not there was one to close, where wpdb answers false the
     * second time and also clears has_connected. Reporting that faithfully was tried and reverted: it
     * made close() actually take the connection away, and this driver has no reconnection, so every
     * statement after it in the process failed. wpdb survives the same test because check_connection()
     * reconnects on the next query.
     *
     * So the honest fix is reconnection, not a truer return value, and that is a feature rather than a
     * shim. Until it exists, core's test_close stays failing and says something true about this driver.
     */
    public function close() {
        if ( ! $this->pg ) return false;
        pg_close( $this->pg );
        $this->pg = null;
        $this->dbh = null;
        $this->ready = false;
        $this->has_connected = false;
        return true;
    }

    /**
     * Reconnect if the connection has gone, and only outside a span.
     *
     * wpdb reconnects on the next statement through check_connection(), which is why WordPress survives a
     * database that drops its connections. This driver had nothing of the kind: once the connection went,
     * every statement for the rest of the request failed.
     *
     * Inside a span it must not reconnect. The span's writes are on the connection that went, so they are
     * gone, and carrying on against a fresh connection would let a request report success for work the
     * database never kept -- the exact failure the broker exists to prevent. So the span is failed instead
     * and rule 7 ends the request, which is what withdrawn() already classifies this as.
     */
    /**
     * wpdb's own connection check, answered without mysqli.
     *
     * wpdb::check_connection() pings the handle with mysqli_ping, which a PostgreSQL connection is not.
     * It mattered only once dbh carried the connection: before that the method saw nothing and gave up
     * quietly. The reconnection below is the same decision made for a statement, so it is reused -- and
     * inside a span it correctly answers false rather than reconnecting over lost writes.
     */
    public function check_connection( $allow_bail = true ) {
        if ( $this->reconnect_if_gone() ) return true;
        if ( $allow_bail ) wp_die( 'bed: the PostgreSQL connection has gone and cannot be reopened' );
        return false;
    }

    private function reconnect_if_gone(): bool {
        if ( $this->pg && pg_connection_status( $this->pg ) === PGSQL_CONNECTION_OK ) return true;
        if ( self::$levels ) {
            self::$span_failed = true;
            $this->note( 'CONNLOST', 'the connection went while a span was open: the span cannot commit' );
            return false;
        }
        $this->pg = null;
        $this->dbh = null;
        $this->note( 'RECONNECT', 'the connection had gone; opening another' );
        return (bool) $this->db_connect( false );
    }
}

Bed_PG_DB::$request_id = substr( bin2hex( random_bytes( 6 ) ), 0, 12 ) . '/' . bed_request_context();
$wpdb = new Bed_PG_DB( DB_USER, DB_PASSWORD, DB_NAME, DB_HOST );
file_put_contents( getenv( 'BED_RULES_LOG' ) ?: '/dev/null',
    "LOADTIME	add_filter " . var_export( function_exists( 'add_filter' ), true ) . "
", FILE_APPEND );
if ( function_exists( 'add_filter' ) ) {
}
// The span's end is registered from inside the first shutdown callback, so that it runs after the ones
// registered before it, WordPress's own among them. The same reasoning as the MySQL drop-in's.
register_shutdown_function( function () {
    register_shutdown_function( function () {
        Bed_PG_DB::end_request();
        if ( $log = getenv( 'BED_PG_LOG' ) ) {
            file_put_contents( $log, sprintf( "SUMMARY\t%s\tuntranslated=%d\tpg_errors=%d\trefused=%d\n",
                $_SERVER['REQUEST_URI'] ?? '-', Bed_PG_DB::$untranslated, Bed_PG_DB::$pg_errors,
                Bed_PG_DB::$refused ), FILE_APPEND );
        }
    } );
} );
