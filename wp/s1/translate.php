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

require_once __DIR__ . '/class-bed-pg-translator.php';

// CLI: one statement per line on stdin
$report = in_array( '--report', $argv, true );
Bed_PG_Translator::$tiebreak = in_array( '--tiebreak', $argv, true ) || (bool) getenv( 'BED_PG_TIEBREAK' );
Bed_PG_Translator::$ci_equality = in_array( '--ci', $argv, true ) || (bool) getenv( 'BED_PG_CI' );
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
