<?php
/**
 * What breaks when the PHP under this site is raised. That is the question January forces: PHP 8.2's
 * security fixes end on 1 January 2027 and 53 percent of reporting sites are at or below it, so the owner
 * is told to move and the consultant has to say what that costs before touching anything.
 *
 * Read with the tokeniser, so a name in a comment or a message is not a finding. Three severities:
 *   error       the code will not run on the target: the function or syntax is gone
 *   deprecated  it runs and warns, and a later PHP removes it
 *   header      the plugin itself says which PHP it needs
 *
 * Usage: phpcompat.php <wp-content> [target version, default 8.4]
 */
$target = $argv[2] ?? '8.4';

// removed: [function => the version that removed it]
$REMOVED = [
    'create_function' => '8.0', 'each' => '8.0', 'money_format' => '8.0', 'ereg' => '7.0',
    'eregi' => '7.0', 'ereg_replace' => '7.0', 'split' => '7.0', 'spliti' => '7.0',
    'mysql_query' => '7.0', 'mysql_connect' => '7.0', 'mysql_fetch_array' => '7.0',
    'mysql_real_escape_string' => '7.0', 'get_magic_quotes_gpc' => '8.0',
    'restore_include_path' => '8.0', 'image2wbmp' => '8.0', 'read_exif_data' => '8.0',
    'hebrevc' => '8.0', 'convert_cyr_string' => '8.0', 'is_real' => '8.0',
    'fgetss' => '8.0', 'zend_logo_guid' => '8.0', 'utf8_encode' => '9.0', 'utf8_decode' => '9.0',
];
// deprecated: [function => the version that deprecated it]
$DEPRECATED = [
    'strftime' => '8.1', 'gmstrftime' => '8.1', 'date_sunrise' => '8.1', 'date_sunset' => '8.1',
    'strptime' => '8.1', 'mhash' => '8.1', 'mhash_count' => '8.1', 'mhash_get_block_size' => '8.1',
    'key_exists' => '8.4', 'utf8_encode' => '8.2', 'utf8_decode' => '8.2',
    'assert_options' => '8.3', 'mysqli_ping' => '8.4', 'mysqli_kill' => '8.4',
    'session_set_save_handler' => '8.4', 'strtolower_with_locale' => '8.2',
];
$DEPRECATED_CONST = [ 'FILTER_SANITIZE_STRING' => '8.1', 'E_STRICT' => '8.4', 'MHASH_MD5' => '8.1' ];

/** Is this call guarded, so a PHP without the function never reaches it? The standard idiom. */
function guarded( array $toks, int $at, string $name ): bool {
    // look back a little for function_exists('name') or a defined()/method_exists test naming it
    for ( $k = max( 0, $at - 120 ); $k < $at; $k++ ) {
        $t = $toks[ $k ];
        if ( ! is_array( $t ) || $t[0] !== T_CONSTANT_ENCAPSED_STRING ) continue;
        if ( strcasecmp( trim( $t[1], "'\"" ), $name ) !== 0 ) continue;
        for ( $j = max( 0, $k - 6 ); $j < $k; $j++ ) {
            if ( is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_STRING &&
                 in_array( strtolower( $toks[ $j ][1] ), [ 'function_exists', 'method_exists', 'is_callable', 'defined' ], true ) ) {
                return true;
            }
        }
    }
    return false;
}

/** Does this version matter for a move to the target? A removal in a PHP later than the target does not. */
function applies( string $version, string $target ): bool {
    return version_compare( $version, $target, '<=' );
}

$hits = [];           // participant => label => [files]
$headers = [];        // participant => the Requires PHP it declares
$files = 0;

function bump( &$hits, $who, $label, $file ) {
    if ( ! isset( $hits[ $who ][ $label ] ) || count( $hits[ $who ][ $label ] ) < 6 ) $hits[ $who ][ $label ][] = $file;
}

