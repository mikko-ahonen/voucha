<?php
/**
 * WooCommerce's own bootstrap, plus the one test base class its suite only defines by accident.
 *
 * `tests/php/src/Internal/StockNotifications/Admin/SettingsControllerTests.php` extends
 * WC_Settings_Unit_Test_Case, which is declared in `tests/php/includes/settings/`. Nothing requires it:
 * when the whole wc-phpunit-main suite runs, PHPUnit happens to load every file under `tests/php` and the
 * class is there by the time the subclass is read. Running one directory does not load the other, so
 * `tests/php/src/Internal` -- 372 test files -- died at load time with "Class WC_Settings_Unit_Test_Case
 * not found" on both engines.
 *
 * This is upstream's accident and not ours to fix in their tree, so the runner points --bootstrap here.
 */
$woo = getenv( 'WOO_DIR' ) ?: '/src/tmp/woo-src/woocommerce/plugins/woocommerce';
require_once $woo . '/tests/legacy/bootstrap.php';
require_once $woo . '/tests/php/includes/settings/class-wc-settings-unit-test-case.php';
