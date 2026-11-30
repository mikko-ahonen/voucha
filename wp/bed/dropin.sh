#!/usr/bin/env bash
# Which database drop-in is installed, and switching between them. WordPress allows exactly one
# wp-content/db.php, so the slot is global state: a run that leaves the wrong one behind breaks every
# later run, and the breakage looks like a translation fault rather than a leftover file. Every gate
# that touches the slot goes through here, and says which one it wants.
#   dropin.sh which          mysql | pg | other | none
#   dropin.sh use mysql|pg   install that one
set -u
source /src/wp/bed/env.sh
D="$WWW/wp-content/db.php"
case "${1:-which}" in
  which)
    [ -f "$D" ] || { echo none; exit 0; }
    if grep -q "Bed_PG_DB" "$D"; then echo pg
    elif grep -q "Bed_Attribution_DB(" "$D" || grep -q "new Bed_Attribution_DB" "$D"; then echo mysql
    else echo other; fi ;;
  use)
    cp /src/wp/e2/class-bed-attribution-db.php "$WWW/wp-content/class-bed-attribution-db.php"
    case "${2:-mysql}" in
      pg)    cp /src/wp/s3/db-pg.php "$D" ;;
      mysql) cp /src/wp/e2/db.php "$D" ;;
      *)     echo "unknown drop-in: ${2:-}" >&2; exit 2 ;;
    esac
    echo "${2:-mysql}" ;;
esac
