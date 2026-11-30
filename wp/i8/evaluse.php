<?php
/**
 * Where eval and its relatives are used, and for what. The count matters less than the purpose: eval in a
 * vendored test fixture is harmless, eval compiling a template is the hard case.
 * Usage: evaluse.php <wp-content>
 */
$root = rtrim( $argv[1], '/' );
$found = [];
foreach ( [ 'plugins' => '', 'themes' => 'theme:' ] as $sub => $prefix ) {
    $dir = "$root/$sub";
    if ( ! is_dir( $dir ) ) continue;
    foreach ( scandir( $dir ) as $name ) {
        if ( $name[0] === '.' || ! is_dir( "$dir/$name" ) ) continue;
        $who = $prefix . $name;
        $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$name", FilesystemIterator::SKIP_DOTS ) );
        foreach ( $it as $f ) {
            if ( $f->getExtension() !== 'php' ) continue;
            $src = @file_get_contents( $f->getPathname() );
            if ( $src === false ) continue;
            $toks = @token_get_all( $src );
            if ( ! $toks ) continue;
            $line = 0;
            foreach ( $toks as $i => $t ) {
                if ( is_array( $t ) ) $line = $t[2];
                $what = null;
                if ( is_array( $t ) && $t[0] === T_EVAL ) $what = 'eval';
                if ( is_array( $t ) && $t[0] === T_STRING ) {
                    $low = strtolower( $t[1] );
                    if ( in_array( $low, [ 'create_function', 'assert' ], true ) ) {
                        $j = $i + 1; while ( isset( $toks[ $j ] ) && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
                        if ( ( $toks[ $j ] ?? '' ) === '(' ) $what = $low;
                    }
                }
                if ( $what === null ) continue;
                $lines = explode( "\n", $src );
                $ctx = trim( $lines[ max( 0, $line - 1 ) ] ?? '' );
                $rel = substr( $f->getPathname(), strlen( "$dir/$name/" ) );
                $vendored = (bool) preg_match( '#(^|/)(vendor|vendor_prefixed|vendor-prefixed|lib/vendor|jetpack_vendor|third-party|node_modules)/#', $rel );
                $found[] = [ 'who' => $who, 'what' => $what, 'file' => $rel, 'line' => $line,
                             'vendored' => $vendored, 'context' => substr( $ctx, 0, 110 ) ];
            }
        }
    }
}
echo json_encode( $found );
fwrite( STDERR, sprintf( "%d sites\n", count( $found ) ) );
