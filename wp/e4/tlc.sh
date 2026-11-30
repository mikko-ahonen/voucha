#!/bin/bash
# Run TLC on the WooCommerce transaction model: $1 = NoBroker|Broker (the .cfg), prints the result and any counterexample.
cd /src/wp/e4 && rm -rf states && java -Xmx2g -XX:+UseParallelGC -cp ~/.local/opt/tla/tla2tools.jar tlc2.TLC -workers 2 -config $1.cfg -deadlock WCTransaction.tla 2>&1 | grep -vE "^(Parsing|Semantic|Starting|Computing|Finished computing|Checking temporal|Progress|Model checking completed|TLC2|Running|The number of states)" | head -${2:-60}
