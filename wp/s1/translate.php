<?php
/**
 * S1: the driver's core. MySQL to PostgreSQL, driven by WordPress's own MySQL lexer rather than by regular
 * expressions, so detection is sound: an identifier is an identifier because the lexer said so, not because
 * a pattern matched inside a string literal.
 *
 * Token-level rules, each verified against data in driver increment 1:
 *   backticked identifier  -> "lowercased"        (MySQL folds identifier case, PostgreSQL does not)
 *   LIKE                   -> ILIKE               (MySQL's default collation is case-insensitive)
 *   YEAR/MONTH/DAY/HOUR(x) -> EXTRACT(... FROM x)::int
 *   IFNULL                 -> COALESCE
 *   RAND()                 -> random()
 *   LIMIT a, b             -> LIMIT b OFFSET a
 *   SQL_CALC_FOUND_ROWS    -> dropped
 *   LOCK IN SHARE MODE     -> FOR SHARE
 * Structural rule:
 *   SELECT DISTINCT <list> ... ORDER BY <cols>, where a sort column is not in the list, is wrapped as
 *   SELECT <list> FROM (SELECT DISTINCT <list>, <cols> ...) s ORDER BY <cols>, because PostgreSQL requires
 *   the sort expressions to appear in a DISTINCT select list and MySQL does not.
 *
 * Not done here, and reported instead: casts that need the column's type (SUM over a text column, a text
 * column compared to an integer) and a GROUP BY that is not on a key. Both need the schema, which the
 * driver will carry; until then they are counted so the residue is known.
 *
 * Usage: translate.php <sqlite-di-root> [--report]   reads one statement per line on stdin.
 */
$root = $argv[1] . '/wp-includes/database';
foreach ([ 'parser/class-wp-parser-token.php','parser/class-wp-parser-grammar.php','parser/class-wp-parser-node.php','parser/class-wp-parser.php',
           'mysql/class-wp-mysql-token.php','mysql/class-wp-mysql-lexer.php','mysql/class-wp-mysql-parser.php' ] as $f) require_once "$root/$f";

class Bed_PG_Translator {
    public static $residue = [];     // reason => count
    public static $schema = [];      // "table.column" or "column" => PostgreSQL data type, for the casts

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
    private const EXTRACT_OF = [ 'YEAR_SYMBOL' => 'YEAR', 'MONTH_SYMBOL' => 'MONTH', 'DAY_SYMBOL' => 'DAY',
                                 'DAYOFMONTH_SYMBOL' => 'DAY', 'HOUR_SYMBOL' => 'HOUR', 'MINUTE_SYMBOL' => 'MINUTE' ];

    /** @return array{0:string,1:array} the PostgreSQL statement and the residue reasons found */
    public static function translate( string $sql ): array {
        $lx = new WP_MySQL_Lexer( $sql, 80038 );
        $toks = [];
        foreach ( $lx->remaining_tokens() as $t ) { if ( $t->get_name() !== 'EOF' ) $toks[] = $t; }
        $res = [];
        $out = self::emit( $toks, $res );
        $out = self::wrap_distinct_order_by( $out, $toks, $res );
        return [ $out, $res ];
    }

