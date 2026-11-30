<?php
/**
 * E9: the policy check. One class, so that what is enforced can be read in one place (design 8.2).
 *
 * The shim calls Bed_Policy::check($stack, $sql) before every statement. The answer is one of:
 *   ['allow']                        the statement may run
 *   ['refuse', <reason>]             enforcing mode refuses it; learning mode runs and logs it
 * The check is on writes only. Reads are not confined (design 8.0). Rows in the policy's shared scopes
 * (the transient options, which are cache by definition and hold no control name) are writable by any
 * participant: their names are unbounded, so no capture can enumerate them.
 *
 * Fail closed, in four places (design 8.3):
 *   1. a write the determiner cannot read at all          -> refuse
 *   2. a write to a table the participant's grant omits   -> refuse
 *   3. a write to a control table whose rows cannot be
 *      determined                                         -> treated as a control write
 *   4. a control write by a participant not named for it   -> refuse
 * Every participant on the stack must satisfy the check, not only the one nearest the statement.
 */
class Bed_Policy {
    private static $p;          // the decoded policy file
    private static $loaded = false;

    public static function load( $path = null ) {
        if ( self::$loaded ) return self::$p !== null;
        self::$loaded = true;
        $path = $path ?: getenv( 'BED_POLICY' );
        self::$p = ( $path && is_readable( $path ) ) ? json_decode( file_get_contents( $path ), true ) : null;
        return self::$p !== null;
    }

    /** The kind of statement, and the table it writes. ['kind' => write|read|other, 'table' => string|null] */
    public static function target( $sql ) {
        $s = ltrim( $sql );
        if ( preg_match( '/^(INSERT\s+(?:IGNORE\s+)?INTO|REPLACE\s+INTO|UPDATE(?:\s+IGNORE)?|DELETE\s+FROM)\s+`?([a-zA-Z0-9_]+)`?/i', $s, $m ) ) {
            return [ 'kind' => 'write', 'table' => strtolower( $m[2] ), 'verb' => strtoupper( substr( $m[1], 0, 6 ) ) ];
        }
        if ( preg_match( '/^(INSERT|REPLACE|UPDATE|DELETE|TRUNCATE|CREATE|ALTER|DROP|RENAME|GRANT|SET\s+GLOBAL)\b/i', $s ) ) {
            return [ 'kind' => 'write', 'table' => null, 'verb' => 'OTHER' ];   // fail closed: a write we cannot read
        }
        return [ 'kind' => 'read', 'table' => null, 'verb' => '' ];
    }

    /** The values a write names in its scope column, or null when they cannot be determined. */
    public static function scope_values( $table, $column, $sql ) {
        // INSERT ... (cols) VALUES (vals), possibly several tuples
        if ( preg_match( '/^\s*(?:INSERT|REPLACE)[^(]*\(([^)]*)\)\s*VALUES\s*(.+)$/is', $sql, $m ) ) {
            $cols = array_map( fn( $c ) => strtolower( trim( trim( $c ), '`' ) ), explode( ',', $m[1] ) );
            $i = array_search( strtolower( $column ), $cols, true );
            if ( $i === false ) return [];                       // the column is not written: no scope named
            $values = preg_split( '/\bON\s+DUPLICATE\s+KEY\b/i', $m[2] )[0];   // not the update clause's tuples
            $out = [];
            if ( preg_match_all( '/\(((?:[^()\']|\'(?:[^\'\\\\]|\\\\.)*\')*)\)/s', $values, $tuples ) ) {
                foreach ( $tuples[1] as $tuple ) {
                    $vals = self::split_values( $tuple );
                    if ( count( $vals ) <= $i ) return null;     // cannot read it
                    $out[] = self::unquote( $vals[ $i ] );
                }
                return $out;
            }
            return null;
        }
        // UPDATE/DELETE ... WHERE col = 'v' | col IN ('a','b'); also col named in SET
        $c = preg_quote( $column, '/' );
        if ( preg_match( '/`?\b' . $c . '\b`?\s*=\s*(\'(?:[^\'\\\\]|\\\\.)*\'|"[^"]*"|-?\d+)/i', $sql, $m ) ) {
            return [ self::unquote( $m[1] ) ];
        }
        if ( preg_match( '/`?\b' . $c . '\b`?\s+IN\s*\(([^)]*)\)/i', $sql, $m ) ) {
            return array_map( [ self::class, 'unquote' ], self::split_values( $m[1] ) );
        }
        return null;                                             // a write to this table, row unknown
    }

