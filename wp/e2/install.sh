#!/bin/bash
# Install the shim and the probe plugin into the bed (idempotent), create the probe page.
source /src/wp/bed/env.sh
cp /src/wp/e2/class-bed-attribution-db.php $WWW/wp-content/class-bed-attribution-db.php
cp /src/wp/e2/db.php $WWW/wp-content/db.php
rm -rf $WWW/wp-content/plugins/bed-probe && cp -r /src/wp/e2/bed-probe $WWW/wp-content/plugins/bed-probe
cd $WWW && $WP plugin activate bed-probe > /dev/null
id=$($WP post list --post_type=page --name=bed-probe-page --field=ID); [ -z "$id" ] && $WP post create --post_type=page --post_status=publish --post_title="Bed probe page" --post_name=bed-probe-page --post_content="[bed_probe]" --porcelain > /dev/null
echo "shim and probe installed"
