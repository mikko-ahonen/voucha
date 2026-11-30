<?php
// A psql stand-in over PHP's pgsql extension (the embedded PostgreSQL ships no psql). Runs each statement given
// as arguments, or read from stdin separated by blank lines when no arguments, and prints rows tab-separated.
// Usage: php pgsql.php [-d dbname] "SQL" ["SQL" ...]
$db = 'wordpress'; $args = array_slice( $argv, 1 );
if ( ( $args[0] ?? '' ) === '-d' ) { $db = $args[1]; $args = array_slice( $args, 2 ); }
$c = pg_connect( "host=127.0.0.1 port=5433 dbname=$db user=postgres" ) or exit( 1 );
$stmts = $args ?: array_filter( array_map( 'trim', preg_split( '/\n\s*\n/', stream_get_contents( STDIN ) ) ) );
$rc = 0;
foreach ( $stmts as $sql ) {
    $r = @pg_query( $c, $sql );
    if ( $r === false ) { fwrite( STDERR, "ERROR: " . pg_last_error( $c ) . "\n  in: " . substr( $sql, 0, 200 ) . "\n" ); $rc = 1; continue; }
    while ( $row = pg_fetch_row( $r ) ) echo implode( "\t", array_map( fn( $v ) => $v ?? 'NULL', $row ) ), "\n";
}
exit( $rc );
