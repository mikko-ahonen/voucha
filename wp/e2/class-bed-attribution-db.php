<?php
/**
 * The broker in the drop-in: attribution by the stack rule, the transaction protocol of the design's
 * section 7, the policy check of section 8, and the statement capture. One class, so that the MySQL
 * drop-in and the PostgreSQL driver enforce the same rules rather than two copies of them. Everything
 * that touches the database goes through execute(), which is what the PostgreSQL driver overrides.
 */
defined( 'ABSPATH' ) || exit;

/**
 * The execution context of this request, for I6: which paths a participant's statements run in.
 * The render path is what a visitor sees; the rest enters with a narrow interface and is a candidate
 * for a boundary the render path never pays for.
 */
function bed_request_context() {
    $uri = $_SERVER['REQUEST_URI'] ?? '';
    $script = $_SERVER['SCRIPT_NAME'] ?? '';
    if ( PHP_SAPI === 'cli' ) return 'cli';
    if ( str_contains( $script, 'wp-cron.php' ) || ! empty( $_GET['doing_wp_cron'] ) ) return 'cron';
    if ( str_contains( $script, 'admin-ajax.php' ) ) return 'ajax';
    if ( str_starts_with( $uri, '/wp-json/' ) || ! empty( $_GET['rest_route'] ) ) return 'rest';
    if ( str_contains( $script, 'wp-login.php' ) ) return 'login';
    if ( str_contains( $uri, '/wp-admin/' ) ) return 'admin';
    return 'render';
}

class Bed_Attribution_DB extends wpdb {
    public static $request_id;
    public static $bed_queries = 0;
    public static $walk_us = 0.0;
    public static $depth = 0;           // what the raw statements through this connection imply (E2 count)
    private static $plugins_dir;
    private static $themes_dir;

    // --- E4: the broker rules in the drop-in (BED_RULES=1) and the request span (BED_SPAN=1) ---------------
    public static $levels = [];         // open levels: each ['owner' => stack as string, 'sp' => savepoint name or null]
    public static $refused = 0;
    public static $span_failed = false; // a refused statement or an error inside the span: roll back at the end
    private static $sp_seq = 0;

    private static function rules() { return (bool) getenv( 'BED_RULES' ); }
    /** Does this database keep a transaction open across DDL? MySQL does not; PostgreSQL does. */
    protected static function ddl_in_span_allowed() { return false; }
    /** Does the driver undo a failed statement by itself, so that the span need not end? */
    protected static function contains_failed_statements() { return false; }
    private static function span_mode() { return (bool) getenv( 'BED_SPAN' ); }
    private static function kind( $query ) {
        $u = strtoupper( ltrim( substr( $query, 0, 24 ) ) );
        foreach ( [ 'START TRANSACTION' => 'start', 'BEGIN' => 'start', 'COMMIT' => 'commit', 'ROLLBACK' => 'rollback',
                    'SAVEPOINT' => 'savepoint', 'RELEASE' => 'release',
                    'CREATE' => 'ddl', 'ALTER' => 'ddl', 'DROP' => 'ddl', 'TRUNCATE' => 'ddl', 'RENAME' => 'ddl',
                    'INSERT' => 'write', 'UPDATE' => 'write', 'DELETE' => 'write', 'REPLACE' => 'write' ] as $k => $v ) {
            if ( str_starts_with( $u, $k ) ) return $v;
        }
        return 'other';
    }
    private static function refuse( $why, $query ) {   // rule 4: the issuer gets an error, the span is unchanged
        self::$refused++;
        if ( $log = getenv( 'BED_RULES_LOG' ) ) file_put_contents( $log, self::$request_id . "\trefused\t$why\t" . substr( str_replace( "\n", ' ', $query ), 0, 120 ) . "\n", FILE_APPEND | LOCK_EX );
    }
    private static function note( $what ) {
        if ( $log = getenv( 'BED_RULES_LOG' ) ) file_put_contents( $log, self::$request_id . "\t$what\n", FILE_APPEND | LOCK_EX );
    }

