# WordPress broker: feasibility results

*Started 30 November 2026 on branch `wp/feasibility`. One section per experiment of `tmp/wordpress-feasibility-plan.md`, written when the experiment ends. The scripts and tests are under `wp/`.*

## The test bed, and how it differs from the plan

The host has no docker, no root and no PHP, so the bed is built from tarballs by `wp/bed/download.sh` and run as the ordinary user. The differences from the plan, and what they cost:

| Plan | Bed | Effect on the experiments |
|---|---|---|
| PHP-FPM behind a web server | static PHP 8.3.32 CLI, built-in server, one process | overhead in E1 is measured on one request at a time, which is the fair case for a proxy |
| MariaDB 11 in a container | MariaDB 11.4.14 generic tarball on port 3307 | none |
| Redis as persistent object cache | a file-backed persistent cache drop-in written for E7 | E7 tests the shim's rules, not Redis |
| WooCommerce's Playwright suite as traffic and oracle | `wp/bed/traffic.py`: 15 storefront pages, a Store API checkout with cash on delivery, a Contact Form 7 submission, 16 admin pages logged in | the oracle is the checkout: an order in status processing and an emptied cart; narrower than the suite |
| WooCommerce 11.4 with `DatabaseTransaction::run()` | WooCommerce 11.3.1 from wordpress.org, where `wc_transaction_query` still issues raw START TRANSACTION, COMMIT and ROLLBACK | E4 prototypes the broker rules against the raw form; the model is of the 11.4 manager read from trunk |

Installed: WordPress 7.0 with Storefront, WooCommerce 11.3.1, Contact Form 7 6.2.6, Yoast SEO 28.9, Elementor 4.4.2, WPForms Lite 2.0.5.2, Akismet 5.7.2, Paid Memberships Pro 3.2.2, and the sample products (18). One round of `traffic.py` is 39 requests and one order, and all 39 pass on the bare bed.

