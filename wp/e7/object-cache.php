<?php
/**
 * E7: a file-backed persistent object cache drop-in (wp-content/object-cache.php) with write-behind.
 *
 * Stands in for Redis on a host without it. Reads come from memory first, then from a file per group and
 * key under BED_CACHE_DIR. Writes land in memory at once, so the request sees its own values, and are queued
 * for the persistent store. The queue is written when the request ends well and dropped when the request's
 * span rolled back: the shim calls bed_cache_end_request($ok) from its shutdown; without the shim the queue
 * is written at shutdown unconditionally. With BED_CACHE_WRITE_THROUGH=1 every write goes to the file at once
 * (the baseline a Redis cache has today).
 */
defined( 'ABSPATH' ) || exit;

function bed_cache_dir() { static $d; return $d ??= ( getenv( 'BED_CACHE_DIR' ) ?: WP_CONTENT_DIR . '/bed-cache' ); }

class Bed_File_Cache {
    private $mem = [];                 // group => key => value
    private $queue = [];               // [group, key, value|null (delete)]
    private $global_groups = [];
    private $non_persistent = [];
    public $cache_hits = 0; public $cache_misses = 0;
    private $blog_prefix = '';
    private $flushed = false;

    private function path( $group, $key ) { return bed_cache_dir() . '/' . rawurlencode( $group ) . '/' . rawurlencode( (string) $key ); }   // readable, for the test's inspection
    private function persistent( $group ) { return ! isset( $this->non_persistent[ $group ] ); }
    private function k( $group, $key ) { return ( isset( $this->global_groups[ $group ] ) ? '' : $this->blog_prefix ) . $key; }

    public function get( $key, $group = 'default', $force = false, &$found = null ) {
        $group = $group ?: 'default'; $key = $this->k( $group, $key );
        if ( isset( $this->mem[ $group ] ) && array_key_exists( $key, $this->mem[ $group ] ) ) { $found = true; $this->cache_hits++; $v = $this->mem[ $group ][ $key ]; return is_object( $v ) ? clone $v : $v; }
        if ( $this->persistent( $group ) && is_file( $p = $this->path( $group, $key ) ) ) {
            $v = unserialize( (string) file_get_contents( $p ) );
            if ( is_array( $v ) && array_key_exists( 'v', $v ) && ( $v['x'] === 0 || $v['x'] > time() ) ) { $this->mem[ $group ][ $key ] = $v['v']; $found = true; $this->cache_hits++; return is_object( $v['v'] ) ? clone $v['v'] : $v['v']; }
        }
        $found = false; $this->cache_misses++; return false;
    }
    public function set( $key, $data, $group = 'default', $expire = 0 ) {
        $group = $group ?: 'default'; $key = $this->k( $group, $key );
        $this->mem[ $group ][ $key ] = is_object( $data ) ? clone $data : $data;
        if ( $this->persistent( $group ) ) $this->enqueue( $group, $key, [ 'v' => $data, 'x' => $expire ? time() + (int) $expire : 0 ] );
        return true;
    }
    public function add( $key, $data, $group = 'default', $expire = 0 ) {
        $g = $group ?: 'default'; $k = $this->k( $g, $key );
        if ( isset( $this->mem[ $g ] ) && array_key_exists( $k, $this->mem[ $g ] ) ) return false;
        if ( $this->persistent( $g ) && is_file( $this->path( $g, $k ) ) ) { $this->get( $key, $group ); if ( isset( $this->mem[ $g ][ $k ] ) ) return false; }
        return $this->set( $key, $data, $group, $expire );
    }
    public function replace( $key, $data, $group = 'default', $expire = 0 ) {
        $g = $group ?: 'default'; $k = $this->k( $g, $key );
        if ( $this->get( $key, $group ) === false ) return false;
        return $this->set( $key, $data, $group, $expire );
    }
    public function delete( $key, $group = 'default' ) {
        $group = $group ?: 'default'; $key = $this->k( $group, $key );
        unset( $this->mem[ $group ][ $key ] );
        if ( $this->persistent( $group ) ) $this->enqueue( $group, $key, null );
        return true;
    }
    public function incr( $key, $n = 1, $group = 'default' ) { $v = $this->get( $key, $group ); if ( $v === false ) return false; $v = max( 0, (int) $v + (int) $n ); $this->set( $key, $v, $group ); return $v; }
    public function decr( $key, $n = 1, $group = 'default' ) { return $this->incr( $key, - (int) $n, $group ); }
    public function flush() { $this->mem = []; $this->queue = []; $this->flushed = true; $this->rm( bed_cache_dir() ); return true; }
    public function flush_runtime() { $this->mem = []; return true; }
    public function flush_group( $group ) { unset( $this->mem[ $group ] ); $this->rm( bed_cache_dir() . '/' . rawurlencode( $group ) ); return true; }
    public function add_global_groups( $groups ) { foreach ( (array) $groups as $g ) $this->global_groups[ $g ] = true; }
    public function add_non_persistent_groups( $groups ) { foreach ( (array) $groups as $g ) $this->non_persistent[ $g ] = true; }
    public function switch_to_blog( $blog_id ) { $this->blog_prefix = is_multisite() ? $blog_id . ':' : ''; }

