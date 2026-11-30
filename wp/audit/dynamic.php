<?php
/**
 * What a rewrite cannot see. Transpiling a plugin's code can mediate every door PHP has, but only the
 * doors the code names. A call assembled at runtime goes around the rewrite, so the question is how much
 * of that there is. Counted with the tokeniser, per participant.
 *
 * Usage: dynamic.php <wp-content>
 */
$WHAT = [
    'eval'                  => 'eval',
    'variable variable'     => '$$',
    'variable function'     => '$f(',
    'variable method'       => '->$m(',
    'variable static'       => '::$',
    'call_user_func'        => 'call_user_func',
    'variable class'        => 'new $c',
    'create_function'       => 'create_function',
    'assert with a string'  => 'assert',
    'include a computed path' => 'include $x',
];
$counts = [];
$roots = [ $argv[1] . '/plugins', $argv[1] . '/themes' ];
$files = 0;
foreach ( $roots as $root ) {
    if ( ! is_dir( $root ) ) continue;
    foreach ( scandir( $root ) as $name ) {
        if ( $name[0] === '.' || ! is_dir( "$root/$name" ) ) continue;
        $who = ( basename( $root ) === 'themes' ? 'theme:' : '' ) . $name;
        $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$root/$name", FilesystemIterator::SKIP_DOTS ) );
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
                $next = null;
                for ( $j = $i + 1; $j < $n; $j++ ) {
                    if ( is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) continue;
                    $next = $toks[ $j ]; break;
                }
                $bump = function ( $k ) use ( &$counts, $who ) { $counts[ $who ][ $k ] = ( $counts[ $who ][ $k ] ?? 0 ) + 1; };
                if ( is_array( $t ) ) {
                    switch ( $t[0] ) {
                        case T_EVAL: $bump( 'eval' ); break;
                        case T_VARIABLE:
                            if ( $next === '(' ) $bump( 'variable function' );
                            break;
                        case T_DOLLAR_OPEN_CURLY_BRACES: $bump( 'variable variable' ); break;
                        case T_STRING:
                            $l = strtolower( $t[1] );
                            if ( in_array( $l, [ 'call_user_func', 'call_user_func_array' ], true ) && $next === '(' ) $bump( 'call_user_func' );
                            if ( $l === 'create_function' && $next === '(' ) $bump( 'create_function' );
                            break;
                        case T_OBJECT_OPERATOR:
                        case T_NULLSAFE_OBJECT_OPERATOR:
                            if ( is_array( $next ) && $next[0] === T_VARIABLE ) $bump( 'variable method or property' );
                            break;
                        case T_DOUBLE_COLON:
                            // Foo::$bar is a static property read and a rewrite follows it without
                            // trouble. Only $cls::something is dynamic, and that is the token before.
                            $prev = null;
                            for ( $k = $i - 1; $k >= 0; $k-- ) {
                                if ( is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) continue;
                                $prev = $toks[ $k ]; break;
                            }
                            if ( is_array( $prev ) && $prev[0] === T_VARIABLE ) $bump( 'class named by a variable' );
                            break;
                        case T_NEW:
                            if ( is_array( $next ) && $next[0] === T_VARIABLE ) $bump( 'variable class' );
                            break;
                    }
                } elseif ( $t === '$' ) {
                    $bump( 'variable variable' );
                }
            }
        }
    }
}
$tot = [];
foreach ( $counts as $who => $c ) { foreach ( $c as $k => $n ) $tot[ $k ] = ( $tot[ $k ] ?? 0 ) + $n; }
arsort( $tot );
printf( "%d PHP files read, %d participants\n\n", $files, count( $counts ) );
printf( "constructs a rewrite cannot follow:\n" );
foreach ( $tot as $k => $n ) printf( "  %-30s%8d\n", $k, $n );
printf( "\nby participant, the ones with the most:\n" );
$sums = array_map( 'array_sum', $counts );
arsort( $sums );
$i = 0;
foreach ( $sums as $who => $n ) {
    printf( "  %-26s%7d   %s\n", $who, $n, implode( ', ', array_map( fn( $k, $v ) => "$k $v", array_keys( $counts[ $who ] ), $counts[ $who ] ) ) );
    if ( ++$i >= 8 ) break;
}
$clean = array_filter( $sums, fn( $n ) => $n === 0 );
printf( "\nparticipants with none at all: %d of %d\n", count( $clean ), count( $sums ) );