    /** Apply the rules to one statement. Returns the statement to run, or null to refuse it. */
    private function apply_rules( $query, $stack ) {
        $kind = self::kind( $query );
        $owner = implode( ',', $stack );
        $open = count( self::$levels ) > 0;
        // the request span: opened by the shim at the first write, owned by nobody on the stack
        if ( self::span_mode() && ! $open && ( $kind === 'write' || $kind === 'start' ) ) {
            $this->raw( 'START TRANSACTION' );
            self::$levels[] = [ 'owner' => '<request>', 'sp' => null ];
            self::note( 'span opened' );
            $open = true;
            if ( $kind === 'start' ) { $kind = 'start'; }   // falls through: the participant's own start becomes a savepoint
        }
        if ( ! self::rules() ) return $query;
        switch ( $kind ) {
            case 'start':
                if ( ! $open ) { self::$levels[] = [ 'owner' => $owner, 'sp' => null ]; return $query; }       // rule 1
                $sp = 'bed_' . ( ++self::$sp_seq );                                                           // rule 2
                self::$levels[] = [ 'owner' => $owner, 'sp' => $sp ];
                return "SAVEPOINT $sp";
            case 'commit': case 'rollback':
                if ( ! $open ) return $query;                                                                  // autocommit: a no-op for MySQL
                $top = self::$levels[ count( self::$levels ) - 1 ];
                if ( $top['owner'] !== $owner ) { self::refuse( "$kind from $owner, level owned by {$top['owner']}", $query ); return null; }  // rule 4
                array_pop( self::$levels );
                if ( $top['sp'] === null ) return $query;                                                      // rule 3 at depth one
                return ( $kind === 'commit' ? 'RELEASE SAVEPOINT ' : 'ROLLBACK TO SAVEPOINT ' ) . $top['sp'];   // rule 3 above depth one
            case 'ddl':
                // rule 5. MySQL commits the open transaction when a participant runs DDL, which ends the
                // span without anyone asking, so the statement is refused. PostgreSQL's DDL is
                // transactional, so the driver for it relaxes this and the statement runs inside the span.
                if ( $open && ! static::ddl_in_span_allowed() ) { self::refuse( "DDL inside a span from $owner", $query ); return null; }
                return $query;
            case 'savepoint': case 'release':
                return $query;   // a participant's own savepoints pass through; MySQL scopes them to the transaction
            default:
                return $query;
        }
    }

    public static $status = null;       // the last status WordPress sent (status_header filter); http_response_code() is unreliable at shutdown
    /** The shim's own statements bypass the rules and the tags. */
    public function raw( $sql ) { return $this->execute( $sql ); }

    /**
     * Run one statement as written. Everything above this line is the broker: attribution, the transaction
     * protocol, the policy and the capture. Below it is the database. The PostgreSQL driver overrides this
     * method and nothing else of the broker, so the rules it enforces are the same rules.
     */
    protected function execute( $sql ) { return parent::query( $sql ); }

    /** Rule 7, and the request span's end: commit when the request ended well, roll back otherwise. */
    public static function end_request() {
        global $wpdb;
        self::note( 'end_request: levels ' . count( self::$levels ) . ', status ' . var_export( self::$status, true ) . ', wpdb ' . ( $wpdb instanceof self ? 'shim' : get_class( $wpdb ) ) );
        if ( ! self::$levels ) return;
        $status = self::$status ?? ( function_exists( 'http_response_code' ) ? http_response_code() : false );
        $fatal = error_get_last();
        $fatal = $fatal && in_array( $fatal['type'], [ E_ERROR, E_CORE_ERROR, E_COMPILE_ERROR, E_USER_ERROR, E_RECOVERABLE_ERROR ], true );
        $ok = ! self::$span_failed && ( $status === false || $status === null || $status < 400 ) && ! $fatal;
        $wpdb->raw( $ok ? 'COMMIT' : 'ROLLBACK' );
        self::note( ( $ok ? 'span committed' : 'span rolled back' ) . ' at request end, status ' . var_export( $status, true ) . ', levels closed ' . count( self::$levels ) );
        self::$levels = [];
        if ( ! $ok && function_exists( 'wp_cache_flush_runtime' ) ) { wp_cache_flush_runtime(); }   // E7: no value from a rolled-back write survives
        if ( function_exists( 'bed_cache_end_request' ) ) bed_cache_end_request( $ok );               // E7: the persistent cache's write-behind
    }

