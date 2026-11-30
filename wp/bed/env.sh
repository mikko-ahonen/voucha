# Source this: paths of the test bed (binaries live in tmp/wpbed, which git ignores).
B=/src/tmp/wpbed
PHP="$B/php-bulk/php -d memory_limit=1G -d opcache.enable_cli=1 -d display_errors=stderr"
WP="$PHP $B/wp-cli.phar --path=$B/www --allow-root"
WWW=$B/www
export LD_LIBRARY_PATH=$B/lib/usr/lib/x86_64-linux-gnu
