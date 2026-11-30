#!/bin/bash
# The embedded PostgreSQL 16.2 (from the zonky test binaries in ~/.m2) on 127.0.0.1:5433, database wordpress. $1 = start|stop|psql
B=/src/tmp/wpbed; PG=$B/pg; D=$B/data/pg
case "${1:-start}" in
  start) [ -d $D ] || { $PG/bin/initdb -D $D -U postgres --auth=trust -E UTF8 > $B/run/initdb.log 2>&1 || { tail -3 $B/run/initdb.log; exit 1; }; }
         $PG/bin/pg_ctl -D $D -o "-p 5433 -k $B/run -c listen_addresses=127.0.0.1" -l $B/run/pg.log status > /dev/null 2>&1 || $PG/bin/pg_ctl -D $D -o "-p 5433 -k $B/run -c listen_addresses=127.0.0.1" -l $B/run/pg.log -w start > /dev/null
         $PG/bin/psql -h 127.0.0.1 -p 5433 -U postgres -tAc "SELECT 1 FROM pg_database WHERE datname='wordpress'" | grep -q 1 || $PG/bin/psql -h 127.0.0.1 -p 5433 -U postgres -c "CREATE DATABASE wordpress" > /dev/null
         echo "postgres on 5433" ;;
  stop)  $PG/bin/pg_ctl -D $D -w stop > /dev/null; echo stopped ;;
  psql)  shift; $PG/bin/psql -h 127.0.0.1 -p 5433 -U postgres wordpress "$@" ;;
esac
