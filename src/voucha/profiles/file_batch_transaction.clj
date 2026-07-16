(ns voucha.profiles.file-batch-transaction
  "The standard MVP process profile (design 11):

      File -> Batch -> Transaction -> Operation -> Attempt

  This is a profile, not a kernel concept. Nothing in the kernel knows what a
  Batch is; it reads these node types, states, constraints and counters out of a
  compiled artifact like any other (design 12).

  Child completion bubbles upward as a distinct event from the one that caused
  it -- a Transaction reaching ENRICHED emits TransactionEnriched, which routes
  to its Batch (design 31). Aggregating routes are marked :on-unsatisfied
  :ignore: a batch that is not yet fully enriched simply does not advance when
  one of its transactions finishes, which is progress, not an error."
  (:require [voucha.profile :as profile]))

(def profile-name "file-batch-transaction")
(def profile-version "v1")

;; How long the batch waits for the mainframe to acknowledge its submission. The
;; batch is still in SUBMISSION_PENDING, so this is a transition-level timeout.
(def submit-timeout-ms (* 15 60 1000))

;; How long the whole submission has to complete, measured from the moment the
;; effect is created. It must outlive acknowledgement -- which moves the batch to
;; SUBMITTED and disarms the timeout above -- so the deadline belongs to the
;; effect rather than to any one state (design 27). Necessarily longer than
;; `submit-timeout-ms`, which it subsumes.
(def submit-completion-timeout-ms (* 60 60 1000))

(def events
  #{;; File
    "FileParseRequested" "FileParsed" "FileParseFailed" "BatchesCreated" "FileFailed"
    ;; Batch
    "BatchValidationRequested" "BatchValidated" "BatchRejected"
    "BatchEnrichmentRequested" "BatchEnrichmentStoreRequested" "BatchReadyForSubmission"
    "BatchFailed" "BatchCompleted" "BatchPartiallyCompleted"
    ;; Transaction
    "TransactionValidationRequested" "TransactionValidated" "TransactionRejected"
    "TransactionScreeningRequested" "TransactionScreened" "TransactionScreeningRejected"
    "TransactionEnrichmentRequested" "TransactionEnrichmentCompleted"
    "TransactionReadyForPosting" "TransactionPosted" "TransactionFailed"
    "TransactionEnriched" "TransactionCompleted"
    ;; Operation
    "OperationStarted" "OperationCancelled" "OperationCompleted" "OperationFailed"
    ;; Attempt
    "AttemptDispatchRequested" "AttemptDispatched" "AttemptAcknowledged"
    "AttemptCompleted" "AttemptFailed" "AttemptTimedOut"
    ;; Effects
    "EnrichmentStored" "EnrichmentStoreFailed"
    "MainframeBatchAcknowledged" "MainframeBatchCompleted"
    "MainframeBatchPartiallyCompleted" "MainframeBatchFailed" "MainframeBatchTimedOut"})

(def effects
  {"enrichment.store"
   {:version "v1"
    :kind :store
    :adapter "enrichment-store"
    :idempotency-key [:tree-id :node-id]
    :correlation-key :node-id
    ;; A store write keyed by (tree, node) is safe to repeat: the write log
    ;; makes it idempotent (design 25, decision D8).
    :uncertainty-policy :retry-safe
    :completion-event "EnrichmentStored"
    :failure-event "EnrichmentStoreFailed"}

   ;; A synchronous REST call. The adapter returns an outcome in one round trip,
   ;; so there is no acknowledgement state to pass through.
   "screening.check"
   {:version "v1"
    :kind :external
    :idempotency-key [:tree-id :node-id]
    :correlation-key :node-id
    ;; The endpoint is a lookup keyed by the idempotency key: safe to call again.
    :uncertainty-policy :retry-safe
    :completion-event "TransactionScreened"
    :failure-event "TransactionScreeningRejected"}

   ;; A queue send. Nothing is returned but the fact that the message left, so
   ;; the effect rests in DISPATCHED; the consumer's acknowledgement and its
   ;; eventual result arrive later on a different channel, correlated by
   ;; correlation_key rather than by an external request id (design 28, 30).
   "ledger.postInstruction"
   {:version "v1"
    :kind :external
    :idempotency-key [:tree-id :node-id]
    :correlation-key :node-id
    ;; The broker deduplicates on message id, which is the idempotency key.
    :uncertainty-policy :retry-safe
    :dispatch-event "AttemptDispatched"
    :ack-event "AttemptAcknowledged"
    :completion-event "AttemptCompleted"
    :failure-event "AttemptFailed"}

   "mainframe.submitBatch"
   {:version "v1"
    :kind :external
    :idempotency-key [:tree-id :node-id]
    :correlation-key :node-id
    ;; The mainframe returns a request id before completing, so an uncertain
    ;; dispatch must be resolved by asking, never by resubmitting (design 29).
    :uncertainty-policy :query
    :status-query "mainframe.batchStatus"
    ;; Acknowledged and then silent is a distinct failure from never acknowledged.
    :completion-timeout-ms submit-completion-timeout-ms
    :timeout-event "MainframeBatchTimedOut"
    :ack-event "MainframeBatchAcknowledged"
    :completion-event "MainframeBatchCompleted"
    :failure-event "MainframeBatchFailed"}})

