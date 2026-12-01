<?php
/**
 * I3: how often one plugin calls another plugin's own functions and classes directly.
 *
 * Hooks cross a quarantine boundary in both directions, and shared state goes through the host. A direct
 * call does not: if a plugin is quarantined, the functions and classes it declares do not exist in the
 * site's process, and calling one is a fatal error. PHP offers an autoloader for a missing class and
 * nothing at all for a missing function, so the two cases differ. This counts both.
 *
 * Usage: crosscalls.php <wp-content>
 */
$root = rtrim( $argv[1], '/' );
$internal = array_flip( array_map( 'strtolower', get_defined_functions()['internal'] ) );

/**
 * What core declares, which is nobody's to own.
 *
 * Without this a name core defines and a plugin happens to define too is attributed to the plugin, and
 * every other plugin's ordinary use of the core name is counted as reaching into it.
 */
$core_fn = []; $core_cls = [];
$ci = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( dirname( $root ), FilesystemIterator::SKIP_DOTS ) );
foreach ( $ci as $f ) {
    if ( $f->getExtension() !== 'php' ) continue;
    $path = $f->getPathname();
    if ( strpos( $path, "$root/plugins/" ) === 0 || strpos( $path, "$root/themes/" ) === 0 ) continue;
    $src = @file_get_contents( $path ); if ( $src === false ) continue;
    if ( preg_match_all( '/^\s*function\s+([a-z_][a-z0-9_]*)\s*\(/mi', $src, $m ) ) foreach ( $m[1] as $n ) $core_fn[ strtolower( $n ) ] = true;
    if ( preg_match_all( '/^\s{0,2}(?:final\s+|abstract\s+)?(?:class|interface|trait)\s+([A-Za-z_][A-Za-z0-9_]*)/mi', $src, $m ) ) foreach ( $m[1] as $n ) $core_cls[ $n ] = true;
}
printf( "core declares %d functions and %d classes\n", count( $core_fn ), count( $core_cls ) );

/** Everything each plugin declares at the top level: functions, classes, interfaces, traits. */
$decl_fn = []; $decl_cls = [];
$bytes = []; $files = [];
$plugins = [];
$dir = "$root/plugins";
foreach ( scandir( $dir ) as $slug ) {
    if ( $slug[0] === '.' || ! is_dir( "$dir/$slug" ) ) continue;
    $plugins[] = $slug;
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$slug", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $src = @file_get_contents( $f->getPathname() );
        if ( $src === false ) continue;
        $bytes[ $slug ] = ( $bytes[ $slug ] ?? 0 ) + strlen( $src );
        $files[ $slug ] = ( $files[ $slug ] ?? 0 ) + 1;
        if ( preg_match_all( '/^function\s+([a-z_][a-z0-9_]*)\s*\(/mi', $src, $m ) ) {
            foreach ( $m[1] as $n ) $decl_fn[ strtolower( $n ) ][ $slug ] = true;
        }
        if ( preg_match_all( '/^\s{0,2}(?:final\s+|abstract\s+)?(?:class|interface|trait)\s+([A-Za-z_][A-Za-z0-9_]*)/mi', $src, $m ) ) {
            foreach ( $m[1] as $n ) $decl_cls[ $n ][ $slug ] = true;
        }
    }
}

/**
 * Who owns the name being used, if anyone.
 *
 * A plugin that declares the name itself is using its own copy, whatever else is on the site: PHP binds
 * to whichever definition loaded first, but the plugin shipped that code and means its own. Vendored
 * libraries make this the common case, not the corner: three plugins vendor Doctrine, and each means its
 * own. A name several other plugins declare cannot be attributed from source at all, so it is counted
 * apart rather than guessed at.
 */
function self_or_owner( array $owners, string $slug, array &$ambiguous ) {
    if ( isset( $owners[ $slug ] ) ) return null;
    if ( count( $owners ) !== 1 ) { $ambiguous[ $slug ] = ( $ambiguous[ $slug ] ?? 0 ) + 1; return null; }
    return array_key_first( $owners );
}

