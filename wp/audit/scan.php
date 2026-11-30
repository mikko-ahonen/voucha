<?php
/**
 * The audit's eyes. PHP reads the plugins with its own tokeniser, so a question about code is asked of
 * code and a question about SQL is asked of the strings that hold it.
 *
 * Grepping the source cannot tell the difference. The first version of this audit reported a MySQL
 * HANDLER statement in two plugins, and the match was the English word "handler" in a comment. The same
 * mistake, made in the translator this morning, corrupted a row. So: code constructs are looked for in
 * the token stream with comments and strings skipped, and SQL constructs are looked for only inside
 * string literals, because that is where SQL lives.
 *
 * Usage: scan.php <wp-content> > findings.json
 */

$CODE = [
    // a sequence of tokens, matched against the stream: [token or literal, ...]
    'wpdb connection handle'       => [ [ T_OBJECT_OPERATOR, '->' ], [ T_STRING, 'dbh' ] ],
    'mysqli called directly'       => [ [ T_STRING, '/^mysqli_(real_)?(query|connect|multi_query|prepare)$/' ], [ '(', '(' ] ],
    'its own mysqli connection'    => [ [ T_NEW, 'new' ], [ T_STRING, 'mysqli' ] ],
    'the removed mysql extension'  => [ [ T_STRING, '/^mysql_(query|connect|pconnect)$/' ], [ '(', '(' ] ],
    'its own PDO connection'       => [ [ T_NEW, 'new' ], [ T_STRING, 'PDO' ] ],
];

$SQL = [
    'full-text MATCH AGAINST' => '/\bMATCH\s*\([^)]{1,200}\)\s*AGAINST\b/i',
    'HANDLER'                 => '/\bHANDLER\s+`?\w+`?\s+(OPEN|READ)\b/i',
    'LOCK TABLES'             => '/\bLOCK\s+TABLES\b/i',
    'GROUP_CONCAT'            => '/\bGROUP_CONCAT\s*\(/i',
    'FIND_IN_SET'             => '/\bFIND_IN_SET\s*\(/i',
    'INSERT IGNORE'           => '/\bINSERT\s+IGNORE\b/i',
    'REGEXP'                  => '/\b(?:REGEXP|RLIKE)\s+/i',
    'STRAIGHT_JOIN'           => '/\bSTRAIGHT_JOIN\b/i',
    'AES_ENCRYPT'             => '/\bAES_ENCRYPT\s*\(/i',
    'SQL_CALC_FOUND_ROWS'     => '/\bSQL_CALC_FOUND_ROWS\b/i',
    'stored procedure call'   => '/\bCALL\s+`?\w+`?\s*\(/i',
];

/** Does the token stream hold this sequence, ignoring whitespace, comments and strings? */
function code_hit( array $toks, array $seq ): bool {
    $n = count( $toks ); $want = count( $seq );
    for ( $i = 0; $i < $n; $i++ ) {
        $k = 0; $j = $i;
        while ( $j < $n && $k < $want ) {
            $t = $toks[ $j ];
            if ( is_array( $t ) && in_array( $t[0], [ T_WHITESPACE, T_COMMENT, T_DOC_COMMENT ], true ) ) { $j++; continue; }
            [ $type, $text ] = $seq[ $k ];
            $ok = false;
            if ( is_array( $t ) ) {
                if ( $t[0] === $type ) {
                    $ok = ( $text[0] === '/' ) ? (bool) preg_match( $text, $t[1] ) : ( strcasecmp( $t[1], $text ) === 0 );
                }
            } else {
                $ok = ( $t === $text );
            }
            if ( ! $ok ) break;
            $k++; $j++;
        }
        if ( $k === $want ) return true;
    }
    return false;
}

/** Every string literal in the file, one at a time, because SQL lives in strings and so does prose. */
function strings_of( array $toks ): array {
    $out = [];
    foreach ( $toks as $t ) {
        if ( is_array( $t ) && in_array( $t[0], [ T_CONSTANT_ENCAPSED_STRING, T_ENCAPSED_AND_WHITESPACE ], true ) ) {
            $out[] = $t[1];
        }
    }
    return $out;
}

$root = rtrim( $argv[1], '/' );
$findings = [];
$files = 0; $failed = 0;
foreach ( [ 'plugins' => '', 'themes' => 'theme:' ] as $sub => $prefix ) {
    $dir = "$root/$sub";
    if ( ! is_dir( $dir ) ) continue;
    foreach ( scandir( $dir ) as $name ) {
        if ( $name[0] === '.' || ! is_dir( "$dir/$name" ) ) continue;
        $who = $prefix . $name;
        $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$name", FilesystemIterator::SKIP_DOTS ) );
        foreach ( $it as $f ) {
            if ( $f->getExtension() !== 'php' ) continue;
            $files++;
            $src = @file_get_contents( $f->getPathname() );
            if ( $src === false ) { $failed++; continue; }
            try { $toks = @token_get_all( $src ); } catch ( Throwable $e ) { $failed++; continue; }
            if ( ! $toks ) { $failed++; continue; }
            $rel = substr( $f->getPathname(), strlen( "$dir/$name/" ) );
            foreach ( $CODE as $label => $seq ) {
                if ( code_hit( $toks, $seq ) ) $findings[ $who ]['code'][ $label ][] = $rel;
            }
            // A string is not SQL because it is a string. Guzzle's host validator holds the sentence
            // "because a handler can read that spelling as an IPv4", which satisfies a pattern for the
            // MySQL HANDLER statement and means nothing. So a construct counts only in a string that also
            // looks like a statement. Even this is a guess, which is why the static phase proposes
            // questions and the capture answers them.
            foreach ( strings_of( $toks ) as $lit ) {
                if ( ! preg_match( '/\b(SELECT|INSERT|UPDATE|DELETE|REPLACE|FROM|WHERE|JOIN|CREATE\s+TABLE|ALTER\s+TABLE)\b/i', $lit ) ) continue;
                foreach ( $SQL as $label => $re ) {
                    if ( preg_match( $re, $lit ) ) $findings[ $who ]['sql'][ $label ][] = $rel;
                }
            }
        }
    }
}
fwrite( STDERR, sprintf( "%d PHP files tokenised, %d unreadable\n", $files, $failed ) );
echo json_encode( [ 'files' => $files, 'unreadable' => $failed, 'findings' => $findings ] );
