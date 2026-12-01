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
 * With BED_GRANTS=1 the policy of design 8.1 to 8.3 is enforced (E9; without it, checked and logged,
 * which is learning mode). With BED_RULES=1 the broker rules of the design's section 7 are applied here (E4), and with BED_SPAN=1 the
 * shim opens a span at a request's first write and ends it at shutdown: commit on a response below 400, rollback
 * otherwise (the request-scoped transaction the design lists as an option).
 *
 * Tags travel as a trailing comment: /* bed p=<innermost> s=<a,b,c> r=<request id> d=<depth> *\/
 * Cost is measured per query (microseconds of the stack walk) and written at shutdown to BED_COST_LOG.
 */
require_once ABSPATH . WPINC . '/class-wpdb.php';
// The policy check (design 8.2, E9). Present only when the experiment installs it.
if ( file_exists( WP_CONTENT_DIR . '/bed-policy.php' ) ) require_once WP_CONTENT_DIR . '/bed-policy.php';

// The broker itself, shared with the PostgreSQL driver.
require_once ( file_exists( WP_CONTENT_DIR . '/class-bed-attribution-db.php' )
    ? WP_CONTENT_DIR . '/class-bed-attribution-db.php'
    : '/src/wp/e2/class-bed-attribution-db.php' );


Bed_Attribution_DB::$request_id = substr( bin2hex( random_bytes( 6 ) ), 0, 12 ) . '/' . bed_request_context();
$wpdb = new Bed_Attribution_DB( DB_USER, DB_PASSWORD, DB_NAME, DB_HOST );
// The broker's hooks are not registered here. WordPress requires this file from require_wp_db(), which
// runs before wp-includes/plugin.php, so add_filter does not exist yet: a hook registered at this point is
// a fatal error, and a hook guarded by function_exists is silently never registered. Bed_Attribution_DB
// wires them from the first statement instead.
// The drop-in loads before WordPress registers its own shutdown hook, and WooCommerce saves the session on that
// hook, so the span's end is registered from inside the first shutdown callback: PHP runs it after the ones
// registered before it, WordPress's included.
register_shutdown_function( function () {
    register_shutdown_function( function () { Bed_Attribution_DB::end_request(); } );
    if ( $log = getenv( 'BED_COST_LOG' ) ) {
        file_put_contents( $log, Bed_Attribution_DB::$request_id . "\t" . Bed_Attribution_DB::$bed_queries . "\t" . sprintf( '%.1f', Bed_Attribution_DB::$walk_us ) . "\t" . ( $_SERVER['REQUEST_URI'] ?? '-' ) . "\n", FILE_APPEND | LOCK_EX );
    }
} );
