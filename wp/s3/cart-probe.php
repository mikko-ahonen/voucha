<?php
/**
 * Plugin Name: Bed Cart Probe
 * Description: S3 diagnosis. The cart's item survives in the session row and the row is read back, yet
 * WooCommerce reports an empty cart on PostgreSQL. The statements were compared and none answered
 * differently, so the loss is above SQL. This logs what the cart loader sees for each item in the session:
 * whether the product object is there, whether it says it exists, and whether it is purchasable.
 */
defined( 'ABSPATH' ) || exit;

function bed_cart_probe_log( $line ) {
    $f = getenv( 'BED_CART_LOG' ) ?: '/tmp/bed-cart.log';
    file_put_contents( $f, $line . "\n", FILE_APPEND | LOCK_EX );
}

add_action( 'woocommerce_cart_loaded_from_session', function ( $cart ) {
    $session = WC()->session ? WC()->session->get( 'cart' ) : null;
    $n = is_array( $session ) ? count( $session ) : -1;
    bed_cart_probe_log( sprintf( 'loaded: session items %d, cart items %d, session key %s',
        $n, count( $cart->get_cart() ), WC()->session ? WC()->session->get_customer_id() : '-' ) );
    if ( ! is_array( $session ) ) return;
    foreach ( $session as $key => $values ) {
        $id = $values['variation_id'] ?? 0;
        $id = $id ?: ( $values['product_id'] ?? 0 );
        $p = $id ? wc_get_product( $id ) : null;
        bed_cart_probe_log( sprintf( '  item %s: product %s -> %s, exists %s, purchasable %s, price %s, qty %s',
            substr( (string) $key, 0, 8 ), $id,
            $p ? get_class( $p ) : 'NULL',
            $p && $p->exists() ? 'yes' : 'no',
            $p && $p->is_purchasable() ? 'yes' : 'no',
            $p ? var_export( $p->get_price(), true ) : '-',
            $values['quantity'] ?? '-' ) );
    }
}, 1 );

add_action( 'woocommerce_remove_cart_item_from_session', function ( $key, $values ) {
    bed_cart_probe_log( '  removed from session: ' . substr( (string) $key, 0, 8 ) );
}, 10, 2 );