    private static function split_values( $s ) {
        $out = []; $cur = ''; $q = null; $n = strlen( $s );
        for ( $i = 0; $i < $n; $i++ ) {
            $ch = $s[ $i ];
            if ( $q !== null ) {
                $cur .= $ch;
                if ( $ch === '\\' && $i + 1 < $n ) { $cur .= $s[ ++$i ]; }
                elseif ( $ch === $q ) { $q = null; }
            } elseif ( $ch === "'" || $ch === '"' ) { $q = $ch; $cur .= $ch; }
            elseif ( $ch === ',' ) { $out[] = trim( $cur ); $cur = ''; }
            else { $cur .= $ch; }
        }
        if ( trim( $cur ) !== '' ) $out[] = trim( $cur );
        return $out;
    }
    private static function unquote( $v ) {
        $v = trim( $v );
        if ( strlen( $v ) >= 2 && ( $v[0] === "'" || $v[0] === '"' ) ) $v = substr( $v, 1, -1 );
        return stripslashes( $v );
    }

    /** Is this write a control write (design 8.1)? null when the table is a control table and the rows are unknown. */
    public static function is_control( $table, $sql ) {
        $ctl = self::$p['control'] ?? [];
        if ( ! isset( $ctl[ $table ] ) ) return false;
        $keys = $ctl[ $table ];
        if ( $keys === [ '*' ] ) return true;                    // any write to this table is a control write
        $column = ( $table === ( self::$p['prefix'] ?? 'wp_' ) . 'options' ) ? 'option_name' : 'meta_key';
        $vals = self::scope_values( $table, $column, $sql );
        if ( $vals === null ) return null;                       // fail closed: treat as control
        foreach ( $vals as $v ) if ( in_array( $v, $keys, true ) ) return true;
        return false;
    }

    /** True when every row the write names falls in a scope the policy shares between participants. */
    private static function only_shared( $table, $sql ) {
        $shared = self::$p['shared_scope'][ $table ] ?? [];
        if ( ! $shared ) return false;
        foreach ( $shared as $column => $prefixes ) {
            $vals = self::scope_values( $table, $column, $sql );
            if ( $vals === null || $vals === [] ) return false;
            foreach ( $vals as $v ) {
                $ok = false;
                foreach ( $prefixes as $pref ) if ( $pref !== '' && str_starts_with( $v, $pref ) ) { $ok = true; break; }
                if ( ! $ok ) return false;
            }
        }
        return true;
    }

    /** The whole check for one statement. */
    public static function check( array $stack, $sql ) {
        if ( ! self::load() ) return [ 'allow' ];
        $t = self::target( $sql );
        if ( $t['kind'] !== 'write' ) return [ 'allow' ];
        if ( $t['table'] === null ) return [ 'refuse', 'a write whose table cannot be determined (' . $t['verb'] . ')' ];
        $table = $t['table'];
        $control = self::is_control( $table, $sql );
        foreach ( $stack as $who ) {
            $e = self::$p['participants'][ $who ] ?? [ 'write' => [], 'scope' => [], 'control' => [] ];
            $ctl_grant = in_array( '*', $e['control'] ?? [], true ) || in_array( $table, $e['control'] ?? [], true );
            if ( $control !== false && ! $ctl_grant ) {
                return [ 'refuse', ( $control === null ? 'a possible control write' : 'a control write' )
                                   . " on $table by $who, which the policy does not name for it" ];
            }
            if ( $control !== false ) continue;                  // a granted control write needs no scope check
            if ( ! in_array( $table, $e['write'] ?? [], true ) && ! self::only_shared( $table, $sql ) ) {
                return [ 'refuse', "a write to $table by $who, which the policy does not grant" ];
            }
            foreach ( ( $e['scope'][ $table ] ?? [] ) as $column => $allowed ) {
                if ( in_array( 'any', $allowed, true ) ) continue;
                $shared = self::$p['shared_scope'][ $table ][ $column ] ?? [];
                $vals = self::scope_values( $table, $column, $sql );
                if ( $vals === null ) return [ 'refuse', "a write to $table.$column by $who whose rows cannot be determined" ];
                foreach ( $vals as $v ) {
                    $ok = false;
                    foreach ( array_merge( $allowed, $shared ) as $pref ) if ( $pref !== '' && str_starts_with( $v, $pref ) ) { $ok = true; break; }
                    if ( ! $ok ) return [ 'refuse', "a write to $table.$column = '$v' by $who, outside its scope" ];
                }
            }
        }
        return [ 'allow' ];
    }
}
