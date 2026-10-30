\* The SEPA example's lemmas for the induction (voucha prove --inductive --lemmas): what the
\* generated invariant cannot derive from the definition's structure, because it holds for
\* reasons in the data. A TLA+ predicate over nodes, queue and effects; the generated module
\* defines ChildrenIn.
\*
\* A paying batch's transactions are past screening. The paying state is also reached from
\* the fallback state on a settlement event, without passing the screening guard; what makes
\* it true is that a settlement comes from a transaction that was commanded to pay, which the
\* batch only does after all were screened (the pay-commanded flag).
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Batch" /\ nodes[n].state = "BATCH_PAY_TRANSACTIONS")
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"TX_SCREENED", "TX_PAYING", "TX_PAY_RETRY_WAIT", "TX_COMPLETED", "TX_FAILED"}
\* A settled or retrying transaction's attempts are done: it moved on an event routed from an
\* attempt that had finished, and it has one attempt in flight at a time.
/\ \A n \in DOMAIN nodes :
     (nodes[n].type = "Transaction" /\ nodes[n].state \in {"TX_COMPLETED", "TX_FAILED", "TX_PAY_RETRY_WAIT"})
       => \A c \in ChildrenIn(nodes, n) : nodes[c].state \in {"ATTEMPT_SUCCEEDED", "ATTEMPT_FAILED"}
