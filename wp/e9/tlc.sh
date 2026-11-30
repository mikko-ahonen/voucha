#!/bin/bash
# Run TLC on the mediation model: $1 = all|no-enforce|no-stack|no-backstop
cd /src/wp/e9 && rm -rf states && java -Xmx2g -cp ~/.local/opt/tla/tla2tools.jar tlc2.TLC -workers 2 -config $1.cfg -deadlock Mediation.tla 2>&1 \
  | grep -E "^Error: Invariant|^State [0-9]+: <|target \|->|No error|states generated|Parse Error|rror:" | head -${2:-30}
