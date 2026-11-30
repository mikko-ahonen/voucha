#!/bin/bash
# Download the test bed's parts into tmp/wpbed/dl (no root on this host: static PHP, generic MariaDB
# tarball, WordPress, wp-cli, plugins, ShardingSphere-Proxy, and libaio from the Ubuntu archive in case
# MariaDB needs it). Idempotent: a file already present is kept.
set -u
cd /src/tmp/wpbed/dl
get() { [ -s "$2" ] && { echo "have $2"; return; }; echo "get $2"; curl -sSL --retry 3 -o "$2" "$1" || echo "FAILED $2"; }
get https://dl.static-php.dev/static-php-cli/common/php-8.3.32-cli-linux-x86_64.tar.gz php-8.3.32-cli.tar.gz
get http://downloads.mariadb.org/rest-api/mariadb/11.4.14/mariadb-11.4.14-linux-systemd-x86_64.tar.gz mariadb-11.4.14.tar.gz
get https://wordpress.org/latest.zip wordpress.zip
get https://github.com/wp-cli/wp-cli/releases/download/v2.12.0/wp-cli.phar wp-cli.phar
get https://dlcdn.apache.org/shardingsphere/5.5.3/apache-shardingsphere-5.5.3-shardingsphere-proxy-bin.tar.gz shardingsphere-proxy-5.5.3.tar.gz
get http://archive.ubuntu.com/ubuntu/pool/main/liba/libaio/libaio1_0.3.112-13build1_amd64.deb libaio1.deb
for p in woocommerce contact-form-7 wordpress-seo elementor wpforms-lite akismet paid-memberships-pro; do
  get https://downloads.wordpress.org/plugin/$p.latest-stable.zip plugin-$p.zip
done
ls -la
echo "=== downloads done $(date -u +%H:%M)"
