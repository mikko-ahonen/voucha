#!/bin/bash
# Generate large, non-ASCII data on the bed: posts, comments, products and orders with Finnish and emoji
# text, so collation, case-folding and four-byte characters are exercised by capture and the PG replay.
set -u; source /src/wp/bed/env.sh; cd $WWW
N_POSTS=${N_POSTS:-3000}; N_COMMENTS=${N_COMMENTS:-2000}; N_PRODUCTS=${N_PRODUCTS:-500}
# non-ASCII title/content fragments
FIN=("Hyvää huomenta" "Äänekoski" "Pöytä ja sänky" "Rääkkylän yöllä" "Smörgåsbord 🥪" "Kahvi ☕ ja pulla" "Töölön tori" "Hääyöaie" "Jyväskylä 🇫🇮" "Säärädiö")
echo "generating $N_POSTS posts with non-ASCII titles..."
$WP post generate --count=$N_POSTS --post_type=post --post_status=publish > /dev/null 2>&1
# set non-ASCII titles on a sample so collation/case cases appear
ids=$($WP post list --post_type=post --posts_per_page=400 --format=ids 2>/dev/null)
i=0; for id in $ids; do t="${FIN[$((i % ${#FIN[@]}))]} #$id"; $WP post update $id --post_title="$t" > /dev/null 2>&1; i=$((i+1)); [ $i -ge 400 ] && break; done
echo "generating $N_COMMENTS comments..."
$WP comment generate --count=$N_COMMENTS --post_id=1 > /dev/null 2>&1 || true
if $WP plugin is-active woocommerce 2>/dev/null; then
  echo "generating $N_PRODUCTS products with non-ASCII names..."
  for n in $(seq 1 $N_PRODUCTS); do t="${FIN[$((n % ${#FIN[@]}))]} tuote $n"; $WP wc product create --name="$t" --regular_price=$((n%90+5)).99 --user=admin > /dev/null 2>&1; done
fi
echo "counts: posts=$($WP post list --post_type=post --format=count) comments=$($WP comment list --format=count) products=$($WP wc product list --user=admin --format=count 2>/dev/null)"
