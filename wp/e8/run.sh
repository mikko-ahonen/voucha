#!/bin/bash
# E8: one transaction holding a site write and the kernel's event, killed at two points, checked from outside.
set -u; cd /src; source wp/bed/env.sh
bash wp/bed/postgres.sh start > /dev/null
PSQL="$B/php-bulk/php /src/wp/bed/pgsql.php"
$PSQL "DELETE FROM wp_posts WHERE post_title LIKE 'bed e8 %'" > /dev/null
run() { timeout 300 clojure -M:dev wp/e8/intent.clj "$@" 2>&1 | grep -vE "^WARNING|SLF4J|^\s*$" | tail -3; }
echo "== prepare"; run prepare
$PSQL "DELETE FROM event_log WHERE tree_id = 'E8'" > /dev/null 2>&1
echo "== run, killed between the writes";  run run between;  echo "   after: $(run check)"
echo "== run, killed after the commit";    run run after;    echo "   after: $(run check)"
echo "== run, no kill";                    run run none;     echo "   after: $(run check)"
echo "== drain";                           run drain
