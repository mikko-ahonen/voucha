<?php
/**
 * I3: the guest. One plugin in a runtime of its own, with a shim where WordPress would be.
 *
 * It does not load WordPress. Hook registration and dispatch are its own business and are implemented
 * here; every other WordPress function is a generated stub that forwards to the host. Values cross as
 * PHP serialisations, which I9 measured as safe for a plugin's hooks.
 *
 * Usage: guest.php <socket path> <wordpress root> <plugin slug> <shim file>
 */
error_reporting( E_ALL );
ini_set( 'display_errors', 'stderr' );

final class Bed_Guest {
    public static $sock = null;
    public static $hooks = [];          // hook => priority => [callbacks]
    public static $calls = 0, $pure_calls = 0, $hook_runs = 0, $failed = 0, $nested = 0;
    public static $current = [];        // hooks being dispatched, to keep a loop from forming

    public static function log( $m ) { fwrite( STDERR, "guest: $m\n" ); }

    public static function send( array $msg ) {
        fwrite( self::$sock, json_encode( $msg ) . "\n" );
        fflush( self::$sock );
    }

    public static function recv() {
        $line = fgets( self::$sock );
        if ( $line === false ) return null;
        return json_decode( $line, true );
    }

    /**
     * A WordPress function the shim does not implement: ask the host. While waiting for the answer the
     * guest must keep serving, because WordPress's dispatch is re-entrant. The plugin's callback fires a
     * hook, the host runs everyone listening on it, and one of those listeners is another of this plugin's
     * callbacks, which arrives here as a dispatch while this call is still outstanding. A plain
     * request-and-answer protocol deadlocks there, and it did: every page stalled for exactly the socket
     * timeout of fifteen seconds, whatever the crossing count.
     */
    public static function call( string $fn, array $args, string $kind = 'state' ) {
        self::$calls++;
        if ( $kind === 'pure' ) self::$pure_calls++;
        $payload = @base64_encode( @serialize( $args ) );
        if ( $payload === false ) { self::$failed++; return null; }
        self::send( [ 't' => 'call', 'fn' => $fn, 'args' => $payload, 'skip' => array_keys( self::$current ) ] );
        while ( true ) {
            $r = self::recv();
            if ( ! is_array( $r ) ) { self::$failed++; return null; }
            if ( ( $r['t'] ?? '' ) === 'ret' ) {
                return $r['v'] === null ? null : @unserialize( base64_decode( $r['v'] ) );
            }
            if ( ( $r['t'] ?? '' ) === 'hook' ) {
                self::$nested++;
                $a = @unserialize( base64_decode( $r['args'] ) );
                $v = self::dispatch( $r['hook'], is_array( $a ) ? $a : [ $a ] );
                self::send( [ 't' => 'ret', 'v' => base64_encode( @serialize( $v ) ) ] );
                continue;
            }
            self::$failed++;
            return null;
        }
    }

    /** Run this plugin's own callbacks for a hook the host dispatched. */
    public static function dispatch( string $hook, array $args ) {
        self::$hook_runs++;
        self::$current[ $hook ] = true;
        $value = $args[0] ?? null;
        if ( isset( self::$hooks[ $hook ] ) ) {
            $prios = self::$hooks[ $hook ];
            ksort( $prios );
            foreach ( $prios as $cbs ) {
                foreach ( $cbs as $cb ) {
                    $n = $cb['accepted'];
                    $pass = $args;
                    $pass[0] = $value;
                    $pass = array_slice( $pass, 0, max( 1, $n ) );
                    try { $out = call_user_func_array( $cb['fn'], $pass ); }
                    catch ( Throwable $e ) { self::log( "callback threw on $hook: " . $e->getMessage() ); continue; }
                    if ( $out !== null ) $value = $out;
                }
            }
        }
        unset( self::$current[ $hook ] );
        return $value;
    }

    public static function registered(): array {
        $out = [];
        foreach ( self::$hooks as $hook => $prios ) {
            foreach ( $prios as $prio => $cbs ) {
                $n = 1;
                foreach ( $cbs as $cb ) $n = max( $n, $cb['accepted'] );
                $out[] = [ 'hook' => $hook, 'priority' => $prio, 'accepted' => $n ];
            }
        }
        return $out;
    }
}

