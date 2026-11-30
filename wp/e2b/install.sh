#!/bin/bash
# #2 harder bed: download and activate the additional plugins that install cleanly on WP 7.1.5, noting which
# ship their own db.php / object-cache.php / advanced-cache.php drop-ins (the real conflict with ours).
set -u; source /src/wp/bed/env.sh; cd $WWW
DL=$B/dl; mkdir -p $DL
added=0; dropins=""
while read -r p; do
  case "$p" in ''|\#*) continue;; esac
  f=$DL/plugin-$p.zip
  [ -s "$f" ] || curl -sSL -o "$f" "https://downloads.wordpress.org/plugin/$p.latest-stable.zip" 2>/dev/null
  # does the zip ship a drop-in?
  di=$(unzip -l "$f" 2>/dev/null | grep -oE "(db|object-cache|advanced-cache)\.php" | sort -u | tr '\n' ',')
  [ -n "$di" ] && dropins="$dropins $p:($di)"
  unzip -q -o "$f" -d wp-content/plugins/ 2>/dev/null
  if $WP plugin activate "$p" > /dev/null 2>&1; then added=$((added+1)); echo "  activated $p ${di:+[ships $di]}"; else echo "  FAILED to activate $p (compat)"; rm -rf "wp-content/plugins/$p"; fi
done < /src/wp/e2b/plugins.txt
echo "=== added $added plugins ==="
echo "=== plugins that ship a database/cache drop-in (conflict with ours): ===$dropins"
echo "=== is our db.php still the active one? ==="; head -3 wp-content/db.php 2>/dev/null | grep -i "bed\|attribution" && echo "  our db.php intact" || echo "  OUR db.php WAS REPLACED"
$WP plugin list --status=active --field=name 2>/dev/null | tr '\n' ' '; echo
