<?php
/**
 * Plugin Name: Bed Quarantine
 * Description: I3, the host side. One plugin is kept out of this process and run in a worker of its own.
 * WordPress never loads it here: its entry is removed from the active plugin list. The worker reports the
 * hooks it registered on, a proxy is installed for each, and a dispatch sends the arguments across and
 * takes the value back. While waiting, the host answers the worker's calls into WordPress, which arrive
 * inside this request and this transaction and so meet the broker's policy as they would in process.
 *
 * BED_QUARANTINE  the plugin slug to keep out
 * BED_Q_LOG       where to write the counts
 */
defined( 'ABSPATH' ) || exit;

final class Bed_Quarantine {
    public static $slug = '';
    public static $main = '';        // the plugin's entry file, which is not always <slug>.php
    public static $sock = null;
    public static $dispatches = 0, $calls_in = 0, $failed = 0;
    public static $us_dispatch = 0.0, $us_calls = 0.0;
    private static $depth = [];
    private static $started = false;

    public static function log( $line ) {
        if ( $f = getenv( 'BED_Q_LOG' ) ) file_put_contents( $f, $line . "\n", FILE_APPEND | LOCK_EX );
    }

    private static function sockpath() { return sys_get_temp_dir() . '/bed-q-' . self::$slug . '.sock'; }

    /** Start the worker if it is not already listening, then connect. */
    public static function connect() {
        if ( self::$sock ) return true;
        $path = self::sockpath();
        for ( $attempt = 0; $attempt < 2; $attempt++ ) {
            $s = @stream_socket_client( "unix://$path", $errno, $errstr, 2 );
            if ( $s ) { stream_set_timeout( $s, 5 ); self::$sock = $s; return true; }
            if ( $attempt === 0 ) {
                @unlink( $path );
                $php = getenv( 'BED_Q_PHP' ) ?: PHP_BINARY;
                $cmd = sprintf( 'setsid %s %s %s %s %s %s > %s 2>&1 < /dev/null &',
                    escapeshellarg( $php ),
                    escapeshellarg( getenv( 'BED_Q_GUEST' ) ?: '/src/wp/i3/guest.php' ),
                    escapeshellarg( $path ), escapeshellarg( ABSPATH ), escapeshellarg( self::$slug ),
                    escapeshellarg( getenv( 'BED_Q_SHIM' ) ?: '' ),
                    escapeshellarg( ( getenv( 'BED_Q_LOG' ) ?: '/tmp/bed-q.log' ) . '.guest' ) );
                exec( $cmd );
                usleep( 400000 );
            }
        }
        self::log( 'could not reach the worker' );
        return false;
    }

    private static function send( array $m ) { fwrite( self::$sock, json_encode( $m ) . "\n" ); fflush( self::$sock ); }

    /**
     * Read until the worker answers, serving whatever it asks for on the way. Its calls into WordPress
     * run here, in this request, so the broker sees them.
     */
    private static function pump() {
        while ( true ) {
            $line = fgets( self::$sock );
            if ( $line === false ) {
                self::$failed++;
                $info = stream_get_meta_data( self::$sock );
                self::log( ! empty( $info['timed_out'] ) ? 'the worker stopped answering: the protocol stalled'
                                                         : 'the worker closed the connection' );
                return null;
            }
            $m = json_decode( $line, true );
            if ( ! is_array( $m ) ) { self::$failed++; return null; }
            if ( ( $m['t'] ?? '' ) === 'ret' ) {
                return $m['v'] === null ? null : @unserialize( base64_decode( $m['v'] ) );
            }
            if ( ( $m['t'] ?? '' ) === 'call' ) {
                $t = hrtime( true );
                self::$calls_in++;
                $args = @unserialize( base64_decode( $m['args'] ) ) ?: [];
                $v = self::serve( $m['fn'], is_array( $args ) ? $args : [ $args ], (array) ( $m['skip'] ?? [] ) );
                self::$us_calls += ( hrtime( true ) - $t ) / 1000;
                self::send( [ 't' => 'ret', 'v' => base64_encode( @serialize( $v ) ) ] );
            }
        }
    }

    /** Run one WordPress function on the worker's behalf. */
    private static function serve( string $fn, array $args, array $skip ) {
        try {
            if ( $fn === '__bed_apply_filters' ) {
                $hook = array_shift( $args );
                foreach ( $skip as $s ) self::$depth[ $s ] = ( self::$depth[ $s ] ?? 0 ) + 1;
                $v = apply_filters_ref_array( $hook, $args );
                foreach ( $skip as $s ) self::$depth[ $s ]--;
                return $v;
            }
            if ( $fn === '__bed_do_action' ) {
                $hook = array_shift( $args );
                foreach ( $skip as $s ) self::$depth[ $s ] = ( self::$depth[ $s ] ?? 0 ) + 1;
                do_action_ref_array( $hook, $args );
                foreach ( $skip as $s ) self::$depth[ $s ]--;
                return null;
            }
            if ( ! function_exists( $fn ) ) { self::log( "the worker asked for $fn, which does not exist here" ); return null; }
            return call_user_func_array( $fn, $args );
        } catch ( Throwable $e ) {
            self::log( "serving $fn threw: " . substr( $e->getMessage(), 0, 90 ) );
            return null;
        }
    }

