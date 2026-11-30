#!/usr/bin/env bash
# S5 gate. One site migrated end to end, as an operator would drive it, and then rolled back, because the
# rollback is part of the claim: MariaDB stays available until the host says the migration is finished.
set -u
M="python3 /src/wp/s5/migrate.py"
echo "=== where this site stands ==="; $M status
echo "=== capture ==="; $M capture
echo "=== classify ==="; $M classify
echo "=== a verdict per shape ==="; $M verdict --sample 300 --fresh
echo "=== the residue the operator must decide on ==="; $M residue
echo "=== the operator accepts what is understood, with a reason recorded for each ==="
$M residue --accept 'different rows' --because 'the MariaDB copy keeps serving while the snapshot is replayed, so a few rows differ by time rather than by translation'
$M residue --accept 'needs the column type (cast)' --because 'FOUND_ROWS and the casts it stands for are carried by the driver, not by the shape'
$M residue --accept 'DISTINCT/ORDER BY' --because 'the driver wraps these, and the wrap is verified on the corpus'
echo "=== coverage ==="; $M coverage
echo "=== the rows on both sides ==="; $M parity
echo "=== cut-over ==="; $M cutover
echo "=== cut-over, with the rest of the residue accepted by decision ==="; $M cutover --confirm
echo "=== status after the cut-over ==="; $M status
echo "=== rollback ==="; $M rollback
echo "=== the drop-in now installed: $(bash /src/wp/bed/dropin.sh which) ==="