// --- the hook half of the shim, which is the guest's own business ---------------------------------------
function add_filter( $hook, $cb, $priority = 10, $accepted = 1 ) {
    Bed_Guest::$hooks[ $hook ][ $priority ][] = [ 'fn' => $cb, 'accepted' => $accepted ];
    return true;
}
function add_action( $hook, $cb, $priority = 10, $accepted = 1 ) { return add_filter( $hook, $cb, $priority, $accepted ); }
function remove_filter( $hook, $cb, $priority = 10 ) {
    if ( ! isset( Bed_Guest::$hooks[ $hook ][ $priority ] ) ) return false;
    foreach ( Bed_Guest::$hooks[ $hook ][ $priority ] as $i => $e ) {
        if ( $e['fn'] === $cb ) { unset( Bed_Guest::$hooks[ $hook ][ $priority ][ $i ] ); return true; }
    }
    return false;
}
function remove_action( $hook, $cb, $priority = 10 ) { return remove_filter( $hook, $cb, $priority ); }
function has_filter( $hook, $cb = false ) { return ! empty( Bed_Guest::$hooks[ $hook ] ); }
function has_action( $hook, $cb = false ) { return has_filter( $hook, $cb ); }
function current_filter() { return array_key_last( Bed_Guest::$current ) ?? false; }
function doing_filter( $hook = null ) { return $hook === null ? (bool) Bed_Guest::$current : isset( Bed_Guest::$current[ $hook ] ); }
function doing_action( $hook = null ) { return doing_filter( $hook ); }
function did_action( $hook ) { return 0; }
/** A hook the guest fires reaches the host, which runs everyone else and skips the guest's own proxy. */
function apply_filters( $hook, $value = null, ...$rest ) {
    return Bed_Guest::call( '__bed_apply_filters', array_merge( [ $hook, $value ], $rest ) );
}
function do_action( $hook, ...$args ) {
    Bed_Guest::call( '__bed_do_action', array_merge( [ $hook ], $args ) );
}
function apply_filters_ref_array( $hook, $args ) { return Bed_Guest::call( '__bed_apply_filters', array_merge( [ $hook ], (array) $args ) ); }
function do_action_ref_array( $hook, $args ) { Bed_Guest::call( '__bed_do_action', array_merge( [ $hook ], (array) $args ) ); }

// --- connect, take the handshake, load the plugin -------------------------------------------------------
[ , $sockpath, $root, $slug, $shim ] = $argv;
require $shim;

$server = @stream_socket_server( "unix://$sockpath", $errno, $errstr );
if ( ! $server ) { fwrite( STDERR, "guest: cannot listen on $sockpath: $errstr\n" ); exit( 1 ); }
Bed_Guest::log( "listening on $sockpath for $slug" );

// The plugin is loaded once in the parent and each connection is served by a fork of it. A long-lived
// worker would otherwise carry one request's plugin state into the next, which it did: the first request
// reported one hook registration and the second reported five, because the first request's dispatches had
// added more. A request must not inherit that. Forking also pays the load cost once.
$prefork = function_exists( 'pcntl_fork' );
while ( true ) {
    $conn = @stream_socket_accept( $server, -1 );
    if ( ! $conn ) continue;
    if ( $prefork ) {
        $pid = pcntl_fork();
        if ( $pid > 0 ) { fclose( $conn ); pcntl_waitpid( $pid, $st, WNOHANG ); continue; }
        if ( $pid < 0 ) { Bed_Guest::log( 'fork failed; serving in the parent' ); }
        else { fclose( $server ); }
    }
    Bed_Guest::$sock = $conn;
    $loaded = false;
    while ( true ) {
        $m = Bed_Guest::recv();
        if ( $m === null ) break;
        switch ( $m['t'] ?? '' ) {
            case 'load':
                foreach ( (array) ( $m['constants'] ?? [] ) as $k => $v ) {
                    if ( ! defined( $k ) ) define( $k, $v );
                }
                // the globals the plugin reads, copied in at the handshake: a guest has no symbol table
                // of WordPress's, and classic-editor compares $wp_version before registering anything
                foreach ( (array) ( $m['globals'] ?? [] ) as $k => $v ) {
                    $GLOBALS[ $k ] = $v === null ? null : @unserialize( base64_decode( $v ) );
                }
                if ( ! $loaded ) {
                    $main = "$root/wp-content/plugins/$slug/" . ( $m['main'] ?? "$slug.php" );
                    try { require $main; $loaded = true; }
                    catch ( Throwable $e ) { Bed_Guest::log( 'load failed: ' . $e->getMessage() ); }
                }
                Bed_Guest::send( [ 't' => 'ret', 'v' => base64_encode( serialize( Bed_Guest::registered() ) ) ] );
                break;
            case 'hook':
                $args = @unserialize( base64_decode( $m['args'] ) );
                $v = Bed_Guest::dispatch( $m['hook'], is_array( $args ) ? $args : [ $args ] );
                Bed_Guest::send( [ 't' => 'ret', 'v' => base64_encode( serialize( $v ) ) ] );
                break;
            case 'stats':
                Bed_Guest::send( [ 't' => 'ret', 'v' => base64_encode( serialize( [
                    'calls' => Bed_Guest::$calls, 'pure' => Bed_Guest::$pure_calls,
                    'hook_runs' => Bed_Guest::$hook_runs, 'failed' => Bed_Guest::$failed,
                    'nested' => Bed_Guest::$nested ] ) ) ] );
                break;
            case 'bye': break 2;
        }
    }
    fclose( $conn );
    if ( $prefork ) exit( 0 );    // the fork serves one connection and goes
}