    /** The proxy standing in the host for one of the worker's callbacks. */
    public static function proxy( string $hook, array $args ) {
        if ( ( self::$depth[ $hook ] ?? 0 ) > 0 ) return $args[0] ?? null;   // the worker is already inside this hook
        if ( ! self::connect() ) return $args[0] ?? null;
        $payload = @base64_encode( @serialize( $args ) );
        if ( $payload === false ) {
            self::$failed++;
            self::log( "could not copy the arguments of $hook" );
            return $args[0] ?? null;
        }
        $t = hrtime( true );
        self::$dispatches++;
        self::send( [ 't' => 'hook', 'hook' => $hook, 'args' => $payload ] );
        $v = self::pump();
        self::$us_dispatch += ( hrtime( true ) - $t ) / 1000;
        return $v;
    }

    public static function start() {
        self::$slug = (string) getenv( 'BED_QUARANTINE' );
        if ( ! self::$slug || self::$started ) return;
        self::$started = true;
        if ( ! self::connect() ) return;
        // the globals the plugin reads, from the list the shim generator scanned out of its code
        $globals = [];
        $listfile = getenv( 'BED_Q_GLOBALS' );
        if ( $listfile && file_exists( $listfile ) ) {
            foreach ( (array) json_decode( (string) file_get_contents( $listfile ), true ) as $name ) {
                if ( ! array_key_exists( $name, $GLOBALS ) ) continue;
                $v = $GLOBALS[ $name ];
                if ( is_object( $v ) && ! ( $v instanceof stdClass ) && ! ( $v instanceof WP_Post ) ) continue;
                $ser = @serialize( $v );
                $globals[ $name ] = $ser === false ? null : base64_encode( $ser );
            }
        }
        if ( ! self::$main ) {
            $active = (array) get_option( 'active_plugins', [] );
            foreach ( $active as $p ) {
                if ( str_starts_with( (string) $p, self::$slug . '/' ) ) { self::$main = basename( (string) $p ); break; }
            }
        }
        if ( ! self::$main ) { self::log( 'cannot find the entry file of ' . self::$slug ); return; }
        self::send( [ 't' => 'load', 'main' => self::$main, 'globals' => $globals, 'constants' => [
            'ABSPATH' => ABSPATH, 'WP_CONTENT_DIR' => WP_CONTENT_DIR, 'WPINC' => WPINC,
            'WP_PLUGIN_DIR' => WP_CONTENT_DIR . '/plugins', 'WP_DEBUG' => (bool) WP_DEBUG,
        ] ] );
        $hooks = self::pump();
        if ( ! is_array( $hooks ) ) { self::log( 'the worker reported no hooks' ); return; }
        foreach ( $hooks as $h ) {
            $hook = $h['hook']; $prio = (int) $h['priority']; $n = max( 1, (int) $h['accepted'] );
            add_filter( $hook, function ( ...$args ) use ( $hook ) {
                return Bed_Quarantine::proxy( $hook, $args );
            }, $prio, $n );
        }
        self::log( sprintf( 'quarantined %s (%s): %d hook registrations proxied', self::$slug, self::$main, count( $hooks ) ) );
    }
}

// WordPress must not load the plugin in this process. The same list names its entry file, which is where
// that name has to come from: Contact Form 7's slug is contact-form-7 and its file is
// wp-contact-form-7.php, so assuming one from the other loads nothing and says nothing about why.
add_filter( 'option_active_plugins', function ( $plugins ) {
    $slug = (string) getenv( 'BED_QUARANTINE' );
    if ( ! $slug || ! is_array( $plugins ) ) return $plugins;
    $keep = [];
    foreach ( $plugins as $p ) {
        if ( str_starts_with( (string) $p, $slug . '/' ) ) { Bed_Quarantine::$main = basename( (string) $p ); continue; }
        $keep[] = $p;
    }
    return $keep;
}, 1 );

add_action( 'muplugins_loaded', [ 'Bed_Quarantine', 'start' ], 1 );

add_action( 'shutdown', function () {
    if ( ! Bed_Quarantine::$slug ) return;
    Bed_Quarantine::log( sprintf( "SUMMARY\t%s\tdispatches %d\tcalls in %d\tfailed %d\tdispatch %.1f ms\tserving %.1f ms",
        $_SERVER['REQUEST_URI'] ?? '-', Bed_Quarantine::$dispatches, Bed_Quarantine::$calls_in,
        Bed_Quarantine::$failed, Bed_Quarantine::$us_dispatch / 1000, Bed_Quarantine::$us_calls / 1000 ) );
}, 1 );
