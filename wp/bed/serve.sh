#!/bin/bash
# Serve the test bed with PHP's built-in server on 127.0.0.1:8080.
# One process by default, because the crawler runs serially. Set BED_WORKERS=N to fork N of them, which is
# the only way this bed can have two requests in flight at once: the built-in server is otherwise
# single-threaded and accepts the next connection only after the last response.
# $1 = start|stop. The router lives beside this script and is copied next to www.
source /src/wp/bed/env.sh
case "${1:-start}" in
  start) if pgrep -f "[1]27.0.0.1:8080 -t" > /dev/null; then echo running; exit 0; fi
         cp /src/wp/bed/router.php $B/router.php
         FORK=""; [ -n "${BED_WORKERS:-}" ] && FORK="PHP_CLI_SERVER_WORKERS=$BED_WORKERS"
         ( cd $B && exec setsid env $FORK $PHP -S 127.0.0.1:8080 -t $B/www $B/router.php ) > $B/run/php-server.log 2>&1 < /dev/null &
         disown; sleep 1; curl -s -o /dev/null -w "home %{http_code} %{time_total}s\n" http://127.0.0.1:8080/ ;;
  stop)  pkill -f "[1]27.0.0.1:8080 -t"; echo stopped ;;
esac
