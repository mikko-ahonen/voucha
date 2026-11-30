<?php
/**
 * Plugin Name: Bed Registration Census
 * Description: I7. The broker mediates the database at one choke point and attributes every statement to
 * the participants on the call stack. WordPress has a second choke point with the same shape: every
 * extension of behaviour is a callback in the hook registration table. This measures that table rather
 * than the dispatches through it: how many callbacks there are, who owns each one, how many sit on a hook
 * another participant declares, and what one full pass with attribution costs.
 */
defined( 'ABSPATH' ) || exit;

class Bed_Registration_Census {
    private static $cache = [];      // callback identity => participant
    public static function cached() { return count( self::$cache ); }
    public static $walk_us = 0.0;
    public static $passes = 0;

    /** Which participant owns a callback, from the file its code lives in. */
    public static function owner( $cb ) {
        $id = self::identity( $cb );
        if ( isset( self::$cache[ $id ] ) ) return self::$cache[ $id ];
        $file = '';
        try {
            if ( is_string( $cb ) && function_exists( $cb ) ) {
                $file = ( new ReflectionFunction( $cb ) )->getFileName();
            } elseif ( $cb instanceof Closure ) {
                $file = ( new ReflectionFunction( $cb ) )->getFileName();
            } elseif ( is_array( $cb ) && count( $cb ) === 2 ) {
                $file = ( new ReflectionMethod( is_object( $cb[0] ) ? get_class( $cb[0] ) : $cb[0], $cb[1] ) )->getFileName();
            } elseif ( is_object( $cb ) && method_exists( $cb, '__invoke' ) ) {
                $file = ( new ReflectionMethod( get_class( $cb ), '__invoke' ) )->getFileName();
            }
        } catch ( Throwable $e ) { $file = ''; }
        return self::$cache[ $id ] = self::participant_of( $file );
    }

    /** A stable name for a callback, so the attribution is done once per site rather than once per request. */
    public static function identity( $cb ) {
        if ( is_string( $cb ) ) return 'f:' . $cb;
        if ( $cb instanceof Closure ) {
            try { $r = new ReflectionFunction( $cb ); return 'c:' . $r->getFileName() . ':' . $r->getStartLine(); }
            catch ( Throwable $e ) { return 'c:?'; }
        }
        if ( is_array( $cb ) && count( $cb ) === 2 ) {
            return 'm:' . ( is_object( $cb[0] ) ? get_class( $cb[0] ) : (string) $cb[0] ) . '::' . (string) $cb[1];
        }
        if ( is_object( $cb ) ) return 'o:' . get_class( $cb );
        return 'x:' . gettype( $cb );
    }

    private static function participant_of( $file ) {
        if ( ! $file ) return 'unknown';
        $f = str_replace( '\\', '/', $file );
        $c = str_replace( '\\', '/', WP_CONTENT_DIR );
        foreach ( [ '/plugins/' => '', '/themes/' => 'theme:', '/mu-plugins/' => 'mu:' ] as $dir => $prefix ) {
            $at = strpos( $f, $c . $dir );
            if ( $at !== false ) {
                $rest = substr( $f, $at + strlen( $c . $dir ) );
                return $prefix . strtok( $rest, '/' );
            }
        }
        return 'core';
    }

    /** One pass over the registration table: the cost the broker would pay per request. */
    public static function pass() {
        global $wp_filter;
        $t = hrtime( true );
        $callbacks = 0; $byowner = []; $hooks = 0;
        foreach ( $wp_filter as $hook => $obj ) {
            $hooks++;
            if ( ! ( $obj instanceof WP_Hook ) ) continue;
            foreach ( $obj->callbacks as $priority => $entries ) {
                foreach ( $entries as $key => $entry ) {
                    $callbacks++;
                    $o = self::owner( $entry['function'] );
                    $byowner[ $o ] = ( $byowner[ $o ] ?? 0 ) + 1;
                }
            }
        }
        self::$walk_us += ( hrtime( true ) - $t ) / 1000;
        self::$passes++;
        return [ 'hooks' => $hooks, 'callbacks' => $callbacks, 'byowner' => $byowner ];
    }
}

foreach ( [ 'plugins_loaded', 'init', 'wp_loaded' ] as $when ) {
    add_action( $when, function () use ( $when ) {
        $r = Bed_Registration_Census::pass();
        $log = getenv( 'BED_I7_LOG' ) ?: '/tmp/bed-i7.log';
        file_put_contents( $log, sprintf( "%s\t%s\t%d hooks\t%d callbacks\t%.1f us cumulative\t%d cached\n",
            $_SERVER['REQUEST_URI'] ?? '-', $when, $r['hooks'], $r['callbacks'],
            Bed_Registration_Census::$walk_us, Bed_Registration_Census::cached() ), FILE_APPEND | LOCK_EX );
        if ( $when === 'wp_loaded' ) {
            file_put_contents( $log, "  owners: " . json_encode( $r['byowner'] ) . "\n", FILE_APPEND | LOCK_EX );
        }
    }, 99 );
}
