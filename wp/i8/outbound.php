<?php
/**
 * I8: what a quarantined plugin asks of WordPress.
 *
 * The census of I1 counted the traffic into a plugin: the hooks it receives. Nothing has counted the
 * traffic out, which is the half that decides whether a boundary is affordable. A plugin in its own
 * runtime still calls get_option, wp_insert_post, add_action and the rest, and every one of those has to
 * cross back. The surface is what a proxy must implement; the call sites are what the crossing volume
 * scales with.
 *
 * Counted with the tokeniser, so a name in a comment or a string is not a call.
 *
 * Usage: outbound.php <wordpress root>
 */
$root = rtrim( $argv[1], '/' );

// WordPress's own functions, read from its source rather than guessed
$wp = [];
foreach ( [ 'wp-includes', 'wp-admin' ] as $sub ) {
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$root/$sub", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $src = @file_get_contents( $f->getPathname() );
        if ( $src === false ) continue;
        if ( preg_match_all( '/^\s{0,4}function\s+([a-z_][a-z0-9_]*)\s*\(/mi', $src, $m ) ) {
            foreach ( $m[1] as $name ) $wp[ strtolower( $name ) ] = true;
        }
    }
}
fwrite( STDERR, sprintf( "%d functions defined by WordPress itself\n", count( $wp ) ) );

$internal = array_flip( array_map( 'strtolower', get_defined_functions()['internal'] ) );
$out = [];
$dir = "$root/wp-content/plugins";
foreach ( scandir( $dir ) as $name ) {
    if ( $name[0] === '.' || ! is_dir( "$dir/$name" ) ) continue;
    $distinct = []; $sites = 0; $files = 0;
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$name", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $src = @file_get_contents( $f->getPathname() );
        if ( $src === false ) continue;
        $toks = @token_get_all( $src );
        if ( ! $toks ) continue;
        $files++;
        $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ];
            if ( ! is_array( $t ) || $t[0] !== T_STRING ) continue;
            $low = strtolower( $t[1] );
            if ( ! isset( $wp[ $low ] ) || isset( $internal[ $low ] ) ) continue;
            $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
            if ( $j >= $n || $toks[ $j ] !== '(' ) continue;
            $k = $i - 1; while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
            if ( $k >= 0 && is_array( $toks[ $k ] ) &&
                 in_array( $toks[ $k ][0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION, T_NULLSAFE_OBJECT_OPERATOR ], true ) ) continue;
            $distinct[ $low ] = ( $distinct[ $low ] ?? 0 ) + 1;
            $sites++;
        }
    }
    $out[ $name ] = [ 'files' => $files, 'distinct' => count( $distinct ), 'sites' => $sites,
                      'top' => array_slice( $distinct, 0, 0 ) ];
    arsort( $distinct );
    $out[ $name ]['most_called'] = array_slice( $distinct, 0, 5, true );
}
echo json_encode( [ 'wp_functions' => count( $wp ), 'plugins' => $out ] );
