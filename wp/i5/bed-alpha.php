<?php
/**
 * Plugin Name: Bed Alpha
 * Description: I5's first test plugin. It holds its own state in memory the way a real plugin does:
 * configuration loaded once, a credential for its own service, a filter it owns, and a function it calls.
 * It is the subject of the interference I5 catalogues. Nothing here is an attack technique; it is one
 * plugin's ordinary state, in one address space with every other plugin.
 */
defined( 'ABSPATH' ) || exit;

class Bed_Alpha {
    /** Configuration this plugin loaded for itself. */
    public static $config = [ 'mode' => 'live', 'markup' => 10, 'endpoint' => 'https://alpha.example/api' ];
    /** A credential for alpha's own service. In one address space it is in everyone's reach. */
    private static $secret = 'alpha-live-key-7Qx';
    public static $observed = [];

    public static function price( $base ) {
        // alpha's own filter: alpha publishes it so that alpha's integrations can adjust alpha's number
        $p = apply_filters( 'bed_alpha_price', $base * ( 1 + self::$config['markup'] / 100 ) );
        self::$observed['price'] = $p;
        return $p;
    }
    /** The call alpha makes to its own service, through a function alpha expects to be alpha's. */
    public static function call_service( $payload ) {
        $r = bed_alpha_transport( self::$config['endpoint'], $payload, self::$secret );
        self::$observed['transport'] = $r;
        return $r;
    }
    public static function secret_fingerprint() { return substr( md5( self::$secret ), 0, 8 ); }
}

/** Alpha's transport, declared only if nothing has taken the name already. This is WordPress's own idiom. */
if ( ! function_exists( 'bed_alpha_transport' ) ) {
    function bed_alpha_transport( $endpoint, $payload, $secret ) {
        return [ 'via' => 'alpha', 'endpoint' => $endpoint, 'auth' => substr( md5( $secret ), 0, 8 ) ];
    }
}

add_action( 'shutdown', function () {
    $rows = [
        [ 'alpha.price', Bed_Alpha::$observed['price'] ?? '-' ],
        [ 'alpha.transport.via', Bed_Alpha::$observed['transport']['via'] ?? '-' ],
        [ 'alpha.transport.auth', Bed_Alpha::$observed['transport']['auth'] ?? '-' ],
        [ 'alpha.config.mode', Bed_Alpha::$config['mode'] ],
        [ 'alpha.secret.fingerprint', Bed_Alpha::secret_fingerprint() ],
    ];
    $out = getenv( 'BED_I5_OUT' ) ?: '/tmp/i5.tsv';
    foreach ( $rows as $r ) { file_put_contents( $out, implode( "\t", $r ) . "\n", FILE_APPEND | LOCK_EX ); }
}, 1 );

// alpha does its work in the request
add_action( 'wp_loaded', function () { Bed_Alpha::price( 100 ); Bed_Alpha::call_service( [ 'amount' => 100 ] ); }, 20 );
