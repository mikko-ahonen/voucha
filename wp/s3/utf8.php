<?php
/**
 * S3: the connection charset, end to end. The harder bed found that a MariaDB connection defaulting to
 * utf8mb3 drops a four-byte character silently, so the same question is asked of PostgreSQL: write a
 * four-byte emoji and a Finnish string through wpdb, read them back, and compare the bytes.
 */
global $wpdb;
$cases = [ 'emoji' => "a\xF0\x9F\x8E\x89b", 'finnish' => 'Hyvää yötä, Äiti', 'cjk' => '東京都', 'nul-free' => "x\xC3\xA5y" ];
$key = 'bed_s3_utf8';
$ok = 0; $bad = 0;
foreach ( $cases as $name => $v ) {
    update_option( $key, $v, false );
    wp_cache_delete( $key, 'options' );
    $back = get_option( $key );
    $same = ( $back === $v );
    printf( "%-10s %s  wrote %d bytes, read %d\n", $name, $same ? 'same' : 'DIFFERENT', strlen( $v ), strlen( (string) $back ) );
    $same ? $ok++ : $bad++;
}
delete_option( $key );
printf( "round trip: %d same, %d different\n", $ok, $bad );