(def node-types
  {"File"
   {:may-contain ["Batch"]
    :initial-state "RECEIVED"
    :states ["RECEIVED" "PARSING" "PARSED" "BATCHES_CREATED" "COMPLETED" "FAILED"]
    :terminal-states ["COMPLETED" "FAILED"]
    :failure-state "FAILED"
    :counters {:batches-completed {:child-type "Batch"
                                   :when-child-enters ["COMPLETED" "PARTIALLY_COMPLETED"]}
               :batches-failed {:child-type "Batch"
                                :when-child-enters ["FAILED" "REJECTED"]}}
    :child-states-allowed {"COMPLETED" {"Batch" ["COMPLETED" "PARTIALLY_COMPLETED" "FAILED" "REJECTED"]}}}

   "Batch"
   {:may-contain ["Transaction"]
    :initial-state "CREATED"
    :states ["CREATED" "VALIDATING" "VALIDATED" "REJECTED"
             "ENRICHMENT_PENDING" "ENRICHED" "ENRICHMENT_STORING" "ENRICHMENT_STORED"
             "SUBMISSION_PENDING" "SUBMITTED" "COMPLETED" "PARTIALLY_COMPLETED" "FAILED"]
    :terminal-states ["REJECTED" "COMPLETED" "PARTIALLY_COMPLETED" "FAILED"]
    :failure-state "FAILED"
    :may-emit-effects ["enrichment.store" "mainframe.submitBatch"]
    :counters {:tx-enriched {:child-type "Transaction" :when-child-enters ["ENRICHED"]}
               :tx-posted {:child-type "Transaction" :when-child-enters ["POSTED"]}
               :tx-failed {:child-type "Transaction" :when-child-enters ["FAILED" "REJECTED"]}}
    ;; Design 16: a completed batch may not hold a transaction still POSTING.
    :child-states-allowed {"SUBMITTED" {"Transaction" ["POSTING" "POSTED" "FAILED" "REJECTED"]}
                           "COMPLETED" {"Transaction" ["POSTED" "FAILED" "REJECTED"]}
                           "PARTIALLY_COMPLETED" {"Transaction" ["POSTED" "FAILED" "REJECTED"]}}}

   "Transaction"
   {:may-contain ["Operation"]
    :initial-state "CREATED"
    :states ["CREATED" "VALIDATING" "VALIDATED" "SCREENING" "ENRICHING" "ENRICHED"
             "POSTING" "POSTED" "REJECTED" "FAILED"]
    :terminal-states ["POSTED" "REJECTED" "FAILED"]
    :failure-state "FAILED"
    :may-emit-effects ["screening.check"]
    :counters {:ops-completed {:child-type "Operation" :when-child-enters ["COMPLETED"]}
               :ops-failed {:child-type "Operation" :when-child-enters ["FAILED" "CANCELLED"]}}}

   "Operation"
   {:may-contain ["Attempt"]
    :initial-state "CREATED"
    :states ["CREATED" "WAITING_FOR_ATTEMPT" "WAITING_FOR_EFFECT"
             "COMPLETED" "FAILED" "CANCELLED"]
    :terminal-states ["COMPLETED" "FAILED" "CANCELLED"]
    :failure-state "FAILED"
    :counters {:attempts-completed {:child-type "Attempt" :when-child-enters ["COMPLETED"]}
               :attempts-failed {:child-type "Attempt" :when-child-enters ["FAILED" "TIMED_OUT"]}}}

   "Attempt"
   {:may-contain []
    :may-emit-effects ["ledger.postInstruction"]
    :initial-state "CREATED"
    :states ["CREATED" "DISPATCHING" "DISPATCHED" "ACKNOWLEDGED"
             "COMPLETED" "FAILED" "TIMED_OUT"]
    :terminal-states ["COMPLETED" "FAILED" "TIMED_OUT"]
    :failure-state "FAILED"}})

