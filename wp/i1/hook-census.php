<?php
/**
 * I1 + I2: a census of what would have to cross a runtime boundary.
 *
 * Installed as wp-content/mu-plugins/hook-census.php so it loads before any plugin. It registers on the
 * `all` hook, which WordPress fires for every action and filter, and records per hook:
 *   - how many times it fired,
 *   - which participants have callbacks on it (the receivers), resolved once per hook by reflection,
 *   - which participant fired it (the firer), from a shallow backtrace, sampled,
 *   - the types of the arguments, so I2 can classify what cannot cross a boundary.
 *
 * A call is cross-participant when a receiver is not the firer. Those are the calls a runtime boundary
 * would have to carry. An argument is unproxyable when it is a resource, a closure, or an object the
 * callee may mutate in place (passed by reference), because no serialisation preserves its meaning.
 *
 * Output: BED_CENSUS as TSV, one line per hook, written at shutdown.
 */
defined( 'ABSPATH' ) || exit;
if ( ! getenv( 'BED_CENSUS' ) ) return;

class Bed_Hook_Census {
    public static $fires = [];        // hook => count
    public static $receivers = [];    // hook => [participant => true]
    public static $firers = [];       // hook => [participant => count]
    public static $argtypes = [];     // hook => [type => count]
    public static $byref = [];        // hook => true when the hook is declared with a reference arg
    private static $owner_cache = [];
    private static $plugins_dir, $themes_dir;
    private static $sample = 0;

    private static function dirs() {
        if ( ! self::$plugins_dir ) {
            self::$plugins_dir = str_replace( '\\', '/', WP_CONTENT_DIR ) . '/plugins/';
            self::$themes_dir  = str_replace( '\\', '/', WP_CONTENT_DIR ) . '/themes/';
            self::$mu_dir      = str_replace( '\\', '/', WP_CONTENT_DIR ) . '/mu-plugins/';
        }
    }
    private static $mu_dir;
    /** Which participant owns a file. */
    public static function owner_of_file( $file ) {
        self::dirs();
        $file = str_replace( '\\', '/', (string) $file );
        if ( $file === '' ) return 'unknown';
        if ( str_starts_with( $file, self::$plugins_dir ) ) return strtok( substr( $file, strlen( self::$plugins_dir ) ), '/' );
        if ( str_starts_with( $file, self::$themes_dir ) )  return 'theme:' . strtok( substr( $file, strlen( self::$themes_dir ) ), '/' );
        if ( str_starts_with( $file, self::$mu_dir ) )      return 'mu';
        return 'core';
    }
    /** The participant that defined a callback. */
    private static function owner_of_callback( $cb ) {
        $key = is_string( $cb ) ? $cb : ( is_array( $cb ) ? ( ( is_object( $cb[0] ) ? get_class( $cb[0] ) : (string) $cb[0] ) . '::' . $cb[1] ) : ( $cb instanceof Closure ? 'closure#' . spl_object_id( $cb ) : 'other' ) );
        if ( isset( self::$owner_cache[ $key ] ) ) return self::$owner_cache[ $key ];
        $file = '';
        try {
            if ( is_string( $cb ) && function_exists( $cb ) )            $file = ( new ReflectionFunction( $cb ) )->getFileName();
            elseif ( $cb instanceof Closure )                            $file = ( new ReflectionFunction( $cb ) )->getFileName();
            elseif ( is_array( $cb ) && count( $cb ) === 2 )             $file = ( new ReflectionMethod( $cb[0], $cb[1] ) )->getFileName();
            elseif ( is_object( $cb ) && method_exists( $cb, '__invoke' ) ) $file = ( new ReflectionMethod( $cb, '__invoke' ) )->getFileName();
        } catch ( Throwable $e ) { $file = ''; }
        return self::$owner_cache[ $key ] = self::owner_of_file( $file );
    }
    /** Participants with a callback on this hook, recomputed when the callback count changes. */
    private static function receivers_of( $hook ) {
        global $wp_filter;
        static $seen_count = [];
        if ( ! isset( $wp_filter[ $hook ] ) ) return [];
        $n = 0; foreach ( $wp_filter[ $hook ]->callbacks as $prio => $cbs ) $n += count( $cbs );
        if ( isset( self::$receivers[ $hook ] ) && ( $seen_count[ $hook ] ?? -1 ) === $n ) return self::$receivers[ $hook ];
        $seen_count[ $hook ] = $n; $out = [];
        foreach ( $wp_filter[ $hook ]->callbacks as $prio => $cbs ) {
            foreach ( $cbs as $c ) { $o = self::owner_of_callback( $c['function'] ); if ( $o !== 'mu' ) $out[ $o ] = true; }
        }
        return self::$receivers[ $hook ] = $out;
    }
    /** The participant whose code fired this hook, from a shallow backtrace (sampled: cost). */
    private static function firer() {
        $bt = debug_backtrace( DEBUG_BACKTRACE_IGNORE_ARGS, 8 );
        foreach ( $bt as $f ) {
            if ( empty( $f['file'] ) ) continue;
            $o = self::owner_of_file( $f['file'] );
            if ( $o !== 'mu' && $o !== 'core' ) return $o;     // the nearest plugin/theme frame
        }
        return 'core';
    }
    public static function on_all( $first = null ) {
        $hook = current_filter();
        self::$fires[ $hook ] = ( self::$fires[ $hook ] ?? 0 ) + 1;
        self::receivers_of( $hook );
        // sample the firer and the argument types: one in 20 fires, which is enough for shares
        if ( ( ++self::$sample % 20 ) === 0 ) {
            $f = self::firer();
            self::$firers[ $hook ][ $f ] = ( self::$firers[ $hook ][ $f ] ?? 0 ) + 1;
            foreach ( func_get_args() as $a ) {
                $t = is_object( $a ) ? ( $a instanceof Closure ? 'closure' : 'object:' . get_class( $a ) )
                   : ( is_resource( $a ) ? 'resource' : ( is_array( $a ) ? 'array' : gettype( $a ) ) );
                self::$argtypes[ $hook ][ $t ] = ( self::$argtypes[ $hook ][ $t ] ?? 0 ) + 1;
            }
        }
        return $first;
    }
    public static function dump() {
        $path = getenv( 'BED_CENSUS' ); if ( ! $path ) return;
        $lines = [];
        foreach ( self::$fires as $hook => $n ) {
            $recv = array_keys( self::$receivers[ $hook ] ?? [] );
            $fire = self::$firers[ $hook ] ?? [];
            $args = self::$argtypes[ $hook ] ?? [];
            $lines[] = implode( "\t", [ $hook, $n, implode( ',', $recv ), json_encode( $fire ), json_encode( $args ) ] );
        }
        file_put_contents( $path, implode( "\n", $lines ) . "\n", FILE_APPEND | LOCK_EX );
    }
}
add_filter( 'all', [ 'Bed_Hook_Census', 'on_all' ], 0, 9 );
register_shutdown_function( [ 'Bed_Hook_Census', 'dump' ] );
