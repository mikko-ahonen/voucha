# WordPress feasibility experiments

The scripts and tests of the plan in `tmp/wordpress-feasibility-plan.md`, run on branch `wp/feasibility`.
Results: `docs/design/wordpress-feasibility-results.md`. Binaries and data live in `tmp/wpbed/` (ignored by git).

- `bed/` builds the test bed: `download.sh`, `mariadb.sh start`, `install-wp.sh`, `serve.sh start`, `traffic.py`.
- `e1/` to `e8/` hold one experiment each: a `run.sh` that produces the numbers, and the tests it ran.

The host has no docker and no root, so the bed is static PHP 8.3 with the built-in web server, a generic
MariaDB 11.4 tarball on port 3307, WordPress installed by wp-cli, and `traffic.py` as traffic generator and
oracle in place of the WooCommerce Playwright suite.
