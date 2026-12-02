<?php
/**
 * S1: the driver core, MySQL to PostgreSQL, driven by WordPress's MySQL lexer.
 * The includer must have loaded the lexer and parser classes.
 */
class Bed_PG_Translator {
    public static $residue = [];     // reason => count
    public static $schema = [];      // "table.column" or "column" => PostgreSQL data type, for the casts
    private static $aliases = [];    // lower-cased alias => the case the statement wrote, per statement
    private static $alias_all = [];  // every output alias of the statement, lower-cased
    private static $is_tables_q = false;  // is this statement a query over information_schema.TABLES
    /**
     * Aggregate a selected column the grouping does not name. Off by default, because PostgreSQL accepts
     * such a column when it depends on a grouped key, and aggregating it then picks a different row than
     * MySQL did. The driver turns it on only for a statement PostgreSQL has already refused, so a
     * statement that works is never altered.
     */
    public static $repair_group_by = false;

    /**
     * Whether to append a deterministic tie-break to an ORDER BY that does not determine a total order.
     *
     * On by default, and a switch so a site can decline it. Two posts with the same post_date have no
     * order of their own, and neither engine promises one: MySQL happens to return them in descending
     * primary-key order and PostgreSQL in the order the rows sit on disk. Nothing is wrong with either
     * answer.
     *
     * It was off by default at first, on the grounds that changing what a site shows is a product
     * decision. That had the argument the wrong way round. The product is a drop-in replacement for
     * MySQL, so MySQL's order is the faithful default and PostgreSQL's arbitrary one is the deviation --
     * every WordPress site and plugin has been written against the former for twenty years. The caution
     * was worth paying for in measurement, and the measurement is in: across all 120 units of core's
     * suite this and the case-insensitive rule together close eight tests and regress none.
     */
    public static $tiebreak = true;

    /**
     * Whether equality on a text column ignores case, as MySQL's collations make it.
     *
     * On by default, for the same reason as the tie-break. Every column in WordPress's schema is declared
     * utf8mb4_unicode_ci or utf8mb4_general_ci, and those collations compare without regard to case, so
     * MySQL finds 'Burrito' when asked for 'burrito' and an account registered as Alice@Example.com when
     * asked for alice@example.com. PostgreSQL compares bytes, and a site that silently stops finding
     * those is not a drop-in replacement.
     *
     * The cost is real and is the reason this stays a switch: lower(col) = lower(literal) cannot use an
     * ordinary index on col, so a site with a large users or options table wants a matching expression
     * index beside each one that matters.
     *
     * It is the same quirk LIKE to ILIKE already handles, wearing a different operator. The cost is that
     * lower(col) = lower(literal) cannot use an ordinary index on col, so a site that turns this on wants
     * a matching expression index beside each one that matters.
     */
    public static $ci_equality = true;

    /**
     * The session's sql_mode, as a string, holding only modes this driver actually exhibits.
     *
     * Set through the driver's set_sql_mode() and read back by the rewrite below, so a caller that sets
     * modes and reads them gets the pair MySQL gives. What it must never do is name a mode whose behaviour
     * is not here: UpdraftPlus writes this value into a backup file and reads it back to decide how to
     * restore, and WooCommerce's Action Scheduler changes how it creates tables on the strength of it.
     */
    public static $sql_mode = '';

    /**
     * The modes this driver can vouch for, each checked rather than assumed.
     *
     * NO_AUTO_VALUE_ON_ZERO: measured. An explicit 0 for an identity column is stored as 0 here, which is
     * what MySQL does with the mode on and not what it does with the mode off, where 0 generates a value.
     * So this driver is always in that mode and saying so is the accurate answer.
     *
     * IGNORE_SPACE: a space between a function name and its parenthesis is accepted, always.
     *
     * PIPES_AS_CONCAT: || concatenates rather than meaning OR, always.
     *
     * NO_ZERO_DATE, NO_ZERO_IN_DATE, ALLOW_INVALID_DATES: without a STRICT mode alongside them these only
     * change whether a warning is raised, and the value stored is the same either way. Nothing observable
     * here differs, so neither claim is false.
     *
     * NO_ENGINE_SUBSTITUTION and NO_DIR_IN_CREATE: there are no storage engines and no DATA DIRECTORY
     * clause to substitute or honour.
     *
     * ONLY_FULL_GROUP_BY: honoured rather than merely reported. It is PostgreSQL's own behaviour, so the
     * driver only has to stop repairing: with the mode set, a query that selects a column the grouping
     * does not name is refused instead of having the column aggregated. A site that asks for it gets it.
     *
     * Everything else is dropped and recorded. A caller asking for STRICT_TRANS_TABLES gets it back
     * absent, which is the truth: the implicit defaults and the value truncation are this driver's
     * non-strict behaviour and a flag would not change them.
     */
    private const VOUCHED_MODES = [
        'IGNORE_SPACE', 'NO_AUTO_VALUE_ON_ZERO', 'PIPES_AS_CONCAT', 'NO_ZERO_DATE', 'NO_ZERO_IN_DATE',
        'ALLOW_INVALID_DATES', 'NO_ENGINE_SUBSTITUTION', 'NO_DIR_IN_CREATE', 'ONLY_FULL_GROUP_BY',
    ];

    /** The subset of a caller's modes this driver exhibits, with the rest reported as the residue it is. */
    public static function vouched_modes( array $modes, array &$res ): string {
        $keep = [];
        foreach ( $modes as $m ) {
            $m = strtoupper( trim( (string) $m ) );
            if ( $m === '' ) continue;
            if ( in_array( $m, self::VOUCHED_MODES, true ) ) { $keep[] = $m; continue; }
            $res[ 'sql_mode ' . $m . ' not reported: this driver does not behave that way' ] = 1;
        }
        return implode( ',', array_unique( $keep ) );
    }
    private static $col_alias_at = []; // token index of each AS that introduces a column alias

    /** The rewriters, built from the spec: each takes the argument list and returns the PostgreSQL call. */
    private static function funcs(): array {
        static $f = null;
        if ( $f !== null ) return $f;
        $f = [];
        foreach ( self::FUNCS_SPEC as $name => $tmpl ) {
            $f[ $name ] = function ( array $args ) use ( $tmpl ) {
                $want = substr_count( $tmpl, '%s' ) + substr_count( $tmpl, '$s' );
                if ( count( $args ) < $want ) $args = array_pad( $args, $want, 'NULL' );
                return vsprintf( $tmpl, array_slice( $args, 0, $want ) );
            };
        }
        return $f;
    }

    /** Is this column reference a text column, so an aggregate or arithmetic on it needs a cast?
     *  A qualifier is often a table alias, which the catalogue does not know, so fall back to the bare
     *  column name, which the schema dump records when its type is the same in every table. */
    private static function is_text_column( string $name ): bool {
        $name = strtolower( $name );
        $t = self::$schema[ $name ] ?? null;
        if ( $t === null && str_contains( $name, '.' ) ) {
            $bare = substr( $name, strrpos( $name, '.' ) + 1 );
            $t = self::$schema[ $bare ] ?? null;
        }
        return $t !== null && in_array( $t, [ 'text', 'character varying', 'character' ], true );
    }
    /** The PostgreSQL type of a column reference, resolving a bare name against the statement's tables. */
    private static function column_type( string $name, array $tables = [] ): ?string {
        $name = strtolower( trim( $name, '"' ) );
        if ( isset( self::$schema[ $name ] ) ) return self::$schema[ $name ];
        $bare = str_contains( $name, '.' ) ? substr( $name, strrpos( $name, '.' ) + 1 ) : $name;
        foreach ( $tables as $t ) {
            $k = strtolower( $t ) . '.' . $bare;
            if ( isset( self::$schema[ $k ] ) ) return self::$schema[ $k ];
        }
        return self::$schema[ $bare ] ?? null;
    }
    /** The tables a statement names, so a bare column can be resolved. */
    private static function tables_of( string $pg ): array {
        preg_match_all( '/\b(?:FROM|JOIN|INTO|UPDATE)\s+"([^"]+)"/i', $pg, $m );
        return array_unique( $m[1] ?? [] );
    }

