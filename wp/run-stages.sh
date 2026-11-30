#!/usr/bin/env bash
# Run the gates of the implemented stages in order, one at a time, because they share the bed, its ports
# and its drop-in slot. Pass the stages to run, or none for all of them. S5 is last: its cut-over leaves
# the site on PostgreSQL.
set -u
R=/src/tmp/wpbed/run
want() { [ $# -eq 0 ] && return 0; for w in $WANT; do [ "$w" = "$1" ] && return 0; done; return 1; }
WANT="${*:-s1 s3 s6 s7 i6 s5}"
run() { # $1 = stage, $2 = script, $3 = timeout, $4 = lines of output to show
  case " $WANT " in *" $1 "*) ;; *) return 0 ;; esac
  echo "##### $1"
  timeout "$3" bash "$2" > "$R/stage-$1.log" 2>&1
  tail -"$4" "$R/stage-$1.log"
}
run s1 /src/wp/s1/gate.sh   1200 14
run s3 /src/wp/s3/run.sh    1200 40
run s6 /src/wp/s6/run.sh     900 30
run s7 /src/wp/s7/run.sh    1200 60
run i6 /src/wp/i6/run.sh    1200 40
run s5 /src/wp/s5/run.sh    2400 60
echo "##### done: $WANT"
