<?php
// E3: parse each statement shape on stdin (one per line) with the WordPress SQLite driver's MySQL lexer and
// parser (the parser the design proposes to reuse). Prints "ok\t<shape>" or "FAIL\t<shape>" per line and a
// summary on stderr. Usage: php parse-check.php /path/to/sqlite-database-integration < shapes.txt
$root = $argv[1] . '/wp-includes/database';
foreach ( [ 'parser/class-wp-parser-token.php', 'parser/class-wp-parser-grammar.php', 'parser/class-wp-parser-node.php', 'parser/class-wp-parser.php',
            'mysql/class-wp-mysql-token.php', 'mysql/class-wp-mysql-lexer.php', 'mysql/class-wp-mysql-parser.php' ] as $f ) {
    require_once "$root/$f";
}
$grammar = new WP_Parser_Grammar( require "$root/mysql/mysql-grammar.php" );
$ok = $fail = 0; $t = hrtime( true );
while ( ( $line = fgets( STDIN ) ) !== false ) {
    $sql = rtrim( $line, "\r\n" );
    if ( $sql === '' ) continue;
    try {
        $lexer  = new WP_MySQL_Lexer( $sql, 80038 );
        $tokens = $lexer->remaining_tokens();
        $parser = new WP_MySQL_Parser( $grammar, $tokens );
        $ast    = $parser->parse();
        if ( $ast === null ) { $fail++; echo "FAIL\t$sql\n"; } else { $ok++; echo "ok\t$sql\n"; }
    } catch ( Throwable $e ) { $fail++; echo "FAIL\t$sql\t" . get_class( $e ) . ': ' . $e->getMessage() . "\n"; }
}
$ms = ( hrtime( true ) - $t ) / 1e6;
fprintf( STDERR, "parsed %d ok, %d failed, %.1f%% ok, %.2f ms per shape\n", $ok, $fail, 100 * $ok / max( 1, $ok + $fail ), $ms / max( 1, $ok + $fail ) );
