\* The SEPA example's lemmas for the induction (voucha prove --inductive --lemmas): what the
\* guards of the auto transitions guarantee about the children, kept afterwards because the
\* counted states are terminal or only move forward. A TLA+ predicate over nodes, queue and
\* effects; the generated module defines ChildrenIn.
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "File" /\ nodes[n].state \in {"FILE_BATCHES_PROCESSED", "FILE_COMPLETED", "FILE_PERMANENT_FAILURE"})
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"BATCH_COMPLETED", "BATCH_REJECTED"}
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Batch" /\ nodes[n].state = "BATCH_COMPLETED")
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"TX_COMPLETED", "TX_FAILED"}
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Batch" /\ nodes[n].state = "BATCH_PAY_TRANSACTIONS")
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"TX_SCREENED", "TX_PAYING", "TX_PAY_RETRY_WAIT", "TX_COMPLETED", "TX_FAILED"}
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Transaction" /\ nodes[n].state \in {"TX_COMPLETED", "TX_FAILED", "TX_PAY_RETRY_WAIT"})
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"ATTEMPT_SUCCEEDED", "ATTEMPT_FAILED"}
\* The fallback states, entered when a cover guard failed: a child is not settled, or the
\* event that settles the last one is queued for the parent.
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Batch" /\ nodes[n].state = "BATCH_PROCESSING")
       => \/ \E c \in ChildrenIn(nodes, n) : nodes[c].state \notin {"TX_COMPLETED", "TX_FAILED"}
          \/ \E j \in DOMAIN queue : queue[j].target = n
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "File" /\ nodes[n].state = "FILE_PROCESS_BATCH")
       => \/ \E c \in ChildrenIn(nodes, n) : nodes[c].state \notin {"BATCH_COMPLETED", "BATCH_REJECTED"}
          \/ \E j \in DOMAIN queue : queue[j].target = n
