<?php
/**
 * Plugin Name: Bed Ops
 * Description: S7, operation. The WP-CLI surface a host drives: see the broker's state, propose a policy
 * from what the capture observed, switch a site between learning and enforcing, and read the refusals.
 * The owner never touches any of it.
 */
defined( 'ABSPATH' ) || exit;
if ( ! defined( 'WP_CLI' ) || ! WP_CLI ) return;

class Bed_Ops_Command {
    private function policy_path() { return getenv( 'BED_POLICY' ) ?: WP_CONTENT_DIR . '/bed-policy.json'; }
    private function mode() {
        if ( getenv( 'BED_GRANTS' ) ) return 'enforcing';
        return file_exists( $this->policy_path() ) ? 'learning' : 'off';
    }
    /** The broker's state on this site. */
    public function status() {
        $p = $this->policy_path();
        $pol = file_exists( $p ) ? json_decode( (string) file_get_contents( $p ), true ) : null;
        WP_CLI::line( 'mode:            ' . $this->mode() );
        WP_CLI::line( 'drop-in:         ' . ( file_exists( WP_CONTENT_DIR . '/db.php' ) ? 'installed' : 'MISSING' ) );
        WP_CLI::line( 'policy:          ' . ( $pol ? count( $pol['participants'] ?? [] ) . ' participants, ' . count( $pol['control'] ?? [] ) . ' control tables' : 'none' ) );
        WP_CLI::line( 'control grants:  ' . implode( ', ', array_keys( array_filter( $pol['participants'] ?? [], fn( $e ) => ! empty( $e['control'] ) ) ) ) ?: '(none)' );
        $log = getenv( 'BED_RULES_LOG' );
        WP_CLI::line( 'refusal log:     ' . ( $log && file_exists( $log ) ? $log . ' (' . count( file( $log ) ) . ' lines)' : 'not configured' ) );
    }
    /**
     * Propose a policy from a capture, for the operator to approve. Control grants are never proposed.
     * ## OPTIONS
     * [--capture=<file>] : the capture to read; defaults to the configured one
     */
    public function propose( $args, $assoc ) {
        $cap = $assoc['capture'] ?? getenv( 'BED_CAPTURE' );
        if ( ! $cap || ! file_exists( $cap ) ) WP_CLI::error( 'no capture to read; run the site in learning mode first' );
        $out = $this->policy_path();
        exec( sprintf( 'python3 /src/wp/e9/policy.py %s --out %s 2>&1', escapeshellarg( $cap ), escapeshellarg( $out ) ), $lines, $rc );
        if ( $rc !== 0 ) WP_CLI::error( 'the proposal failed: ' . implode( ' ', $lines ) );
        foreach ( $lines as $l ) WP_CLI::line( $l );
        WP_CLI::success( "proposed into $out; review it, then switch to enforcing" );
    }
    /**
     * The refusals the broker recorded, newest last.
     * ## OPTIONS
     * [--limit=<n>] : how many to show
     */
    public function refusals( $args, $assoc ) {
        $log = getenv( 'BED_RULES_LOG' );
        if ( ! $log || ! file_exists( $log ) ) WP_CLI::error( 'no refusal log configured (BED_RULES_LOG)' );
        $lines = array_values( array_filter( file( $log ), fn( $l ) => str_contains( $l, 'refused' ) ) );
        $n = (int) ( $assoc['limit'] ?? 20 );
        foreach ( array_slice( $lines, -$n ) as $l ) WP_CLI::line( rtrim( $l ) );
        WP_CLI::line( sprintf( '-- %d refusals in total', count( $lines ) ) );
    }
    /** What the host must set to switch mode; printed rather than done, because the host owns the process. */
    public function mode_help() {
        WP_CLI::line( 'learning:  BED_POLICY=<file>                 (checks and logs, refuses nothing)' );
        WP_CLI::line( 'enforcing: BED_POLICY=<file> BED_GRANTS=1     (refuses what the policy does not grant)' );
        WP_CLI::line( 'the span:  BED_SPAN=1 BED_RULES=1            (one transaction per request, protocol on)' );
        WP_CLI::line( 'current:   ' . $this->mode() );
    }
}
WP_CLI::add_command( 'bed', 'Bed_Ops_Command' );