foreach ( [ 'plugins' => '', 'themes' => 'theme:' ] as $sub => $prefix ) {
    $dir = "{$argv[1]}/$sub";
    if ( ! is_dir( $dir ) ) continue;
    foreach ( scandir( $dir ) as $name ) {
        if ( $name[0] === '.' || ! is_dir( "$dir/$name" ) ) continue;
        $who = $prefix . $name;
        $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$name", FilesystemIterator::SKIP_DOTS ) );
        foreach ( $it as $f ) {
            if ( $f->getExtension() !== 'php' ) continue;
            $files++;
            $src = @file_get_contents( $f->getPathname() );
            if ( $src === false ) continue;
            $rel = substr( $f->getPathname(), strlen( "$dir/$name/" ) );
            if ( ! isset( $headers[ $who ] ) && preg_match( '/^[\s*#]*Requires PHP:\s*([0-9.]+)/mi', substr( $src, 0, 8192 ), $m ) ) {
                $headers[ $who ] = $m[1];
            }
            $toks = @token_get_all( $src );
            if ( ! $toks ) continue;
            $n = count( $toks );
            for ( $i = 0; $i < $n; $i++ ) {
                $t = $toks[ $i ];
                if ( ! is_array( $t ) ) continue;
                // a call: name followed by (, not preceded by -> :: or function
                if ( $t[0] === T_STRING ) {
                    $low = strtolower( $t[1] );
                    $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
                    $k = $i - 1; while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
                    $qualified = $k >= 0 && is_array( $toks[ $k ] ) &&
                        in_array( $toks[ $k ][0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION, T_NULLSAFE_OBJECT_OPERATOR ], true );
                    if ( $j < $n && $toks[ $j ] === '(' && ! $qualified ) {
                        $g = guarded( $toks, $i, $t[1] ) ? ', behind a guard' : '';
                        if ( isset( $REMOVED[ $low ] ) && applies( $REMOVED[ $low ], $target ) )
                            bump( $hits, $who, "removed in PHP {$REMOVED[$low]}: $low()$g", $rel );
                        if ( isset( $DEPRECATED[ $low ] ) && applies( $DEPRECATED[ $low ], $target ) )
                            bump( $hits, $who, "deprecated in PHP {$DEPRECATED[$low]}: $low()$g", $rel );
                    }
                    if ( isset( $DEPRECATED_CONST[ $t[1] ] ) && ! $qualified && applies( $DEPRECATED_CONST[ $t[1] ], $target ) )
                        bump( $hits, $who, "deprecated in PHP {$DEPRECATED_CONST[$t[1]]}: {$t[1]}", $rel );
                }
                // ${var} inside a string, deprecated in 8.2
                if ( $t[0] === T_DOLLAR_OPEN_CURLY_BRACES && applies( '8.2', $target ) )
                    bump( $hits, $who, 'deprecated in PHP 8.2: ${var} interpolation', $rel );
                // $s{0} string offset, removed in 8.0
                if ( $t[0] === T_VARIABLE ) {
                    $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
                    if ( $j < $n && $toks[ $j ] === '{' ) {
                        $k = $j + 1;
                        if ( $k < $n && is_array( $toks[ $k ] ) && in_array( $toks[ $k ][0], [ T_LNUMBER, T_VARIABLE ], true ) ) {
                            $e = $k + 1;
                            if ( $e < $n && $toks[ $e ] === '}' ) bump( $hits, $who, 'removed in PHP 8.0: $s{0} string offset', $rel );
                        }
                    }
                }
                // an implicitly nullable parameter, deprecated in 8.4: a class type, a name, = null
                if ( $t[0] === T_FUNCTION ) {
                    $depth = 0;
                    for ( $j = $i + 1; $j < $n && $j < $i + 400; $j++ ) {
                        if ( $toks[ $j ] === '(' ) { $depth++; continue; }
                        if ( $toks[ $j ] === ')' ) { if ( --$depth === 0 ) break; continue; }
                        if ( $depth !== 1 ) continue;
                        if ( ! is_array( $toks[ $j ] ) || $toks[ $j ][0] !== T_STRING ) continue;
                        if ( in_array( strtolower( $toks[ $j ][1] ), [ 'mixed', 'null' ], true ) ) continue;
                        // a type, then a variable, then = null, with no leading ?
                        $p = $j - 1; while ( $p > $i && is_array( $toks[ $p ] ) && $toks[ $p ][0] === T_WHITESPACE ) $p--;
                        if ( $toks[ $p ] === '?' ) continue;
                        $q = $j + 1; while ( $q < $n && is_array( $toks[ $q ] ) && $toks[ $q ][0] === T_WHITESPACE ) $q++;
                        if ( ! ( is_array( $toks[ $q ] ) && $toks[ $q ][0] === T_VARIABLE ) ) continue;
                        $r = $q + 1; while ( $r < $n && is_array( $toks[ $r ] ) && $toks[ $r ][0] === T_WHITESPACE ) $r++;
                        if ( $toks[ $r ] !== '=' ) continue;
                        $u = $r + 1; while ( $u < $n && is_array( $toks[ $u ] ) && $toks[ $u ][0] === T_WHITESPACE ) $u++;
                        if ( is_array( $toks[ $u ] ) && $toks[ $u ][0] === T_STRING && strtolower( $toks[ $u ][1] ) === 'null' ) {
                            if ( applies( '8.4', $target ) )
                                bump( $hits, $who, 'deprecated in PHP 8.4: an implicitly nullable parameter', $rel );
                            break;
                        }
                    }
                }
            }
        }
    }
}
echo json_encode( [ 'target' => $target, 'files' => $files, 'hits' => $hits, 'requires' => $headers ] );
fwrite( STDERR, sprintf( "%d PHP files read\n", $files ) );
