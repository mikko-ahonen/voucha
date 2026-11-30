#!/bin/bash
# Install WordPress on the test bed's MariaDB, activate the seven plugins and the Storefront theme, import
# WooCommerce's sample products, enable cash-on-delivery and a flat-rate shipping zone so the Store API can
# complete a checkout. Idempotent where wp-cli is.
set -u; source /src/wp/bed/env.sh; cd $WWW
[ -f wp-config.php ] || $WP config create --dbname=wordpress --dbuser=wp --dbpass=wp --dbhost=127.0.0.1:3307 --skip-check \
  --extra-php <<'PHP'
define('WP_DEBUG', false);
define('DISABLE_WP_CRON', true);
define('WP_AUTO_UPDATE_CORE', false);
define('AUTOMATIC_UPDATER_DISABLED', true);
PHP
$WP core is-installed 2>/dev/null || $WP core install --url=http://127.0.0.1:8080 --title="Bed" --admin_user=admin --admin_password=admin --admin_email=admin@example.com --skip-email
$WP rewrite structure '/%postname%/' --hard
$WP theme activate storefront
$WP plugin activate woocommerce contact-form-7 wordpress-seo elementor wpforms-lite akismet paid-memberships-pro wordpress-importer
$WP option update woocommerce_coming_soon no
$WP option update woocommerce_onboarding_profile '{"skipped":true}' --format=json
$WP option update woocommerce_currency USD
$WP option update woocommerce_store_address "1 Main St"; $WP option update woocommerce_store_city "Springfield"
$WP option update woocommerce_default_country "US:CA"; $WP option update woocommerce_store_postcode "90210"
$WP option update woocommerce_calc_taxes no
$WP option update woocommerce_enable_guest_checkout yes
if [ "$($WP wc product list --user=admin --format=count)" -lt 10 ]; then
  $WP import wp-content/plugins/woocommerce/sample-data/sample_products.xml --authors=create
fi
$WP wc payment_gateway update cod --enabled=true --user=admin > /dev/null
$WP wc shipping_zone_method create 0 --method_id=flat_rate --settings='{"cost":"5"}' --user=admin > /dev/null 2>&1 || true
$WP wc tool run install_pages --user=admin > /dev/null 2>&1 || true
echo "products: $($WP wc product list --user=admin --format=count)"
$WP plugin list --fields=name,status,version
# Paid Memberships Pro: one level and its pages (the plugin has no CLI; the setup wizard is skipped)
if [ "$($WP db query "SELECT COUNT(*) FROM wp_pmpro_membership_levels" --skip-column-names 2>/dev/null)" = "0" ]; then
  $WP db query "INSERT INTO wp_pmpro_membership_levels (name, description, confirmation, initial_payment, billing_amount, cycle_number, cycle_period, billing_limit, trial_amount, trial_limit, allow_signups, expiration_number, expiration_period) VALUES ('Bed Level','','',10,0,0,'',0,0,0,1,0,'')"
fi
for pg in account:pmpro_account levels:pmpro_levels checkout:pmpro_checkout billing:pmpro_billing cancel:pmpro_cancel confirmation:pmpro_confirmation invoice:pmpro_invoice login:pmpro_login; do
  key=${pg%%:*}; sc=${pg#*:}; slug=membership-$key; [ $key = account ] && slug=membership-account; [ $key = levels ] && slug=membership-levels
  id=$($WP post list --post_type=page --name=$slug --field=ID); [ -z "$id" ] && id=$($WP post create --post_type=page --post_status=publish --post_title="Membership $key" --post_name=$slug --post_content="[$sc]" --porcelain)
  $WP option patch insert pmpro_${key}_page_id "" $id > /dev/null 2>&1 || $WP option update pmpro_${key}_page_id $id > /dev/null
done