    /** Emit the token stream as PostgreSQL, applying the token-level rules. */
    private static function emit( array $toks, array &$res ): string {
        $parts = []; $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ]; $name = $t->get_name(); $val = $t->get_value();
            switch ( true ) {
                case $name === 'BACK_TICK_QUOTED_ID':
                    $parts[] = '"' . strtolower( str_replace( '"', '""', $val ) ) . '"'; break;
                case $name === 'SINGLE_QUOTED_TEXT':
                    // a zero date is a valid MySQL value and an error in PostgreSQL; rewrite it as the
                    // loader rewrites the stored data, so a comparison against it still matches
                    $v = str_replace( [ '0000-00-00 00:00:00', '0000-00-00' ], [ '0001-01-01 00:00:00', '0001-01-01' ], $val );
                    $parts[] = "'" . str_replace( "'", "''", $v ) . "'"; break;
                case $name === 'DOUBLE_QUOTED_TEXT':
                    $parts[] = "'" . str_replace( "'", "''", $val ) . "'"; break;   // MySQL double quotes are a string
                case $name === 'LIKE_SYMBOL':
                    $parts[] = 'ILIKE'; break;
                case $name === 'SQL_CALC_FOUND_ROWS_SYMBOL':
                    break;                                                          // dropped
                case isset( self::EXTRACT_OF[ $name ] ) && ( $toks[ $i + 1 ] ?? null ) && $toks[ $i + 1 ]->get_name() === 'OPEN_PAR_SYMBOL':
                    [ $inner, $i ] = self::take_parens( $toks, $i + 1 );
                    $parts[] = 'EXTRACT(' . self::EXTRACT_OF[ $name ] . ' FROM ' . self::emit( $inner, $res ) . ')::int'; break;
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
                case $name === 'IFNULL_SYMBOL' || ( $name === 'IDENTIFIER' && strcasecmp( $val, 'IFNULL' ) === 0 ):
                    $parts[] = 'COALESCE'; break;
                case $name === 'RAND_SYMBOL':
                    $parts[] = 'random'; break;
                case $name === 'LIMIT_SYMBOL':
                    // LIMIT a, b  ->  LIMIT b OFFSET a
                    $a = $toks[ $i + 1 ] ?? null; $c = $toks[ $i + 2 ] ?? null; $b = $toks[ $i + 3 ] ?? null;
                    if ( $a && $c && $b && $a->get_name() === 'INT_NUMBER' && $c->get_name() === 'COMMA_SYMBOL' && $b->get_name() === 'INT_NUMBER' ) {
                        $parts[] = 'LIMIT ' . $b->get_value() . ' OFFSET ' . $a->get_value(); $i += 3;
                    } else { $parts[] = 'LIMIT'; }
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
        $innerAdds = implode( ', ', array_map( fn( $it ) => self::emit( $it, $res ), $sortExprToks ) );
        $inner = 'SELECT DISTINCT ' . self::emit( $selectList, $res ) . ', ' . $innerAdds . ' ' . self::emit( $body, $res );
        // the subquery exposes its columns unqualified, so the outer list must drop the table qualifiers:
        // SELECT t.term_id ... becomes SELECT term_id FROM ( ... ) s
        $outerList = implode( ', ', array_map( fn( $c ) => '"' . $c . '"', self::bare_columns( $selectList ) ) );
        // the outer sort refers to the inner column by its bare name
        $sortCols = []; foreach ( $sortExprToks as $k => $it ) {
            $last = null; foreach ( $it as $t ) if ( in_array( $t->get_name(), [ 'IDENTIFIER', 'BACK_TICK_QUOTED_ID' ], true ) ) $last = strtolower( $t->get_value() );
            if ( $last !== null ) $sortCols[] = '"' . $last . '"' . ( isset( $dirs[ $k ] ) ? ' ' . $dirs[ $k ] : '' );
        }
        $outerSort = implode( ', ', $sortCols );
        $tail = $limitToks ? ' ' . self::emit( $limitToks, $res ) : '';
        return 'SELECT ' . $outerList . ' FROM (' . $inner . ') s ORDER BY ' . $outerSort . $tail;
    }
}

// CLI: one statement per line on stdin
$report = in_array( '--report', $argv, true );
foreach ( $argv as $k => $a ) if ( $a === '--schema' && isset( $argv[ $k + 1 ] ) ) {
    $j = json_decode( (string) file_get_contents( $argv[ $k + 1 ] ), true );
    if ( is_array( $j ) ) Bed_PG_Translator::$schema = $j;
}
$resall = [];
while ( ( $line = fgets( STDIN ) ) !== false ) {
    $sql = rtrim( $line, "\r\n" ); if ( $sql === '' ) continue;
    try {
        [ $pg, $res ] = Bed_PG_Translator::translate( $sql );
        foreach ( $res as $k => $v ) $resall[ $k ] = ( $resall[ $k ] ?? 0 ) + 1;
        echo $report ? '' : $pg . "\n";
    } catch ( Throwable $e ) {
        $resall[ 'translator error: ' . get_class( $e ) ] = ( $resall[ 'translator error: ' . get_class( $e ) ] ?? 0 ) + 1;
        if ( ! $report ) echo "-- UNTRANSLATED: $sql\n";
    }
}
if ( $report ) { foreach ( $resall as $k => $v ) fprintf( STDERR, "%6d  %s\n", $v, $k ); }
