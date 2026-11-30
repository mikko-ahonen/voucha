<?php
/**
 * Plugin Name: Bed Hook Policy
 * Description: I7. The broker's method, applied to WordPress's second choke point. A plugin changes another
 * plugin's behaviour by registering a callback on a hook that plugin declares. That registration is the
 * act to govern, and it is a closed set: the bed's 27 plugins make 618 such registrations in all of their
 * code, against 22,443 cross-participant hook calls in a single page view. So the policy names hooks the
 * way it names tables, and a guard on each governed hook removes a callback the policy does not grant.
 *
 * No process boundary, no second runtime, no change to WordPress. The guard sits at the front of the hook
 * it governs, runs when that hook fires, and walks only that hook's own callbacks.
 */
defined( 'ABSPATH' ) || exit;

class Bed_Hook_Policy {
    /** hook => [ 'owner' => participant, 'allow' => [participants] ] */
    public static $policy = [];
    public static $removed = 0;
    public static $would_remove = 0;
    public static $walk_us = 0.0;
    public static $dispatches = 0;
    private static $owner_cache = [];
    private static $seen_count = [];

    public static function enforcing() { return (bool) getenv( 'BED_HOOK_GRANTS' ); }

    private static function log( $line ) {
        if ( $f = getenv( 'BED_HOOK_LOG' ) ) file_put_contents( $f, $line . "\n", FILE_APPEND | LOCK_EX );
    }

    /** The participant a callback belongs to, from the file its code lives in. Attributed once per site. */
    public static function owner( $cb ) {
        $id = self::identity( $cb );
        if ( isset( self::$owner_cache[ $id ] ) ) return self::$owner_cache[ $id ];
        $file = '';
        try {
            if ( is_string( $cb ) && str_contains( $cb, '::' ) ) {
                [ $c, $m ] = explode( '::', $cb, 2 );
                $file = ( new ReflectionMethod( $c, $m ) )->getFileName();
            } elseif ( is_string( $cb ) && function_exists( $cb ) ) {
                $file = ( new ReflectionFunction( $cb ) )->getFileName();
            } elseif ( $cb instanceof Closure ) {
                $file = ( new ReflectionFunction( $cb ) )->getFileName();
            } elseif ( is_array( $cb ) && count( $cb ) === 2 ) {
                $file = ( new ReflectionMethod( is_object( $cb[0] ) ? get_class( $cb[0] ) : $cb[0], $cb[1] ) )->getFileName();
            } elseif ( is_object( $cb ) && method_exists( $cb, '__invoke' ) ) {
                $file = ( new ReflectionMethod( get_class( $cb ), '__invoke' ) )->getFileName();
            }
        } catch ( Throwable $e ) { $file = ''; }
        return self::$owner_cache[ $id ] = self::participant_of( $file );
    }

    public static function identity( $cb ) {
        if ( is_string( $cb ) ) return 'f:' . $cb;
        if ( $cb instanceof Closure ) {
            try { $r = new ReflectionFunction( $cb ); return 'c:' . $r->getFileName() . ':' . $r->getStartLine(); }
            catch ( Throwable $e ) { return 'c:?'; }
        }
        if ( is_array( $cb ) && count( $cb ) === 2 )
            return 'm:' . ( is_object( $cb[0] ) ? get_class( $cb[0] ) : (string) $cb[0] ) . '::' . (string) $cb[1];
        if ( is_object( $cb ) ) return 'o:' . get_class( $cb );
        return 'x:' . gettype( $cb );
    }

    private static function participant_of( $file ) {
        if ( ! $file ) return 'unknown';
        $f = str_replace( '\\', '/', $file );
        $c = str_replace( '\\', '/', WP_CONTENT_DIR );
        foreach ( [ '/plugins/' => '', '/themes/' => 'theme:', '/mu-plugins/' => 'mu:' ] as $dir => $prefix ) {
            $at = strpos( $f, $c . $dir );
            if ( $at !== false ) return $prefix . strtok( substr( $f, $at + strlen( $c . $dir ) ), '/' );
        }
        return 'core';
    }

    /**
     * The guard. It runs at the front of a governed hook, walks that hook's callbacks, and takes out the
     * ones the policy does not grant. It re-walks only when the number of callbacks has changed, so a
     * second dispatch of the same hook costs one integer comparison.
     */
    public static function guard( $hook, $value = null ) {
        global $wp_filter;
        self::$dispatches++;
        $obj = $wp_filter[ $hook ] ?? null;
        if ( ! $obj instanceof WP_Hook ) return $value;
        $n = 0;
        foreach ( $obj->callbacks as $entries ) { $n += count( $entries ); }
        if ( ( self::$seen_count[ $hook ] ?? -1 ) === $n ) return $value;
        self::$seen_count[ $hook ] = $n;

        $t = hrtime( true );
        $rule = self::$policy[ $hook ];
        $owner = $rule['owner'];
        $allow = $rule['allow'] ?? [];
        foreach ( $obj->callbacks as $priority => $entries ) {
            foreach ( $entries as $key => $entry ) {
                $cb = $entry['function'];
                if ( is_array( $cb ) && isset( $cb[1] ) && $cb[1] === 'bed_hook_guard' ) continue;
                $who = self::owner( $cb );
                if ( $who === $owner || $who === 'core' || $who === 'unknown' || str_starts_with( $who, 'mu:' ) ) continue;
                if ( in_array( $who, $allow, true ) ) continue;
                if ( self::enforcing() ) {
                    remove_filter( $hook, $cb, $priority );
                    self::$removed++;
                    self::log( sprintf( "refused\t%s\ton %s owned by %s", $who, $hook, $owner ) );
                } else {
                    self::$would_remove++;
                    self::log( sprintf( "would refuse\t%s\ton %s owned by %s", $who, $hook, $owner ) );
                }
            }
        }
        self::$seen_count[ $hook ] = -1;   // the table changed under us; count it again next time
        self::$walk_us += ( hrtime( true ) - $t ) / 1000;
        return $value;
    }

    public static function install() {
        $path = getenv( 'BED_HOOK_POLICY' );
        if ( ! $path || ! file_exists( $path ) ) return;
        $j = json_decode( (string) file_get_contents( $path ), true );
        if ( ! is_array( $j ) || ! isset( $j['hooks'] ) ) return;
        self::$policy = $j['hooks'];
        foreach ( array_keys( self::$policy ) as $hook ) {
            add_filter( $hook, function ( $value = null ) use ( $hook ) {
                return Bed_Hook_Policy::guard( $hook, $value );
            }, PHP_INT_MIN, 99 );
        }
        self::log( sprintf( "installed\t%d governed hooks\tmode %s", count( self::$policy ),
            self::enforcing() ? 'enforcing' : 'learning' ) );
    }
}

Bed_Hook_Policy::install();

add_action( 'shutdown', function () {
    if ( ! Bed_Hook_Policy::$policy ) return;
    $f = getenv( 'BED_HOOK_LOG' );
    if ( ! $f ) return;
    file_put_contents( $f, sprintf( "SUMMARY\t%s\tgoverned %d\tdispatches %d\tremoved %d\twould remove %d\twalk %.1f us\n",
        $_SERVER['REQUEST_URI'] ?? '-', count( Bed_Hook_Policy::$policy ), Bed_Hook_Policy::$dispatches,
        Bed_Hook_Policy::$removed, Bed_Hook_Policy::$would_remove, Bed_Hook_Policy::$walk_us ), FILE_APPEND | LOCK_EX );
}, 1 );
