<?php
/**
 * Which PHP extensions the installed plugins actually call. The question behind it: a wasm build of PHP
 * ships a chosen set of extensions, so a plugin needing one that is not in the build cannot run at all.
 * Counted with the tokeniser and attributed by asking PHP which extension owns each function.
 *
 * Usage: extensions.php <wp-content>
 */
$owner = [];
foreach ( get_loaded_extensions() as $ext ) {
    foreach ( (array) @get_extension_funcs( $ext ) as $fn ) $owner[ strtolower( $fn ) ] = $ext;
}
$byext = [];      // extension => plugin => calls
$files = 0;
$root = rtrim( $argv[1], '/' );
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
            $toks = @token_get_all( @file_get_contents( $f->getPathname() ) ?: '' );
            if ( ! $toks ) continue;
            $n = count( $toks );
            for ( $i = 0; $i < $n; $i++ ) {
                $t = $toks[ $i ];
                if ( ! is_array( $t ) || $t[0] !== T_STRING ) continue;
                $low = strtolower( $t[1] );
                if ( ! isset( $owner[ $low ] ) ) continue;
                $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
                if ( $j >= $n || $toks[ $j ] !== '(' ) continue;
                $k = $i - 1; while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
                if ( $k >= 0 && is_array( $toks[ $k ] ) &&
                     in_array( $toks[ $k ][0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION ], true ) ) continue;
                $e = $owner[ $low ];
                $byext[ $e ][ $who ] = ( $byext[ $e ][ $who ] ?? 0 ) + 1;
            }
        }
    }
}
$rows = [];
foreach ( $byext as $e => $plugs ) $rows[] = [ 'ext' => $e, 'plugins' => count( $plugs ), 'calls' => array_sum( $plugs ),
                                               'who' => array_slice( array_keys( $plugs ), 0, 4 ) ];
usort( $rows, fn( $a, $b ) => $b['plugins'] <=> $a['plugins'] );
echo json_encode( [ 'files' => $files, 'extensions' => $rows ] );
fwrite( STDERR, sprintf( "%d files, %d extensions used\n", $files, count( $byext ) ) );