    /** The column reference a token run denotes, qualified or bare, or null when it is not a plain column. */
    private static function column_ref( array $toks ): ?string {
        $ids = []; foreach ( $toks as $t ) {
            $nm = $t->get_name();
            if ( in_array( $nm, [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID' ], true ) ) $ids[] = strtolower( $t->get_value() );
            elseif ( $nm !== 'DOT_SYMBOL' ) return null;         // anything else means it is an expression
        }
        if ( ! $ids ) return null;
        return count( $ids ) >= 2 ? $ids[ count( $ids ) - 2 ] . '.' . end( $ids ) : $ids[0];
    }

    /**
     * MySQL functions with a PostgreSQL equivalent that is not a rename. The AES pair needs pgcrypto, and
     * carries a caveat worth stating: MySQL's AES_ENCRYPT folds a key of any length into 128 bits in its
     * own way, so a value MySQL encrypted cannot be decrypted here. A plugin that keeps an encrypted
     * column must re-encrypt it at migration, and the differential verdict shows the column as different.
     */
    private const FUNCS_SPEC = [
        'HEX'         => "upper(encode(%s::bytea, 'hex'))",
        'UNHEX'       => "decode(%s, 'hex')",
        'AES_ENCRYPT' => "encrypt(%s::bytea, %s::bytea, 'aes')",
        'AES_DECRYPT' => "decrypt(%s::bytea, %s::bytea, 'aes')",
        'CHAR_LENGTH' => 'length(%s)',
        'LCASE'       => 'lower(%s)',
        'UCASE'       => 'upper(%s)',
        'CURDATE'     => 'current_date',
        'UTC_TIMESTAMP' => "timezone('UTC', now())",
        'FROM_UNIXTIME' => 'to_timestamp(%s)',
        'CONVERT_TZ'  => 'timezone(%3$s, timezone(%2$s, %1$s))',
    ];
    private const EXTRACT_OF = [ 'YEAR_SYMBOL' => 'YEAR', 'MONTH_SYMBOL' => 'MONTH', 'DAY_SYMBOL' => 'DAY',
                                 'DAYOFMONTH_SYMBOL' => 'DAY', 'HOUR_SYMBOL' => 'HOUR', 'MINUTE_SYMBOL' => 'MINUTE',
                                 'SECOND_SYMBOL' => 'SECOND' ];

    /**
     * MySQL's DATE_FORMAT specifiers, in PostgreSQL's to_char spelling.
     *
     * FM suppresses the padding that to_char adds by default and MySQL does not, so %c on the third month
     * gives 3 and not 03. What is absent is absent on purpose: %U and %u number weeks by rules PostgreSQL
     * has no template for, and emitting a near-enough answer for a date is worse than refusing.
     */
    private const DATE_FORMAT_OF = [
        '%Y' => 'YYYY', '%y' => 'YY', '%m' => 'MM', '%c' => 'FMMM', '%d' => 'DD', '%e' => 'FMDD',
        '%H' => 'HH24', '%k' => 'FMHH24', '%h' => 'HH12', '%I' => 'HH12', '%l' => 'FMHH12',
        '%i' => 'MI', '%s' => 'SS', '%S' => 'SS', '%f' => 'US', '%p' => 'AM',
        '%M' => 'FMMonth', '%b' => 'Mon', '%W' => 'FMDay', '%a' => 'Dy', '%j' => 'DDD', '%%' => '%',
    ];

    /**
     * The conflict target for an upsert. MySQL's ON DUPLICATE KEY means any unique key; PostgreSQL needs one
     * named. The right one is the unique index whose columns the insert actually supplies: a primary key the
     * statement never writes, an identity, can never conflict, so choosing it would turn a duplicate into an
     * error instead of an update.
     */
    private static function conflict_target( string $table, array $insertCols ): ?string {
        $spec = self::$schema[ '@unique:' . strtolower( $table ) ] ?? null;
        if ( ! $spec ) return null;
        $have = array_map( 'strtolower', $insertCols );
        $best = null;
        foreach ( explode( '|', $spec ) as $idx ) {
            $cols = array_map( 'trim', explode( ',', strtolower( $idx ) ) );
            if ( ! $cols || array_diff( $cols, $have ) ) continue;      // the insert must supply every column
            if ( $best === null || count( $cols ) < count( $best ) ) $best = $cols;
        }
        if ( $best === null ) return null;
        return implode( ', ', array_map( fn( $c ) => '"' . $c . '"', $best ) );
    }

    /** @return array{0:string,1:array} the PostgreSQL statement and the residue reasons found */
    public static function translate( string $sql ): array {
        // The broker tags every statement with a trailing comment naming the participants on the stack.
        // Several rules here read the statement to its end, so the tag is taken off and put back after.
        $tag = '';
        if ( preg_match( '{\s*/\*\s*bed\s.*?\*/\s*$}s', $sql, $tm ) ) {
            $tag = $tm[0];
            $sql = substr( $sql, 0, strlen( $sql ) - strlen( $tm[0] ) );
        }
        [ $out, $res ] = self::translate_body( $sql );
        return [ $out . $tag, $res ];
    }

    private static function translate_body( string $sql ): array {
        $res0 = [];
        // MySQL session statements have no PostgreSQL equivalent and no effect worth emulating; a plugin
        // setting @@time_zone or sql_mode must not fail the request, so they become a no-op select
        if ( preg_match( '/^\s*SET\s+(?!ROLE|LOCAL|TRANSACTION|CONSTRAINTS)/i', $sql ) ) return [ 'SELECT 1', [ 'MySQL session SET: no-op' => 1 ] ];
        // MySQL's system variables. The time zone is the one plugins read, to convert a stored UTC value
        // into the server's zone; the rest are settings PostgreSQL does not have, and a plugin reading one
        // gets null rather than a failed statement.
        if ( str_contains( $sql, '@@' ) ) {
            $sql = preg_replace( '/@@(?:global\.|session\.|local\.)?time_zone\b/i', "current_setting('TimeZone')", $sql );
            // sql_mode answers an empty string, not null. MySQL always returns a string here -- an engine
            // with no modes set answers '' and never NULL -- and the honest value for this driver is the
            // set of modes it enforces, which is none of them. Returning null instead said nothing at all,
            // which is a third answer neither engine gives.
            //
            // Reporting back whatever WordPress asked for would make core's three sql_mode tests pass and
            // is not done, because the modes would not be enforced. The line between the impersonations
            // this driver does make -- db_version(), has_cap() -- and this one is whether the caller's
            // next decision comes out right: a plugin gating on the version gets a feature that works,
            // and a plugin gating on NO_AUTO_VALUE_ON_ZERO would skip a workaround it still needs.
            $sql = preg_replace( '/@@(?:global\.|session\.|local\.)?sql_mode\b/i',
                                 "'" . str_replace( "'", "''", self::$sql_mode ) . "'", $sql );
            // The flag matters: without it "@@SESSION.foo" left ".foo" behind, because the optional
            // qualifier is lower case in the pattern and the suffix then matched only "SESSION". The
            // result was "SELECT NULL.sql_mode", a syntax error, so a plugin reading any session variable
            // in upper case got a failed statement where it should have got null.
            $sql = preg_replace( '/@@(?:global\.|session\.|local\.)?[\w$]+/i', 'NULL', $sql );
        }
        $is_tables = (bool) preg_match( '/\binformation_schema\s*\.\s*`?tables`?/i', $sql );
        self::$is_tables_q = $is_tables;
        if ( $is_tables ) $res0['information_schema.TABLES: answered from the catalogue by MySQL\'s column names'] = 1;
        $show = self::show( $sql );
        if ( $show !== null ) return $show;
        $lx = new WP_MySQL_Lexer( $sql, 80038 );
        $toks = [];
        foreach ( $lx->remaining_tokens() as $t ) { if ( $t->get_name() !== 'EOF' ) $toks[] = $t; }
        $res = $res0;
        // The aliases this statement declares, in the case it wrote them. An alias is a name the caller
        // reads back from the result, so its case is part of the answer; PostgreSQL keeps the case only if
        // the identifier is quoted as written. Every mention of the alias takes the same case, so that an
        // ORDER BY on it still binds.
        self::$aliases = []; self::$alias_all = []; self::$col_alias_at = [];
        $in_from = false;
        for ( $k = 0; $k < count( $toks ); $k++ ) {
            $nm = $toks[ $k ]->get_name();
            if ( in_array( $nm, [ 'FROM_SYMBOL', 'JOIN_SYMBOL', 'UPDATE_SYMBOL', 'INTO_SYMBOL' ], true ) ) { $in_from = true; continue; }
            if ( in_array( $nm, [ 'WHERE_SYMBOL', 'GROUP_SYMBOL', 'ORDER_SYMBOL', 'HAVING_SYMBOL', 'LIMIT_SYMBOL',
                                  'UNION_SYMBOL', 'SELECT_SYMBOL', 'SET_SYMBOL' ], true ) ) { $in_from = false; continue; }
            if ( $nm !== 'AS_SYMBOL' ) continue;
            $a = $toks[ $k + 1 ] ?? null;
            // A quoted string counts as an alias here. MySQL accepts a string literal where an identifier
            // belongs -- "SELECT TABLE_NAME AS 'table'" is core's own SQL, in
            // WP_Site_Health::should_suggest_persistent_object_cache() -- and PostgreSQL answers "syntax
            // error at or near 'table'". So the whole statement failed, the caller read an empty array by
            // table name, and the admin Site Health page broke on a key it was sure would be there.
            if ( ! $a || ! in_array( $a->get_name(),
                    [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID', 'SINGLE_QUOTED_TEXT', 'DOUBLE_QUOTED_TEXT' ], true ) ) {
                continue;
            }
            if ( $in_from ) continue;                        // a table alias, which columns are qualified by
            $v = $a->get_value();
            self::$col_alias_at[ $k ] = true;
            self::$alias_all[ strtolower( $v ) ] = true;
            if ( $v !== strtolower( $v ) ) self::$aliases[ strtolower( $v ) ] = $v;
        }
        $out = self::emit( $toks, $res );
        $out = self::wrap_distinct_order_by( $out, $toks, $res );
        $out = self::replace_into( $out, $res );
        $out = self::upsert( $out, $toks, $res );
        // Everything below reads the statement as text, so the string literals are put aside first. A
        // value is not SQL: a plugin's option name "w3-total-cache" contains what looks like arithmetic,
        // and rewriting it would corrupt the row. The lexer is what makes the difference knowable.
        [ $out, $lits ] = self::mask_strings( $out );
        $out = self::case_types( $out, $res );
        $out = self::group_by_order( $out, $res );
        $out = self::empty_in( $out, $res );
        $out = self::numeric_empty( $out, $res );
        $out = self::boolean_operand( $out, $res );
        $out = self::cast_types( $out, $res );
        $out = self::multi_delete( $out, $res );
        $out = self::insert_ignore( $out, $res );
        $out = self::update_changed_rows( $out, $res );
        $out = self::text_compared_to_number( $out, $res );
        if ( self::$ci_equality ) $out = self::ci_equality( $out, $res );
        // MySQL compares a formatted date to a number by coercing the string, which is how WordPress's
        // date_query asks for an hour range: DATE_FORMAT(d, '%H.%i') >= 9.000000. to_char returns text, so
        // the cast has to be put back or PostgreSQL refuses the comparison.
        $out = preg_replace( '/(to_char\((?:[^()]|\([^()]*\))*\))\s*(<=|>=|<>|!=|=|<|>)\s*(-?\d+(?:\.\d+)?)(?![\w.])/i',
                             '$1::numeric $2 $3', $out );
        // And the other direction. A meta query asks for a number that looks like a string:
        // CAST(meta_value AS DECIMAL(10,2)) LIKE '%.3%'. MySQL turns the decimal back into characters for
        // the comparison and PostgreSQL has no operator for a pattern against a number.
        $out = preg_replace( '/(CAST\s*\((?:[^()]|\([^()]*\))*AS\s+numeric(?:\s*\([^()]*\))?\s*\))\s*(?=(?:NOT\s+)?I?LIKE\b)/i',
                             '$1::text ', $out );
        $out = self::text_arithmetic( $out, $res );
        $out = self::date_arithmetic( $out, $res );
        $out = self::distinct_with_group_by( $out, $res );
        if ( self::$tiebreak ) $out = self::distinct_first_seen( $out, $res );
        if ( self::$repair_group_by ) $out = self::group_by_select( $out, $res );
        if ( self::$tiebreak ) $out = self::order_tiebreak( $out, $res );
        $out = self::alias_case( $out );
        $out = self::ddl( $out, $res );
        $out = self::alter_column( $out, $res );
        $out = self::alter_add( $out, $res );
        $out = self::alias_in_having( $out, $res );
        $out = self::unmask_strings( $out, $lits );
        if ( $is_tables ) $out = self::information_schema( $out );
        return [ $out, $res ];
    }


    /**
     * MySQL's SHOW and DESCRIBE, answered from PostgreSQL's catalogue. These are not queries a plugin can
     * be asked to give up: dbDelta reads the columns and the indexes of a table before it alters it, and a
     * plugin checks whether its own table exists before creating it. Without them a plugin creates a table
     * that is already there. The column names are MySQL's, because the caller reads them by name.
     * @return array{0:string,1:array}|null null when the statement is not one of these
     */
    private static function show( string $sql ): ?array {
        $q = trim( rtrim( trim( $sql ), ';' ) );
        if ( ! preg_match( '/^(SHOW|DESCRIBE|DESC)\s/i', $q ) ) return null;
        $res = [];
        // SHOW [FULL] TABLES [LIKE 'pattern']
        if ( preg_match( "/^SHOW\s+(?:FULL\s+)?TABLES(?:\s+FROM\s+\S+)?(?:\s+LIKE\s+'((?:[^'\\\\]|\\\\.)*)')?$/i", $q, $m ) ) {
            $w = isset( $m[1] ) && $m[1] !== ''
                ? " AND tablename LIKE '" . str_replace( "'", "''", self::unescape_mysql_literal( $m[1] ) ) . "'" : '';
            // The session's temporary schema counts as well as the current one. A temporary table lives in
            // pg_temp_N, so a list filtered on current_schema() alone does not have it, and WordPress's
            // test suite -- which makes every table temporary -- was told its tables did not exist.
            return [ 'SELECT tablename AS "Tables_in_database" FROM pg_tables '
                . "WHERE schemaname IN (current_schema(), "
                . "COALESCE((SELECT nspname FROM pg_namespace WHERE oid = pg_my_temp_schema()), ''))" . $w, $res ];
        }
        // SHOW COLUMNS FROM t  /  DESCRIBE t
        if ( preg_match( '/^(?:SHOW\s+(?:FULL\s+)?COLUMNS\s+FROM|DESCRIBE|DESC)\s+`?([\w$]+)`?(?:\s+LIKE\s+\'((?:[^\'\\\\]|\\\\.)*)\')?$/i', $q, $m ) ) {
            $t = strtolower( $m[1] );
            $w = isset( $m[2] ) && $m[2] !== '' ? " AND c.column_name LIKE '" . str_replace( "'", "''", self::unescape_mysql_literal( $m[2] ) ) . "'" : '';
            // The declared name and type if the DDL recorded them, and PostgreSQL's own otherwise.
            return [ "SELECT COALESCE(substring(col_description(format('%I.%I', c.table_schema, c.table_name)::regclass, "
                . "c.ordinal_position) from 'name:([^|]*)'), c.column_name) AS \"Field\", "
                // WordPress needs both: the type to find a column's length and to tell dbDelta the schema
                // has not changed, the name because it declares "ID" and PostgreSQL stores "id".
                . "COALESCE(substring(col_description(format('%I.%I', c.table_schema, c.table_name)::regclass, "
                . "c.ordinal_position) from '^mysql:([^|]*)'), "
                . "CASE WHEN c.character_maximum_length IS NOT NULL THEN c.data_type || '(' || c.character_maximum_length || ')' ELSE c.data_type END) AS \"Type\", "
                . "CASE WHEN c.data_type IN ('character varying','character','text') "
                . "THEN 'utf8mb4_unicode_ci' ELSE NULL END AS \"Collation\", "
                . "CASE WHEN c.is_nullable = 'YES' THEN 'YES' ELSE 'NO' END AS \"Null\", "
                . "CASE WHEN kc.column_name IS NOT NULL THEN 'PRI' ELSE '' END AS \"Key\", "
                // The default as MySQL states it. PostgreSQL's catalogue holds an expression --
                // ''::character varying, '0'::bigint, '0001-01-01 00:00:00'::timestamp without time zone
                // -- and dbDelta compares it against the text the schema declares, so every column with a
                // default read as changed and was altered on every run. The cast comes off, the quotes
                // come off, a doubled quote inside halves, and the zero date goes back to MySQL's spelling.
                . "CASE WHEN c.column_default IS NULL THEN NULL ELSE "
                . "replace(replace(replace(regexp_replace(regexp_replace(c.column_default, "
                . "'::[a-zA-Z0-9_ ]+(\\[\\])?$', ''), '^''(.*)''$', '\\1'), "
                . "'0001-01-01 00:00:00', '0000-00-00 00:00:00'), '0001-01-01', '0000-00-00'), "
                . "'''''', '''') END AS \"Default\", "
                . "CASE WHEN c.is_identity = 'YES' THEN 'auto_increment' ELSE '' END AS \"Extra\" "
                . 'FROM information_schema.columns c '
                . 'LEFT JOIN information_schema.table_constraints tc ON tc.table_name = c.table_name '
                . "AND tc.constraint_type = 'PRIMARY KEY' AND tc.table_schema = c.table_schema "
                . 'LEFT JOIN information_schema.key_column_usage kc ON kc.constraint_name = tc.constraint_name '
                . 'AND kc.column_name = c.column_name '
                // The schema PostgreSQL itself would resolve the name to, which honours the search path
                // and so prefers the session's temporary table over a permanent one of the same name.
                . "WHERE c.table_name = '" . $t . "' AND c.table_schema = (SELECT n.nspname "
                . 'FROM pg_class cl JOIN pg_namespace n ON n.oid = cl.relnamespace '
                . "WHERE cl.oid = to_regclass('" . $t . "'))" . $w
                . ' ORDER BY c.ordinal_position', $res ];
        }
        // SHOW INDEX FROM t: what dbDelta compares its own index list against
        if ( preg_match( '/^SHOW\s+(?:INDEX|INDEXES|KEYS)\s+(?:FROM|IN)\s+`?([\w$]+)`?(?:\s+WHERE\s+(.+?))?\s*;?$/is', $q, $m ) ) {
            $t = strtolower( $m[1] );
            // dbDelta's own test asks "SHOW INDEXES FROM t WHERE Key_name='a_key'". Without the WHERE
            // clause this fell through to the empty answer, get_row returned null, and the test died
            // reading a property of it. The condition names the columns of the result, which are
            // MySQL's mixed-case names and so have to be quoted for PostgreSQL.
            $where = '';
            if ( isset( $m[2] ) && trim( $m[2] ) !== '' ) {
                $where = preg_replace_callback(
                    '/\b(Table|Non_unique|Key_name|Seq_in_index|Column_name|Collation|Cardinality|Sub_part|Packed|Null|Index_type|Comment|Index_comment|Visible|Expression)\b/i',
                    static function ( $mm ) {
                        static $canon = [ 'table' => 'Table', 'non_unique' => 'Non_unique', 'key_name' => 'Key_name',
                            'seq_in_index' => 'Seq_in_index', 'column_name' => 'Column_name', 'collation' => 'Collation',
                            'cardinality' => 'Cardinality', 'sub_part' => 'Sub_part', 'packed' => 'Packed',
                            'null' => 'Null', 'index_type' => 'Index_type', 'comment' => 'Comment',
                            'index_comment' => 'Index_comment', 'visible' => 'Visible', 'expression' => 'Expression' ];
                        return '"' . ( $canon[ strtolower( $mm[1] ) ] ?? $mm[1] ) . '"';
                    }, trim( $m[2] ) );
            }
            // Key_name is PRIMARY for the primary key, because dbDelta lower-cases it and looks for
            // "primary"; PostgreSQL's own name for it is the table's name with _pkey on the end, which
            // matches nothing and makes dbDelta add a primary key the table already has. Column_name is
            // the declared name for the same reason: dbDelta builds "PRIMARY KEY (`ID`)" from the schema
            // and compares it with what this returns, so "id" is a different index to it.
            //
            // Sub_part stays NULL on purpose. dbDelta searches the index list it built without subparts --
            // "Check if the index definition exists, ignoring subparts" -- so a prefix length is the one
            // part of a MySQL index definition that does not have to survive the translation.
            $sql = 'SELECT t.relname AS "Table", CASE WHEN ix.indisunique THEN 0 ELSE 1 END AS "Non_unique", '
                . "CASE WHEN ix.indisprimary THEN 'PRIMARY' "
                . "ELSE COALESCE(substring(obj_description(i.oid, 'pg_class') from '^mysql:([^|]*)'), i.relname) END AS \"Key_name\", "
                . 'k.ord AS "Seq_in_index", '
                . "COALESCE(substring(col_description(t.oid, a.attnum) from 'name:([^|]*)'), a.attname) AS \"Column_name\", "
                . "'A' AS \"Collation\", 0 AS \"Cardinality\", NULL AS \"Sub_part\", NULL AS \"Packed\", "
                . "CASE WHEN a.attnotnull THEN '' ELSE 'YES' END AS \"Null\", "
                . "COALESCE(substring(obj_description(i.oid, 'pg_class') from '[|]type:([A-Z]+)'), 'BTREE') AS \"Index_type\" "
                // The index's own column order, not the table's. ANY(ix.indkey) with an ORDER BY on
                // attnum returns the columns in the order the table declares them, so a compound index
                // on (column_2, column_1) read back as (column_1, column_2) and dbDelta, which compares
                // the column list as text, added the index again on every run. unnest WITH ORDINALITY
                // keeps the position, which is also what Seq_in_index is supposed to be.
                . 'FROM pg_class t JOIN pg_index ix ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid '
                . 'CROSS JOIN unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) '
                . 'JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum '
                . "WHERE t.oid = to_regclass('" . $t . "') "
                . 'ORDER BY i.relname, k.ord';
            if ( $where !== '' ) $sql = 'SELECT * FROM (' . $sql . ') "bed_idx" WHERE ' . $where;
            return [ $sql, $res ];
        }
        // SHOW VARIABLES and the rest: a plugin reading a MySQL setting gets an empty answer rather than an error
        $res['SHOW statement answered as empty: ' . strtoupper( preg_split( '/\s+/', $q )[1] ?? '' )] = 1;
        return [ 'SELECT NULL AS "Variable_name", NULL AS "Value" WHERE false', $res ];
    }


    /**
     * A MySQL string literal's body with MySQL's escapes resolved.
     *
     * The SHOW answers are built from the statement as written, before the lexer has read it, so their
     * string literals still carry MySQL's escaping where every other literal in this file has had it
     * resolved by emit(). That matters for exactly one thing and it is not a corner.
     *
     * $wpdb->esc_like() escapes an underscore as \_ so that a table name is matched literally, and
     * _real_escape() then doubles the backslash because MySQL's lexer will halve it again. PostgreSQL's
     * lexer does not, so SHOW TABLES LIKE 'wptests\\_options' asked PostgreSQL for a literal backslash
     * followed by any character and matched nothing. Every caller that checks whether its table exists --
     * core's dbDelta tests and any plugin that guards its own CREATE TABLE -- was told it did not.
     *
     * \% and \_ are left alone, because MySQL does not treat them as escapes in a string literal: the
     * backslash is kept and LIKE is what reads it.
     */
    private static function unescape_mysql_literal( string $body ): string {
        $out = ''; $n = strlen( $body );
        for ( $i = 0; $i < $n; $i++ ) {
            $c = $body[ $i ];
            if ( $c === "'" && ( $body[ $i + 1 ] ?? '' ) === "'" ) { $out .= "'"; $i++; continue; }
            if ( $c !== '\\' || $i + 1 >= $n ) { $out .= $c; continue; }
            $next = $body[ ++$i ];
            switch ( $next ) {
                case '0': $out .= "\0"; break;
                case 'n': $out .= "\n"; break;
                case 'r': $out .= "\r"; break;
                case 't': $out .= "\t"; break;
                case 'b': $out .= chr( 8 ); break;
                case 'Z': $out .= chr( 26 ); break;
                case '%': case '_': $out .= '\\' . $next; break;   // LIKE's business, not the lexer's
                default: $out .= $next;                            // \\ and \' and anything else
            }
        }
        return $out;
    }

    /**
     * A grouped query that sorts by a column the grouping does not name. MySQL picks a value from one row
     * of the group; PostgreSQL refuses the query. Aggregate the sort column the way MySQL's choice would
     * land: the largest for a descending sort, the smallest for an ascending one.
     */
    private static function group_by_order( string $pg, array &$res ): string {
        if ( ! preg_match( '/\bORDER\s+BY\b/i', $pg ) ) return $pg;
        if ( ! preg_match( '/\bGROUP\s+BY\b/i', $pg ) ) {
            // one row, from an aggregate over the whole table: MySQL accepts a sort that cannot apply,
            // PostgreSQL refuses the ungrouped column. Dropping the sort is what MySQL effectively does.
            if ( preg_match( '/^\s*SELECT\s+(COUNT|SUM|MAX|MIN|AVG)\s*\(.*?\)\s*(AS\s+"?[\w$]+"?\s*)?\bFROM\b/is', $pg )
                 && ! preg_match( '/\bFROM\s*\(/i', $pg ) ) {
                $cut = preg_replace( '/\s+ORDER\s+BY\b.*?(?=\s+LIMIT\b|\s+OFFSET\b|$)/is', '', $pg );
                if ( $cut !== $pg ) $res['ORDER BY on an aggregate with no grouping: dropped, it orders one row'] = 1;
                return $cut;
            }
            return $pg;
        }
        $gpos = stripos( $pg, 'GROUP BY' );
        $opos = stripos( $pg, 'ORDER BY' );
        if ( $opos < $gpos ) return $pg;
        $group = substr( $pg, $gpos, $opos - $gpos );
        $tail = substr( $pg, $opos );
        $end = preg_match( '/\b(LIMIT|OFFSET|FOR\s+SHARE|FOR\s+UPDATE)\b/i', $tail, $mm, PREG_OFFSET_CAPTURE )
            ? $mm[0][1] : strlen( $tail );
        $order = substr( $tail, 0, $end );
        $rest = substr( $tail, $end );
        $changed = false;
        // the grouping's own terms, so a column that only appears inside a grouped expression still counts
        // as ungrouped: MySQL sorts by a value it picks from the group, PostgreSQL will not
        $terms = [];
        foreach ( explode( ',', preg_replace( '/^\s*GROUP\s+BY\s*/i', '', $group ) ) as $g ) {
            $g = strtolower( trim( $g ) );
            $terms[] = $g;
            $terms[] = trim( $g, '"' );
            if ( str_contains( $g, '.' ) ) $terms[] = trim( substr( $g, strrpos( $g, '.' ) + 1 ), '"' );
        }
        $order = preg_replace_callback( '/("?[\w$]+"?(?:\."?[\w$]+"?)?)(\s+(?:ASC|DESC))?(\s*(?:,|$))/i',
            function ( $m ) use ( $terms, &$changed ) {
                $ref = $m[1];
                if ( preg_match( '/^(ORDER|BY|ASC|DESC|NULLS|FIRST|LAST)$/i', trim( $ref, '"' ) ) ) return $m[0];
                // A number is never a column, and the pattern reaches inside parentheses: the 10 in
                // "ORDER BY CAST(meta_value AS DECIMAL(10, 2))" is followed by a comma and was being
                // wrapped, which PostgreSQL answered with "type modifiers must be simple constants".
                if ( preg_match( '/^\d+$/', trim( $ref, '"' ) ) ) return $m[0];
                if ( isset( self::$alias_all[ strtolower( trim( $ref, '"' ) ) ] ) ) return $m[0];   // an output alias
                $low = strtolower( $ref );
                $bare = trim( $low, '"' );
                $tail = str_contains( $bare, '.' ) ? substr( $bare, strrpos( $bare, '.' ) + 1 ) : $bare;
                if ( in_array( $low, $terms, true ) || in_array( $bare, $terms, true ) || in_array( $tail, $terms, true ) )
                    return $m[0];                                                        // it is grouped
                if ( preg_match( '/\(/', $ref ) ) return $m[0];                          // an expression
                $dir = strtoupper( trim( (string) ( $m[2] ?? '' ) ) );
                $fn = $dir === 'ASC' ? 'min' : 'max';
                $changed = true;
                return $fn . '(' . $ref . ')' . ( $m[2] ?? '' ) . $m[3];
            }, $order );
        if ( ! $changed ) return $pg;
        $res['ORDER BY a column outside the GROUP BY: aggregated, as MySQL picks one row of the group'] = 1;
        return substr( $pg, 0, $opos ) . $order . $rest;
    }


    /**
     * An empty IN list. WordPress builds one when the set it collected is empty, and both databases refuse
     * it, so it is a symptom of an earlier difference rather than a dialect gap. IN (NULL) matches nothing,
     * which is what the caller's empty set meant, and the statement runs instead of failing the request.
     */
    private static function empty_in( string $pg, array &$res ): string {
        if ( ! preg_match( '/\bIN\s*\(\s*\)/i', $pg ) ) return $pg;
        $res['empty IN list: emitted as IN (NULL), which matches nothing'] = 1;
        return preg_replace( '/\bIN\s*\(\s*\)/i', 'IN (NULL)', $pg );
    }

    /** Split a comma-separated SQL list, respecting quotes and parentheses. */
    private static function split_list( string $s ): array {
        $out = []; $buf = ''; $depth = 0; $q = false; $n = strlen( $s );
        for ( $i = 0; $i < $n; $i++ ) {
            $c = $s[ $i ];
            if ( $q ) {
                $buf .= $c;
                if ( $c === "'" ) { if ( ( $s[ $i + 1 ] ?? '' ) === "'" ) { $buf .= "'"; $i++; } else { $q = false; } }
                continue;
            }
            if ( $c === "'" ) { $q = true; $buf .= $c; continue; }
            if ( $c === '(' ) { $depth++; $buf .= $c; continue; }
            if ( $c === ')' ) { $depth--; $buf .= $c; continue; }
            if ( $c === ',' && $depth === 0 ) { $out[] = $buf; $buf = ''; continue; }
            $buf .= $c;
        }
        if ( trim( $buf ) !== '' ) $out[] = $buf;
        return $out;
    }

    private const NUMERIC_TYPES = [ 'smallint', 'integer', 'bigint', 'numeric', 'real', 'double precision', 'boolean' ];

    /**
     * The empty string written into a number. MySQL outside strict mode coerces it to zero and warns;
     * PostgreSQL refuses the statement. WordPress and its plugins rely on the coercion, because a form
     * field that was left blank arrives as an empty string. The column's type decides, so this needs the
     * schema; without the schema the statement is left alone and the error is reported instead.
     */
    /**
     * An integer where PostgreSQL wants a truth value.
     *
     * MySQL reads 0 as false and anything else as true, so WordPress writes "AND 0" to mean that a query
     * can match nothing: WP_Query does it when a term or an author cannot be resolved. PostgreSQL refuses
     * with "argument of AND must be type boolean, not type integer", and because each statement inside
     * the span runs behind its own savepoint the refusal is contained and the page carries on with a
     * result it did not get. A query that should return no rows instead returns whatever the caller does
     * with a failure.
     *
     * Only a bare 0 or 1 standing alone as an operand of AND or OR is rewritten. A comparison is left
     * alone, because "AND x = 1" is already a truth value and the 1 in it is an integer on purpose.
     */
    private static function boolean_operand( string $pg, array &$res ): string {
        $out = preg_replace_callback(
            '/\b(AND|OR)\s+([01])(?=\s*(?:\)|$|\bAND\b|\bOR\b|\bORDER\b|\bGROUP\b|\bLIMIT\b|\bHAVING\b))/i',
            static function ( $m ) { return $m[1] . ' ' . ( $m[2] === '0' ? 'false' : 'true' ); },
            $pg );
        if ( $out !== $pg ) $res['an integer used as a truth value: MySQL reads 0 as false, PostgreSQL will not'] = 1;
        return $out;
    }

    /**
     * MySQL's cast target names, which PostgreSQL does not have.
     *
     * Anchored on the closing parenthesis of the cast, so an alias that happens to be called signed is
     * left alone. SIGNED and UNSIGNED both become bigint: PostgreSQL has no unsigned integer, and a
     * column that held one is bigint after the load for the same reason.
     */
    /**
     * MySQL's multi-table DELETE, as one statement PostgreSQL will take.
     *
     * MySQL names the tables to delete from before the FROM and works out which rows match before it
     * deletes any of them. WordPress uses it to expire transients, where both rows live in the options
     * table under two aliases:
     *
     *   DELETE a, b FROM wp_options a, wp_options b
     *   WHERE a.option_name LIKE '_transient_%' AND b.option_name = CONCAT('_transient_timeout_', ...)
     *
     * PostgreSQL has no such form. Two separate deletes would not do: the first changes what the second
     * matches, and the pair is not one statement, so a failure between them leaves half the work done.
     * A data-modifying CTE is both, because every branch of one statement reads the same snapshot, which
     * is what MySQL does when it decides the row set before deleting:
     *
     *   WITH bed_doomed AS (SELECT a.ctid AS bed_c0, b.ctid AS bed_c1 FROM wp_options a, wp_options b WHERE ...),
     *        bed_del_0 AS (DELETE FROM wp_options WHERE ctid IN (SELECT bed_c0 FROM bed_doomed))
     *   DELETE FROM wp_options WHERE ctid IN (SELECT bed_c1 FROM bed_doomed)
     *
     * ctid is the row's physical address, which is stable for the length of a statement and needs no
     * knowledge of the table's keys. The one thing lost is the count: MySQL reports the rows removed from
     * every table and the statement above reports only the last branch's. WordPress ignores it here, and
     * the alternative is a form PostgreSQL does not have.
     *
     * A FROM clause this cannot read, anything with an explicit JOIN among it, is left alone and recorded.
     * Deleting from one table and leaving the rest would be worse than a statement that fails.
     */
    private static function multi_delete( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*DELETE\s+((?:[\w"$]+\s*,\s*)+[\w"$]+)\s+FROM\s+/i', $pg, $m ) ) return $pg;
        $give_up = static function () use ( &$res, $pg ) {
            $res['a DELETE naming more than one table, in a form this cannot rewrite'] = 1;
            return $pg;
        };
        $aliases = array_map( static fn( $a ) => strtolower( trim( $a, " \t\"" ) ), explode( ',', $m[1] ) );
        $rest = substr( $pg, strlen( $m[0] ) );
        $wpos = self::top_level( $rest, 'WHERE' );
        $from = $wpos === null ? $rest : substr( $rest, 0, $wpos );
        $tail = $wpos === null ? '' : ' ' . substr( $rest, $wpos );
        if ( preg_match( '/\bJOIN\b/i', $from ) ) return $give_up();

        $table_of = [];
        foreach ( explode( ',', $from ) as $ref ) {
            if ( ! preg_match( '/^\s*"?([\w$]+)"?\s+(?:AS\s+)?"?([\w$]+)"?\s*$/i', $ref, $r ) ) return $give_up();
            $table_of[ strtolower( $r[2] ) ] = $r[1];
        }
        $selects = [];
        foreach ( $aliases as $i => $a ) {
            if ( ! isset( $table_of[ $a ] ) ) return $give_up();
            $selects[] = '"' . $a . '".ctid AS bed_c' . $i;
        }

        $sql = 'WITH bed_doomed AS (SELECT ' . implode( ', ', $selects ) . ' FROM ' . trim( $from ) . $tail . ')';
        $last = count( $aliases ) - 1;
        foreach ( $aliases as $i => $a ) {
            $del = 'DELETE FROM "' . $table_of[ $a ] . '" WHERE ctid IN (SELECT bed_c' . $i . ' FROM bed_doomed)';
            if ( $i === $last ) { $sql .= ' ' . $del; break; }
            $sql .= ', bed_del_' . $i . ' AS (' . $del . ')';
        }
        $res['a multi-table DELETE rewritten as one data-modifying CTE'] = 1;
        return $sql;
    }

    /**
     * MySQL's ALTER TABLE CHANGE and MODIFY, as PostgreSQL's ALTER COLUMN sub-commands.
     *
     * dbDelta brings a table up to the schema a plugin declares by restating each column in full:
     * ALTER TABLE t CHANGE COLUMN `id` id int(11) NOT NULL AUTO_INCREMENT. The old and the new name are
     * the same, because it is redefining the column and not renaming it. PostgreSQL has no CHANGE and no
     * MODIFY; it takes a list of sub-commands in one statement, which keeps the restatement atomic.
     *
     * Three things are dropped deliberately. The identity clause goes, because the column already has its
     * identity from the CREATE TABLE and ADD GENERATED on a column that has one is an error, while
     * dbDelta means this as a restatement. A definition that makes a column nullable produces no DROP NOT
     * NULL, because the same statement is issued for primary keys and dropping their constraint is worse
     * than leaving a column stricter than asked. And a CHANGE that really does rename is recorded and left
     * alone: PostgreSQL wants RENAME COLUMN in a statement of its own, so the atomicity could not be kept.
     */
    private static function alter_column( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*ALTER\s+TABLE\s+("?[\w$]+"?)\s+(CHANGE|MODIFY)(?:\s+COLUMN)?\s+("?[\w$]+"?)\s+(.*)$/is',
                           $pg, $m ) ) return $pg;
        [ , $table, $verb, $first, $rest ] = $m;
        $bare = static fn( $x ) => trim( $x, "\"`" );
        if ( strcasecmp( $verb, 'CHANGE' ) === 0 ) {
            if ( ! preg_match( '/^("?[\w$]+"?)\s+(.*)$/is', $rest, $r ) ) return $pg;
            $old = $bare( $first ); $col = $bare( $r[1] ); $def = trim( $r[2] );
            if ( strcasecmp( $old, $col ) !== 0 ) {
                $res['ALTER TABLE CHANGE that renames a column: PostgreSQL needs RENAME COLUMN on its own'] = 1;
                return $pg;
            }
        } else {
            $col = $bare( $first ); $def = trim( $rest );
        }
        // The identity clause goes before anything else is read out of the definition, because it has the
        // word DEFAULT inside it: "GENERATED BY DEFAULT AS IDENTITY" otherwise yields a default of "AS".
        if ( preg_match( '/\bGENERATED\s+BY\s+DEFAULT\s+AS\s+IDENTITY\b|\bAUTO_INCREMENT\b/i', $def ) ) {
            $def = preg_replace( '/\bGENERATED\s+BY\s+DEFAULT\s+AS\s+IDENTITY\b|\bAUTO_INCREMENT\b/i', '', $def );
            $res['an identity restated by ALTER TABLE: the column already has one'] = 1;
        }
        $stop = 'NOT\s+NULL|NULL\b|DEFAULT\b|GENERATED\b|COLLATE\b|COMMENT\b|UNIQUE\b|PRIMARY\b|FIRST\b|AFTER\b';
        $type = trim( preg_split( '/\s+(?=' . $stop . ')/i', $def )[0] );
        if ( $type === '' ) return $pg;
        $cmds = [ 'ALTER COLUMN "' . $col . '" TYPE ' . $type ];
        if ( preg_match( '/\bNOT\s+NULL\b/i', $def ) ) $cmds[] = 'ALTER COLUMN "' . $col . '" SET NOT NULL';
        if ( preg_match( '/\bDEFAULT\s+(\x27(?:[^\x27]|\x27\x27)*\x27|[\w.+-]+)/i', $def, $d ) )
            $cmds[] = 'ALTER COLUMN "' . $col . '" SET DEFAULT ' . $d[1];
        $res['ALTER TABLE ' . strtoupper( $verb ) . ' rewritten as ALTER COLUMN'] = 1;
        return 'ALTER TABLE ' . $table . ' ' . implode( ', ', $cmds );
    }

    /**
     * The ALTER TABLE ADD forms dbDelta restates, which PostgreSQL will not take twice.
     *
     * dbDelta brings a table up to a declared schema by issuing every piece of it, whether or not the
     * piece is already there. MySQL tolerates some of that; PostgreSQL answers "multiple primary keys for
     * table" and stops. A guard around the statement makes the restatement idempotent, which is what
     * dbDelta means by it.
     *
     * A full-text key becomes an ordinary index. PostgreSQL's full-text search is a different index on a
     * different column type and the query that would use it is not translated either, so the honest
     * outcome is an index of the right name over the right column, recorded as the lesser thing it is.
     * dbDelta then finds the index it asked for and stops asking.
     */
    private static function alter_add( string $pg, array &$res ): string {
        if ( preg_match( '/^\s*ALTER\s+TABLE\s+"?([\w$]+)"?\s+ADD\s+PRIMARY\s+KEY\s*(\([^()]*\))\s*$/i', $pg, $m ) ) {
            $res['ADD PRIMARY KEY guarded, because dbDelta restates one the table already has'] = 1;
            return "DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = '\"" . $m[1]
                . "\"'::regclass AND contype = 'p') THEN ALTER TABLE \"" . $m[1] . '" ADD PRIMARY KEY '
                . $m[2] . '; END IF; END $$';
        }
        // The same statements an inline key produces, so a full-text index added after the fact reads back
        // the same way as one declared with the table. It used to be created under its MySQL name with no
        // record of its kind, so SHOW INDEX reported BTREE and dbDelta added it again on every run.
        if ( preg_match( '/^\s*ALTER\s+TABLE\s+"?([\w$]+)"?\s+ADD\s+(FULLTEXT|SPATIAL)\s+(?:KEY|INDEX)\s+"?([\w$]+)"?\s*(\([^()]*\))\s*$/i', $pg, $m ) ) {
            $res['a full-text or spatial index made an ordinary one'] = 1;
            $cols = preg_replace( '/\s*\(\s*\d+\s*\)/', '', $m[4] );
            return implode( '; ', self::index_statements( strtolower( $m[1] ), strtolower( $m[3] ), $cols,
                                                          false, strtoupper( $m[2] ) ) );
        }
        return $pg;
    }

    /**
     * A select-list alias used in HAVING, which MySQL allows and PostgreSQL does not.
     *
     * PostgreSQL takes an alias in GROUP BY and in ORDER BY, where it is unambiguous, and refuses it in
     * HAVING and WHERE, where the expression has not been computed yet. MySQL takes it everywhere, and
     * WordPress relies on that when it looks for shared terms:
     *
     *   SELECT tt.term_id, t.*, count(*) AS term_tt_count FROM ... GROUP BY t.term_id HAVING term_tt_count > 1
     *
     * The alias is replaced by the expression it names, in parentheses, which is what MySQL computes. Only
     * the HAVING clause is touched: an alias in ORDER BY is already legal and rewriting it would turn a
     * reference to a computed column into a second computation.
     */
    private static function alias_in_having( string $pg, array &$res ): string {
        // top_level answers false when the keyword is absent, not null. Checking for null let a false
        // through, and "false < $end" is true because false is zero, so the clause's end collapsed to the
        // start of the statement and the substitution silently did nothing.
        $hpos = self::top_level( $pg, 'HAVING' );
        if ( $hpos === false ) return $pg;
        $spos = self::top_level( $pg, 'SELECT' );
        $fpos = self::top_level( $pg, 'FROM' );
        if ( $spos === false || $fpos === false || $fpos <= $spos ) return $pg;

        $list = substr( $pg, $spos + 6, $fpos - $spos - 6 );
        $aliases = [];
        foreach ( self::split_commas( $list ) as $item ) {
            if ( preg_match( '/^(.*\S)\s+AS\s+"?([\w$]+)"?\s*$/is', $item, $m ) ) {
                $aliases[ $m[2] ] = trim( $m[1] );
            }
        }
        if ( ! $aliases ) return $pg;

        // The clause runs to the next thing that can follow it, or to the end.
        $end = strlen( $pg );
        foreach ( [ 'ORDER', 'LIMIT', 'OFFSET', 'FETCH', 'WINDOW' ] as $kw ) {
            $at = self::top_level( $pg, $kw, $hpos + 6 );
            if ( $at !== false && $at < $end ) $end = $at;
        }
        $clause = substr( $pg, $hpos, $end - $hpos );
        $before = $clause;
        foreach ( $aliases as $alias => $expr ) {
            $clause = preg_replace( '/"?\b' . preg_quote( $alias, '/' ) . '\b"?/', '(' . $expr . ')', $clause );
        }
        if ( $clause === $before ) return $pg;
        $res['a select-list alias used in HAVING, replaced by what it names'] = 1;
        return substr( $pg, 0, $hpos ) . $clause . substr( $pg, $end );
    }

    /** Split a comma-separated list on the commas that belong to it, not to a nested call. */
    /**
     * Append the leading table's primary key to an ORDER BY that does not determine a total order.
     *
     * MySQL leaves ties in whatever order the storage engine hands them over, and for InnoDB reading an
     * index backwards that is descending primary key. PostgreSQL leaves them in the order the heap holds,
     * which after a fresh insert is ascending. Core's own suite asserts the MySQL order: a sticky-posts
     * test creates five posts in one second and expects [8,7,6,5,4] from ORDER BY post_date DESC.
     *
     * So this reproduces MySQL's accident rather than correcting it, which is the same choice made for
     * every other non-strict-mode behaviour here. The direction is the last ordering term's, because that
     * is the direction the index is being read in.
     *
     * Four shapes are left alone. A GROUP BY query cannot order by a column it does not group. DISTINCT
     * requires every ordering term in the select list, so adding one is an error rather than a tie-break.
     * A UNION's ORDER BY sees the result's columns and not a table's. And a statement whose ORDER BY
     * already names the key is total already.
     */
    private static function order_tiebreak( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*SELECT\b/i', $pg ) ) return $pg;
        if ( self::top_level( $pg, 'UNION' ) !== false ) return $pg;
        if ( preg_match( '/^\s*SELECT\s+DISTINCT\b/i', $pg ) ) return $pg;
        // A DISTINCT with no ORDER BY is distinct_first_seen()'s question, and it has a better answer
        // than the primary key: the position each value was first met at.
        $ob = self::top_level( $pg, 'ORDER' );
        // A statement with no ORDER BY at all is the harder half of the same question, and the one that
        // cost the most to find. InnoDB answers a simple lookup in primary-key order, so MySQL's callers
        // get used to it: get_term() reads "SELECT t.*, tt.* ... WHERE t.term_id IN (1085)" for a shared
        // term, which has two term_taxonomy rows, and takes the first. PostgreSQL's join order put the
        // other one first, so the wrong taxonomy came back and a term split silently did not happen.
        //
        // So the key is appended ascending, which is the order a primary-key scan returns. Marked here and
        // handled below, because the clause has to be created rather than extended.
        $no_order = ( $ob === false );
        // A GROUP BY used to stop this pass outright, on the grounds that a grouped query cannot order by
        // a column it does not group. True, but WordPress's own tax queries group by the primary key --
        // "GROUP BY wptests_posts.ID ORDER BY max(post_date) DESC" is what a tags_exclude request becomes
        // -- and that is both legal to order by and precisely the tie-break wanted. So the clause is read
        // rather than taken as a veto, and the key is appended only when the grouping already names it.
        $gb = self::top_level( $pg, 'GROUP' );
        $grouped = null;
        if ( $gb !== false ) {
            $gend = strlen( $pg );
            foreach ( [ 'HAVING', 'ORDER', 'LIMIT', 'OFFSET', 'WINDOW' ] as $kw ) {
                $at = self::top_level( $pg, $kw, $gb );
                if ( $at !== false && $at < $gend ) $gend = $at;
            }
            $terms = substr( $pg, $gb, $gend - $gb );
            if ( ! preg_match( '/^\s*GROUP\s+BY\s+/i', $terms, $gm ) ) return $pg;
            $grouped = [];
            foreach ( self::split_commas( substr( $terms, strlen( $gm[0] ) ) ) as $t ) {
                $t = trim( $t );
                $t = preg_replace( '/^.*\.\s*/', '', $t );
                $grouped[] = strtolower( trim( $t, '"' ) );
            }
        }
        $from = self::top_level( $pg, 'FROM' );
        // top_level answers false, not null, when the keyword is absent -- so comparing the FROM against
        // an absent ORDER BY read as "$from > 0" and refused every statement that had no ordering at all.
        if ( $from === false || ( ! $no_order && $from > $ob ) ) return $pg;

        // The leading table, and the name the rest of the statement calls it by. Anything that is not a
        // plain name is not a table whose key we can look up: a subquery in the FROM has no primary key.
        if ( ! preg_match( '/\G\s*("?)([A-Za-z_][\w$]*)\1(\s+(?:AS\s+)?("?)([A-Za-z_][\w$]*)\4)?/iA',
                           $pg, $m, 0, $from + 4 ) ) return $pg;
        $table = $m[2];
        $alias = $m[5] ?? '';
        if ( $alias !== '' && preg_match( '/^(ON|USING|WHERE|ORDER|LIMIT|GROUP|HAVING|LEFT|RIGHT|INNER|CROSS|JOIN|UNION|OFFSET|FOR)$/i', $alias ) ) {
            $alias = '';
        }
        $spec = self::$schema[ '@unique:' . strtolower( $table ) ] ?? null;
        if ( ! $spec ) return $pg;
        // The dump writes the primary key first, and only a single-column key is a tie-break on its own.
        $pk = trim( explode( '|', $spec )[0] );
        if ( $pk === '' || str_contains( $pk, ',' ) ) return $pg;
        if ( $grouped !== null && ! in_array( strtolower( $pk ), $grouped, true ) ) return $pg;

        // Where the ORDER BY clause ends. Everything that may follow it, so the key goes inside it.
        $end = strlen( $pg );
        foreach ( [ 'LIMIT', 'OFFSET', 'FOR', 'FETCH' ] as $kw ) {
            $at = self::top_level( $pg, $kw, $no_order ? 0 : $ob );
            if ( $at !== false && $at < $end ) $end = $at;
        }
        // Always qualified, and computed before either branch needs it. An unqualified "id" in a join is
        // ambiguous the moment the other table has one too.
        $qual = '"' . strtolower( $alias !== '' ? $alias : $table ) . '".';
        if ( $no_order ) {
            // An aggregate with nothing to group by has no row to order: PostgreSQL would answer "column
            // must appear in the GROUP BY clause". Those statements return one row anyway, so there is
            // no order to fix.
            $list_end = self::top_level( $pg, 'FROM' );
            $select_list = substr( $pg, 0, $list_end === false ? strlen( $pg ) : $list_end );
            if ( $grouped === null
                 && preg_match( '/\b(?:count|sum|avg|min|max|group_concat|string_agg|array_agg)\s*\(/i', $select_list ) ) {
                return $pg;
            }
            // Only when the statement looks the leading table up by its own primary key. That is the one
            // case where MySQL's order is knowable: InnoDB walks the primary key, so the rows come back in
            // it. Any other restriction and MySQL uses whichever index suits -- a meta_key lookup follows
            // that index, not the key -- and ordering by the primary key then invents an order MySQL did
            // not use. Tests_Image_Header::test_check_get_previous_crop found that the hard way: ordering
            // an unrelated lookup by the key changed which attachment came back and the test saw a crop
            // that is not there.
            $where_at = self::top_level( $pg, 'WHERE' );
            if ( $where_at === false ) return $pg;
            $cond = substr( $pg, $where_at, $end - $where_at );
            $keyref = '(?:"?' . preg_quote( $alias, '/' ) . '"?\s*\.\s*)?"?' . preg_quote( $pk, '/' ) . '"?';
            if ( ! preg_match( '/(?<![\w$.])' . $keyref . '\s*(?:=|IN\b)/i', $cond ) ) return $pg;

            // Every joined table's key, in the order the statement names them, because one table's key
            // does not break a tie across a join: get_term() reads a shared term's two term_taxonomy rows
            // through wptests_terms, where both rows carry the same term_id, and it is term_taxonomy's own
            // key that decides which comes first. MySQL's nested loop gives the driving table then the
            // joined one, which is what this reproduces.
            $keys = [];
            foreach ( self::from_tables( $pg, $from ) as $t ) {
                $sp = self::$schema[ '@unique:' . $t['table'] ] ?? null;
                if ( ! $sp ) continue;
                $k = trim( explode( '|', $sp )[0] );
                if ( $k === '' || str_contains( $k, ',' ) ) continue;
                $keys[] = '"' . $t['alias'] . '"."' . strtolower( $k ) . '" ASC';
            }
            if ( ! $keys ) return $pg;
            $res['an ORDER BY added on the keys, the order a key scan returns'] = 1;
            return rtrim( substr( $pg, 0, $end ) ) . ' ORDER BY ' . implode( ', ', $keys ) . ' '
                . ltrim( substr( $pg, $end ) );
        }
        $terms = substr( $pg, $ob, $end - $ob );
        if ( ! preg_match( '/^\s*ORDER\s+BY\s+/i', $terms, $bm ) ) return $pg;
        $list = substr( $terms, strlen( $bm[0] ) );

        $parts = self::split_commas( $list );
        if ( ! $parts ) return $pg;
        // Already total: an ordering term that is exactly the key, qualified or not.
        foreach ( $parts as $t ) {
            $bare = trim( preg_replace( '/\s+(ASC|DESC)\s*$/i', '', trim( $t ) ) );
            $bare = preg_replace( '/^.*\.\s*/', '', $bare );
            if ( strcasecmp( trim( $bare, '"' ), $pk ) === 0 ) return $pg;
        }
        $dir = preg_match( '/\bDESC\s*$/i', trim( end( $parts ) ) ) ? 'DESC' : 'ASC';
        $add = ', ' . $qual . '"' . $pk . '" ' . $dir;

        // Appended at the end of the terms and before whatever followed them, keeping the spacing that was
        // there. A clause that ran to the end of the statement has no trailing space to preserve.
        $tail = rtrim( $list );
        $gap = substr( $list, strlen( $tail ) );
        $res['order tie-break'] = "appended $qual$pk $dir to an ORDER BY that was not total";
        return substr( $pg, 0, $ob ) . $bm[0] . $tail . $add . $gap . substr( $pg, $end );
    }

    /**
     * Make an UPDATE report the number of rows it changed, which is the number MySQL reports.
     *
     * The two engines count differently and neither is wrong. MySQL's affected-rows is rows *changed*:
     * setting a column to the value it already holds counts nothing, because the client library does not
     * ask for CLIENT_FOUND_ROWS. PostgreSQL's is rows *matched*: it rewrites the row and counts it.
     *
     * Nobody would notice except that WordPress branches on the number. update_option() calls
     * $wpdb->update() and returns false when it reports zero, which is how "nothing to do" is told apart
     * from "written". On PostgreSQL every such write reported one, so update_option() returned true and
     * went on to overwrite the options cache with the value it had just sanitised -- an integer where the
     * database had a string. The next reader compared it with === against '1' and got false. Three of
     * core's check_comment() tests failed on that, reporting that a comment was approved when the option
     * said to hold it, and the statements all ran without an error.
     *
     * The fix is a predicate: only touch the rows whose values would actually change. ROW(...) IS DISTINCT
     * FROM ROW(...) is null-safe, which matters because setting a column to NULL that is already NULL is
     * one of the cases MySQL counts as nothing. It also stops PostgreSQL rewriting a row for no reason,
     * which is a smaller version of the same saving.
     *
     * Left alone: an UPDATE whose SET list is not a list of plain column assignments, and one carrying
     * RETURNING, because then the caller is reading rows rather than counting them.
     */
    private static function update_changed_rows( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*UPDATE\s+/i', $pg, $um ) ) return $pg;
        if ( self::top_level( $pg, 'RETURNING' ) !== false ) return $pg;
        // MySQL's UPDATE ... ORDER BY ... LIMIT has no PostgreSQL form and fails on its own merits.
        // Wrapping its condition would only change which error it fails with.
        if ( self::top_level( $pg, 'LIMIT' ) !== false || self::top_level( $pg, 'ORDER' ) !== false ) return $pg;
        $set = self::top_level( $pg, 'SET', strlen( $um[0] ) );
        if ( $set === false ) return $pg;

        // The SET list runs to whichever comes first of PostgreSQL's FROM and WHERE, or to the end.
        $end = strlen( $pg );
        $where = self::top_level( $pg, 'WHERE', $set );
        $from = self::top_level( $pg, 'FROM', $set );
        foreach ( [ $where, $from ] as $at ) if ( $at !== false && $at < $end ) $end = $at;

        // With a FROM clause the guard's column names have to say which table they come from, because the
        // joined table may carry a column of the same name and an unqualified name would be ambiguous.
        $qual = '';
        if ( $from !== false && preg_match( '/\G\s*("?)([A-Za-z_][\w$]*)\1(?:\s+(?:AS\s+)?("?)([A-Za-z_][\w$]*)\3)?/iA',
                                            $pg, $tm, 0, strlen( $um[0] ) ) ) {
            $qual = '"' . strtolower( $tm[4] !== '' ? $tm[4] : $tm[2] ) . '".';
        }

        $lhs = []; $rhs = [];
        foreach ( self::split_commas( substr( $pg, $set + 3, $end - $set - 3 ) ) as $a ) {
            // col = expr, with the qualifier taken separately rather than stripped afterwards: a greedy
            // strip turns the quoted column "my.col" into col" and writes a broken statement. Anything
            // that does not match -- a (a, b) = (subquery) assignment, for one -- is left alone.
            if ( ! preg_match( '/^\s*(?:("[^"]+"|[A-Za-z_][\w$]*)\s*\.\s*)?("[^"]+"|[A-Za-z_][\w$]*)\s*=\s*(.+)$/s', $a, $m ) ) {
                return $pg;
            }
            if ( trim( $m[3] ) === '' ) return $pg;
            $col = $qual . $m[2];
            // Both sides read as text. Without the cast a row comparison between a text column and a
            // numeric expression -- which is what a meta_value arithmetic update becomes -- is an error:
            // "operator does not exist: text = numeric". Text has an output form for every type, so the
            // comparison always resolves. It is coarser than MySQL's: 1 and 1.0 read as different text and
            // the row is written where MySQL would have skipped it, which is the direction that is safe,
            // because it counts a change that did not happen rather than missing one that did.
            $lhs[] = $col . '::text';
            $rhs[] = '(' . trim( $m[3] ) . ')::text';
        }
        if ( ! $lhs ) return $pg;

        $guard = 'ROW(' . implode( ', ', $lhs ) . ') IS DISTINCT FROM ROW(' . implode( ', ', $rhs ) . ')';
        $res['update counts changed rows'] = 'an UPDATE was limited to the rows whose values change, as MySQL counts them';

        if ( $where !== false ) {
            // The existing condition is wrapped rather than extended. A condition ending in an OR would
            // take the new term as its last alternative and the guard would stop guarding.
            $cond = substr( $pg, $where + 5 );
            return substr( $pg, 0, $where ) . 'WHERE (' . trim( $cond ) . ') AND ' . $guard;
        }
        return rtrim( $pg ) . ' WHERE ' . $guard;
    }

    private static function split_commas( string $s ): array {
        $out = []; $cur = ''; $depth = 0; $q = false;
        for ( $i = 0; $i < strlen( $s ); $i++ ) {
            $c = $s[ $i ];
            if ( $q ) { $cur .= $c; if ( $c === "\x27" ) $q = false; continue; }
            if ( $c === "\x27" ) { $q = true; $cur .= $c; continue; }
            if ( $c === '(' ) $depth++;
            if ( $c === ')' ) $depth--;
            if ( $c === ',' && $depth === 0 ) { $out[] = $cur; $cur = ''; continue; }
            $cur .= $c;
        }
        if ( trim( $cur ) !== '' ) $out[] = $cur;
        return $out;
    }

    /**
     * INSERT IGNORE, which MySQL uses to mean "skip a row that collides".
     *
     * ON CONFLICT DO NOTHING says the same thing and, without a target named, covers any unique index the
     * row would violate, which is what IGNORE does. The two are not identical: MySQL's IGNORE also turns
     * some other errors into warnings, a value too long among them, and PostgreSQL has nothing for that.
     * The duplicate key is what WordPress and the plugins use it for.
     *
     * The audit lists this against six plugins, Jetpack, MailPoet, WooCommerce, Wordfence, UpdraftPlus and
     * Yoast, so it is not only core's own.
     */
    private static function insert_ignore( string $pg, array &$res ): string {
        if ( ! preg_match( '/^(\s*INSERT\s+)IGNORE(\s+INTO\b)/i', $pg ) ) return $pg;
        $out = preg_replace( '/^(\s*INSERT\s+)IGNORE(\s+INTO\b)/i', '$1$2', $pg, 1 );
        if ( ! preg_match( '/\bON\s+CONFLICT\b/i', $out ) ) {
            $trail = '';
            if ( preg_match( '/(\s*;\s*)$/', $out, $tm ) ) {
                $trail = $tm[1];
                $out = substr( $out, 0, -strlen( $trail ) );
            }
            $out = rtrim( $out ) . ' ON CONFLICT DO NOTHING' . $trail;
        }
        $res['INSERT IGNORE as ON CONFLICT DO NOTHING: the duplicate key is skipped, other errors are not'] = 1;
        return $out;
    }

    /**
     * Put MySQL's implicit default where an insert sent NULL to a NOT NULL column.
     *
     * MySQL, outside strict mode, stores the type's zero value: the empty string for text, 0 for a number.
     * WordPress counts on it. wp_insert_post sends no post_content and wp_handle_comment_submission sends
     * no comment_author, and both columns are NOT NULL with no default, so PostgreSQL answers "null value
     * in column violates not-null constraint" and the row is lost.
     *
     * Called with the column PostgreSQL named, so the guess is not ours: the position of that column in
     * the insert's own list says which value to replace, and the schema says what to replace it with.
     * Returns null when the statement is not a shape this can read, which leaves the original error.
     */
    public static function null_to_implicit_default( string $pg, string $table, string $col ): ?string {
        if ( ! preg_match( '/^(\s*INSERT\s+INTO\s+"?' . preg_quote( $table, '/' ) . '"?\s*\()([^)]*)(\)\s*VALUES\s*\()/is',
                           $pg, $m, PREG_OFFSET_CAPTURE ) ) return null;
        $cols = array_map( static fn( $c ) => strtolower( trim( $c, " \t\r\n\"`" ) ), explode( ',', $m[2][0] ) );
        $at = array_search( strtolower( $col ), $cols, true );
        if ( $at === false ) return null;

        $vstart = $m[3][1] + strlen( $m[3][0] );        // just inside the VALUES parenthesis
        $depth = 1; $q = false; $vend = null;
        for ( $i = $vstart; $i < strlen( $pg ); $i++ ) {
            $ch = $pg[ $i ];
            if ( $q ) { if ( $ch === "\x27" ) $q = false; continue; }
            if ( $ch === "\x27" ) { $q = true; continue; }
            if ( $ch === '(' ) { $depth++; continue; }
            if ( $ch === ')' ) { $depth--; if ( $depth === 0 ) { $vend = $i; break; } }
        }
        if ( $vend === null ) return null;
        $vals = self::split_commas( substr( $pg, $vstart, $vend - $vstart ) );
        if ( count( $vals ) !== count( $cols ) || ! isset( $vals[ $at ] ) ) return null;
        if ( strcasecmp( trim( $vals[ $at ] ), 'NULL' ) !== 0 ) return null;

        $type = self::column_type( $table . '.' . $col ) ?? self::column_type( $col );
        $zero = in_array( $type, self::NUMERIC_TYPES, true ) ? '0'
            : ( $type !== null && str_contains( $type, 'timestamp' ) ? "'1970-01-01 00:00:00'" : "\x27\x27" );
        $vals[ $at ] = ' ' . $zero;
        return substr( $pg, 0, $vstart ) . implode( ',', $vals ) . substr( $pg, $vend );
    }

    /**
     * Give a NOT NULL column with no default the default MySQL behaves as if it had.
     *
     * MySQL, outside strict mode, fills a column left out of an insert with the type's zero: the empty
     * string for text, 0 for a number. WordPress relies on it everywhere.
     * "INSERT INTO wptests_posts (id, post_title) VALUES (1, 'Post 1')" leaves out post_content, which is
     * NOT NULL with no default, and PostgreSQL answers "null value in column post_content violates
     * not-null constraint" and loses the row.
     *
     * Declaring the default makes the table behave as the MySQL one did. It is not a change of meaning: a
     * column MySQL would have filled is filled, and one the statement names explicitly is unaffected.
     */
    private static function not_null_defaults( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*CREATE\s+TABLE\b/i', $pg ) ) return $pg;
        $open = strpos( $pg, '(' );
        if ( $open === false ) return $pg;
        $depth = 0; $close = null; $q = false;
        for ( $i = $open; $i < strlen( $pg ); $i++ ) {
            $ch = $pg[ $i ];
            if ( $q ) { if ( $ch === "\x27" ) $q = false; continue; }
            if ( $ch === "\x27" ) { $q = true; continue; }
            if ( $ch === '(' ) $depth++;
            if ( $ch === ')' ) { $depth--; if ( $depth === 0 ) { $close = $i; break; } }
        }
        if ( $close === null ) return $pg;

        $added = 0;
        $items = array_map( static function ( $item ) use ( &$added ) {
            $t = trim( $item );
            // only a column definition: a key or a constraint is somebody else's business
            if ( ! preg_match( '/^"?[\w$]+"?\s+\S/', $t ) ) return $item;
            if ( preg_match( '/^(PRIMARY|UNIQUE|KEY|INDEX|CONSTRAINT|FOREIGN|CHECK|FULLTEXT|SPATIAL)\b/i', $t ) ) return $item;
            if ( ! preg_match( '/\bNOT\s+NULL\b/i', $t ) ) return $item;
            if ( preg_match( '/\bDEFAULT\b/i', $t ) ) return $item;
            // AUTO_INCREMENT is in the list because this pass runs before that word becomes IDENTITY, and
            // a column with both a default and an identity is an error PostgreSQL refuses outright.
            if ( preg_match( '/\bGENERATED\b|\bIDENTITY\b|\bSERIAL\b|\bAUTO_INCREMENT\b/i', $t ) ) return $item;
            if ( ! preg_match( '/^"?[\w$]+"?\s+([\w ]+?)(\s*\(|\s|$)/', $t, $tm ) ) return $item;
            $type = strtolower( trim( $tm[1] ) );
            if ( str_contains( $type, 'bytea' ) ) $zero = "\x27\\x\x27";
            // The zero date, as the loader and the emitter write it, so an omitted date column reads back
            // as the 0000-00-00 MySQL would have given.
            elseif ( str_contains( $type, 'timestamp' ) ) $zero = "\x270001-01-01 00:00:00\x27";
            elseif ( str_contains( $type, 'date' ) ) $zero = "\x270001-01-01\x27";
            // PostgreSQL's spellings and MySQL's both, so this does not depend on running after the type
            // map: int and tinyint are what a CREATE TABLE says before the map and integer after it.
            elseif ( preg_match( '/^(smallint|integer|bigint|numeric|real|double|decimal|bit|int|tinyint|mediumint|float)/', $type ) ) $zero = '0';
            elseif ( str_contains( $type, 'json' ) ) return $item;
            else $zero = "\x27\x27";
            $added++;
            return $item . ' DEFAULT ' . $zero;
        }, self::split_commas( substr( $pg, $open + 1, $close - $open - 1 ) ) );

        if ( ! $added ) return $pg;
        $res['a NOT NULL column given the default MySQL behaves as if it had'] = 1;
        return substr( $pg, 0, $open + 1 ) . implode( ',', $items ) . substr( $pg, $close );
    }

    private static function cast_types( string $pg, array &$res ): string {
        $out = preg_replace( '/\bAS\s+(?:SIGNED|UNSIGNED)(?:\s+INTEGER)?\s*\)/i', 'AS bigint)', $pg );
        $out = preg_replace( '/\bAS\s+CHAR(?:\s*\(\s*\d+\s*\))?\s*\)/i', 'AS text)', $out );
        $out = preg_replace( '/\bAS\s+DECIMAL(\s*\(\s*\d+\s*(?:,\s*\d+\s*)?\))?\s*\)/i', 'AS numeric$1)', $out );
        // AS BINARY becomes text and not bytea. WordPress casts to BINARY to ask for a case-sensitive
        // comparison rather than for bytes, and bytea has none of the text operators the comparison then
        // uses: CAST(meta_key AS bytea) ~ 'pattern' has no meaning. The case sensitivity is carried by the
        // operator instead, below.
        $out = preg_replace( '/\bAS\s+BINARY(?:\s*\(\s*\d+\s*\))?\s*\)/i', 'AS text)', $out );
        // MySQL's BINARY prefix operator says "compare these bytes, not these characters", which in
        // PostgreSQL is the difference between ~ and ~* and between LIKE and ILIKE. The keyword goes and
        // the operator beside it loses its case folding.
        $out = preg_replace( '/~\*\s+BINARY\s+/i', '~ ', $out );
        $out = preg_replace( '/\bILIKE\s+BINARY\s+/i', 'LIKE ', $out );
        $out = preg_replace( '/\bBINARY\s+(?=[\x27(])/i', '', $out );
        if ( $out !== $pg ) $res['a MySQL cast target renamed'] = 1;
        return $out;
    }

    /**
     * Equality on a text column, compared without regard to case as MySQL's collations compare it.
     *
     * Only a text column against a string literal, and only when the schema says the column is text. A
     * column-to-column comparison is left alone: MySQL would ignore case there too, but the literal case
     * is the one WordPress depends on -- get_term_by('name', 'burrito') must find 'Burrito', and
     * get_user_by('email', 'Alice@Example.com') must find the account registered in lower case -- and
     * every column this touches is one more index that cannot be used.
     *
     * The literals are already masked when this runs, so a value that looks like a comparison cannot be
     * mistaken for one.
     */
    private static function ci_equality( string $pg, array &$res ): string {
        // From the WHERE clause onwards, and no earlier. An assignment is an equals sign too: applied to
        // the whole statement this turned "SET slug = 'taco'" into "SET lower(slug) = lower('taco')",
        // which PostgreSQL refuses, so the update silently did not happen and 58 of the term unit's tests
        // failed where 2 had. The pass is worth nothing in a SET list and everything after a WHERE.
        $at = self::top_level( $pg, 'WHERE' );
        if ( $at === false ) return $pg;
        $head = substr( $pg, 0, $at );
        $tail = substr( $pg, $at );
        $out = $head . preg_replace_callback(
            '/((?:"[\w$]+"|[A-Za-z_][\w$]*)(?:\s*\.\s*(?:"[\w$]+"|[A-Za-z_][\w$]*))?)\s*(=|<>|!=)\s*(\x27\d{3,}\x27)/',
            static function ( $m ) use ( &$res ) {
                $col = str_replace( [ '"', ' ' ], '', $m[1] );
                if ( ! self::is_text_column( $col ) ) return $m[0];
                $res['equality on a text column made case-insensitive, as MySQL compares it'] = 1;
                return 'lower(' . $m[1] . ') ' . $m[2] . ' lower(' . $m[3] . ')';
            }, $tail );
        // And an IN list, which is how WP_Term_Query asks for a term by name: t.name IN ('burrito').
        // Only when every element is a literal, because lower() of an expression list is a different
        // question and not one WordPress asks.
        return preg_replace_callback(
            '/((?:"[\\w$]+"|[A-Za-z_][\\w$]*)(?:\\s*\\.\\s*(?:"[\\w$]+"|[A-Za-z_][\\w$]*))?)\\s+(NOT\\s+)?IN\\s*\\(\\s*((?:\\x27\\d{3,}\\x27\\s*,\\s*)*\\x27\\d{3,}\\x27)\\s*\\)/i',
            static function ( $m ) use ( &$res ) {
                $col = str_replace( [ '"', ' ' ], '', $m[1] );
                if ( ! self::is_text_column( $col ) ) return $m[0];
                $vals = [];
                foreach ( explode( ',', $m[3] ) as $v ) $vals[] = 'lower(' . trim( $v ) . ')';
                $res['equality on a text column made case-insensitive, as MySQL compares it'] = 1;
                return 'lower(' . $m[1] . ') ' . ( $m[2] ?? '' ) . 'IN (' . implode( ', ', $vals ) . ')';
            }, $out );
    }

    /**
     * A text column compared to a number.
     *
     * WordPress declares comment_approved and post_status as text and compares them to numbers, which
     * MySQL coerces and PostgreSQL refuses with "operator does not exist: character varying = integer".
     *
     * The two kinds of comparison need opposite treatment and getting that backwards is worse than not
     * translating at all. For equality the number becomes a string, because the column holds the digits
     * and a value MySQL would coerce to zero, "spam" in comment_approved, must not stop the statement.
     * For an ordering comparison the string is read as a number instead, because quoting would compare
     * lexically and '9' >= '10' is true that way and false as arithmetic.
     *
     * That reading has to be the one MySQL does, which is the leading numeric prefix or zero when there is
     * none. A plain cast looked simpler and was wrong: WordPress compares option_value against a timeout
     * while the same column holds a transient's payload, and PostgreSQL evaluates the cast on rows the
     * other conditions would have excluded, so "invalid input syntax for numeric" stopped a statement
     * MySQL runs without complaint. substring with no capturing group returns the whole match, and
     * COALESCE supplies the zero.
     */
    private static function text_compared_to_number( string $pg, array &$res ): string {
        $col_re = '[A-Za-z_][\w$]*(?:\.[A-Za-z_][\w$]*)?|"[^"]+"(?:\."[^"]+")?';
        $num_re = '-?\d+(?:\.\d+)?';
        $out = preg_replace_callback(
            '/(' . $col_re . ')\s*(=|<>|!=|<=|>=|<|>)\s*(' . $num_re . ')(?![\w.])/',
            static function ( $m ) use ( &$res ) {
                $col = str_replace( '"', '', $m[1] );
                if ( ! self::is_text_column( $col ) ) return $m[0];
                if ( $m[2] === '=' || $m[2] === '<>' || $m[2] === '!=' ) {
                    $res['a text column compared to a number: the number is quoted'] = 1;
                    return $m[1] . ' ' . $m[2] . " '" . $m[3] . "'";
                }
                $res['a text column ordered against a number: read as MySQL reads it'] = 1;
                return 'COALESCE(substring(' . $m[1] . " from '^\\s*-?[0-9]+(?:\\.[0-9]+)?')::numeric, 0) "
                    . $m[2] . ' ' . $m[3];
            },
            $pg );
        return $out;
    }

    private static function numeric_empty( string $pg, array &$res ): string {
        if ( ! self::$schema || ! preg_match( "/''/", $pg ) ) return $pg;
        $tables = self::tables_of( $pg );
        $is_num = function ( string $col ) use ( $tables ) {
            $t = self::column_type( $col, $tables );
            return $t !== null && in_array( $t, self::NUMERIC_TYPES, true );
        };
        $hit = false;
        // INSERT INTO "t" (cols) VALUES (...), (...)
        if ( preg_match( '/^(\s*INSERT\s+INTO\s+"?[\w$]+"?\s*\()([^()]*)(\)\s*VALUES\s*)(.+)$/is', $pg, $m ) ) {
            $cols = array_map( fn( $c ) => trim( trim( $c ), '"' ), self::split_list( $m[2] ) );
            $tail = $m[4];
            $tail = preg_replace_callback( '/\(((?:[^()\']|\'(?:[^\']|\'\')*\')*)\)/', function ( $t ) use ( $cols, $is_num, &$hit ) {
                $vals = self::split_list( $t[1] );
                if ( count( $vals ) !== count( $cols ) ) return $t[0];
                foreach ( $vals as $k => $v ) {
                    if ( trim( $v ) === "''" && $is_num( $cols[ $k ] ) ) { $vals[ $k ] = ' 0'; $hit = true; }
                }
                return '(' . implode( ',', $vals ) . ')';
            }, $tail );
            if ( $hit ) { $res["the empty string written into a number: zero, as MySQL coerces it"] = 1; return $m[1] . $m[2] . $m[3] . $tail; }
            return $pg;
        }
        // UPDATE "t" SET "c" = '' , ...
        $pg2 = preg_replace_callback( '/("?[\w$]+"?)(\s*=\s*)\'\'/', function ( $m ) use ( $is_num, &$hit ) {
            if ( ! $is_num( trim( $m[1], '"' ) ) ) return $m[0];
            $hit = true; return $m[1] . $m[2] . '0';
        }, $pg );
        if ( $hit ) $res["the empty string written into a number: zero, as MySQL coerces it"] = 1;
        return $pg2;
    }


    /**
     * Arithmetic on a text column. WordPress sorts a meta value numerically by writing "meta_value + 0",
     * because MySQL coerces the text to a number. PostgreSQL has no such operator, so the column is cast,
     * with the empty string treated as null the way MySQL's coercion treats it as zero-ish.
     */
    private static function text_arithmetic( string $pg, array &$res ): string {
        if ( ! self::$schema || ! preg_match( '/[+\-*\/]/', $pg ) ) return $pg;
        $tables = self::tables_of( $pg );
        $col = '((?:"?[\w$]+"?\.)?"?[\w$]+"?)';
        $hit = false;
        $wrap = function ( string $c ) { return "NULLIF(" . $c . ", '')::numeric"; };
        $pg = preg_replace_callback( '/' . $col . '\s*([+\-*\/])\s*(-?\d+(?:\.\d+)?)/',
            function ( $m ) use ( $tables, &$hit, $wrap ) {
                if ( ! self::is_text_in( $m[1], $tables ) ) return $m[0];
                $hit = true; return $wrap( $m[1] ) . ' ' . $m[2] . ' ' . $m[3];
            }, $pg );
        $pg = preg_replace_callback( '/(-?\d+(?:\.\d+)?)\s*([+\-*\/])\s*' . $col . '/',
            function ( $m ) use ( $tables, &$hit, $wrap ) {
                if ( ! self::is_text_in( $m[3], $tables ) ) return $m[0];
                $hit = true; return $m[1] . ' ' . $m[2] . ' ' . $wrap( $m[3] );
            }, $pg );
        if ( $hit ) $res['arithmetic on a text column: cast to numeric, as MySQL coerces it'] = 1;
        return $pg;
    }

    /** Is this reference a text column, resolving a bare name against the statement's tables? */
    private static function is_text_in( string $ref, array $tables ): bool {
        $t = self::column_type( str_replace( '"', '', $ref ), $tables );
        return $t !== null && in_array( $t, [ 'text', 'character varying', 'character' ], true );
    }


    /**
     * A sort or grouping term that names an output alias. The alias kept the case the statement wrote, so
     * the reference to it must match: MySQL binds the name without regard to case, PostgreSQL does not.
     * Only a bare name is rewritten; a qualified reference names a column of a table, not an alias.
     */
    private static function alias_case( string $pg ): string {
        if ( ! self::$aliases ) return $pg;
        return preg_replace_callback( '/\b(ORDER\s+BY|GROUP\s+BY|HAVING)\b(.*?)(?=\bLIMIT\b|\bOFFSET\b|\bFOR\s+SHARE\b|\bFOR\s+UPDATE\b|$)/is',
            function ( $m ) {
                $tail = preg_replace_callback( '/(?<![.\w])"([^"]+)"(?![\w$."(])|(?<![."\w])([A-Za-z_][\w$]*)(?![\w$."(])/', function ( $w ) {
                    $bare = $w[1] !== '' ? $w[1] : ( $w[2] ?? '' );
                    $low = strtolower( $bare );
                    if ( preg_match( '/^(asc|desc|nulls|first|last|and|or|not|null|by|case|when|then|else|end|is|in)$/', $low ) ) return $w[0];
                    return isset( self::$aliases[ $low ] ) ? '"' . self::$aliases[ $low ] . '"' : $w[0];
                }, $m[2] );
                return $m[1] . $tail;
            }, $pg );
    }


    /**
     * A DISTINCT with no ORDER BY, returned in the order MySQL returns it: first seen first.
     *
     * get_available_post_mime_types() asks for SELECT DISTINCT post_mime_type with no ordering at all, and
     * core's test asserts the answer is ['image/jpeg', 'application/pdf'] -- the order the attachments
     * were uploaded. MySQL gives that because it reports each distinct value the first time it meets it
     * while scanning, and a scan in primary-key order is insertion order. PostgreSQL hash-aggregates and
     * answers in hash order, which is a correct answer to a question that did not ask.
     *
     * So the first-seen position is computed rather than hoped for: group by the selected columns, take
     * the smallest primary key in each group, and order by that. On an append-only table -- which every
     * WordPress table is -- the smallest key is the first row inserted, so this is MySQL's answer and not
     * an approximation of it.
     *
     * Only where every selected item is a plain column and the key is not among them, because then the
     * grouping returns exactly the rows the DISTINCT would and the ordering is the only thing added. A
     * DISTINCT carrying its own LIMIT is left alone: that is unordered on both engines and picking a
     * window of an unordered result is not a question with an answer.
     */
    private static function distinct_first_seen( string $pg, array &$res ): string {
        if ( ! preg_match( '/^(\s*)SELECT\s+DISTINCT\s+/i', $pg, $dm ) ) return $pg;
        foreach ( [ 'ORDER', 'GROUP', 'UNION', 'LIMIT', 'OFFSET', 'HAVING' ] as $kw ) {
            if ( self::top_level( $pg, $kw ) !== false ) return $pg;
        }
        $from = self::top_level( $pg, 'FROM' );
        if ( $from === false || $from <= strlen( $dm[0] ) ) return $pg;
        $list = substr( $pg, strlen( $dm[0] ), $from - strlen( $dm[0] ) );
        $rest = substr( $pg, $from );

        $cols = [];
        foreach ( self::split_commas( $list ) as $c ) {
            $c = trim( $c );
            if ( ! preg_match( '/^(?:("[^"]+"|[A-Za-z_][\w$]*)\s*\.\s*)?("[^"]+"|[A-Za-z_][\w$]*)$/', $c, $cm ) ) {
                return $pg;                              // an expression, or an alias: not this pass's business
            }
            $cols[] = [ 'ref' => $c, 'name' => strtolower( trim( $cm[2], '"' ) ) ];
        }
        if ( ! $cols ) return $pg;

        // The leading table and its key, the same way the tie-break finds them.
        if ( ! preg_match( '/\G\s*FROM\s+("?)([A-Za-z_][\w$]*)\1(?:\s+(?:AS\s+)?("?)([A-Za-z_][\w$]*)\3)?/iA', $pg, $tm, 0, $from ) ) return $pg;
        $table = strtolower( $tm[2] );
        $alias = isset( $tm[4] ) && $tm[4] !== '' ? strtolower( $tm[4] ) : $table;
        if ( preg_match( '/^(ON|USING|WHERE|ORDER|LIMIT|GROUP|HAVING|LEFT|RIGHT|INNER|CROSS|JOIN|UNION|OFFSET|FOR)$/i', $alias ) ) {
            $alias = $table;
        }
        $spec = self::$schema[ '@unique:' . $table ] ?? null;
        if ( ! $spec ) return $pg;
        $pk = trim( explode( '|', $spec )[0] );
        if ( $pk === '' || str_contains( $pk, ',' ) ) return $pg;
        foreach ( $cols as $c ) if ( $c['name'] === strtolower( $pk ) ) return $pg;   // already total

        $inner = implode( ', ', array_column( $cols, 'ref' ) );
        $outer = implode( ', ', array_map( static fn( $c ) => '"' . $c['name'] . '"', $cols ) );
        $res['a DISTINCT with no ORDER BY returned first-seen first, as MySQL returns it'] = 1;
        return $dm[1] . 'SELECT ' . $outer . ' FROM (SELECT ' . $inner
            . ', min("' . $alias . '"."' . strtolower( $pk ) . '") AS "bed_first" ' . $rest
            . ' GROUP BY ' . $inner . ') "bed_seen" ORDER BY "bed_first"';
    }

    /**
     * The tables a statement reads, with the name each is referred to by, in the order they appear.
     *
     * tables_of() cannot be used: it wants quoted names and WordPress writes bare ones. This reads the
     * FROM and the JOINs only, so a table named inside a subquery is not mistaken for one of them.
     */
    private static function from_tables( string $pg, int $from ): array {
        $end = strlen( $pg );
        foreach ( [ 'WHERE', 'GROUP', 'HAVING', 'ORDER', 'LIMIT', 'OFFSET', 'WINDOW', 'UNION' ] as $kw ) {
            $at = self::top_level( $pg, $kw, $from );
            if ( $at !== false && $at < $end ) $end = $at;
        }
        $section = substr( $pg, $from, $end - $from );
        $out = [];
        preg_match_all( '/\b(?:FROM|JOIN)\s+("?)([A-Za-z_][\w$]*)\1(?:\s+(?:AS\s+)?("?)([A-Za-z_][\w$]*)\3)?/i',
                        $section, $ms, PREG_SET_ORDER );
        foreach ( $ms as $m ) {
            $table = strtolower( $m[2] );
            $alias = isset( $m[4] ) && $m[4] !== '' ? strtolower( $m[4] ) : $table;
            if ( preg_match( '/^(ON|USING|WHERE|ORDER|LIMIT|GROUP|HAVING|LEFT|RIGHT|INNER|CROSS|JOIN|UNION|OFFSET|FOR|AS)$/i', $alias ) ) {
                $alias = $table;
            }
            $out[] = [ 'table' => $table, 'alias' => $alias ];
        }
        return $out;
    }

    /**
     * Drop a DISTINCT that a GROUP BY has already made redundant.
     *
     * WordPress writes both: get_terms() asks for SELECT DISTINCT over a grouped, aggregated query.
     * MySQL takes it. PostgreSQL takes it too, but then requires every ORDER BY expression to appear in
     * the select list, which the GROUP BY repair's min() wrappers do not -- so the two rules cannot both
     * be satisfied without nesting, and nesting is what broke.
     *
     * Where every grouping term appears in the select list, the grouped rows are already unique and the
     * DISTINCT asks for nothing. That is a proof, not a guess, and it is the case WordPress produces:
     * GROUP BY t.term_id with t.term_id selected. Anything else is left alone.
     */
    private static function distinct_with_group_by( string $pg, array &$res ): string {
        if ( ! preg_match( '/^(\s*SELECT\s+)DISTINCT\s+/i', $pg, $dm ) ) return $pg;
        $gb = self::top_level( $pg, 'GROUP' );
        if ( $gb === false ) return $pg;
        $gend = strlen( $pg );
        foreach ( [ 'HAVING', 'ORDER', 'LIMIT', 'OFFSET', 'WINDOW' ] as $kw ) {
            $at = self::top_level( $pg, $kw, $gb );
            if ( $at !== false && $at < $gend ) $gend = $at;
        }
        $terms = substr( $pg, $gb, $gend - $gb );
        if ( ! preg_match( '/^\s*GROUP\s+BY\s+/i', $terms, $gm ) ) return $pg;
        $select_end = self::top_level( $pg, 'FROM' );
        if ( $select_end === false || $select_end < strlen( $dm[0] ) ) return $pg;
        $list = substr( $pg, strlen( $dm[0] ), $select_end - strlen( $dm[0] ) );
        foreach ( self::split_commas( substr( $terms, strlen( $gm[0] ) ) ) as $g ) {
            $g = trim( $g );
            if ( $g === '' ) continue;
            // The grouping term has to appear in the select list as written, qualifier and all.
            if ( ! preg_match( '/(?<![\w$.])' . preg_quote( $g, '/' ) . '(?![\w$])/i', $list ) ) return $pg;
        }
        $res['DISTINCT dropped: the grouping already makes the rows unique'] = 1;
        return $dm[1] . substr( $pg, strlen( $dm[0] ) );
    }

    /**
     * A grouped query that selects a column the grouping does not name. MySQL returns the value from one
     * row of the group, chosen by nothing in particular; PostgreSQL refuses the query. The column is
     * aggregated with min(), which is one row of the group and is at least the same row for the same data.
     * Only a plain column is touched: an expression is left alone and reported if it fails.
     */
    private static function group_by_select( string $pg, array &$res ): string {
        if ( ! preg_match( '/^\s*SELECT\b/i', $pg ) ) return $pg;
        $gb  = self::top_level( $pg, 'GROUP BY' );
        $sel = self::top_level( $pg, 'SELECT' );
        $frm = $sel === false ? false : self::top_level( $pg, 'FROM', $sel + 6 );
        if ( $gb === false || $sel === false || $frm === false ) return $pg;
        $at = $sel + 6;
        $list = substr( $pg, $at, $frm - $at );
        $gend = strlen( $pg );
        foreach ( [ 'ORDER BY', 'LIMIT', 'HAVING', 'OFFSET' ] as $kw ) {
            $k = self::top_level( $pg, $kw, $gb + 8 );
            if ( $k !== false && $k < $gend ) $gend = $k;
        }
        $g = [ 1 => substr( $pg, $gb + 8, $gend - $gb - 8 ) ];
        // the grouping's terms exactly as written. A bare name is not matched against a qualified column
        // here: GROUP BY "ID" groups by the output alias ID, which covers the column that declares that
        // alias and no other column whose name happens to end in id.
        $terms = [];
        foreach ( explode( ',', $g[1] ) as $t ) {
            $t = strtolower( trim( $t ) );
            $terms[] = $t; $terms[] = trim( $t, '"' );
        }
        // A wildcard cannot be aggregated column by column, so one that the grouping does not cover ends
        // the repair. One it does cover is left alone: PostgreSQL allows every column of a table whose
        // primary key is in the GROUP BY, which is why "SELECT tt.term_id, t.* ... GROUP BY t.term_id"
        // needs only tt.term_id aggregating. Bailing on any wildcard at all meant this statement, which
        // WordPress uses to find shared terms, was never repaired.
        foreach ( self::split_list( $list ) as $it ) {
            if ( ! preg_match( '/^\s*(?:("?[\w$]+"?)\.)?\*\s*$/', trim( $it ), $wm ) ) continue;
            $qual = isset( $wm[1] ) ? strtolower( trim( $wm[1], '"' ) ) : '';
            if ( $qual === '' ) return $pg;                  // a bare * names no table to be grouped by
            $covered = false;
            foreach ( $terms as $t ) {
                if ( $t !== '' && str_starts_with( $t, $qual . '.' ) ) { $covered = true; break; }
            }
            if ( ! $covered ) return $pg;
        }
        $hit = false;
        $items = array_map( function ( $item ) use ( $terms, &$hit ) {
            $trim = trim( $item );
            if ( $trim === '' ) return $item;
            // the wildcard the grouping covers, left as it is
            if ( preg_match( '/^(?:"?[\w$]+"?\.)?\*$/', $trim ) ) return $item;
            // an item that already aggregates is one value for the group
            if ( preg_match( '/\b(COUNT|SUM|MIN|MAX|AVG|GROUP_CONCAT|STRING_AGG|ARRAY_AGG)\s*\(/i', $trim ) ) return $item;
            if ( ! preg_match( '/^((?:"?[\w$]+"?\.)?"?[\w$]+"?)(\s+AS\s+"?[\w$]+"?)?$/i', $trim, $mm ) ) {
                // an expression over ungrouped columns: MySQL evaluates it for one row of the group, so
                // aggregate the expression itself and keep whatever name the statement gave it
                if ( ! preg_match( '/^(.*?)(\s+AS\s+"?[\w$]+"?)\s*$/is', $trim, $em ) ) {
                    $hit = true; return ' min(' . $trim . ')';
                }
                $expr = trim( $em[1] );
                $low2 = strtolower( $expr );
                foreach ( $terms as $t ) if ( $t !== '' && $t === $low2 ) return $item;   // the grouping names it
                $hit = true;
                return ' min(' . $expr . ')' . $em[2];
            }
            $ref = $mm[1]; $alias = $mm[2] ?? '';
            $low = strtolower( $ref ); $bare = trim( $low, '"' );
            $tail = str_contains( $bare, '.' ) ? substr( $bare, strrpos( $bare, '.' ) + 1 ) : $bare;
            if ( in_array( $low, $terms, true ) || in_array( $bare, $terms, true ) ) return $item;
            if ( ! str_contains( $bare, '.' ) && in_array( $tail, $terms, true ) ) return $item;
            if ( $alias !== '' ) {                                  // the grouping may name the alias
                $an = strtolower( trim( preg_replace( '/^\s*AS\s+/i', '', $alias ) ) );
                if ( in_array( $an, $terms, true ) || in_array( trim( $an, '"' ), $terms, true ) ) return $item;
            }
            $hit = true;
            return ' min(' . $ref . ')' . ( $alias !== '' ? $alias : ' AS "' . trim( $tail, '"' ) . '"' );
        }, self::split_list( $list ) );
        // The ORDER BY needs the same treatment. PostgreSQL requires an ordering expression to be grouped
        // or aggregated just as it requires a selected one, and WordPress orders a meta query by the value
        // it joined in: GROUP BY wptests_posts.ID ORDER BY wptests_postmeta.meta_value. Rewriting only the
        // select list left those statements failing for the same reason they started with.
        $tail = substr( $pg, $at + strlen( $list ) );
        $ob = self::top_level( $tail, 'ORDER BY' );
        if ( $ob !== false ) {
            $oend = strlen( $tail );
            foreach ( [ 'LIMIT', 'OFFSET', 'FETCH' ] as $kw ) {
                $k = self::top_level( $tail, $kw, $ob + 8 );
                if ( $k !== false && $k < $oend ) $oend = $k;
            }
            // An alias the select list declares is legal in an ORDER BY and must be left alone.
            $declared = [];
            foreach ( $items as $it ) {
                if ( preg_match( '/\bAS\s+"?([\w$]+)"?\s*$/i', trim( $it ), $am ) ) $declared[] = strtolower( $am[1] );
            }
            $clause = substr( $tail, $ob + 8, $oend - $ob - 8 );
            $parts_ob = array_map( function ( $term ) use ( $terms, $declared, &$hit ) {
                $t = trim( $term );
                if ( $t === '' ) return $term;
                if ( ! preg_match( '/^((?:"?[\w$]+"?\.)?"?[\w$]+"?)(\s+(?:ASC|DESC))?$/i', $t, $om ) ) {
                    // An expression rather than a column: WordPress orders a meta query by
                    // CAST(meta_value AS ...), and PostgreSQL wants that grouped or aggregated too.
                    // MySQL computes it for one row of the group, so min of the whole expression says the
                    // same thing. One that already aggregates is one value for the group already.
                    if ( preg_match( '/\b(COUNT|SUM|MIN|MAX|AVG|STRING_AGG|ARRAY_AGG)\s*\(/i', $t ) ) return $term;
                    $dir2 = '';
                    if ( preg_match( '/^(.*?)(\s+(?:ASC|DESC))$/is', $t, $dm ) ) { $t = trim( $dm[1] ); $dir2 = $dm[2]; }
                    $ungrouped = false;
                    if ( preg_match_all( '/"?([\w$]+)"?\.\s*"?([\w$]+)"?/', $t, $cm, PREG_SET_ORDER ) ) {
                        foreach ( $cm as $one ) {
                            $q = strtolower( $one[1] . '.' . $one[2] );
                            if ( ! in_array( $q, $terms, true ) ) { $ungrouped = true; break; }
                        }
                    }
                    if ( ! $ungrouped ) return $term;
                    $hit = true;
                    return ' min(' . $t . ')' . $dir2;
                }
                $ref = $om[1]; $dir = $om[2] ?? '';
                $low = strtolower( $ref ); $bare = trim( $low, '"' );
                if ( in_array( $low, $terms, true ) || in_array( $bare, $terms, true ) ) return $term;
                if ( in_array( $bare, $declared, true ) ) return $term;
                if ( ! str_contains( $bare, '.' ) ) return $term;   // a bare name is an alias or a grouped name
                $hit = true;
                return ' min(' . $ref . ')' . $dir;
            // The clause is split on the commas that belong to it, not on the one inside
            // DECIMAL(10, 2): a naive split tore that type modifier in half and the wrapping then
            // produced "numeric (10), 2)".
            }, self::split_commas( $clause ) );
            // The space before whatever follows the clause belongs to the clause and was being trimmed
            // away with the direction keyword, which produced "DESCLIMIT".
            $tail = substr( $tail, 0, $ob + 8 ) . implode( ',', $parts_ob ) . ' ' . substr( $tail, $oend );
        }
        if ( ! $hit ) return $pg;
        $res['a selected column outside the GROUP BY: aggregated, as MySQL picks one row of the group'] = 1;
        return substr( $pg, 0, $at ) . implode( ',', $items ) . ' ' . $tail;
    }


    /**
     * Put the string literals aside, leaving a statement whose shape can be read with patterns. Each
     * literal becomes a literal of digits, so a rule that asks "is this operand a string" still sees one
     * and a rule that looks for a column, a number or an operator cannot see inside a value. The empty
     * string is left as it is, because one rule is about exactly that.
     * @return array{0:string,1:array<int,string>}
     */
    private static function mask_strings( string $sql ): array {
        $lits = []; $out = ''; $n = strlen( $sql ); $i = 0;
        while ( $i < $n ) {
            $c = $sql[ $i ];
            if ( $c !== "'" ) { $out .= $c; $i++; continue; }
            $j = $i + 1; $body = '';
            while ( $j < $n ) {
                if ( $sql[ $j ] === "'" ) {
                    if ( ( $sql[ $j + 1 ] ?? '' ) === "'" ) { $body .= "''"; $j += 2; continue; }
                    break;
                }
                $body .= $sql[ $j ]; $j++;
            }
            if ( $body === '' ) { $out .= "''"; $i = $j + 1; continue; }
            $k = count( $lits ); $lits[ $k ] = $body;
            $out .= "'" . str_pad( (string) $k, 3, '0', STR_PAD_LEFT ) . "'";
            $i = $j + 1;
        }
        return [ $out, $lits ];
    }

    /** Put the literals back where their stand-ins are. */
    private static function unmask_strings( string $sql, array $lits ): string {
        if ( ! $lits ) return $sql;
        return preg_replace_callback( "/'(\d{3,})'/", function ( $m ) use ( $lits ) {
            $k = (int) ltrim( $m[1], '0' ) ?: ( $m[1] === str_repeat( '0', strlen( $m[1] ) ) ? 0 : -1 );
            return array_key_exists( $k, $lits ) ? "'" . $lits[ $k ] . "'" : $m[0];
        }, $sql );
    }


    /** MySQL's information_schema.TABLES, as a plugin reads it: a table list with sizes and an engine. */
    private const IS_TABLES = [
        'table_catalog' => "current_database()", 'table_schema' => 'current_database()::text',   // MySQL's schema is its database
        'table_name' => 'c.relname::text', 'table_type' => "'BASE TABLE'", 'engine' => "'InnoDB'",
        'version' => '10', 'row_format' => "'Dynamic'",
        // PostgreSQL reports reltuples as -1 for a table it has never analysed, meaning "unknown". MySQL's
        // TABLE_ROWS is an estimate too but is never negative, and WordPress compares it against a
        // threshold: WP_Site_Health::should_suggest_persistent_object_cache() asks whether the row count
        // has passed 1,000, and -1 answered no for every table on a fresh database. Unknown becomes 0,
        // which is what MySQL reports for a table with nothing in it.
        'table_rows' => 'GREATEST(c.reltuples::bigint, 0)',
        'avg_row_length' => '0', 'data_length' => 'pg_table_size(c.oid)',
        'index_length' => 'pg_indexes_size(c.oid)', 'data_free' => '0',
        // The next identifier the table would hand out, which MySQL keeps in this column and WordPress
        // reads to find out what the next user's id will be before the user exists. PostgreSQL keeps it in
        // the sequence behind the identity column: last_value is NULL until the sequence is first used, and
        // then the next value is one past it. A table with no identity has no answer, as in MySQL.
        'auto_increment' => '(SELECT COALESCE(s.last_value + 1, s.start_value) FROM pg_sequences s '
            . 'JOIN pg_class sc ON sc.relname = s.sequencename AND sc.relnamespace = n.oid '
            . 'JOIN pg_depend d ON d.objid = sc.oid AND d.refobjid = c.oid '
            . "WHERE s.schemaname = n.nspname AND d.deptype IN ('a','i') LIMIT 1)",
        
        'table_collation' => "'utf8mb4_unicode_ci'", 'table_comment' => "''",
    ];

    /**
     * A query over MySQL's information_schema. WordPress and several plugins ask it how large their tables
     * are and whether a table exists; PostgreSQL has an information_schema of its own, but not these
     * columns. The table reference becomes a subquery over the catalogue that answers by MySQL's names.
     * The substitution happens after the emitter, because what it inserts is PostgreSQL and the lexer
     * reads MySQL: a double-quoted name is a string to MySQL, and `::` is two colons.
     */
    private static function information_schema( string $pg ): string {
        $cols = [];
        foreach ( self::IS_TABLES as $name => $expr ) $cols[] = $expr . ' AS "' . strtoupper( $name ) . '"';
        $sub = '(SELECT ' . implode( ', ', $cols )
             . ' FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace'
             // The session's temporary schema counts as well as the current one, as it does for the SHOW
             // answers. WordPress's test suite makes every table temporary, so a view filtered on
             // current_schema() alone reported nothing about any of them -- including the next
             // AUTO_INCREMENT value, which reads as NULL for a table that is not listed.
             . " WHERE c.relkind = 'r' AND n.nspname IN (current_schema(), "
             . "COALESCE((SELECT nspname FROM pg_namespace WHERE oid = pg_my_temp_schema()), ''))) AS t_is_tables";
        return preg_replace( '/"?information_schema"?\s*\.\s*"?tables"?/i', $sub, $pg );
    }


    /**
     * MySQL's date arithmetic. DATE_SUB(x, INTERVAL 7 DAY) is x minus seven days, and the interval is
     * written without quotes, which PostgreSQL does not accept. Both the function and the interval are
     * rewritten: the interval gets its quotes, and the function becomes the operator it stands for.
     */
    private static function date_arithmetic( string $pg, array &$res ): string {
        if ( ! preg_match( '/\b(interval|date_sub|date_add|adddate|subdate)\b/i', $pg ) ) return $pg;
        $units = 'microsecond|second|minute|hour|day|week|month|quarter|year';
        $hit = false;
        // INTERVAL 7 DAY -> interval '7 day'
        $pg = preg_replace_callback( "/\binterval\s+(\d+)\s+($units)s?\b/i", function ( $m ) use ( &$hit ) {
            $hit = true; return "interval '" . $m[1] . ' ' . strtolower( $m[2] ) . "'";
        }, $pg );
        // DATE_SUB(x, interval '..') -> (x - interval '..'), and the same for DATE_ADD
        for ( $pass = 0; $pass < 3; $pass++ ) {
            $before = $pg;
            $pg = preg_replace_callback(
                "/\b(date_sub|subdate|date_add|adddate)\s*\(\s*((?:[^()']|'[^']*'|\([^()]*\))+?)\s*,\s*(interval\s+'[^']*')\s*\)/i",
                function ( $m ) use ( &$hit ) {
                    $op = in_array( strtolower( $m[1] ), [ 'date_sub', 'subdate' ], true ) ? '-' : '+';
                    $hit = true; return '(' . trim( $m[2] ) . ' ' . $op . ' ' . $m[3] . ')';
                }, $pg );
            if ( $pg === $before ) break;
        }
        if ( $hit ) $res['date arithmetic: the interval quoted and the function made an operator'] = 1;
        return $pg;
    }


    /**
     * The offset of a keyword at the top level of a statement: outside every parenthesis and every string.
     * A lazy pattern is not enough. "EXTRACT(EPOCH FROM x)" contains the word FROM, and a rule that takes
     * the first one cuts the select list in half, which is how the GROUP BY repair once produced
     * min(EXTRACT(EPOCH) FROM ...). The literals are already masked when these rules run.
     * @return int|false
     */
    private static function top_level( string $sql, string $kw, int $start = 0 ) {
        $n = strlen( $sql ); $depth = 0; $q = false; $len = strlen( $kw );
        for ( $i = $start; $i < $n; $i++ ) {
            $c = $sql[ $i ];
            if ( $q ) { if ( $c === "'" ) $q = false; continue; }
            if ( $c === "'" ) { $q = true; continue; }
            if ( $c === '(' ) { $depth++; continue; }
            if ( $c === ')' ) { $depth--; continue; }
            if ( $depth !== 0 ) continue;
            if ( strcasecmp( substr( $sql, $i, $len ), $kw ) !== 0 ) continue;
            $before = $i === 0 ? ' ' : $sql[ $i - 1 ];
            $after = $sql[ $i + $len ] ?? ' ';
            if ( preg_match( '/[\w$]/', $before ) || preg_match( '/[\w$]/', $after ) ) continue;
            return $i;
        }
        return false;
    }

    /** Emit the token stream as PostgreSQL, applying the token-level rules. */
    private static function emit( array $toks, array &$res ): string {
        $parts = []; $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ]; $name = $t->get_name(); $val = $t->get_value();
            switch ( true ) {
                case $name === 'AS_SYMBOL' && isset( self::$col_alias_at[ $i ] ):
                    // the alias keeps the case the statement wrote, because the caller reads it back by name
                    $a = str_replace( '"', '""', $toks[ $i + 1 ]->get_value() );
                    $parts[] = 'AS "' . $a . '"'; $i++; break;
                case self::$is_tables_q && isset( self::IS_TABLES[ strtolower( (string) $val ) ] )
                      && ! ( ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'DOT_SYMBOL' ):
                    // a column of the information_schema view, which the subquery names in MySQL's case
                    $parts[] = '"' . strtoupper( $val ) . '"'; break;
                case $name === 'BACK_TICK_QUOTED_ID':
                    $parts[] = '"' . strtolower( str_replace( '"', '""', $val ) ) . '"'; break;
                case $name === 'SINGLE_QUOTED_TEXT':
                    // a zero date is a valid MySQL value and an error in PostgreSQL; rewrite it as the
                    // loader rewrites the stored data, so a comparison against it still matches
                    $v = str_replace( [ '0000-00-00 00:00:00', '0000-00-00' ], [ '0001-01-01 00:00:00', '0001-01-01' ], $val );
                    $parts[] = "'" . str_replace( "'", "''", $v ) . "'"; break;
                case $name === 'DOUBLE_QUOTED_TEXT':
                    $parts[] = "'" . str_replace( "'", "''", $val ) . "'"; break;   // MySQL double quotes are a string
                case $name === 'HEX_NUMBER':
                    // MySQL's X'..' is a binary string, and the columns it is compared against are bytea
                    // after the load. decode() gives bytea; a hex literal compared with text is residue.
                    $hex = strtolower( $val );
                    if ( str_starts_with( $hex, "x'" ) ) $hex = substr( $hex, 2, -1 );
                    elseif ( str_starts_with( $hex, '0x' ) ) $hex = substr( $hex, 2 );
                    if ( strlen( $hex ) % 2 ) $hex = '0' . $hex;
                    $parts[] = "decode('" . $hex . "', 'hex')"; break;
                case $name === 'LIKE_SYMBOL':
                    $parts[] = 'ILIKE'; break;
                case $name === 'SQL_CALC_FOUND_ROWS_SYMBOL':
                    break;                                                          // dropped
                case $name === 'WEEK_SYMBOL' && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // MySQL's WEEK takes an optional mode saying which day starts a week and whether the
                    // year's first partial week counts. PostgreSQL's EXTRACT(WEEK) is ISO-8601 only, which
                    // is MySQL's mode 3. Any other mode is answered with the ISO week and recorded, since
                    // the alternative is refusing a query WordPress uses for archive links.
                    [ $inner, $i ] = self::take_parens( $toks, $i + 1 );
                    $args = self::split_args( $inner );
                    if ( count( $args ) > 1 ) $res['WEEK with a mode: answered as the ISO week, which is mode 3'] = 1;
                    $parts[] = 'EXTRACT(WEEK FROM (' . self::emit( $args[0] ?? $inner, $res ) . ')::timestamp)::int'; break;
                case ( str_ends_with( $name, '_SYMBOL' ) || $name === 'IDENTIFIER' )
                      && ( strcasecmp( $val, 'WEEKDAY' ) === 0 || strcasecmp( $val, 'DAYOFWEEK' ) === 0 )
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // The two disagree about which day the week starts on, and so do MySQL's own two
                    // functions. PostgreSQL's DOW is 0 for Sunday. MySQL's WEEKDAY is 0 for Monday and its
                    // DAYOFWEEK is 1 for Sunday, so each needs its own arithmetic.
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $dow = 'EXTRACT(DOW FROM (' . self::emit( $inner, $res ) . ')::timestamp)::int';
                    $parts[] = strcasecmp( $val, 'WEEKDAY' ) === 0 ? '((' . $dow . ' + 6) % 7)' : '(' . $dow . ' + 1)';
                    $i = $j; break;
                case $name === 'DATE_FORMAT_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'DATE_FORMAT' ) === 0 ):
                    if ( ! ( $toks[ $i + 1 ] ?? null ) || $toks[ $i + 1 ]->get_name() !== 'OPEN_PAR_SYMBOL' ) {
                        $parts[] = $val; break;
                    }
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $args = self::split_args( $inner );
                    $fmt = count( $args ) > 1 ? self::emit( $args[1], $res ) : null;
                    $tmpl = $fmt !== null ? self::to_char_format( $fmt ) : null;
                    if ( $tmpl === null ) {
                        // A format assembled at runtime, or one with a specifier to_char cannot express.
                        // Left as it stands so the statement fails loudly rather than formatting a date wrong.
                        $res['DATE_FORMAT with a format this cannot express'] = 1;
                        $parts[] = $val; break;
                    }
                    $parts[] = 'to_char(' . self::emit( $args[0], $res ) . ', ' . $tmpl . ')';
                    $i = $j; break;
                case ( $name === 'IDENTIFIER' || $name === 'FIELD_SYMBOL' ) && strcasecmp( $val, 'FIELD' ) === 0
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // MySQL's FIELD gives the position of its first argument among the rest, which is how
                    // WordPress keeps a list of posts in the order it asked for them. PostgreSQL has
                    // array_position, which answers NULL where FIELD answers 0, and 0 sorts before
                    // everything in MySQL while NULL sorts after it in PostgreSQL. The COALESCE is what
                    // keeps an ORDER BY in the same order. Everything is compared as text, because FIELD
                    // compares a bigint column against integer literals and the array has to have one type.
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $args = self::split_args( $inner );
                    if ( count( $args ) < 2 ) { $parts[] = $val; break; }
                    $needle = self::emit( array_shift( $args ), $res );
                    $hay = [];
                    foreach ( $args as $a ) $hay[] = self::emit( $a, $res );
                    $parts[] = 'COALESCE(array_position(ARRAY[' . implode( ', ', $hay ) . ']::text[], ('
                        . $needle . ')::text), 0)';
                    $i = $j; break;
                case ( str_ends_with( $name, '_SYMBOL' ) || $name === 'IDENTIFIER' )
                      && in_array( strtoupper( $val ), [ 'ROUND', 'FLOOR', 'CEIL', 'CEILING', 'ABS', 'TRUNCATE' ], true )
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // A number held in a text column. MySQL coerces it for arithmetic and for these
                    // functions alike; PostgreSQL answers "function round(character varying, integer) does
                    // not exist". The same NULLIF cast the aggregates use is applied to the first
                    // argument, and the empty string becomes null rather than zero, which is what MySQL's
                    // coercion of an empty string amounts to in a sum.
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $args = self::split_args( $inner );
                    $fn = strtoupper( $val ) === 'TRUNCATE' ? 'trunc' : strtolower( $val );
                    $first = $args[0] ?? $inner;
                    $ref = self::column_ref( $first );
                    $head = self::emit( $first, $res );
                    if ( $ref !== null && self::is_text_column( $ref ) ) {
                        $head = 'NULLIF(' . $head . ", '')::numeric";
                        // The cast is to numeric, which rounds exactly. MySQL reads the string as a double
                        // first, so ROUND('12.345', 2) is 12.34 there and 12.35 here: the double nearest
                        // 12.345 is a shade below it. Only a value sitting exactly on the rounding digit
                        // differs, and the exact answer is the better one to give, but it is a difference
                        // and not a translation.
                        $res['ROUND or TRUNCATE over a text column: exact rather than through a double'] = 1;
                    }
                    $rest = [];
                    foreach ( array_slice( $args, 1 ) as $a ) $rest[] = self::emit( $a, $res );
                    $parts[] = $fn . '(' . $head . ( $rest ? ', ' . implode( ', ', $rest ) : '' ) . ')';
                    $i = $j; break;
                case ( str_ends_with( $name, '_SYMBOL' ) || $name === 'IDENTIFIER' )
                      && strcasecmp( $val, 'LAST_DAY' ) === 0
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // MySQL's last day of the month. PostgreSQL has no such function, and the month's end
                    // is the start of the next month less a day.
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $parts[] = "(date_trunc('month', (" . self::emit( $inner, $res )
                        . ")::timestamp) + interval '1 month' - interval '1 day')::date";
                    $i = $j; break;
                case $name === 'REGEXP_SYMBOL' || $name === 'RLIKE_SYMBOL':
                    // MySQL's REGEXP ignores case for a non-binary collation, so the case-insensitive
                    // operator is the honest translation. A NOT already emitted has to be taken back,
                    // because PostgreSQL spells the negation in the operator and not before the operand.
                    if ( $parts && strcasecmp( end( $parts ), 'NOT' ) === 0 ) { array_pop( $parts ); $parts[] = '!~*'; }
                    else $parts[] = '~*';
                    $res['REGEXP as ~*: the two dialects agree on ordinary patterns and not on all of them'] = 1;
                    break;
                case isset( self::EXTRACT_OF[ $name ] ) && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    [ $inner, $i ] = self::take_parens( $toks, $i + 1 );
                    // The source is cast. MySQL's YEAR and its relatives take a string as readily as a
                    // date, and WordPress hands them a text column often enough that PostgreSQL answered
                    // "function pg_catalog.extract(unknown, text) does not exist". A cast on a column that
                    // is already a timestamp costs nothing.
                    $parts[] = 'EXTRACT(' . self::EXTRACT_OF[ $name ] . ' FROM ('
                        . self::emit( $inner, $res ) . ')::timestamp)::int'; break;
                case ( $name === 'SUM_SYMBOL' || $name === 'AVG_SYMBOL' ) && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $ref = self::column_ref( $inner );
                    if ( $ref !== null && self::is_text_column( $ref ) ) {
                        // MySQL coerces a text column in an aggregate; PostgreSQL will not, so cast, treating
                        // the empty string as null the way MySQL's coercion treats it as zero-ish
                        $parts[] = strtoupper( $val ) . '(NULLIF(' . self::emit( $inner, $res ) . ", '')::numeric)";
                        $i = $j; break;
                    }
                    if ( $ref !== null && self::$schema ) {
                        $bare = str_contains( $ref, '.' ) ? substr( strtolower( $ref ), strrpos( strtolower( $ref ), '.' ) + 1 ) : strtolower( $ref );
                        if ( ! isset( self::$schema[ strtolower( $ref ) ] ) && ! isset( self::$schema[ $bare ] ) )
                            $res['aggregate over a column the schema does not name'] = 1;
                    }
                    $parts[] = strtoupper( $val ) . '(' . self::emit( $inner, $res ) . ')'; $i = $j; break;
                case $name === 'UNIX_TIMESTAMP_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'UNIX_TIMESTAMP' ) === 0 ):
                    // MySQL's seconds since the epoch, as an integer, with no argument meaning now
                    if ( ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL' ) {
                        [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                        $arg = $inner ? self::emit( $inner, $res ) : 'now()';
                        $parts[] = 'EXTRACT(EPOCH FROM ' . $arg . ')::bigint'; $i = $j; break;
                    }
                    $parts[] = 'EXTRACT(EPOCH FROM now())::bigint'; break;
                case ( $name === 'IDENTIFIER' || str_ends_with( $name, '_SYMBOL' ) )
                      && isset( self::funcs()[ strtoupper( $val ) ] )
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    [ $inner, $j ] = self::take_parens( $toks, $i + 1 );
                    $args = self::split_list( self::emit( $inner, $res ) );
                    $parts[] = ( self::funcs()[ strtoupper( $val ) ] )( array_map( 'trim', $args ) );
                    $res[ strtoupper( $val ) . ': translated to the PostgreSQL equivalent' ] = 1;
                    $i = $j; break;
                case $name === 'IFNULL_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'IFNULL' ) === 0 ):
                    $parts[] = 'COALESCE'; break;
                case ( $name === 'RAND_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'RAND' ) === 0 ) )
                      && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    // RAND takes an optional seed, which makes MySQL's sequence repeatable. PostgreSQL
                    // seeds with setseed() in a statement of its own and has no way to do it inside an
                    // expression, so the seed is dropped and recorded: an ORDER BY RAND(5) is still
                    // random, just not the same random twice.
                    [ $inner, $i ] = self::take_parens( $toks, $i + 1 );
                    if ( $inner ) $res['RAND with a seed: the order is random but not repeatable'] = 1;
                    $parts[] = 'random()'; break;
                case $name === 'RAND_SYMBOL':
                    $parts[] = 'random'; break;
                case $name === 'LIMIT_SYMBOL':
                    // LIMIT a, b  ->  LIMIT b OFFSET a
                    $a = $toks[ $i + 1 ] ?? null; $c = $toks[ $i + 2 ] ?? null; $b = $toks[ $i + 3 ] ?? null;
                    if ( $a && $c && $b && $a->get_name() === 'INT_NUMBER' && $c->get_name() === 'COMMA_SYMBOL' && $b->get_name() === 'INT_NUMBER' ) {
                        $parts[] = 'LIMIT ' . $b->get_value() . ' OFFSET ' . $a->get_value(); $i += 3;
                    } else { $parts[] = 'LIMIT'; }
                    break;
                case $name === 'JOIN_SYMBOL':
                    // MySQL accepts a JOIN with its condition in the WHERE clause; PostgreSQL requires ON,
                    // USING, or the word CROSS. The join is a cross join, and the WHERE still restricts it.
                    $stop = [ 'WHERE_SYMBOL', 'GROUP_SYMBOL', 'ORDER_SYMBOL', 'LIMIT_SYMBOL', 'HAVING_SYMBOL',
                              'UNION_SYMBOL', 'JOIN_SYMBOL', 'SEMICOLON_SYMBOL' ];
                    $has_cond = false; $depth = 0;
                    for ( $k = $i + 1; $k < $n; $k++ ) {
                        $nm = $toks[ $k ]->get_name();
                        if ( $nm === 'OPEN_PAR_SYMBOL' ) { $depth++; continue; }
                        if ( $nm === 'CLOSE_PAR_SYMBOL' ) { $depth--; continue; }
                        if ( $depth > 0 ) continue;           // a derived table has its own clauses
                        if ( $nm === 'ON_SYMBOL' || $nm === 'USING_SYMBOL' ) { $has_cond = true; break; }
                        if ( in_array( $nm, $stop, true ) ) break;
                    }
                    $prev = $parts ? strtoupper( trim( (string) end( $parts ) ) ) : '';
                    if ( $has_cond || in_array( $prev, [ 'LEFT', 'RIGHT', 'FULL', 'OUTER', 'NATURAL', 'CROSS' ], true ) ) {
                        $parts[] = 'JOIN'; break;       // an outer join without a condition is an error in both
                    }
                    if ( $prev === 'INNER' ) array_pop( $parts );
                    $parts[] = 'CROSS JOIN';
                    $res['JOIN without ON: emitted as CROSS JOIN, as MySQL reads it'] = 1;
                    break;
                case $name === 'LOCK_SYMBOL' && self::ahead( $toks, $i, [ 'IN_SYMBOL', 'SHARE_SYMBOL', 'MODE_SYMBOL' ] ):
                    $parts[] = 'FOR SHARE'; $i += 3; break;
                default:
                    $parts[] = $val;
            }
            // residue a stateless token stream cannot resolve
            if ( $name === 'FOUND_ROWS_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'FOUND_ROWS' ) === 0 ) )
                $res['FOUND_ROWS(): needs driver state, the count of the preceding SQL_CALC_FOUND_ROWS query'] = 1;
            if ( $name === 'IDENTIFIER' && strcasecmp( $val, 'information_schema' ) === 0 )
                $res['information_schema: needs the schema emulation of S2'] = 1;
        }
        return self::join_sql( $parts );
    }


    /** MySQL's column types, in the DDL a plugin runs itself, mapped to PostgreSQL's. */
    private const DDL_TYPES = [
        'tinyint' => 'smallint', 'smallint' => 'smallint', 'mediumint' => 'integer', 'int' => 'integer',
        'integer' => 'integer', 'bigint' => 'bigint', 'tinytext' => 'text', 'mediumtext' => 'text',
        'longtext' => 'text', 'text' => 'text', 'datetime' => 'timestamp', 'double' => 'double precision',
        'float' => 'real', 'tinyblob' => 'bytea', 'blob' => 'bytea', 'mediumblob' => 'bytea',
        'longblob' => 'bytea', 'binary' => 'bytea', 'varbinary' => 'bytea', 'json' => 'jsonb',
        'enum' => 'text', 'set' => 'text', 'year' => 'smallint', 'bit' => 'bit',
        // MySQL's spatial types are binary blobs with functions over them, and PostgreSQL has them only
        // with PostGIS, which is not in every build -- pg_available_extensions on this one lists pgcrypto
        // and nothing else. Mapped to bytea, which is what they are on the wire, so a CREATE TABLE
        // declaring one succeeds and the column round-trips. The declared name is recorded like every
        // other, so SHOW FULL COLUMNS reports "geometrycollection" and dbDelta leaves the column alone.
        //
        // The functions are a different matter and are not translated: a plugin doing real geometry needs
        // PostGIS and this makes its schema work, not its queries. Core's own use is the dbDelta test.
        'geometry' => 'bytea', 'geometrycollection' => 'bytea', 'geomcollection' => 'bytea',
        'point' => 'bytea', 'linestring' => 'bytea', 'polygon' => 'bytea',
        'multipoint' => 'bytea', 'multilinestring' => 'bytea', 'multipolygon' => 'bytea',
    ];

    /**
     * Translate the DDL a plugin runs for itself. A plugin creates and alters its own tables at runtime
     * through dbDelta or its own migrations, so the driver must carry the types, the identity column and
     * the inline keys. The index definitions are dropped and recorded: an index is performance, and
     * PostgreSQL wants it as a separate statement.
     */
    private static function ddl( string $pg, array &$res ): string {
        // TEMPORARY has to be allowed through here. WordPress's own test suite rewrites every CREATE
        // TABLE into a temporary one, and a plugin that rebuilds a lookup table does the same, so a gate
        // that matched only "CREATE TABLE" left the whole DDL pass unrun: bigint(20), auto_increment and
        // the inline keys all reached PostgreSQL as written and the statement failed. PostgreSQL spells
        // the keyword the same way, so only the gate was wrong.
        if ( ! preg_match( '/^\s*(CREATE\s+(?:TEMPORARY\s+|TEMP\s+)?TABLE|ALTER\s+TABLE)/i', $pg ) ) return $pg;
        // The declared MySQL type, recorded before the map below replaces it.
        //
        // MySQL's four TEXT types and four BLOB types all become one PostgreSQL type, which loses the
        // length MySQL enforces: tinytext holds 255 bytes and longtext four gigabytes, and both are
        // "text". WordPress needs that length. strip_invalid_text_for_column() reads it out of
        // SHOW FULL COLUMNS and raises WordPress's own error before the statement runs, which is how a
        // too-long comment author becomes a WP_Error rather than a database failure. Without the length
        // there is nothing to check, so the comment was written and MySQL's answer was the opposite.
        //
        // So the declared type is kept where it survives the request: a comment on the PostgreSQL column.
        // SHOW FULL COLUMNS reads it back, which means nothing else has to change and no dump has to be
        // re-taken. Only the types whose length PostgreSQL cannot hold are worth recording; varchar and
        // char keep theirs.
        $comments = self::type_comments( $pg );
        // SET and ENUM first, with their value lists, because the general pass below cannot see past its
        // own match to tell a type from the keyword. Both hold one of a set of strings, and text is the
        // closest PostgreSQL has without creating a type of its own.
        $pg = preg_replace_callback(
            '/\b(set|enum)\s*\((?:[^()\x27]|\x27(?:[^\x27]|\x27\x27)*\x27)*\)/i',
            static function ( $m ) use ( &$res ) {
                $res['a MySQL ' . strtolower( $m[1] ) . ' column became text'] = 1;
                return 'text';
            }, $pg );
        // types: name, optional width, optional unsigned/zerofill
        $pg = preg_replace_callback(
            '/\b(' . implode( '|', array_keys( self::DDL_TYPES ) ) . ')\b(?:\s*(\(\s*\d+\s*(?:,\s*\d+\s*)?\)))?((?:\s+(?:unsigned|zerofill))*)/i',
            function ( $m ) {
                $name = strtolower( $m[1] );
                // SET and ENUM are types only when a value list follows, SET('a','b'). A bare SET is the
                // keyword, and mapping it turned "ALTER COLUMN user_login SET DEFAULT ''" into
                // "ALTER COLUMN user_login text DEFAULT ''", which PostgreSQL read as a syntax error at
                // "text" and which this rule had been doing to every such statement.
                // A set or an enum with its value list was handled above, so anything left is the
                // keyword: ALTER COLUMN x SET DEFAULT, which mapping to text made a syntax error of.
                if ( $name === 'set' || $name === 'enum' ) return $m[0];
                $t = self::DDL_TYPES[ $name ];
                // a width means nothing in PostgreSQL except for the string types
                $keep = in_array( $t, [ 'text', 'bit' ], true ) && ! empty( $m[2] ) && $t === 'bit';
                return $t . ( $keep ? $m[2] : '' );
            }, $pg );
        $pg = preg_replace( '/\b(varchar|char|decimal|numeric)\b(?:\s*(\(\s*\d+\s*(?:,\s*\d+\s*)?\)))?((?:\s+(?:unsigned|zerofill))*)/i', '$1$2', $pg );
        $pg = self::not_null_defaults( $pg, $res );
        // the identity column
        if ( preg_match( '/\bAUTO_INCREMENT\b/i', $pg ) ) {
            $pg = preg_replace( '/\bAUTO_INCREMENT\b(?!\s*=)/i', 'GENERATED BY DEFAULT AS IDENTITY', $pg, 1 );
            $pg = preg_replace( '/\s*\bAUTO_INCREMENT\s*=\s*\d+/i', '', $pg );
            $pg = preg_replace( '/\s*\bAUTO_INCREMENT\b/i', '', $pg );
        }
        // ALTER TABLE t ADD [UNIQUE] KEY|INDEX n (cols): PostgreSQL makes an index with its own statement
        // The column list may carry a prefix length, KEY name (col(10)), which is a second pair of
        // parentheses. A pattern that allows none left the statement alone, and PostgreSQL then read
        // "ADD KEY key_1" as adding a column named KEY of type key_1. The same hole was in the inline
        // index rule and cost WordPress seven of its twelve tables.
        if ( preg_match( '/^\s*ALTER\s+TABLE\s+"?([\w$]+)"?\s+ADD\s+(UNIQUE\s+)?(?:KEY|INDEX)\s+(?:"?([\w$]+)"?\s*)?(\((?:[^()]|\([^()]*\))*\))\s*$/i', $pg, $m ) ) {
            $table = strtolower( $m[1] );
            $uniq = $m[2] ? 'UNIQUE ' : '';
            // A prefix length indexes the first n characters, which PostgreSQL does with an expression
            // index and not a column list. The whole column is indexed instead, which is a larger index
            // and the same answers.
            $cols = preg_replace( '/\s*\(\s*\d+\s*\)/', '', $m[4] );
            if ( $cols !== $m[4] ) $res['an index prefix length dropped: the whole column is indexed'] = 1;
            $name = $m[3] ? strtolower( $m[3] ) : substr( md5( $cols ), 0, 8 ) . '_idx';
            return implode( '; ', self::index_statements( $table, $name, $cols, $uniq !== '' ) );
        }
        // The table this DDL is about, needed by both inline-index passes below.
        $table = '';
        if ( preg_match( '/^\s*CREATE\s+(?:TEMPORARY\s+|TEMP\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?"?([\w$]+)"?/i', $pg, $tm0 ) ) {
            $table = strtolower( $tm0[1] );
        }
        // Inline keys: each becomes a statement of its own, PostgreSQL wanting them separately.
        //
        // The column list can carry a prefix length, which MySQL writes as a second pair of parentheses:
        // KEY meta_key (meta_key(191)). An expression that matches only a list without nested parentheses
        // leaves such a key in place, and PostgreSQL then reads KEY as a column of type meta_key. That is
        // why WordPress could create five of its twelve tables and no more: every core table with a
        // prefixed index failed, and so would any plugin that makes its table with one.
        $list = '\((?:[^()]|\([^()]*\))*\)';
        // A named inline UNIQUE KEY becomes a unique index of its own rather than a table constraint,
        // because a constraint takes PostgreSQL's name for it -- the table and the columns with _key on
        // the end -- and dbDelta looks for the name MySQL gave it. wptests_term_taxonomy's
        // term_id_taxonomy was added on every run for that reason. A unique index satisfies ON CONFLICT
        // the same way a constraint does, so nothing else changes.
        $pg = preg_replace_callback( '/,?\s*\bUNIQUE\s+(?:KEY|INDEX)\b(?:\s+"([^"]*)"|\s+(\w+))?\s*(' . $list . ')/i',
            // A prefix length has no meaning here either: the whole value is indexed.
            static function ( $m ) use ( $table, &$comments ) {
                $cols = preg_replace( '/\s*\(\s*\d+\s*\)/', '', $m[3] );
                $name = strtolower( ( $m[1] ?? '' ) !== '' ? $m[1] : ( $m[2] ?? '' ) );
                if ( $table === '' || $name === '' ) {
                    return ( str_starts_with( ltrim( $m[0] ), ',' ) ? ', ' : '' ) . 'UNIQUE ' . $cols;
                }
                $comments = array_merge( $comments, self::index_statements( $table, $name, $cols, true ) );
                return '';
            }, $pg );
        // Inline keys come out of the column list and go back as statements of their own, in the same
        // batch. They used to be dropped and nothing replaced them, so every table a plugin created
        // through this translator had no index but its primary key: slow, and dbDelta added them back on
        // every run because SHOW INDEX could not see them. Core's own dbDelta tests said so and the cost
        // was in the schema rather than in the tests.
        $before = $pg;
        $pg = preg_replace_callback(
            '/,\s*(FULLTEXT\s+|SPATIAL\s+)?(?:KEY|INDEX)\b(?:\s+"([^"]*)"|\s+(\w+))?\s*(' . $list . ')/i',
            static function ( $m ) use ( $table, &$comments, &$res ) {
                if ( $table === '' ) return '';
                $name = strtolower( $m[2] !== '' ? $m[2] : ( $m[3] ?? '' ) );
                $cols = preg_replace( '/\s*\(\s*\d+\s*\)/', '', $m[4] );
                if ( $cols !== $m[4] ) $res['an index prefix length dropped: the whole column is indexed'] = 1;
                // A FULLTEXT or SPATIAL index becomes an ordinary one, because PostgreSQL's full-text
                // search is a different thing with a different query language. The kind is still recorded:
                // dbDelta builds "FULLTEXT KEY `x` (`y`)" from the declared schema and compares it with
                // what SHOW INDEX returns, so an index that reports BTREE is an index it will add again.
                $kind = strtoupper( trim( (string) $m[1] ) );
                if ( $kind !== '' ) $res[ 'a ' . strtolower( $kind ) . ' index became an ordinary index' ] = 1;
                $comments = array_merge( $comments, self::index_statements( $table, $name, $cols, false, $kind ) );
                return '';
            }, $pg );
        if ( $pg !== $before ) $res['inline DDL indexes moved into statements of their own'] = 1;
        // table options
        $pg = preg_replace( '/\s*\b(ENGINE|DEFAULT\s+CHARSET|CHARACTER\s+SET|COLLATE|ROW_FORMAT)\s*=?\s*[\w$]+/i', '', $pg );
        if ( preg_match( '/\bON\s+UPDATE\s+CURRENT_TIMESTAMP\b/i', $pg ) ) {
            $pg = preg_replace( '/\s*\bON\s+UPDATE\s+CURRENT_TIMESTAMP(\s*\(\s*\))?/i', '', $pg );
            $res['ON UPDATE CURRENT_TIMESTAMP dropped: PostgreSQL needs a trigger'] = 1;
        }
        $pg = preg_replace( "/\bDEFAULT\s+'0000-00-00( 00:00:00)?'/i", "DEFAULT '0001-01-01$1'", $pg );
        return $comments ? $pg . '; ' . implode( '; ', $comments ) : $pg;
    }

    /**
     * The statements that make one index and record the name MySQL knows it by.
     *
     * The PostgreSQL name carries the table, because an index name is unique per schema in PostgreSQL and
     * per table in MySQL: two plugins each with a KEY post_id on their own table would otherwise collide
     * and the second CREATE INDEX IF NOT EXISTS would silently do nothing.
     *
     * That renaming has to be undone for the reader. dbDelta compares the index list it builds from the
     * declared schema against SHOW INDEX by name, so the MySQL name goes in a comment on the index and
     * SHOW INDEX reports it instead of PostgreSQL's.
     */
    private static function index_statements( string $table, string $name, string $cols, bool $unique = false,
                                              string $kind = '' ): array {
        $pgname = $table . '_' . ( $name !== '' ? $name : substr( md5( $cols ), 0, 8 ) . '_idx' );
        $out = [ 'CREATE ' . ( $unique ? 'UNIQUE ' : '' ) . 'INDEX IF NOT EXISTS "' . $pgname
                 . '" ON "' . $table . '" ' . $cols ];
        if ( $name !== '' || $kind !== '' ) {
            $out[] = 'COMMENT ON INDEX "' . $pgname . '" IS \'mysql:' . str_replace( "'", "''", $name )
                . ( $kind !== '' ? '|type:' . $kind : '' ) . '\'';
        }
        return $out;
    }

    /**
     * The COMMENT ON COLUMN statements that record each column's declared MySQL type.
     *
     * Only the TEXT and BLOB families, whose length is lost when they become one PostgreSQL type. The
     * statements are appended to the DDL separated by semicolons, which one pg_query call takes as a
     * batch; a failure in any of them fails the whole batch, so the table is never created with some of
     * its lengths recorded and not others.
     */
    private static function type_comments( string $pg ): array {
        $out = [];
        if ( preg_match( '/^\s*CREATE\s+(?:TEMPORARY\s+|TEMP\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?"?([\w$]+)"?\s*\((.*)\)[^)]*$/is', $pg, $m ) ) {
            $table = strtolower( $m[1] );
            foreach ( self::split_commas( $m[2] ) as $def ) {
                $c = self::column_declaration( $def );
                if ( $c ) $out[] = self::type_comment( $table, $c[0], $c[1] );
            }
            return $out;
        }
        // The ALTER forms a plugin uses to change its own table after the fact.
        if ( preg_match( '/^\s*ALTER\s+TABLE\s+"?([\w$]+)"?\s+(?:ADD\s+(?:COLUMN\s+)?|MODIFY\s+(?:COLUMN\s+)?|CHANGE\s+(?:COLUMN\s+)?"?[A-Za-z_][\w$]*"?\s+)(.*)$/is', $pg, $m ) ) {
            $c = self::column_declaration( $m[2] );
            if ( $c ) $out[] = self::type_comment( strtolower( $m[1] ), $c[0], $c[1] );
        }
        return $out;
    }

    /**
     * One column definition read as [ declared name, declared type ], or null when it is not one.
     *
     * The type is written the way MySQL writes it back: lower case, the display width kept and its spaces
     * removed, the unsigned and zerofill attributes following one space. decimal(10, 2) is reported by
     * MySQL as decimal(10,2), and dbDelta compares the string.
     *
     * An index definition is not a column. The check is on an unquoted leading keyword, because a column
     * may legitimately be called "key" and a quoted name is therefore always a column.
     */
    private static function column_declaration( string $def ): ?array {
        if ( preg_match( '/^\s*(?:PRIMARY\s+KEY|UNIQUE(?:\s+(?:KEY|INDEX))?|KEY|INDEX|FULLTEXT|SPATIAL|CONSTRAINT|FOREIGN\s+KEY|CHECK)\b/i', $def ) ) {
            return null;
        }
        if ( ! preg_match( '/^\s*(?:"([^"]+)"|([A-Za-z_][\w$]*))\s+([A-Za-z]+)\s*(\([^()]*\))?((?:\s+(?:unsigned|zerofill))*)/i', $def, $c ) ) {
            return null;
        }
        $name = $c[1] !== '' ? $c[1] : $c[2];
        $type = strtolower( $c[3] );
        if ( ! empty( $c[4] ) ) $type .= preg_replace( '/\s+/', '', $c[4] );
        if ( ! empty( $c[5] ) ) $type .= ' ' . strtolower( trim( preg_replace( '/\s+/', ' ', $c[5] ) ) );
        return [ $name, $type ];
    }

    /**
     * What a column was declared as, kept where PostgreSQL's own catalogue cannot say it.
     *
     * Two things are recorded and both are read back by SHOW FULL COLUMNS and SHOW INDEX. The type,
     * because PostgreSQL answers "bigint" where MySQL answers "bigint(20) unsigned" and "character
     * varying(255)" where MySQL answers "varchar(255)", and because its four TEXT types collapse into one
     * and take their length with them. The name, because PostgreSQL folds an unquoted identifier to lower
     * case and WordPress declares "ID".
     *
     * dbDelta is why this matters beyond a length check. It compares the schema a caller declares against
     * SHOW FULL COLUMNS and SHOW INDEX as text, and alters the table on any difference -- so a plugin
     * whose tables read back in PostgreSQL's spelling has its schema rewritten every time dbDelta runs.
     */
    private static function type_comment( string $table, string $col, string $type ): string {
        return 'COMMENT ON COLUMN "' . $table . '"."' . strtolower( $col ) . '" IS '
            . "'mysql:" . str_replace( "'", "''", $type ) . '|name:' . str_replace( "'", "''", $col ) . "'";
    }

    /**
     * MySQL coerces the branches of a CASE to one type; PostgreSQL requires them to match already. Where a
     * branch returns text and another a number, the numbers become text, which is the coercion MySQL would
     * have applied. A nested CASE is recorded rather than guessed at.
     */
    private static function case_types( string $pg, array &$res ): string {
        if ( ! preg_match( '/\bCASE\b/i', $pg ) ) return $pg;
        $tables = self::tables_of( $pg );
        return preg_replace_callback( '/\bCASE\b(.*?)\bEND\b/is', function ( $m ) use ( &$res, $tables ) {
            $body = $m[1];
            if ( preg_match( '/\bCASE\b/i', $body ) ) { $res['nested CASE: branch types not reconciled'] = 1; return $m[0]; }
            if ( ! preg_match_all( '/\b(?:THEN|ELSE)\s+("(?:[^"]*)"|\'(?:[^\']*)\'|-?\d+(?:\.\d+)?)/i', $body, $ops, PREG_SET_ORDER ) ) return $m[0];
            $kinds = [];
            foreach ( $ops as $o ) {
                $v = $o[1];
                if ( $v[0] === "'" ) { $kinds['text'] = 1; continue; }
                if ( $v[0] !== '"' ) { $kinds['number'] = 1; continue; }
                $t = self::column_type( $v, $tables );
                if ( $t === null ) { $kinds['unknown'] = 1; }
                elseif ( in_array( $t, [ 'text', 'character varying', 'character' ], true ) ) { $kinds['text'] = 1; }
                elseif ( $t === 'bytea' ) { $kinds['bytea'] = 1; }
                else { $kinds['number'] = 1; }
            }
            unset( $kinds['unknown'] );
            if ( count( $kinds ) < 2 ) return $m[0];
            // MySQL coerces the branches to a string; do that explicitly, and encode bytes the way MySQL
            // shows them rather than the way PostgreSQL casts them
            $res['CASE branches of mixed type: reconciled as text, as MySQL coerces them'] = 1;
            $body = preg_replace_callback( '/\b(THEN|ELSE)(\s+)("(?:[^"]*)"|-?\d+(?:\.\d+)?)/i', function ( $b ) use ( $tables ) {
                $v = $b[3];
                if ( $v[0] !== '"' ) return $b[1] . $b[2] . "'" . $v . "'";
                $t = self::column_type( $v, $tables );
                if ( $t === 'bytea' ) return $b[1] . $b[2] . "encode(" . $v . ", 'hex')";
                if ( $t !== null && ! in_array( $t, [ 'text', 'character varying', 'character' ], true ) ) return $b[1] . $b[2] . $v . '::text';
                return $b[1] . $b[2] . $v;
            }, $body );
            return 'CASE' . $body . 'END';
        }, $pg );
    }

    private static function ahead( array $toks, int $i, array $names ): bool {
        foreach ( $names as $k => $want ) { $t = $toks[ $i + 1 + $k ] ?? null; if ( ! $t || $t->get_name() !== $want ) return false; }
        return true;
    }
    /** Collect the tokens inside a balanced paren group starting at $i (an OPEN_PAR); returns [inner, index of CLOSE_PAR]. */
    private static function take_parens( array $toks, int $i ): array {
        $depth = 0; $inner = []; $n = count( $toks );
        for ( $j = $i; $j < $n; $j++ ) {
            $nm = $toks[ $j ]->get_name();
            if ( $nm === 'OPEN_PAR_SYMBOL' ) { $depth++; if ( $depth === 1 ) continue; }
            if ( $nm === 'CLOSE_PAR_SYMBOL' ) { $depth--; if ( $depth === 0 ) return [ $inner, $j ]; }
            $inner[] = $toks[ $j ];
        }
        return [ $inner, $n - 1 ];
    }
    /** The arguments of a call, split on the commas that belong to it rather than to a nested call. */
    private static function split_args( array $toks ): array {
        $out = []; $cur = []; $depth = 0;
        foreach ( $toks as $t ) {
            $nm = $t->get_name();
            if ( $nm === 'OPEN_PAR_SYMBOL' ) $depth++;
            if ( $nm === 'CLOSE_PAR_SYMBOL' ) $depth--;
            if ( $nm === 'COMMA_SYMBOL' && $depth === 0 ) { $out[] = $cur; $cur = []; continue; }
            $cur[] = $t;
        }
        if ( $cur ) $out[] = $cur;
        return $out;
    }

    /**
     * A MySQL date format as a to_char template, or null when it cannot be one.
     *
     * The format has to be a literal: one built at runtime cannot be rewritten here, and guessing would
     * put a wrongly formatted date into a page with nothing to show that it happened. An unknown specifier
     * returns null for the same reason.
     */
    private static function to_char_format( string $literal ): ?string {
        $t = trim( $literal );
        if ( strlen( $t ) < 2 || $t[0] !== "'" || substr( $t, -1 ) !== "'" ) return null;
        $fmt = str_replace( "''", "'", substr( $t, 1, -1 ) );
        $out = '';
        for ( $i = 0; $i < strlen( $fmt ); $i++ ) {
            if ( $fmt[ $i ] !== '%' ) { $out .= $fmt[ $i ]; continue; }
            $spec = substr( $fmt, $i, 2 );
            if ( ! isset( self::DATE_FORMAT_OF[ $spec ] ) ) return null;
            $out .= self::DATE_FORMAT_OF[ $spec ];
            $i++;
        }
        return "'" . str_replace( "'", "''", $out ) . "'";
    }

    /** Join emitted pieces with spacing that keeps SQL valid and readable. */
    private static function join_sql( array $parts ): string {
        $s = ''; $noSpaceBefore = [ ',', ')', '.', ';' ]; $noSpaceAfter = [ '(', '.' ];
        $prev = '';
        foreach ( $parts as $p ) {
            if ( $p === '' ) continue;
            if ( $s !== '' && ! in_array( $p, $noSpaceBefore, true ) && ! in_array( $prev, $noSpaceAfter, true ) ) $s .= ' ';
            $s .= $p; $prev = $p;
        }
        return $s;
    }


    /**
     * MySQL's INSERT ... ON DUPLICATE KEY UPDATE becomes PostgreSQL's INSERT ... ON CONFLICT (key) DO UPDATE,
     * and VALUES(col) in the update list becomes EXCLUDED.col. The conflict target is the table's primary key
     * from the schema dump; without it the statement cannot be translated and is reported.
     */
    /**
     * MySQL's REPLACE INTO, as the upsert PostgreSQL has.
     *
     * REPLACE deletes any row whose unique key the new row would collide with and inserts the new one.
     * PostgreSQL has no such statement, so this was left untranslated and failed: $wpdb->replace()
     * returned false and whatever the caller wanted written was not.
     *
     * The rewrite is into ON DUPLICATE KEY UPDATE, which the pass below then turns into ON CONFLICT DO
     * UPDATE. One difference survives and is worth stating rather than hiding: REPLACE deletes the old
     * row, so a column the statement does not mention reverts to its default, where DO UPDATE leaves it
     * as it was. $wpdb->replace() supplies every column it knows about and a plugin's REPLACE usually
     * writes a whole row, so the two agree in the cases WordPress produces, but they are not the same
     * statement.
     */
    private static function replace_into( string $pg, array &$res ): string {
        if ( ! preg_match( '/^(\s*)REPLACE(\s+INTO\s+"?[a-z0-9_]+"?\s*\(([^)]*)\))/i', $pg, $m ) ) return $pg;
        if ( preg_match( '/\bON\s+DUPLICATE\s+KEY\b/i', $pg ) ) return $pg;
        $cols = [];
        foreach ( explode( ',', $m[3] ) as $c ) {
            $c = trim( trim( $c ), '" `' );
            if ( $c !== '' ) $cols[] = '"' . strtolower( $c ) . '" = VALUES("' . strtolower( $c ) . '")';
        }
        if ( ! $cols ) return $pg;
        $res['REPLACE INTO -> an upsert; a column it does not name keeps its value rather than its default'] = 1;
        return $m[1] . 'INSERT' . substr( $pg, strlen( $m[1] ) + strlen( 'REPLACE' ) )
            . ' ON DUPLICATE KEY UPDATE ' . implode( ', ', $cols );
    }

    private static function upsert( string $pg, array $toks, array &$res ): string {
        if ( ! preg_match( '/^(.*?)\s+ON\s+DUPLICATE\s+KEY\s+UPDATE\s+(.*)$/is', $pg, $m ) ) return $pg;
        $head = $m[1]; $set = $m[2];
        if ( ! preg_match( '/^\s*INSERT\s+(?:IGNORE\s+)?INTO\s+"?([a-z0-9_]+)"?/i', $head, $tm ) ) {
            $res['ON DUPLICATE KEY on an unrecognised target'] = 1; return $pg;
        }
        // the columns the insert supplies, from its column list
        $insertCols = [];
        if ( preg_match( '/^\s*INSERT\s+(?:IGNORE\s+)?INTO\s+"?[a-z0-9_]+"?\s*\(([^)]*)\)/i', $head, $cm ) ) {
            foreach ( explode( ',', $cm[1] ) as $c ) $insertCols[] = strtolower( trim( trim( $c ), '" ' ) );
        }
        $target = self::conflict_target( $tm[1], $insertCols );
        if ( $target === null ) { $res['ON DUPLICATE KEY without a known conflict target'] = 1; return $pg; }
        $set = preg_replace( '/\bVALUES\s*\(\s*("?[a-z0-9_]+"?)\s*\)/i', 'EXCLUDED.$1', $set );
        $res['ON DUPLICATE KEY -> ON CONFLICT'] = 1;
        return $head . ' ON CONFLICT (' . $target . ') DO UPDATE SET ' . $set;
    }

    /** The bare column name of each comma-separated select-list item: the last identifier in the item. */
    private static function bare_columns( array $selectList ): array {
        $out = []; $cur = null; $depth = 0;
        foreach ( $selectList as $t ) {
            $nm = $t->get_name();
            if ( $nm === 'OPEN_PAR_SYMBOL' ) $depth++;
            elseif ( $nm === 'CLOSE_PAR_SYMBOL' ) $depth--;
            elseif ( $depth === 0 && $nm === 'COMMA_SYMBOL' ) { if ( $cur !== null ) $out[] = $cur; $cur = null; continue; }
            if ( in_array( $nm, [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID' ], true ) ) $cur = strtolower( $t->get_value() );
        }
        if ( $cur !== null ) $out[] = $cur;
        return $out;
    }
    /**
     * PostgreSQL requires every ORDER BY expression of a SELECT DISTINCT to appear in the select list.
     * Where MySQL sorted by a column outside the list, wrap: the inner query keeps DISTINCT and adds the
     * sort columns, the outer selects the original list and sorts.
     */
    private static function wrap_distinct_order_by( string $pg, array $toks, array &$res ): string {
        // Not when the statement groups. The wrap puts the sort expression in an inner select list and
        // moves the ORDER BY outside, and the GROUP BY repair that runs later reads only the outermost
        // SELECT -- so the inner one kept its ungrouped columns and PostgreSQL refused the whole thing:
        // "column tt.term_taxonomy_id must appear in the GROUP BY clause". One statement failing that way
        // made wp_get_object_terms return nothing and took two of the term unit's tests with it.
        //
        // A grouped query needs no wrap anyway. distinct_with_group_by() drops the DISTINCT where the
        // grouping already proves the rows unique, and group_by_order() aggregates the sort expression in
        // place, which is what the wrap was for.
        if ( self::top_level( $pg, 'GROUP' ) !== false ) return $pg;
        $names = array_map( fn( $t ) => $t->get_name(), $toks );
        if ( ( $names[0] ?? '' ) !== 'SELECT_SYMBOL' ) return $pg;
        $hasDistinct = ( $names[1] ?? '' ) === 'DISTINCT_SYMBOL';
        if ( ! $hasDistinct ) return $pg;
        // find top-level FROM and ORDER BY
        $depth = 0; $from = -1; $order = -1;
        for ( $i = 0; $i < count( $toks ); $i++ ) {
            $nm = $names[ $i ];
            if ( $nm === 'OPEN_PAR_SYMBOL' ) $depth++;
            elseif ( $nm === 'CLOSE_PAR_SYMBOL' ) $depth--;
            elseif ( $depth === 0 && $nm === 'FROM_SYMBOL' && $from < 0 ) $from = $i;
            elseif ( $depth === 0 && $nm === 'ORDER_SYMBOL' && $order < 0 ) $order = $i;
        }
        if ( $from < 0 || $order < 0 ) return $pg;
        $selectList = array_slice( $toks, 2, $from - 2 );
        $body       = array_slice( $toks, $from, $order - $from );
        $orderPart  = array_slice( $toks, $order );          // ORDER BY ... [LIMIT ...]
        // the sort expressions, up to a LIMIT
        $sortToks = []; foreach ( array_slice( $orderPart, 2 ) as $t ) { if ( $t->get_name() === 'LIMIT_SYMBOL' ) break; $sortToks[] = $t; }
        $limitToks = []; $seen = false; foreach ( $orderPart as $t ) { if ( $t->get_name() === 'LIMIT_SYMBOL' ) $seen = true; if ( $seen ) $limitToks[] = $t; }
        // sort columns already in the select list? compare the bare identifier names
        $listIds = []; foreach ( $selectList as $t ) if ( in_array( $t->get_name(), [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID' ], true ) ) $listIds[] = strtolower( $t->get_value() );
        $sortIds = []; foreach ( $sortToks as $t ) if ( in_array( $t->get_name(), [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID' ], true ) ) $sortIds[] = strtolower( $t->get_value() );
        $missing = array_values( array_diff( $sortIds, $listIds ) );
        if ( ! $missing ) return $pg;
        $res['DISTINCT with ORDER BY outside the list: wrapped'] = 1;
        // split the sort into its expressions and their directions: the expressions join the inner select
        // list, the directions stay in the outer ORDER BY, or ASC leaks into the select list
        $sortExprToks = []; $dirs = []; $item = []; $depth = 0;
        $flush = function () use ( &$sortExprToks, &$item ) { if ( $item ) { $sortExprToks[] = $item; $item = []; } };
        foreach ( $sortToks as $t ) {
            $nm = $t->get_name();
            if ( $nm === 'OPEN_PAR_SYMBOL' ) $depth++;
            elseif ( $nm === 'CLOSE_PAR_SYMBOL' ) $depth--;
            if ( $depth === 0 && $nm === 'COMMA_SYMBOL' ) { $flush(); continue; }
            if ( $depth === 0 && in_array( $nm, [ 'ASC_SYMBOL', 'DESC_SYMBOL' ], true ) ) { $dirs[ count( $sortExprToks ) ] = strtoupper( $t->get_value() ); continue; }
            $item[] = $t;
        }
        $flush();
        // each sort expression gets a name of its own in the subquery, because an expression has no column
        // name to refer to from outside: "meta_value + 0" is not a column called meta_value
        $innerAdds = implode( ', ', array_map(
            fn( $k, $it ) => self::emit( $it, $res ) . ' AS "bed_sort_' . $k . '"',
            array_keys( $sortExprToks ), $sortExprToks ) );
        $inner = 'SELECT DISTINCT ' . self::emit( $selectList, $res ) . ', ' . $innerAdds . ' ' . self::emit( $body, $res );
        // the subquery exposes its columns unqualified, so the outer list must drop the table qualifiers:
        // SELECT t.term_id ... becomes SELECT term_id FROM ( ... ) s
        $outerList = implode( ', ', array_map( fn( $c ) => '"' . $c . '"', self::bare_columns( $selectList ) ) );
        // the outer sort refers to the inner column by its bare name
        $sortCols = []; foreach ( array_keys( $sortExprToks ) as $k ) {
            $sortCols[] = '"bed_sort_' . $k . '"' . ( isset( $dirs[ $k ] ) ? ' ' . $dirs[ $k ] : '' );
        }
        $outerSort = implode( ', ', $sortCols );
        $tail = $limitToks ? ' ' . self::emit( $limitToks, $res ) : '';
        return 'SELECT ' . $outerList . ' FROM (' . $inner . ') s ORDER BY ' . $outerSort . $tail;
    }
}

