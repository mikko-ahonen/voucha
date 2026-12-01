<?php
/**
 * Plugin Name: Bed Contend
 * Description: S8, contention. Two endpoints that write named option rows in a stated order, so two
 * requests can be made to want the same rows at the same time. The broker holds one transaction open for
 * the whole request, which means a row this request writes stays locked until the request ends. That is
 * the design, and this is how we find out what it costs and what it breaks.
 */
defined( 'ABSPATH' ) || exit;

add_action( 'rest_api_init', function () {
    /**
     * Write the named rows in the order given, then a witness row last.
     *
     * The witness is what makes a lost write visible. A request that answers 200 has told the client its
     * work is done, so the witness it wrote last must be readable afterwards. If it is not, the span was
     * rolled back under a request that reported success, and the client has no way to know.
     */
    register_rest_route( 'bed/v1', '/contend', [
        'methods'  => 'GET',
        'permission_callback' => '__return_true',
        'callback' => function ( $req ) {
            global $wpdb;
            $rows    = array_filter( array_map( 'trim', explode( ',', (string) $req->get_param( 'rows' ) ) ) );
            $hold    = (int) $req->get_param( 'hold' );
            $witness = (string) $req->get_param( 'witness' );
            $value   = $witness ?: wp_generate_uuid4();
            $errors = [];
            $stuck  = [];
            // A witness written before the contended rows as well as after. The span can lose its middle
            // without losing its ends: each statement inside the span runs under a savepoint, so a
            // statement the database kills is rolled back to that savepoint and the span carries on. A
            // witness at the end therefore cannot see a write that was taken away in the middle.
            if ( $witness ) update_option( "bed_first_$witness", $value, false );
            foreach ( $rows as $i => $r ) {
                if ( $i > 0 && $hold > 0 ) usleep( $hold * 1000 );   // long enough for the other request to take its first row
                $wpdb->last_error = '';
                update_option( "bed_row_$r", $value, false );
                if ( $wpdb->last_error ) $errors[ $r ] = $wpdb->last_error;
            }
            // Read each row back inside the same transaction, which sees this request's own uncommitted
            // writes. A row that does not hold what this request just wrote to it was written and then
            // lost, and the request is about to answer 200 anyway.
            foreach ( $rows as $r ) {
                $got = $wpdb->get_var( $wpdb->prepare(
                    "SELECT option_value FROM {$wpdb->options} WHERE option_name = %s", "bed_row_$r" ) );
                $stuck[ $r ] = ( (string) $got === (string) $value );
            }
            if ( $witness ) update_option( "bed_witness_$witness", $value, false );
            // A rollback on demand, so the answer the client gets can be checked without having to win
            // a race first.
            if ( $req->get_param( 'fail' ) ) Bed_Attribution_DB::$span_failed = true;
            return [
                'rows'    => $rows,
                'witness' => $witness,
                'stuck'   => $stuck,
                'errors'  => $errors,
                'error'   => $wpdb->last_error,
            ];
        },
    ] );

    /** Which witnesses are readable. Run after the writers have finished, in a request of its own. */
    register_rest_route( 'bed/v1', '/witness', [
        'methods'  => 'GET',
        'permission_callback' => '__return_true',
        'callback' => function ( $req ) {
            $out = [];
            $which = preg_replace( '/[^a-z]/', '', (string) ( $req->get_param( 'which' ) ?: 'witness' ) );
            foreach ( array_filter( explode( ',', (string) $req->get_param( 'names' ) ) ) as $n ) {
                $out[ $n ] = get_option( "bed_{$which}_$n", null ) !== null;
            }
            return $out;
        },
    ] );
} );
