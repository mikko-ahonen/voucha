<?php
/**
 * How much of PHP the installed code actually uses. The question behind it: what would a new interpreter
 * have to implement before WordPress and these plugins ran on it? Counted with the tokeniser, so a
 * function name in a comment or a string is not counted as a call.
 *
 * Usage: stdlib.php <wp root>
 */
$internal = array_flip( array_map( 'strtolower', get_defined_functions()['internal'] ) );
$calls = [];
$classes = [];
$roots = [ $argv[1] . '/wp-content/plugins', $argv[1] . '/wp-content/themes', $argv[1] . '/wp-includes' ];
$files = 0;
foreach ( $roots as $root ) {
    if ( ! is_dir( $root ) ) continue;
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( $root, FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $files++;
        $src = @file_get_contents( $f->getPathname() );
        if ( $src === false ) continue;
        $toks = @token_get_all( $src );
        if ( ! $toks ) continue;
        $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ];
            if ( ! is_array( $t ) || $t[0] !== T_STRING ) continue;
            $name = strtolower( $t[1] );
            // a call is a name followed by an open paren, not preceded by -> :: or function
            $j = $i + 1;
            while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
            if ( $j >= $n || $toks[ $j ] !== '(' ) {
                // new ClassName
                $k = $i - 1;
                while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
                if ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_NEW ) {
                    $classes[ $t[1] ] = ( $classes[ $t[1] ] ?? 0 ) + 1;
                }
                continue;
            }
            $k = $i - 1;
            while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
            if ( $k >= 0 && is_array( $toks[ $k ] ) &&
                 in_array( $toks[ $k ][0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION, T_NULLSAFE_OBJECT_OPERATOR ], true ) ) continue;
            if ( isset( $internal[ $name ] ) ) $calls[ $name ] = ( $calls[ $name ] ?? 0 ) + 1;
        }
    }
}
arsort( $calls ); arsort( $classes );
$builtin_classes = array_filter( array_keys( $classes ), fn( $c ) => class_exists( $c, false ) || in_array( $c, [
    'DateTime','DateTimeImmutable','DateTimeZone','DateInterval','DOMDocument','DOMXPath','SimpleXMLElement',
    'PDO','mysqli','ArrayObject','SplObjectStorage','SplFileObject','ReflectionClass','ReflectionMethod',
    'Closure','Generator','ZipArchive','Imagick','IntlDateFormatter','NumberFormatter','Collator' ], true ) );
printf( "%d PHP files read\n", $files );
printf( "%d distinct PHP built-in functions called, %d calls in total\n", count( $calls ), array_sum( $calls ) );
printf( "%d distinct built-in classes instantiated\n", count( $builtin_classes ) );
printf( "\nthe twenty most used:\n" );
$i = 0;
foreach ( $calls as $name => $n ) { printf( "  %-22s%7d\n", $name, $n ); if ( ++$i >= 20 ) break; }
printf( "\nbuilt-in classes: %s\n", implode( ', ', array_slice( $builtin_classes, 0, 24 ) ) );
