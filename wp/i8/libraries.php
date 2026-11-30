<?php
/**
 * Which libraries WordPress ships and which the plugins bring, and where two plugins bring the same one.
 *
 * A vendored library belongs to the runtime that uses it, so for isolation it travels with its plugin. For
 * conflicts it matters whether the copy is namespaced: a prefixed vendor directory cannot collide, while a
 * plain one means whoever loads first wins the class name. And for recipes it matters most of all, because
 * a finding inside a library is a finding about the library, and one recipe fixes every plugin shipping it.
 *
 * Usage: libraries.php <wordpress root>
 */
$root = rtrim( $argv[1], '/' );
$out = [ 'core' => [], 'plugins' => [] ];

// what WordPress itself bundles, by the directories it keeps them in
foreach ( [ 'wp-includes', 'wp-admin/includes' ] as $sub ) {
    $d = "$root/$sub";
    if ( ! is_dir( $d ) ) continue;
    foreach ( scandir( $d ) as $n ) {
        if ( $n[0] === '.' || ! is_dir( "$d/$n" ) ) continue;
        if ( in_array( $n, [ 'blocks', 'block-supports', 'block-bindings', 'css', 'js', 'images', 'fonts',
                             'certificates', 'theme-compat', 'customize', 'widgets', 'rest-api', 'sitemaps',
                             'interactivity-api', 'html-api', 'style-engine', 'php-compat', 'l10n', 'blocks-json' ], true ) ) continue;
        $files = iterator_count( new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$d/$n", FilesystemIterator::SKIP_DOTS ) ) );
        $out['core'][] = [ 'name' => "$sub/$n", 'files' => $files ];
    }
}

// what the plugins bring, read from composer's own record where there is one
$dir = "$root/wp-content/plugins";
foreach ( scandir( $dir ) as $slug ) {
    if ( $slug[0] === '.' || ! is_dir( "$dir/$slug" ) ) continue;
    $libs = [];
    $it = new RecursiveIteratorIterator( new RecursiveDirectoryIterator( "$dir/$slug", FilesystemIterator::SKIP_DOTS ) );
    foreach ( $it as $f ) {
        if ( $f->getBasename() !== 'installed.json' ) continue;
        $rel = substr( $f->getPath(), strlen( "$dir/$slug/" ) );
        $j = json_decode( @file_get_contents( $f->getPathname() ) ?: '', true );
        $pkgs = $j['packages'] ?? ( is_array( $j ) ? $j : [] );
        if ( ! is_array( $pkgs ) ) continue;
        // a prefixed or scoped directory cannot collide with another plugin's copy
        $scoped = (bool) preg_match( '#(vendor[_-]prefixed|[a-z]+_vendor|third-party|scoped)#', $rel );
        foreach ( $pkgs as $p ) {
            if ( ! isset( $p['name'] ) ) continue;
            $libs[] = [ 'name' => $p['name'], 'version' => $p['version'] ?? '?', 'scoped' => $scoped, 'at' => $rel ];
        }
    }
    if ( $libs ) $out['plugins'][ $slug ] = $libs;
}
echo json_encode( $out );
fwrite( STDERR, sprintf( "%d core directories, %d plugins with a composer record\n",
    count( $out['core'] ), count( $out['plugins'] ) ) );
