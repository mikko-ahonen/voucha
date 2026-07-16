(ns voucha.example.batch
  "Reference application on the standard FileBatchTransaction profile (design 67).

  This proves the profile, not a hard-coded kernel. Every rule these handlers
  rely on -- that a transaction cannot post before its batch is submitted, that
  a batch cannot close while a transaction is still posting, that a file
  completes only when all its batches are terminal -- lives in the artifact.

  Handlers are deterministic. They read `ctx`, they return a plan. They never
  call a database, a clock, or a mainframe."
  (:require [voucha.plan :as plan]
            [voucha.profiles.file-batch-transaction :as fbt]))

(defn- node-id [ctx] (get-in ctx [:node :node-id]))
(defn- node-data [ctx] (get-in ctx [:node :local-data]))
(defn- payload [ev k] (get-in ev [:payload k]))

;; --- File ---------------------------------------------------------------------

(defn start-parse
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "PARSING")
      (plan/patch (list 'assoc-in [:filename] (payload ev :filename)))))

(defn parsed
  "The parse result arrives as event payload -- the handler does not read a file."
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "PARSED")
      (plan/patch (list 'assoc-in [:record-count] (payload ev :record-count)))))

(defn parse-failed
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "FAILED")
      (plan/patch (list 'assoc-in [:error] (payload ev :error)))))

(defn batches-created
  "Create one Batch child per batch described in the event."
  [ctx ev]
  (reduce (fn [p batch-id] (plan/child p batch-id "Batch"))
          (-> (plan/plan) (plan/state "BATCHES_CREATED"))
          (payload ev :batch-ids)))

(defn complete
  "Reached only when the artifact's aggregate rule says every batch is terminal."
  [ctx _ev]
  (let [{:keys [counters]} (node-data ctx)]
    (-> (plan/plan)
        (plan/state "COMPLETED")
        (plan/patch (list 'assoc-in [:batches-failed] (get counters :batches-failed 0))))))

(defn fail [_ctx _ev] (-> (plan/plan) (plan/state "FAILED")))

;; --- Batch --------------------------------------------------------------------

(defn start-validation
  [_ctx _ev] (-> (plan/plan) (plan/state "VALIDATING")))

(defn validated
  "Create a Transaction child per record in the validated batch."
  [_ctx ev]
  (reduce (fn [p tx-id] (plan/child p tx-id "Transaction"))
          (-> (plan/plan)
              (plan/state "VALIDATED")
              (plan/patch (list 'assoc-in [:validated-count] (count (payload ev :transaction-ids)))))
          (payload ev :transaction-ids)))

(defn rejected
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "REJECTED")
      (plan/patch (list 'assoc-in [:rejection-reason] (payload ev :reason)))
      (plan/emit "BatchCompleted")))

(defn start-enrichment
  [_ctx _ev] (-> (plan/plan) (plan/state "ENRICHMENT_PENDING")))

(defn enriched
  "Bubbled from a transaction. Only reached once the aggregate rule holds."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "ENRICHED")
      (plan/patch (list 'assoc-in [:enriched-count]
                        (get-in (node-data ctx) [:counters :tx-enriched] 0)))))

(defn store-enrichment
  "Decides that enrichment should be stored. Does not write a database."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "ENRICHMENT_STORING")
      (plan/store "enrichment.store" {:batch-id (node-id ctx)
                                      :enriched (get-in (node-data ctx) [:counters :tx-enriched] 0)})
      (plan/await* "EnrichmentStored")))

(defn enrichment-stored
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "ENRICHMENT_STORED")
      (plan/patch (list 'assoc-in [:enrichment-ref] (payload ev :record-key)))))

(defn submit
  "Creates an effect intent. `mainframe.submitBatch` performs no I/O here."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "SUBMISSION_PENDING")
      (plan/call "mainframe.submitBatch"
                 {:batch-id (node-id ctx)
                  :enrichment-ref (:enrichment-ref (node-data ctx))})
      (plan/await* "MainframeBatchAcknowledged")
      (plan/timeout-after (* 15 60 1000) "MainframeBatchTimedOut")))

(defn acknowledged
  "The mainframe returned a durable request id before finishing the work."
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "SUBMITTED")
      (plan/patch (list 'assoc-in [:mainframe-request-id] (payload ev :request-id)))))

(defn completed
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "COMPLETED")
      (plan/patch (list 'assoc-in [:external-batch-id] (payload ev :external-batch-id)))
      (plan/emit "BatchCompleted")))

(defn partially-completed
  "Some transactions failed, and the batch's policy tolerates that."
  [ctx ev]
  (-> (plan/plan)
      (plan/state "PARTIALLY_COMPLETED")
      (plan/patch (list 'assoc-in [:external-batch-id] (payload ev :external-batch-id))
                  (list 'assoc-in [:failed-count]
                        (get-in (node-data ctx) [:counters :tx-failed] 0)))
      (plan/emit "BatchCompleted")))

(defn failed
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) "unspecified")))
      (plan/emit "BatchCompleted")))

(defn submit-timed-out
  [_ctx _ev]
  (-> (plan/plan)
      (plan/state "FAILED")
      (plan/patch (list 'assoc-in [:error] "mainframe submission timed out"))
      (plan/emit "BatchCompleted")))

;; --- Transaction ----------------------------------------------------------------

(defn tx-start-validation [_ctx _ev] (-> (plan/plan) (plan/state "VALIDATING")))
(defn tx-validated [_ctx _ev] (-> (plan/plan) (plan/state "VALIDATED")))

(defn tx-rejected
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "REJECTED")
      (plan/patch (list 'assoc-in [:reason] (payload ev :reason)))
      (plan/emit "TransactionCompleted")))

(defn tx-start-enrichment [_ctx _ev] (-> (plan/plan) (plan/state "ENRICHING")))

(defn tx-screen
  "Synchronous REST screening. Decides that the call should happen; the adapter
  makes it, after this transaction commits."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "SCREENING")
      (plan/call "screening.check" {:transaction-id (node-id ctx)
                                    :amount (:amount (node-data ctx))})
      (plan/await* "TransactionScreened")))

(defn tx-screened
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "ENRICHING")
      (plan/patch (list 'assoc-in [:screening-result] (payload ev :result))
                  (list 'assoc-in [:screening-reference] (payload ev :reference)))))

(defn tx-screening-rejected
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "REJECTED")
      (plan/patch (list 'assoc-in [:reason] (or (payload ev :reason) "screening rejected")))
      (plan/emit "TransactionCompleted")))

(defn tx-enriched
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "ENRICHED")
      (plan/patch (list 'assoc-in [:enrichment] (payload ev :enrichment)))
      (plan/emit "TransactionEnriched")))

(defn tx-failed
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "FAILED")
      (plan/patch (list 'assoc-in [:error] (payload ev :error)))
      (plan/emit "TransactionCompleted")))

(defn tx-post
  "Posting is delegated: the transaction creates an Operation child and commands
  it to start. The queue send happens two levels down, on an Attempt."
  [ctx _ev]
  (let [op-id (str "OP-" (node-id ctx))]
    (-> (plan/plan)
        (plan/state "POSTING")
        (plan/child op-id "Operation")
        (plan/emit-to op-id "OperationStarted"))))

(defn tx-posted-by-operations
  "Reached only when the artifact's aggregate rule says every operation completed."
  [_ctx _ev]
  (-> (plan/plan)
      (plan/state "POSTED")
      (plan/emit "TransactionCompleted")))

(defn tx-posted
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "POSTED")
      (plan/patch (list 'assoc-in [:ledger-posting-id] (payload ev :posting-id)))
      (plan/emit "TransactionCompleted")))

;; --- Operation / Attempt ----------------------------------------------------------

(defn op-started
  "An operation is a unit of work; an attempt is one try at it."
  [ctx _ev]
  (let [attempt-id (str (node-id ctx) "-A1")]
    (-> (plan/plan)
        (plan/state "WAITING_FOR_ATTEMPT")
        (plan/child attempt-id "Attempt")
        (plan/emit-to attempt-id "AttemptDispatchRequested"))))
(defn op-attempt-dispatched [_ctx _ev] (-> (plan/plan) (plan/state "WAITING_FOR_EFFECT")))
(defn op-completed [_ctx _ev] (-> (plan/plan) (plan/state "COMPLETED") (plan/emit "OperationCompleted")))
(defn op-failed [_ctx _ev] (-> (plan/plan) (plan/state "FAILED") (plan/emit "OperationFailed")))
(defn op-cancelled [_ctx _ev] (-> (plan/plan) (plan/state "CANCELLED") (plan/emit "OperationFailed")))

(defn at-start-dispatch
  "Post the instruction onto a queue. Nothing comes back but the send; the
  consumer answers later, correlated by this node's id."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "DISPATCHING")
      (plan/call "ledger.postInstruction" {:attempt-id (node-id ctx)})
      (plan/await* "AttemptDispatched")))
(defn at-dispatched [_ctx _ev] (-> (plan/plan) (plan/state "DISPATCHED") (plan/emit "AttemptDispatched")))
(defn at-acknowledged
  "The queue consumer has the message. It has not done the work yet."
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "ACKNOWLEDGED")
      (plan/patch (list 'assoc-in [:consumer] (payload ev :consumer))
                  (list 'assoc-in [:message-id] (payload ev :message-id)))))
(defn at-completed
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "COMPLETED")
      (plan/patch (list 'assoc-in [:ledger-posting-id] (payload ev :posting-id)))
      (plan/emit "AttemptCompleted")))
(defn at-failed [_ctx _ev] (-> (plan/plan) (plan/state "FAILED") (plan/emit "AttemptFailed")))
(defn at-timed-out [_ctx _ev] (-> (plan/plan) (plan/state "TIMED_OUT") (plan/emit "AttemptFailed")))

;; --- registry ---------------------------------------------------------------------

(def handlers
  {'file/start-parse start-parse
   'file/parsed parsed
   'file/parse-failed parse-failed
   'file/batches-created batches-created
   'file/complete complete
   'file/fail fail

   'batch/start-validation start-validation
   'batch/validated validated
   'batch/rejected rejected
   'batch/start-enrichment start-enrichment
   'batch/enriched enriched
   'batch/store-enrichment store-enrichment
   'batch/enrichment-stored enrichment-stored
   'batch/submit submit
   'batch/acknowledged acknowledged
   'batch/completed completed
   'batch/partially-completed partially-completed
   'batch/failed failed
   'batch/submit-timed-out submit-timed-out

   'transaction/start-validation tx-start-validation
   'transaction/validated tx-validated
   'transaction/rejected tx-rejected
   'transaction/start-enrichment tx-start-enrichment
   'transaction/screen tx-screen
   'transaction/screened tx-screened
   'transaction/screening-rejected tx-screening-rejected
   'transaction/enriched tx-enriched
   'transaction/failed tx-failed
   'transaction/post tx-post
   'transaction/posted tx-posted
   'transaction/posted-by-operations tx-posted-by-operations

   'operation/started op-started
   'operation/attempt-dispatched op-attempt-dispatched
   'operation/completed op-completed
   'operation/failed op-failed
   'operation/cancelled op-cancelled

   'attempt/start-dispatch at-start-dispatch
   'attempt/dispatched at-dispatched
   'attempt/acknowledged at-acknowledged
   'attempt/completed at-completed
   'attempt/failed at-failed
   'attempt/timed-out at-timed-out})

(def app
  "What `txsm dev` and `txsm verify` need: a definition, the handlers implementing
  its transitions, and the adapters that reach the outside world.

  No adapters are named here, so `txsm dev` fakes every effect the profile
  declares -- which is exactly what makes the reference application runnable
  without a mainframe."
  {:definition fbt/definition
   :handlers handlers
   :effect-adapters {}
   :store-adapters {}})
