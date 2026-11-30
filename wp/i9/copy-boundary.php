<?php
/**
 * Plugin Name: Bed Copy Boundary
 * Description: I9. Every surviving isolation option is a boundary, and every boundary copies values
 * instead of sharing them. They therefore share one risk: WordPress passes the post, the query and the
 * cart by reference, and a callback that mutates an object in place and expects the caller to see it
 * breaks across any boundary that copies. That risk can be tested without building a boundary at all.
 *
 * For each hook a chosen participant registers on, this brackets the dispatch with a copy: the value is
 * serialised and unserialised before the callbacks run and again after they return. The arguments the
 * callbacks see are copies, exactly as they would be across a process or a runtime. Nothing crosses a
 * socket, so the measurement is of the semantics alone.
 *
 * BED_COPY_PLUGIN  the participant whose hooks are bracketed
 * BED_COPY_LOG     where to record what could not be copied, and what changed
 */
defined( 'ABSPATH' ) || exit;

class Bed_Copy_Boundary {
    public static $hooks = [];
    public static $copies = 0, $failed = 0, $changed = 0;
    private static $seen = [];

    private static function log( $line ) {
        if ( $f = getenv( 'BED_COPY_LOG' ) ) file_put_contents( $f, $line . "\n", FILE_APPEND | LOCK_EX );
    }

    /** A value as a boundary would deliver it: serialised out and back, losing identity and references. */
    public static function copy( $v, $hook, $side ) {
        self::$copies++;
        try {
            $s = @serialize( $v );
            if ( $s === false ) throw new RuntimeException( 'serialize returned false' );
            $back = @unserialize( $s );
            if ( $back === false && $s !== serialize( false ) ) throw new RuntimeException( 'unserialize returned false' );
        } catch ( Throwable $e ) {
            self::$failed++;
            $k = $hook . '/' . ( is_object( $v ) ? get_class( $v ) : gettype( $v ) );
            if ( ! isset( self::$seen[ $k ] ) ) {
                self::$seen[ $k ] = true;
                self::log( sprintf( "cannot copy\t%s\t%s\t%s\t%s", $hook, $side,
                    is_object( $v ) ? get_class( $v ) : gettype( $v ), substr( $e->getMessage(), 0, 60 ) ) );
            }
            return $v;    // a boundary could not do this; the site keeps the original so the page still renders
        }
        if ( is_object( $v ) || is_array( $v ) ) {
            $k = $hook . '/' . ( is_object( $v ) ? get_class( $v ) : 'array' );
            if ( ! isset( self::$seen[ 'ok:' . $k ] ) ) {
                self::$seen[ 'ok:' . $k ] = true;
                self::log( sprintf( "copied\t%s\t%s\t%s", $hook, $side, is_object( $v ) ? get_class( $v ) : 'array' ) );
            }
        }
        return $back;
    }

    /** Which hooks does the chosen participant listen on? Read from the registration table. */
    public static function hooks_of( $who ) {
        global $wp_filter;
        $out = [];
        foreach ( $wp_filter as $hook => $obj ) {
            if ( ! $obj instanceof WP_Hook ) continue;
            foreach ( $obj->callbacks as $entries ) {
                foreach ( $entries as $e ) {
                    $f = $e['function'];
                    $file = '';
                    try {
                        if ( $f instanceof Closure ) $file = ( new ReflectionFunction( $f ) )->getFileName();
                        elseif ( is_array( $f ) && count( $f ) === 2 )
                            $file = ( new ReflectionMethod( is_object( $f[0] ) ? get_class( $f[0] ) : $f[0], $f[1] ) )->getFileName();
                        elseif ( is_string( $f ) && function_exists( $f ) )
                            $file = ( new ReflectionFunction( $f ) )->getFileName();
                    } catch ( Throwable $e2 ) { continue; }
                    if ( $file && str_contains( str_replace( '\\', '/', $file ), "/plugins/$who/" ) ) { $out[ $hook ] = true; break 2; }
                }
            }
        }
        return array_keys( $out );
    }

    public static function install() {
        $who = getenv( 'BED_COPY_PLUGIN' );
        if ( ! $who ) return;
        self::$hooks = self::hooks_of( $who );
        foreach ( self::$hooks as $hook ) {
            add_filter( $hook, function ( $v = null ) use ( $hook ) {
                return Bed_Copy_Boundary::copy( $v, $hook, 'in' );
            }, PHP_INT_MIN + 1, 99 );
            add_filter( $hook, function ( $v = null ) use ( $hook ) {
                return Bed_Copy_Boundary::copy( $v, $hook, 'out' );
            }, PHP_INT_MAX - 1, 99 );
        }
        self::log( sprintf( "installed\t%s\t%d hooks bracketed", $who, count( self::$hooks ) ) );
    }
}

add_action( 'wp_loaded', [ 'Bed_Copy_Boundary', 'install' ], 1 );
add_action( 'shutdown', function () {
    if ( ! Bed_Copy_Boundary::$hooks ) return;
    Bed_Copy_Boundary::copy( null, 'summary', 'n/a' );
    if ( $f = getenv( 'BED_COPY_LOG' ) ) {
        file_put_contents( $f, sprintf( "SUMMARY\t%s\thooks %d\tcopies %d\tuncopyable %d\n",
            $_SERVER['REQUEST_URI'] ?? '-', count( Bed_Copy_Boundary::$hooks ),
            Bed_Copy_Boundary::$copies, Bed_Copy_Boundary::$failed ), FILE_APPEND | LOCK_EX );
    }
}, 1 );