(def transitions
  [;; --- File ------------------------------------------------------------------
   {:node-type "File" :from "RECEIVED" :on "FileParseRequested" :to "PARSING"
    :handler 'file/start-parse}
   {:node-type "File" :from "PARSING" :on "FileParsed" :to "PARSED"
    :handler 'file/parsed}
   {:node-type "File" :from "PARSING" :on "FileParseFailed" :to "FAILED"
    :handler 'file/parse-failed}
   {:node-type "File" :from "PARSED" :on "BatchesCreated" :to "BATCHES_CREATED"
    :handler 'file/batches-created}
   {:node-type "File" :from "BATCHES_CREATED" :on "BatchCompleted" :to "COMPLETED"
    :handler 'file/complete
    ;; Design 17: a file completes only when every batch is terminal.
    :requires [{:constraint :counters-cover-children
                :counters [:batches-completed :batches-failed]}]}
   {:node-type "File" :from "BATCHES_CREATED" :on "FileFailed" :to "FAILED"
    :handler 'file/fail}

   ;; --- Batch -----------------------------------------------------------------
   {:node-type "Batch" :from "CREATED" :on "BatchValidationRequested" :to "VALIDATING"
    :handler 'batch/start-validation
    :requires [{:constraint :ancestor-state :node-type "File" :forbidden ["FAILED"]}]}
   {:node-type "Batch" :from "VALIDATING" :on "BatchValidated" :to "VALIDATED"
    :handler 'batch/validated}
   {:node-type "Batch" :from "VALIDATING" :on "BatchRejected" :to "REJECTED"
    :handler 'batch/rejected
    :emit ["BatchCompleted"]}
   {:node-type "Batch" :from "VALIDATED" :on "BatchEnrichmentRequested" :to "ENRICHMENT_PENDING"
    :handler 'batch/start-enrichment}
   ;; Bubbled from children; ignored until every transaction is enriched.
   {:node-type "Batch" :from "ENRICHMENT_PENDING" :on "TransactionEnriched" :to "ENRICHED"
    :handler 'batch/enriched
    :requires [{:constraint :all-children-in :child-type "Transaction" :states ["ENRICHED"]}]}
   {:node-type "Batch" :from "ENRICHED" :on "BatchEnrichmentStoreRequested" :to "ENRICHMENT_STORING"
    :handler 'batch/store-enrichment
    :effects ["enrichment.store"]
    :await ["EnrichmentStored"]}
   {:node-type "Batch" :from "ENRICHMENT_STORING" :on "EnrichmentStored" :to "ENRICHMENT_STORED"
    :handler 'batch/enrichment-stored}
   {:node-type "Batch" :from "ENRICHMENT_STORED" :on "BatchReadyForSubmission" :to "SUBMISSION_PENDING"
    :handler 'batch/submit
    :effects ["mainframe.submitBatch"]
    :await ["MainframeBatchAcknowledged"]
    :timeout {:after-ms submit-timeout-ms :event "MainframeBatchTimedOut"}
    ;; Design 15: do not submit a batch whose file was cancelled or failed.
    :requires [{:constraint :ancestor-state :node-type "File" :forbidden ["FAILED"]}]}
   {:node-type "Batch" :from "SUBMISSION_PENDING" :on "MainframeBatchAcknowledged" :to "SUBMITTED"
    :handler 'batch/acknowledged}
   {:node-type "Batch" :from "SUBMISSION_PENDING" :on "MainframeBatchTimedOut" :to "FAILED"
    :handler 'batch/submit-timed-out
    :emit ["BatchCompleted"]}
   {:node-type "Batch" :from "SUBMITTED" :on "MainframeBatchCompleted" :to "COMPLETED"
    :handler 'batch/completed
    :emit ["BatchCompleted"]
    ;; A batch may not close while a transaction is still POSTING (design 14).
    :requires [{:constraint :counters-cover-children :counters [:tx-posted :tx-failed]}
               {:constraint :no-outstanding-effects :scope :node}]}
   {:node-type "Batch" :from "SUBMITTED" :on "MainframeBatchPartiallyCompleted" :to "PARTIALLY_COMPLETED"
    :handler 'batch/partially-completed
    :emit ["BatchCompleted"]
    :requires [{:constraint :counter :counter :tx-failed :op :> :value 0}]}
   {:node-type "Batch" :from "SUBMITTED" :on "MainframeBatchFailed" :to "FAILED"
    :handler 'batch/failed
    :emit ["BatchCompleted"]}
   ;; The submit effect's own completion timeout, arriving after acknowledgement
   ;; moved the batch here. The mainframe may still be holding the batch, which is
   ;; why cancelling the effect flags it for an operator rather than closing it.
   {:node-type "Batch" :from "SUBMITTED" :on "MainframeBatchTimedOut" :to "FAILED"
    :handler 'batch/submit-timed-out
    :emit ["BatchCompleted"]}
   {:node-type "Batch" :from "ENRICHMENT_PENDING" :on "BatchFailed" :to "FAILED"
    :handler 'batch/failed
    :emit ["BatchCompleted"]}
   {:node-type "Batch" :from "ENRICHMENT_STORING" :on "EnrichmentStoreFailed" :to "FAILED"
    :handler 'batch/failed
    :emit ["BatchCompleted"]}

   ;; --- Transaction -----------------------------------------------------------
   {:node-type "Transaction" :from "CREATED" :on "TransactionValidationRequested" :to "VALIDATING"
    :handler 'transaction/start-validation}
   {:node-type "Transaction" :from "VALIDATING" :on "TransactionValidated" :to "VALIDATED"
    :handler 'transaction/validated}
   {:node-type "Transaction" :from "VALIDATING" :on "TransactionRejected" :to "REJECTED"
    :handler 'transaction/rejected
    :emit ["TransactionCompleted"]}
   {:node-type "Transaction" :from "VALIDATED" :on "TransactionEnrichmentRequested" :to "ENRICHING"
    :handler 'transaction/start-enrichment
    :requires [{:constraint :parent-state :allowed ["ENRICHMENT_PENDING"]}]}
   ;; Synchronous REST screening, an optional step before enrichment.
   {:node-type "Transaction" :from "VALIDATED" :on "TransactionScreeningRequested" :to "SCREENING"
    :handler 'transaction/screen
    :effects ["screening.check"]
    :await ["TransactionScreened"]}
   {:node-type "Transaction" :from "SCREENING" :on "TransactionScreened" :to "ENRICHING"
    :handler 'transaction/screened
    :requires [{:constraint :parent-state :allowed ["ENRICHMENT_PENDING"]}]}
   {:node-type "Transaction" :from "SCREENING" :on "TransactionScreeningRejected" :to "REJECTED"
    :handler 'transaction/screening-rejected
    :emit ["TransactionCompleted"]}
   {:node-type "Transaction" :from "ENRICHING" :on "TransactionEnrichmentCompleted" :to "ENRICHED"
    :handler 'transaction/enriched
    :emit ["TransactionEnriched"]}
   {:node-type "Transaction" :from "ENRICHING" :on "TransactionFailed" :to "FAILED"
    :handler 'transaction/failed
    :emit ["TransactionCompleted"]}
   ;; Design 14: a transaction cannot post unless its batch is at or past submission.
   {:node-type "Transaction" :from "ENRICHED" :on "TransactionReadyForPosting" :to "POSTING"
    :handler 'transaction/post
    :requires [{:constraint :parent-state
                :allowed ["ENRICHMENT_STORED" "SUBMISSION_PENDING" "SUBMITTED"]}]}
   {:node-type "Transaction" :from "POSTING" :on "TransactionPosted" :to "POSTED"
    :handler 'transaction/posted
    :emit ["TransactionCompleted"]}
   ;; Posting delegated to Operation/Attempt children: the transaction posts once
   ;; every operation it created has completed.
   {:node-type "Transaction" :from "POSTING" :on "OperationCompleted" :to "POSTED"
    :handler 'transaction/posted-by-operations
    :emit ["TransactionCompleted"]
    :requires [{:constraint :all-children-in :child-type "Operation" :states ["COMPLETED"]}]}
   {:node-type "Transaction" :from "POSTING" :on "TransactionFailed" :to "FAILED"
    :handler 'transaction/failed
    :emit ["TransactionCompleted"]}

   ;; --- Operation -------------------------------------------------------------
   {:node-type "Operation" :from "CREATED" :on "OperationStarted" :to "WAITING_FOR_ATTEMPT"
    :handler 'operation/started}
   {:node-type "Operation" :from "WAITING_FOR_ATTEMPT" :on "AttemptDispatched" :to "WAITING_FOR_EFFECT"
    :handler 'operation/attempt-dispatched}
   {:node-type "Operation" :from "WAITING_FOR_EFFECT" :on "AttemptCompleted" :to "COMPLETED"
    :handler 'operation/completed
    :emit ["OperationCompleted"]}
   ;; Design 17: an operation fails only once its attempts are exhausted.
   {:node-type "Operation" :from "WAITING_FOR_EFFECT" :on "AttemptFailed" :to "FAILED"
    :handler 'operation/failed
    :emit ["OperationFailed"]
    :requires [{:constraint :counter :counter :attempts-failed :op :>= :value 3}]}
   {:node-type "Operation" :from "WAITING_FOR_ATTEMPT" :on "OperationCancelled" :to "CANCELLED"
    :handler 'operation/cancelled
    :emit ["OperationFailed"]}

   ;; --- Attempt ---------------------------------------------------------------
   {:node-type "Attempt" :from "CREATED" :on "AttemptDispatchRequested" :to "DISPATCHING"
    :handler 'attempt/start-dispatch
    :effects ["ledger.postInstruction"]
    :await ["AttemptDispatched"]
    ;; Design 14: an attempt cannot be retried if its parent operation is cancelled.
    :requires [{:constraint :parent-state :forbidden ["CANCELLED" "FAILED" "COMPLETED"]}]}
   {:node-type "Attempt" :from "DISPATCHING" :on "AttemptDispatched" :to "DISPATCHED"
    :handler 'attempt/dispatched}
   {:node-type "Attempt" :from "DISPATCHED" :on "AttemptAcknowledged" :to "ACKNOWLEDGED"
    :handler 'attempt/acknowledged}
   {:node-type "Attempt" :from "DISPATCHED" :on "AttemptTimedOut" :to "TIMED_OUT"
    :handler 'attempt/timed-out
    :emit ["AttemptFailed"]}
   {:node-type "Attempt" :from "ACKNOWLEDGED" :on "AttemptCompleted" :to "COMPLETED"
    :handler 'attempt/completed}
   {:node-type "Attempt" :from "ACKNOWLEDGED" :on "AttemptFailed" :to "FAILED"
    :handler 'attempt/failed}])

(def routing
  [{:event "TransactionEnriched" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "TransactionCompleted" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "BatchCompleted" :from-node-type "Batch" :to-node-type "File"
    :scope :upward :on-unsatisfied :ignore}
   {:event "OperationCompleted" :from-node-type "Operation" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   {:event "OperationFailed" :from-node-type "Operation" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   {:event "AttemptDispatched" :from-node-type "Attempt" :to-node-type "Operation"
    :scope :upward :on-unsatisfied :ignore}
   {:event "AttemptCompleted" :from-node-type "Attempt" :to-node-type "Operation"
    :scope :upward :on-unsatisfied :ignore}
   {:event "AttemptFailed" :from-node-type "Attempt" :to-node-type "Operation"
    :scope :upward :on-unsatisfied :ignore}])

(def chain-views
  {"BatchChain"
   {:node-type "Batch"
    :steps [{:name "Validate"
             :active-states ["CREATED" "VALIDATING"]
             :complete-states ["VALIDATED" "ENRICHMENT_PENDING" "ENRICHED"
                               "ENRICHMENT_STORING" "ENRICHMENT_STORED"
                               "SUBMISSION_PENDING" "SUBMITTED" "COMPLETED" "PARTIALLY_COMPLETED"]
             :failed-states ["REJECTED"]}
            {:name "Enrich"
             :active-states ["ENRICHMENT_PENDING"]
             :complete-states ["ENRICHED" "ENRICHMENT_STORING" "ENRICHMENT_STORED"
                               "SUBMISSION_PENDING" "SUBMITTED" "COMPLETED" "PARTIALLY_COMPLETED"]
             :progress-counters [:tx-enriched :tx-failed]}
            {:name "Store enrichment"
             :active-states ["ENRICHMENT_STORING"]
             :complete-states ["ENRICHMENT_STORED" "SUBMISSION_PENDING" "SUBMITTED"
                               "COMPLETED" "PARTIALLY_COMPLETED"]}
            {:name "Submit"
             :active-states ["SUBMISSION_PENDING"]
             :complete-states ["SUBMITTED" "COMPLETED" "PARTIALLY_COMPLETED"]}
            {:name "Reconcile"
             :active-states ["SUBMITTED"]
             :complete-states ["COMPLETED" "PARTIALLY_COMPLETED"]
             :progress-counters [:tx-posted :tx-failed]}
            {:name "Complete"
             :active-states []
             :complete-states ["COMPLETED" "PARTIALLY_COMPLETED"]}]}})

(def definition
  {:profile {:name profile-name :version profile-version}
   :events events
   :effects effects
   :node-types node-types
   :transitions transitions
   :routing routing
   :chain-views chain-views})

(deftype FileBatchTransactionProfile []
  profile/ProcessProfile
  (definition [_] definition))

(defn profile [] (->FileBatchTransactionProfile))
