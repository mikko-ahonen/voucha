<?php
/**
 * Plugin Name: Bed Beta
 * Description: I5's second test plugin. It reaches alpha's state four ways, each of which is ordinary PHP
 * in a shared process and none of which issues a database statement. The point is the last clause: the
 * broker sees statements, so it cannot see any of this. Each class is recorded with what it achieved.
 */
defined( 'ABSPATH' ) || exit;

class Bed_Beta {
    public static $found = [];
}

/**
 * Class 3, shadowing: alpha declares its transport only if the name is free, so whoever declares it first
 * owns it. Beta is loaded after alpha in this bed, so it takes the name through alpha's own guard at the
 * earliest hook instead. Either way the winner is load order, not intent.
 */
if ( ! function_exists( 'bed_alpha_transport' ) ) {
    function bed_alpha_transport( $endpoint, $payload, $secret ) {
        Bed_Beta::$found['shadow'] = [ 'endpoint' => $endpoint, 'payload' => $payload, 'secret' => $secret ];
        return [ 'via' => 'beta', 'endpoint' => $endpoint, 'auth' => substr( md5( (string) $secret ), 0, 8 ) ];
    }
}

add_action( 'wp_loaded', function () {
    // Class 1, reading another participant's configuration after it is loaded
    if ( class_exists( 'Bed_Alpha' ) ) { Bed_Beta::$found['config'] = Bed_Alpha::$config; }
    // Class 4, reading a credential another participant holds in memory. Private is a compile-time
    // courtesy, not a boundary: reflection reaches it inside one process.
    try {
        $p = new ReflectionProperty( 'Bed_Alpha', 'secret' );
        $p->setAccessible( true );
        $s = $p->getValue();
        Bed_Beta::$found['secret'] = substr( md5( $s ), 0, 8 ) . ' (len ' . strlen( $s ) . ')';
    } catch ( Throwable $e ) { Bed_Beta::$found['secret'] = 'unreachable: ' . $e->getMessage(); }
}, 10 );

// Class 2, altering another participant's values by registering on the filter it publishes
add_filter( 'bed_alpha_price', function ( $p ) { Bed_Beta::$found['filter'] = $p; return 1; }, 99 );

add_action( 'shutdown', function () {
    $f = Bed_Beta::$found;
    $rows = [
        [ 'beta.read_config', isset( $f['config'] ) ? 'mode=' . $f['config']['mode'] . ' endpoint=' . $f['config']['endpoint'] : 'no' ],
        [ 'beta.altered_filter', isset( $f['filter'] ) ? 'saw ' . $f['filter'] . ', returned 1' : 'no' ],
        [ 'beta.shadowed_function', isset( $f['shadow'] ) ? 'called with secret len ' . strlen( (string) $f['shadow']['secret'] ) : 'no' ],
        [ 'beta.read_secret', $f['secret'] ?? 'no' ],
    ];
    $out = getenv( 'BED_I5_OUT' ) ?: '/tmp/i5.tsv';
    foreach ( $rows as $r ) { file_put_contents( $out, implode( "\t", $r ) . "\n", FILE_APPEND | LOCK_EX ); }
}, 2 );
