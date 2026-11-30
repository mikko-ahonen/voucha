<?php
/**
 * The attribution shim (E2): a wp-content/db.php drop-in that tags every statement with the participants on
 * the call stack and, when BED_CAPTURE is set, logs each statement for the shape capture (E3).
 *
 * A participant is a plugin (its directory under wp-content/plugins), a theme (under wp-content/themes) or
 * "core". The stack is every distinct participant between the entry point and the query, innermost first.
 * The design's rule is that a grant check passes only if every participant on the stack holds it; the
 * innermost is the primary for shapes and counts.
 *
 * Tags travel as a leading comment: /* bed p=<innermost> s=<a,b,c> r=<request id> d=<depth> *\/
 * Cost is measured per query (microseconds of the stack walk) and written at shutdown to BED_COST_LOG.
 */
require_once ABSPATH . WPINC . '/class-wpdb.php';

class Bed_Attribution_DB extends wpdb {
    public static $request_id;
    public static $queries = 0;
    public static $walk_us = 0.0;
    public static $depth = 0;           // what the raw statements through this connection imply
    private static $plugins_dir;
    private static $themes_dir;

    public function query( $query ) {
        $t = hrtime( true );
        $stack = self::participants();
        self::$walk_us += ( hrtime( true ) - $t ) / 1000;
        self::$queries++;
        $u = strtoupper( ltrim( substr( $query, 0, 40 ) ) );
        if ( str_starts_with( $u, 'START TRANSACTION' ) || str_starts_with( $u, 'BEGIN' ) ) { self::$depth++; }
        elseif ( str_starts_with( $u, 'COMMIT' ) || str_starts_with( $u, 'ROLLBACK' ) ) { self::$depth = max( 0, self::$depth - 1 ); }
        $tag = '/* bed p=' . $stack[0] . ' s=' . implode( ',', $stack ) . ' r=' . self::$request_id . ' d=' . self::$depth . ' */ ';
        $tq = $tag . $query;
        $q0 = hrtime( true );
        $r = parent::query( $tq );
        if ( getenv( 'BED_CAPTURE' ) ) {
            $ms = ( hrtime( true ) - $q0 ) / 1e6;
            file_put_contents( getenv( 'BED_CAPTURE' ), self::$request_id . "\t" . implode( ',', $stack ) . "\t" . sprintf( '%.2f', $ms ) . "\t" . str_replace( [ "\r", "\n" ], ' ', $query ) . "\n", FILE_APPEND | LOCK_EX );
        }
        return $r;
    }

    /** The distinct participants on the stack, innermost first; "core" when no plugin or theme frame is there. */
    public static function participants() {
        if ( ! self::$plugins_dir ) {
            self::$plugins_dir = wp_normalize_path( WP_PLUGIN_DIR ) . '/';
            self::$themes_dir  = wp_normalize_path( get_theme_root() ) . '/';
        }
        $out = [];
        foreach ( debug_backtrace( DEBUG_BACKTRACE_IGNORE_ARGS ) as $f ) {
            if ( empty( $f['file'] ) ) continue;
            $file = str_replace( '\\', '/', $f['file'] );
            if ( str_starts_with( $file, self::$plugins_dir ) ) {
                $p = strtok( substr( $file, strlen( self::$plugins_dir ) ), '/' );
            } elseif ( str_starts_with( $file, self::$themes_dir ) ) {
                $p = 'theme:' . strtok( substr( $file, strlen( self::$themes_dir ) ), '/' );
            } else {
                continue;
            }
            if ( $p === 'bed-probe' && str_contains( $file, '/bed-probe/' ) ) { /* the test plugin counts as a plugin */ }
            if ( ! in_array( $p, $out, true ) ) $out[] = $p;
        }
        return $out ?: [ 'core' ];
    }
}

Bed_Attribution_DB::$request_id = substr( bin2hex( random_bytes( 6 ) ), 0, 12 );
$wpdb = new Bed_Attribution_DB( DB_USER, DB_PASSWORD, DB_NAME, DB_HOST );
register_shutdown_function( function () {
    if ( $log = getenv( 'BED_COST_LOG' ) ) {
        file_put_contents( $log, Bed_Attribution_DB::$request_id . "\t" . Bed_Attribution_DB::$queries . "\t" . sprintf( '%.1f', Bed_Attribution_DB::$walk_us ) . "\t" . ( $_SERVER['REQUEST_URI'] ?? '-' ) . "\n", FILE_APPEND | LOCK_EX );
    }
} );
