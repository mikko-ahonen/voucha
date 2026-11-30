<?php
/**
 * Plugin Name: Bed Bridge
 * Description: S6, the bridge. A plugin records an outbound call as an intent inside the request's
 * transaction, through the voucha kernel's SQL interface, and the runtime carries it out after the commit.
 * The site's data and the intent commit together or not at all, so a call whose outcome never arrives is a
 * recorded unknown with a declared policy rather than a second charge.
 */
defined( 'ABSPATH' ) || exit;

/**
 * Record an intent in the current transaction.
 *
 * @param string $spec    the effect specification the definition declares, e.g. 'card.charge'
 * @param array  $args    the payload the participant is asking for
 * @param string $key     the idempotency key; the same key is the same request to the participant
 * @return string|false   the event id the kernel assigned, or false when the kernel is not reachable
 */
function bed_intent( string $spec, array $args, string $key ) {
    global $wpdb;
    $tree = apply_filters( 'bed_intent_tree', getenv( 'BED_BRIDGE_TREE' ) ?: 'E8' );
    $node = apply_filters( 'bed_intent_node', getenv( 'BED_BRIDGE_NODE' ) ?: 'F1' );
    $payload = wp_json_encode( [ 'spec' => $spec, 'args' => $args, 'idempotency_key' => $key ] );
    $event_id = 'wp-' . $key;
    // One statement, inside whatever transaction the request already holds: the site's write and this
    // record share a fate. The kernel reads its inbox after the commit, so nothing is dispatched for a
    // request that rolled back, and nothing is lost for one that committed.
    $ok = $wpdb->query( $wpdb->prepare(
        "INSERT INTO event_log (event_id, tree_id, target_node_id, event_type, payload, status, correlation_key, actor)"
        . " VALUES (%s, %s, %s, %s, %s, 'pending', %s, %s)",
        $event_id, $tree, $node, 'FileReceived', $payload, $key, 'wordpress'
    ) );
    if ( $ok === false ) { return false; }
    do_action( 'bed_intent_recorded', $spec, $key );
    return $event_id;
}

/**
 * Scheduled work, taken off the page load. WordPress has no scheduler of its own: it checks for due
 * events on a visitor's request and spawns a loopback request to run them, so a visitor pays for the
 * site's maintenance and a site with no visitors never runs it. With the runtime beside the fleet the
 * schedule belongs there, and the page load stops spawning anything.
 */
if ( getenv( 'BED_CRON_EXTERNAL' ) && ! defined( 'DISABLE_WP_CRON' ) ) {
    define( 'DISABLE_WP_CRON', true );
}
add_action( 'bed_cron_ran', function ( $n ) {
    if ( $log = getenv( 'BED_CRON_LOG' ) ) {
        file_put_contents( $log, date( 'c' ) . "\tran\t$n\n", FILE_APPEND | LOCK_EX );
    }
} );

/** A test surface: write a site row and record an intent in the same request. */
add_action( 'rest_api_init', function () {
    register_rest_route( 'bed/v1', '/intent', [
        'methods' => 'GET', 'permission_callback' => '__return_true',
        'callback' => function ( $req ) {
            global $wpdb;
            $key = (string) ( $req->get_param( 'key' ) ?: 'bridge-' . wp_rand( 1000, 999999 ) );
            $t = $wpdb->prefix . 'bed_bridge_rows';
            // MySQL's dialect, as a plugin would write it: the driver is what translates it
            $wpdb->query( "CREATE TABLE IF NOT EXISTS $t (id bigint(20) unsigned NOT NULL AUTO_INCREMENT, note text NOT NULL, created datetime NOT NULL, PRIMARY KEY (id))" );
            $wpdb->query( $wpdb->prepare( "INSERT INTO $t (note, created) VALUES (%s, now())", 'bridge ' . $key ) );
            $site_row = (int) $wpdb->get_var( $wpdb->prepare( "SELECT count(*) FROM $t WHERE note = %s", 'bridge ' . $key ) );
            // The kill point, for the gate. It has to be a signal, not exit(): exit runs the shutdown
            // functions, and one of those is the span's own commit, so the request would end tidily and
            // prove nothing. SIGKILL leaves the transaction open and the connection dropped, which is
            // what a crashed worker does.
            if ( getenv( 'BED_BRIDGE_KILL' ) === 'between' ) { posix_kill( getmypid(), SIGKILL ); }
            $ev = bed_intent( 'card.charge', [ 'amount' => 1000 ], $key );
            if ( getenv( 'BED_BRIDGE_KILL' ) === 'before_commit' ) { posix_kill( getmypid(), SIGKILL ); }
            return [ 'key' => $key, 'site_rows' => $site_row, 'intent' => $ev ];
        },
    ] );
} );
