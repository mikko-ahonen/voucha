#!/bin/bash
# Start (or init and start) the test bed's MariaDB as an unprivileged user on port 3307, socket tmp/wpbed/run/mariadb.sock.
# $1 = start|stop|client
B=/src/tmp/wpbed; M=$B/mariadb; D=$B/data/mariadb; S=$B/run/mariadb.sock
export LD_LIBRARY_PATH=$B/lib/usr/lib/x86_64-linux-gnu
case "${1:-start}" in
  start)
    if [ ! -d "$D/mysql" ]; then
      $M/scripts/mariadb-install-db --basedir=$M --datadir=$D --auth-root-authentication-method=normal > $B/run/install-db.log 2>&1 || { tail -5 $B/run/install-db.log; exit 1; }
    fi
    pgrep -f "mariadbd.*$D" > /dev/null && { echo "running"; exit 0; }
    setsid nohup $M/bin/mariadbd --no-defaults --basedir=$M --datadir=$D --socket=$S --port=3307 --bind-address=127.0.0.1 \
      --innodb-buffer-pool-size=512M --max-connections=200 --log-error=$B/run/mariadb.err --pid-file=$B/run/mariadb.pid \
      > /dev/null 2>&1 < /dev/null &
    for i in $(seq 1 30); do [ -S $S ] && break; sleep 1; done
    [ -S $S ] && echo "started" || { tail -5 $B/run/mariadb.err; exit 1; }
    ;;
  stop) $M/bin/mariadb-admin --socket=$S -uroot shutdown ;;
  client) shift; $M/bin/mariadb --socket=$S -uroot "$@" ;;
esac