$fn_calls = []; $cls_uses = []; $ambiguous_fn = []; $ambiguous_cls = [];
foreach ( $plugins as $slug ) {
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$slug", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $toks = @token_get_all( @file_get_contents( $f->getPathname() ) ?: '' );
        if ( ! $toks ) continue;
        $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ];
            if ( ! is_array( $t ) || $t[0] !== T_STRING ) continue;
            $name = $t[1]; $low = strtolower( $name );
            $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
            $k = $i - 1; while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
            $prev = $k >= 0 ? $toks[ $k ] : null;
            $qualified = is_array( $prev ) && in_array( $prev[0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION,
                                                                    T_NULLSAFE_OBJECT_OPERATOR, T_CLASS, T_INTERFACE, T_TRAIT ], true );
            // a call to a function another plugin declares
            if ( ! $qualified && $j < $n && $toks[ $j ] === '(' && isset( $decl_fn[ $low ] ) && ! isset( $internal[ $low ] ) && ! isset( $core_fn[ $low ] ) ) {
                $owner = self_or_owner( $decl_fn[ $low ], $slug, $ambiguous_fn );
                if ( $owner !== null ) $fn_calls[ $slug ][ $owner ] = ( $fn_calls[ $slug ][ $owner ] ?? 0 ) + 1;
            }
            // a use of a class another plugin declares: new X, X::, instanceof X, extends X
            $is_class_use = ( is_array( $prev ) && in_array( $prev[0], [ T_NEW, T_INSTANCEOF, T_EXTENDS, T_IMPLEMENTS ], true ) )
                            || ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_DOUBLE_COLON );
            if ( $is_class_use && isset( $decl_cls[ $name ] ) && ! isset( $core_cls[ $name ] ) ) {
                $owner = self_or_owner( $decl_cls[ $name ], $slug, $ambiguous_cls );
                if ( $owner !== null ) $cls_uses[ $slug ][ $owner ] = ( $cls_uses[ $slug ][ $owner ] ?? 0 ) + 1;
            }
        }
    }
}
$rows = [];
foreach ( $plugins as $slug ) {
    $f = array_sum( $fn_calls[ $slug ] ?? [] );
    $c = array_sum( $cls_uses[ $slug ] ?? [] );
    if ( $f + $c === 0 ) continue;
    $rows[] = [ 'slug' => $slug, 'fn' => $f, 'cls' => $c,
                'reaches' => array_values( array_unique( array_merge( array_keys( $fn_calls[ $slug ] ?? [] ), array_keys( $cls_uses[ $slug ] ?? [] ) ) ) ) ];
}
usort( $rows, fn( $a, $b ) => ( $b['fn'] + $b['cls'] ) <=> ( $a['fn'] + $a['cls'] ) );
printf( "%d plugins, %d declaring top-level functions, %d declaring classes\n\n", count( $plugins ), count( $decl_fn ), count( $decl_cls ) );
printf( "%-24s%8s%8s   %s\n", 'plugin', 'fn', 'class', 'reaches into' );
foreach ( $rows as $r ) printf( "  %-22s%8d%8d   %s\n", $r['slug'], $r['fn'], $r['cls'], implode( ', ', array_slice( $r['reaches'], 0, 4 ) ) );
printf( "\n%d of %d plugins call into another plugin directly\n", count( $rows ), count( $plugins ) );
printf( "names too widely declared to attribute: %d function calls, %d class uses\n",
        array_sum( $ambiguous_fn ), array_sum( $ambiguous_cls ) );

/** How much of the tower is the same code, carried more than once. */
$shared = 0; $copies = 0;
foreach ( $decl_cls as $name => $owners ) if ( count( $owners ) > 1 ) { $shared++; $copies += count( $owners ); }
printf( "\n%d class names are declared by more than one plugin, %d copies in all\n", $shared, $copies );
arsort( $bytes );
printf( "largest plugins by PHP carried\n" );
$n = 0;
foreach ( $bytes as $slug => $b ) { if ( $n++ >= 8 ) break; printf( "  %-22s%8.1f MB in %5d files\n", $slug, $b / 1048576, $files[ $slug ] ); }
printf( "  %-22s%8.1f MB in %5d files\n", 'all 30 plugins', array_sum( $bytes ) / 1048576, array_sum( $files ) );

/** Quarantining a plugin breaks whoever calls into it, so the number that matters is the one coming in. */
$incoming = [];
foreach ( $fn_calls as $from => $tos ) foreach ( $tos as $to => $c ) $incoming[ $to ]['fn'] = ( $incoming[ $to ]['fn'] ?? 0 ) + $c;
foreach ( $cls_uses as $from => $tos ) foreach ( $tos as $to => $c ) $incoming[ $to ]['cls'] = ( $incoming[ $to ]['cls'] ?? 0 ) + $c;
foreach ( $plugins as $slug ) {
    $callers = [];
    foreach ( [ $fn_calls, $cls_uses ] as $set ) foreach ( $set as $from => $tos ) if ( isset( $tos[ $slug ] ) ) $callers[ $from ] = true;
    $incoming[ $slug ]['callers'] = count( $callers );
}
uasort( $incoming, fn( $a, $b ) => ( ( $b['fn'] ?? 0 ) + ( $b['cls'] ?? 0 ) ) <=> ( ( $a['fn'] ?? 0 ) + ( $a['cls'] ?? 0 ) ) );
printf( "\nwhat quarantining each plugin would cut, counted inbound\n" );
printf( "%-24s%8s%8s%10s\n", 'plugin', 'fn', 'class', 'callers' );
foreach ( $incoming as $slug => $i ) {
    if ( ( $i['fn'] ?? 0 ) + ( $i['cls'] ?? 0 ) === 0 ) continue;
    printf( "  %-22s%8d%8d%10d\n", $slug, $i['fn'] ?? 0, $i['cls'] ?? 0, $i['callers'] );
}
printf( "\nthe three quarantine specimens\n" );
foreach ( [ 'classic-editor', 'duplicate-post', 'contact-form-7' ] as $slug ) {
    $i = $incoming[ $slug ] ?? [];
    printf( "  %-22s inbound %d function calls, %d class uses, from %d plugins\n",
            $slug, $i['fn'] ?? 0, $i['cls'] ?? 0, $i['callers'] ?? 0 );
}