    private function enqueue( $group, $key, $entry ) {
        if ( getenv( 'BED_CACHE_WRITE_THROUGH' ) ) { $this->write( $group, $key, $entry ); return; }
        $this->queue[] = [ $group, $key, $entry ];
    }
    private function write( $group, $key, $entry ) {
        $p = $this->path( $group, $key );
        if ( $entry === null ) { @unlink( $p ); return; }
        $d = dirname( $p ); is_dir( $d ) || @mkdir( $d, 0777, true );
        file_put_contents( $p, serialize( $entry ), LOCK_EX );
    }
    /** The request ended: write the queue if it ended well, drop it otherwise. Returns the queue's length. */
    public function end_request( $ok ) {
        $n = count( $this->queue );
        if ( $ok ) foreach ( $this->queue as [ $g, $k, $e ] ) $this->write( $g, $k, $e );
        $this->queue = [];
        if ( $log = getenv( 'BED_CACHE_LOG' ) ) file_put_contents( $log, ( $ok ? 'written' : 'dropped' ) . "\t$n\n", FILE_APPEND | LOCK_EX );
        return $n;
    }
    private function rm( $dir ) { if ( ! is_dir( $dir ) ) return; foreach ( new RecursiveIteratorIterator( new RecursiveDirectoryIterator( $dir, FilesystemIterator::SKIP_DOTS ), RecursiveIteratorIterator::CHILD_FIRST ) as $f ) { $f->isDir() ? @rmdir( $f ) : @unlink( $f ); } }
}

function wp_cache_init() { $GLOBALS['wp_object_cache'] = new Bed_File_Cache(); }
function wp_cache_get( $key, $group = '', $force = false, &$found = null ) { return $GLOBALS['wp_object_cache']->get( $key, $group, $force, $found ); }
function wp_cache_get_multiple( $keys, $group = '', $force = false ) { $o = []; foreach ( $keys as $k ) $o[ $k ] = wp_cache_get( $k, $group, $force ); return $o; }
function wp_cache_set( $key, $data, $group = '', $expire = 0 ) { return $GLOBALS['wp_object_cache']->set( $key, $data, $group, $expire ); }
function wp_cache_set_multiple( $data, $group = '', $expire = 0 ) { $o = []; foreach ( $data as $k => $v ) $o[ $k ] = wp_cache_set( $k, $v, $group, $expire ); return $o; }
function wp_cache_add( $key, $data, $group = '', $expire = 0 ) { return $GLOBALS['wp_object_cache']->add( $key, $data, $group, $expire ); }
function wp_cache_add_multiple( $data, $group = '', $expire = 0 ) { $o = []; foreach ( $data as $k => $v ) $o[ $k ] = wp_cache_add( $k, $v, $group, $expire ); return $o; }
function wp_cache_replace( $key, $data, $group = '', $expire = 0 ) { return $GLOBALS['wp_object_cache']->replace( $key, $data, $group, $expire ); }
function wp_cache_delete( $key, $group = '' ) { return $GLOBALS['wp_object_cache']->delete( $key, $group ); }
function wp_cache_delete_multiple( $keys, $group = '' ) { $o = []; foreach ( $keys as $k ) $o[ $k ] = wp_cache_delete( $k, $group ); return $o; }
function wp_cache_incr( $key, $n = 1, $group = '' ) { return $GLOBALS['wp_object_cache']->incr( $key, $n, $group ); }
function wp_cache_decr( $key, $n = 1, $group = '' ) { return $GLOBALS['wp_object_cache']->decr( $key, $n, $group ); }
function wp_cache_flush() { return $GLOBALS['wp_object_cache']->flush(); }
function wp_cache_flush_runtime() { return $GLOBALS['wp_object_cache']->flush_runtime(); }
function wp_cache_flush_group( $group ) { return $GLOBALS['wp_object_cache']->flush_group( $group ); }
function wp_cache_supports( $feature ) { return in_array( $feature, [ 'add_multiple', 'set_multiple', 'get_multiple', 'delete_multiple', 'flush_runtime', 'flush_group' ], true ); }
function wp_cache_close() { return true; }
function wp_cache_add_global_groups( $groups ) { $GLOBALS['wp_object_cache']->add_global_groups( $groups ); }
function wp_cache_add_non_persistent_groups( $groups ) { $GLOBALS['wp_object_cache']->add_non_persistent_groups( $groups ); }
function wp_cache_switch_to_blog( $blog_id ) { $GLOBALS['wp_object_cache']->switch_to_blog( $blog_id ); }
function wp_cache_reset() { }
/** Called by the shim at the end of the request with whether the span committed; without the shim, at shutdown. */
function bed_cache_end_request( $ok ) { static $done = false; if ( $done ) return 0; $done = true; return $GLOBALS['wp_object_cache']->end_request( $ok ); }
// The fallback is deferred the same way as the shim's span end, so it runs after it (the shim loads first and
// defers first): with the shim present the shim decides, without it the queue is written.
register_shutdown_function( function () { register_shutdown_function( function () { bed_cache_end_request( true ); } ); } );
