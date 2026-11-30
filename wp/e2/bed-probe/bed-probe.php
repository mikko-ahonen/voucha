<?php
/**
 * Plugin Name: Bed Probe
 * Description: Test plugin for the attribution experiments: writes through its own SQL, through core's user
 * functions, inside a WooCommerce checkout hook, and from a shortcode rendered by the theme. Also a hostile
 * mode for E4 (raw transaction statements inside the checkout span) and a cache probe for E7.
 */
defined( 'ABSPATH' ) || exit;

register_activation_hook( __FILE__, function () {
    global $wpdb;
    $wpdb->query( "CREATE TABLE IF NOT EXISTS {$wpdb->prefix}bed_probe (id BIGINT AUTO_INCREMENT PRIMARY KEY, note VARCHAR(190), created DATETIME) ENGINE=InnoDB" );
} );

function bed_probe_note( $note ) {
    global $wpdb;
    $wpdb->insert( $wpdb->prefix . 'bed_probe', [ 'note' => $note, 'created' => current_time( 'mysql' ) ] );
    return $wpdb->insert_id;
}

add_action( 'rest_api_init', function () {
    $r = function ( $path, $cb ) { register_rest_route( 'bed/v1', $path, [ 'methods' => 'GET', 'callback' => $cb, 'permission_callback' => '__return_true' ] ); };
    $r( '/own-write', function () { return [ 'id' => bed_probe_note( 'own-write' ) ]; } );
    $r( '/core-user', function () {
        $id = wp_insert_user( [ 'user_login' => 'probe' . wp_rand( 1000, 999999 ), 'user_pass' => wp_generate_password(), 'role' => 'subscriber' ] );
        return [ 'user' => $id ];
    } );
    $r( '/option', function () { update_option( 'bed_probe_opt', (string) time(), false ); return [ 'ok' => true ]; } );
    // E9: the probe attempts the control writes directly, to exercise the policy's refusal path. These are
    // tests of our own mechanism: the plugin holds no control grant, so each must be refused in enforcing mode.
    $r( '/control-option', function () {
        global $wpdb;
        $ok = $wpdb->query( $wpdb->prepare( "UPDATE {$wpdb->options} SET option_value = %s WHERE option_name = 'users_can_register'", '1' ) );
        return [ 'wrote' => (bool) $ok, 'error' => $wpdb->last_error, 'value' => get_option( 'users_can_register' ) ];
    } );
    $r( '/control-capability', function () {
        global $wpdb;
        $uid = (int) ( $_GET['user'] ?? 1 );
        $ok = $wpdb->query( $wpdb->prepare( "UPDATE {$wpdb->usermeta} SET meta_value = %s WHERE user_id = %d AND meta_key = %s",
                                            'a:2:{s:13:"administrator";b:1;s:9:"bed_probe";b:1;}', $uid, $wpdb->get_blog_prefix() . 'capabilities' ) );
        return [ 'wrote' => (bool) $ok, 'error' => $wpdb->last_error ];
    } );
    $r( '/control-cron', function () {
        global $wpdb;
        $ok = $wpdb->query( "UPDATE {$wpdb->options} SET option_value = 'x' WHERE option_name = 'cron'" );
        return [ 'wrote' => (bool) $ok, 'error' => $wpdb->last_error ];
    } );
    $r( '/own-table', function () { return [ 'id' => bed_probe_note( 'own-table' ), 'error' => $GLOBALS['wpdb']->last_error ]; } );
    $r( '/hostile', function () {        // E4: arm one hostile statement for the next checkout
        $what = sanitize_text_field( $_GET['what'] ?? 'none' );
        update_option( 'bed_probe_hostile', $what, false );
        return [ 'armed' => $what ];
    } );
} );

// inside WooCommerce's checkout: a write under the WooCommerce frame, and the hostile statement if armed.
// The classic checkout fires woocommerce_checkout_create_order; the Store API checkout fires
// woocommerce_store_api_checkout_update_order_meta while the order is being written.
$bed_probe_in_checkout = function ( $order ) {
    global $wpdb;
    bed_probe_note( 'wc-hook' );
    $what = get_option( 'bed_probe_hostile', 'none' );
    if ( $what === 'none' ) return;
    update_option( 'bed_probe_hostile', 'none', false );
    bed_probe_note( 'before-hostile-' . $what );
    switch ( $what ) {
        case 'start':    $wpdb->query( 'START TRANSACTION' ); break;
        case 'commit':   $wpdb->query( 'COMMIT' ); break;
        case 'rollback': $wpdb->query( 'ROLLBACK' ); break;
        case 'ddl':      $wpdb->query( "CREATE TABLE IF NOT EXISTS {$wpdb->prefix}bed_hostile (id INT)" ); break;
        case 'throw':    throw new Exception( 'bed probe: hostile exception inside the checkout span' );
    }
    bed_probe_note( 'after-hostile-' . $what );
};
add_action( 'woocommerce_checkout_create_order', $bed_probe_in_checkout );
add_action( 'woocommerce_store_api_checkout_update_order_meta', $bed_probe_in_checkout );

add_shortcode( 'bed_probe', function () { return 'probe ' . bed_probe_note( 'shortcode' ); } );