    public function query( $query ) {
        $t = hrtime( true );
        $stack = self::participants();
        self::$walk_us += ( hrtime( true ) - $t ) / 1000;
        self::$bed_queries++;
        $u = strtoupper( ltrim( substr( $query, 0, 40 ) ) );
        if ( str_starts_with( $u, 'START TRANSACTION' ) || str_starts_with( $u, 'BEGIN' ) ) { self::$depth++; }
        elseif ( str_starts_with( $u, 'COMMIT' ) || str_starts_with( $u, 'ROLLBACK' ) ) { self::$depth = max( 0, self::$depth - 1 ); }
        if ( ( self::rules() || self::span_mode() ) && ! str_contains( $query, '/* bed ' ) ) {
            $query = $this->apply_rules( $query, $stack );
            if ( $query === null ) { $this->last_error = 'bed: statement refused by the broker rules'; return false; }
        }
        // The grants (design 8.1 to 8.3). Enforced when BED_GRANTS is set; otherwise checked and logged,
        // which is learning mode. The check is on the whole stack, not the nearest participant.
        if ( class_exists( 'Bed_Policy' ) && ! str_contains( $query, '/* bed ' ) ) {
            $verdict = Bed_Policy::check( $stack, $query );
            if ( $verdict[0] === 'refuse' ) {
                self::note( ( getenv( 'BED_GRANTS' ) ? 'refused' : 'would refuse' ) . "\t" . $verdict[1] . "\t" . substr( str_replace( "\n", ' ', $query ), 0, 120 ) );
                if ( getenv( 'BED_GRANTS' ) ) {
                    self::$refused++;
                    $this->last_error = 'bed: ' . $verdict[1];
                    return false;
                }
            }
        }
        // the tag goes at the end: wpdb::query classifies the statement by its first word (insert_id, rows_affected)
        $tag = ' /* bed p=' . $stack[0] . ' s=' . implode( ',', $stack ) . ' r=' . self::$request_id . ' d=' . self::$depth . ' */';
        $tq = $query . $tag;
        $q0 = hrtime( true );
        $r = $this->execute( $tq );
        if ( $r === false && self::$levels && self::rules() ) {
            // A statement that fails inside the span. Whether that has to end the span depends on the
            // database. On MySQL a failed statement leaves the transaction open but the broker cannot undo
            // it, so the conservative rule holds and the span rolls back at the end. Where the driver runs
            // each statement behind a savepoint of its own, the failure is already undone and the rest of
            // the request is sound, so the span may still commit. WordPress needs this: a plugin issues a
            // statement it expects to fail on nearly every request, dbDelta and Elementor's table check
            // among them, and ending the request over it would lose the visitor's cart.
            if ( static::contains_failed_statements() ) {
                self::note( 'failed statement contained by a savepoint: ' . substr( (string) $this->last_error, 0, 80 ) );
            } else {
                self::$span_failed = true;
                self::note( 'error inside the span: ' . substr( (string) $this->last_error, 0, 100 ) );
            }
        }
        if ( getenv( 'BED_CAPTURE' ) ) {
            $ms = ( hrtime( true ) - $q0 ) / 1e6;
            file_put_contents( getenv( 'BED_CAPTURE' ), self::$request_id . "\t" . implode( ',', $stack ) . "\t" . sprintf( '%.2f', $ms ) . "\t" . str_replace( [ "\r", "\n" ], ' ', $query ) . "\n", FILE_APPEND | LOCK_EX );
        }
        return $r;
    }
    /** The distinct participants on the stack, innermost first; "core" when no plugin or theme frame is there. */
    public static function participants() {
        if ( ! self::$plugins_dir ) {   // WP_CONTENT_DIR is set before the drop-in loads; the plugin and theme constants are not
            self::$plugins_dir = str_replace( '\\', '/', WP_CONTENT_DIR ) . '/plugins/';
            self::$themes_dir  = str_replace( '\\', '/', WP_CONTENT_DIR ) . '/themes/';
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

