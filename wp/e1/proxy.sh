#!/bin/bash
# Start or stop ShardingSphere-Proxy on 127.0.0.1:3308 with the E1 configuration (pass-through to MariaDB 3307).
B=/src/tmp/wpbed; SS=$B/ss; C=$B/ss-conf
case "${1:-start}" in
  start) mkdir -p $C; cp /src/wp/e1/global.yaml /src/wp/e1/database-wordpress.yaml $C/; cp $SS/conf/logback.xml $C/
         export JAVA_OPTS="-Xmx1g -Xms512m" ; cd $SS && bash bin/start.sh -p 3308 -c $C -a 127.0.0.1 > $B/run/ss-start.log 2>&1
         for i in $(seq 1 60); do (echo > /dev/tcp/127.0.0.1/3308) 2>/dev/null && break; sleep 1; done
         (echo > /dev/tcp/127.0.0.1/3308) 2>/dev/null && echo started || { tail -20 $SS/logs/stdout.log; exit 1; } ;;
  stop)  cd $SS && bash bin/stop.sh > /dev/null 2>&1; echo stopped ;;
esac
