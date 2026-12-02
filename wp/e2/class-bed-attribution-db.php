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
    private static $ob_level = 0;       // the output buffer the span owns, so a rollback can still change the answer

    /**
     * Does this error mean the database withdrew work the request had already done?
     *
     * A statement that fails because it was wrong is contained: it did nothing, the savepoint undoes the
     * nothing, and the request carries on sound. A statement that fails because the database broke a
     * deadlock is not. Its write is gone, the request is going on to use what it thinks it wrote, and on
     * MySQL the whole transaction went with it. The distinction cannot be left to the driver's general
     * relaxation, because the relaxation exists for the first kind and this is the second.
     */
    protected static function withdrawn( $err ) {
        $e = strtolower( (string) $err );
        foreach ( [ 'deadlock', 'could not serialize', 'current transaction is aborted',
                    'lock wait timeout', 'restart transaction', 'canceling statement due to',
                    'server has gone away', 'lost connection' ] as $sig ) {
            if ( str_contains( $e, $sig ) ) return true;
        }
        return false;
    }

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
    private static $wired = false;

    /**
     * Register the hooks the broker needs. Called from the first statement, which is the earliest point
     * every driver reaches.
     *
     * This belongs to the broker and not to a drop-in. WordPress allows one wp-content/db.php, and the
     * two drivers are two different files in that slot: a hook added to one of them is simply absent on
     * the other, which is how the output-buffer handover below came to work on MySQL and do nothing on
     * PostgreSQL. Everything the rules depend on is wired here instead, where both drivers inherit it.
     */
    public static function wire() {
        if ( self::$wired || ! function_exists( 'add_filter' ) ) return;
        self::$wired = true;
        // The status WordPress settled on. Rule 7 commits below 400 and rolls back at or above it, so it
        // needs the status the request actually sent and not whatever the SAPI reports at shutdown.
        add_filter( 'status_header', function ( $header, $code ) { self::$status = (int) $code; return $header; }, 10, 2 );
        if ( ! self::span_mode() || getenv( 'BED_STREAM' ) ) return;
        // WordPress flushes every output buffer at shutdown priority 1, before the span has decided
        // whether it is committing. A span that rolls back then has no way left to tell the client,
        // because the page and the headers have already gone. With a span open the broker owns the
        // flush and performs it after rule 7 has ruled.
        $own = function () { remove_action( 'shutdown', 'wp_ob_end_flush_all', 1 ); };
        add_action( 'init', $own, 0 );
        add_action( 'rest_api_init', $own, 0 );
        add_action( 'admin_init', $own, 0 );
        $own();
        self::note( 'broker hooks wired' );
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
            // Hold the answer while the span is open. Rule 7 can decide at the end of the request that
            // the span must roll back, and by then WordPress has long since settled on a status and a
            // page. Without a buffer to discard there is no way left to tell the client, and a client
            // told 200 over a rollback has been given the one answer that is never true.
            // BED_STREAM gives the answer back its streaming, and gives up the ability to correct it:
            // a span that rolls back then cannot change a status the client already has. It exists so the
            // cost of holding the answer can be measured against not holding it.
            if ( ! getenv( 'BED_STREAM' ) && ! headers_sent() && self::$ob_level === 0 && php_sapi_name() !== 'cli' ) {
                ob_start();
                self::$ob_level = ob_get_level();
            }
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

    /**
     * Whether execute() reaches wpdb::query(), which applies the query filter on its own.
     *
     * True here, because the default execute() is wpdb::query(). A driver that runs the statement itself
     * says false and the broker applies the filter instead, so a plugin's filter runs exactly once either
     * way. The MySQL path sees the statement with the broker's tag on it, which is one application too
     * late to be tidy but is what it has always done; the PostgreSQL path sees the statement the caller
     * wrote, which is what a filter is for.
     */
    protected static function execute_applies_query_filter(): bool { return true; }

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
        self::note( ( $ok ? 'span committed' : 'span rolled back' ) . ' at request end, status ' . var_export( $status, true ) . ', levels closed ' . count( self::$levels )
            . ', peak memory ' . round( memory_get_peak_usage( true ) / 1048576, 1 ) . ' MB' );
        self::$levels = [];
        $ok ? self::release_answer() : self::answer_honestly( $status );
        if ( ! $ok && function_exists( 'wp_cache_flush_runtime' ) ) { wp_cache_flush_runtime(); }   // E7: no value from a rolled-back write survives
        if ( function_exists( 'bed_cache_end_request' ) ) bed_cache_end_request( $ok );               // E7: the persistent cache's write-behind
    }

    /** The span committed: let the page the request built go out as it is. */
    private static function release_answer() {
        while ( self::$ob_level && ob_get_level() >= self::$ob_level ) { @ob_end_flush(); }
        self::$ob_level = 0;
    }

    /**
     * The span rolled back, so the answer has to say so.
     *
     * A request whose writes were all undone did not do what it was asked, and 200 is a lie the client
     * cannot detect. Three things can be true here. The client is already being told about a failure, in
     * which case nothing needs changing. The page is still in the buffer the span opened, in which case
     * it is discarded and the answer becomes 500. Or the answer has already gone out, which cannot be
     * repaired and is recorded instead: that residue is the measure of how much of this is reachable.
     */
    private static function answer_honestly( $status ) {
        if ( $status !== false && $status !== null && $status >= 400 ) return;
        if ( php_sapi_name() === 'cli' ) return;
        if ( headers_sent( $file, $line ) ) {
            self::note( "span rolled back after the answer had gone out, at $file:$line" );
            self::release_answer();
            return;
        }
        $discarded = 0;
        while ( self::$ob_level && ob_get_level() >= self::$ob_level ) {
            $discarded += (int) ob_get_length();
            @ob_end_clean();
        }
        self::$ob_level = 0;
        // http_response_code() is not enough. It changes the value PHP reports and, on the SAPI this bed
        // serves with, does not change the status line the client receives. The headers the request had
        // queued belong to a page that is not being sent, so they go too.
        header_remove();
        header( ( $_SERVER['SERVER_PROTOCOL'] ?? 'HTTP/1.1' ) . ' 500 Internal Server Error', true, 500 );
        header( 'Retry-After: 1' );
        $json = function_exists( 'wp_is_json_request' ) ? wp_is_json_request() : false;
        header( 'Content-Type: ' . ( $json ? 'application/json' : 'text/plain' ) . '; charset=utf-8' );
        $why = 'This request was not completed. Nothing it changed was kept. Try again.';
        echo $json
            ? wp_json_encode( [ 'code' => 'bed_span_rolled_back', 'message' => $why,
                                'data' => [ 'status' => 500, 'request' => self::$request_id ] ] )
            : $why;
        self::note( "answered 500 over a rolled-back span, discarded $discarded bytes" );
    }

    public function query( $query ) {
        self::wire();
        // wpdb::prepare replaces every literal percent sign in the finished statement with a sentinel of
        // the form {sha256}, so that a later prepare cannot read it as a placeholder, and wpdb::query puts
        // them back by adding remove_placeholder_escape to the query filter at priority 0. A driver that
        // overrides the execution and does not call wpdb::query never reaches that line, and the sentinel
        // goes to the database: DATE_FORMAT(d, '%H.%i') arrives as DATE_FORMAT(d, '{hash}H.{hash}i'), and
        // so does every LIKE pattern prepare built. Undoing it here means both drivers see the statement
        // WordPress meant, and the tag and the capture record that rather than the sentinel.
        if ( method_exists( $this, 'remove_placeholder_escape' ) ) {
            $query = $this->remove_placeholder_escape( $query );
        }
        // The query filter, which wpdb::query() applies and which a driver that overrides the execution
        // therefore skips. It is not a detail: core's own transient tests read the statements through it,
        // Query Monitor and the debug bar collect them through it, and a caching plugin rewrites them
        // through it. Skipping it made the site quietly different from the one the plugin was written for.
        //
        // It is also where wpdb puts remove_placeholder_escape, at priority 0, so the explicit call above
        // is now belt as well as braces: the filter is registered lazily, the first time prepare() builds
        // a placeholder, and the statements before that would otherwise pass unfiltered.
        //
        // An empty return means "do not run this", which is how a plugin cancels a statement. wpdb answers
        // false and reports no insert id, and so does this.
        if ( function_exists( 'apply_filters' ) && ! static::execute_applies_query_filter() ) {
            $query = apply_filters( 'query', $query );
            if ( ! $query ) { $this->insert_id = 0; return false; }
        }
        // The check wpdb::query makes before it writes: a statement carrying bytes that are not valid in
        // the column's character set is refused here rather than at the database. WordPress answers its
        // own error, "Could not perform query because it contains invalid data", and a driver that
        // overrides the execution skips the check and lets PostgreSQL answer "invalid byte sequence for
        // encoding UTF8" instead -- a different error, at a later point, after the statement has been
        // sent. It is the third thing wpdb::query does besides running the statement, after the query
        // filter and the query log, and the pattern is worth naming: replacing wpdb::query means
        // inheriting everything it did.
        //
        // check_current_query is wpdb's own flag for "the caller has already checked this one", which
        // wpdb clears after each query, so it is read and cleared the same way here.
        if ( static::execute_applies_query_filter() === false && method_exists( $this, 'strip_invalid_text_from_query' ) ) {
            if ( $this->check_current_query && ! $this->check_ascii( $query ) ) {
                $stripped = $this->strip_invalid_text_from_query( $query );
                $this->flush();
                if ( $stripped !== $query ) {
                    $this->insert_id = 0;
                    $this->last_query = $query;
                    if ( function_exists( 'wp_load_translations_early' ) ) wp_load_translations_early();
                    $this->last_error = __( 'WordPress database error: Could not perform query because it contains invalid data.' );
                    self::note( 'INVALIDTEXT', 'a statement was refused before it ran: ' . substr( $query, 0, 80 ) );
                    return false;
                }
            }
            $this->check_current_query = true;
        }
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
            // The relaxation covers a statement that failed and did nothing. It does not cover one whose
            // work the database took away, which is a different event wearing the same return value.
            if ( static::contains_failed_statements() && ! static::withdrawn( $this->last_error ) ) {
                self::note( 'failed statement contained by a savepoint: ' . substr( (string) $this->last_error, 0, 80 ) );
            } else {
                self::$span_failed = true;
                self::note( 'error inside the span: ' . substr( (string) $this->last_error, 0, 100 ) );
            }
        }
        if ( getenv( 'BED_CAPTURE' ) ) {
            $ms = ( hrtime( true ) - $q0 ) / 1e6;
            // The tab goes with the newlines. WordPress formats its SQL with both, so a statement left as
            // written carries tabs of its own and the line stops being four fields: one shop page put 29
            // of them on a line, and every tool that reads the fourth field got the first few words of
            // the statement and nothing else.
            // The identifier the statement produced goes on the end, as a fifth field, so a reader that
            // takes the first four is unaffected. It costs nothing -- the value is already to hand -- and
            // it is the only way to compare what two engines actually allocated rather than what they
            // report afterwards. An earlier attempt at this ran a query per statement from inside query()
            // and recursed; this asks nothing.
            file_put_contents( getenv( 'BED_CAPTURE' ), self::$request_id . "\t" . implode( ',', $stack ) . "\t" . sprintf( '%.2f', $ms ) . "\t" . str_replace( [ "\r", "\n", "\t" ], ' ', $query ) . "\t" . (int) $this->insert_id . "\n", FILE_APPEND | LOCK_EX );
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

