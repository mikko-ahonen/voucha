#!/bin/bash
# Serve the test bed with PHP's built-in server on 127.0.0.1:8080 (single process; the crawler runs serially).
# $1 = start|stop. The router lives beside this script and is copied next to www.
source /src/wp/bed/env.sh
case "${1:-start}" in
  start) if pgrep -f "[1]27.0.0.1:8080 -t" > /dev/null; then echo running; exit 0; fi
         cp /src/wp/bed/router.php $B/router.php
         ( cd $B && exec setsid $PHP -S 127.0.0.1:8080 -t $B/www $B/router.php ) > $B/run/php-server.log 2>&1 < /dev/null &
         disown; sleep 1; curl -s -o /dev/null -w "home %{http_code} %{time_total}s\n" http://127.0.0.1:8080/ ;;
  stop)  pkill -f "[1]27.0.0.1:8080 -t"; echo stopped ;;
esac
