#!/usr/bin/env python3
"""S6: what the database holds for one idempotency key, on either side of a kill."""
import subprocess, sys
B = '/src/tmp/wpbed'

def q(sql):
    r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', sql], capture_output=True, text=True)
    return r.stdout.strip()

key = sys.argv[1]
site = q(f"SELECT count(*) FROM wp_bed_bridge_rows WHERE note = 'bridge {key}'") or '0'
intent = q(f"SELECT count(*) FROM event_log WHERE correlation_key = '{key}'") or '0'
print(f"site rows {site.strip()}, intents {intent.strip()}")
