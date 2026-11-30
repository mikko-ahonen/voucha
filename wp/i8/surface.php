<?php
/**
 * I8, part two: which of a plugin's calls into WordPress have to cross a boundary.
 *
 * The surface counted in part one is not uniform. Contact Form 7's five most frequent calls are __(),
 * esc_html(), apply_filters(), add_action() and wp_parse_args(), and three of those five touch no state
 * at all: they translate, escape and merge arrays. A function with no state can live inside the
 * quarantined runtime and cost nothing. Only a function that reaches the site's state has to cross.
 *
 * The classification is by the file WordPress defines the function in, which is WordPress's own division
 * of labour and better than a list we invent.
 *
 * Usage: surface.php <wordpress root> <plugin slug> [...]
 */
$root = rtrim( $argv[1], '/' );
$PURE_FILES = [ 'formatting.php', 'l10n.php', 'kses.php', 'functions.php', 'shortcodes.php',
                'class-wp-error.php', 'escape.php', 'compat.php' ];
$STATE_FILES = [ 'option.php', 'post.php', 'user.php', 'query.php', 'meta.php', 'taxonomy.php',
                 'comment.php', 'cache.php', 'transient.php', 'link-template.php', 'capabilities.php',
                 'class-wpdb.php', 'wp-db.php', 'pluggable.php', 'cron.php', 'rewrite.php' ];

$where = [];
foreach ( [ 'wp-includes', 'wp-admin' ] as $sub ) {
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$root/$sub", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $src = @file_get_contents( $f->getPathname() );
        if ( $src === false ) continue;
        if ( preg_match_all( '/^\s{0,4}function\s+([a-z_][a-z0-9_]*)\s*\(/mi', $src, $m ) ) {
            foreach ( $m[1] as $name ) $where[ strtolower( $name ) ] = $f->getBasename();
        }
    }
}
$internal = array_flip( array_map( 'strtolower', get_defined_functions()['internal'] ) );

function classify( $fn, $file, $PURE_FILES, $STATE_FILES ) {
    if ( in_array( $fn, [ 'add_action', 'add_filter', 'apply_filters', 'do_action', 'remove_action',
                          'remove_filter', 'has_action', 'has_filter', 'did_action', 'doing_filter' ], true ) ) return 'hook';
    if ( in_array( $file, $STATE_FILES, true ) ) return 'state';
    if ( in_array( $file, $PURE_FILES, true ) ) return 'pure';
    return 'other';
}

array_shift( $argv ); array_shift( $argv );
printf( "%-22s%8s%8s%8s%8s   %s\n", 'plugin', 'pure', 'hook', 'state', 'other', 'crossings needed' );
foreach ( $argv as $slug ) {
    $dir = "$root/wp-content/plugins/$slug";
    if ( ! is_dir( $dir ) ) { printf( "%-22s not installed\n", $slug ); continue; }
    $counts = [ 'pure' => 0, 'hook' => 0, 'state' => 0, 'other' => 0 ];
    $sites  = [ 'pure' => 0, 'hook' => 0, 'state' => 0, 'other' => 0 ];
    $seen = [];
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( $dir, FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getExtension() !== 'php' ) continue;
        $toks = @token_get_all( @file_get_contents( $f->getPathname() ) ?: '' );
        if ( ! $toks ) continue;
        $n = count( $toks );
        for ( $i = 0; $i < $n; $i++ ) {
            $t = $toks[ $i ];
            if ( ! is_array( $t ) || $t[0] !== T_STRING ) continue;
            $low = strtolower( $t[1] );
            if ( ! isset( $where[ $low ] ) || isset( $internal[ $low ] ) ) continue;
            $j = $i + 1; while ( $j < $n && is_array( $toks[ $j ] ) && $toks[ $j ][0] === T_WHITESPACE ) $j++;
            if ( $j >= $n || $toks[ $j ] !== '(' ) continue;
            $k = $i - 1; while ( $k >= 0 && is_array( $toks[ $k ] ) && $toks[ $k ][0] === T_WHITESPACE ) $k--;
            if ( $k >= 0 && is_array( $toks[ $k ] ) &&
                 in_array( $toks[ $k ][0], [ T_OBJECT_OPERATOR, T_DOUBLE_COLON, T_FUNCTION ], true ) ) continue;
            $c = classify( $low, $where[ $low ], $PURE_FILES, $STATE_FILES );
            $sites[ $c ]++;
            if ( ! isset( $seen[ $low ] ) ) { $seen[ $low ] = true; $counts[ $c ]++; }
        }
    }
    $cross = $counts['hook'] + $counts['state'];
    printf( "%-22s%8d%8d%8d%8d   %d of %d distinct, %d of %d sites\n", $slug,
        $counts['pure'], $counts['hook'], $counts['state'], $counts['other'],
        $cross, array_sum( $counts ), $sites['hook'] + $sites['state'], array_sum( $sites ) );
}
