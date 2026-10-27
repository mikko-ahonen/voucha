(ns voucha.profiles.file-batch-transaction
  "The SEPA instant payment example -- the reference process profile (design 11):
  a credit-transfer file, as a debtor bank processes one. Every term is public -- ISO 20022 pain.001/pain.002,
  the EPC SEPA Credit Transfer and SCT Instant rulebooks -- and nothing here
  describes any particular institution's process.

      File -> Batch -> Transaction -> Attempt

  A File (a pain.001 message) is archived to a receive file, then each Batch (a
  payment-information block: one debtor account, one execution date) is checked
  against its control sum, its Transactions validated and screened against the
  sanctions list, and each Transaction paid by an Attempt: debit the debtor
  account, send over one of two rails, and reverse the debit if the rail rejects
  the payment.

    * SCT Inst -- the instant scheme: an asynchronous send whose answer arrives
                  later as a callback (a queued effect whose outcome is delivered
                  on a separate channel). A send with no answer is resolved by a
                  status inquiry, never by sending again.
    * SCT      -- the standard scheme: a synchronous submission accepted or
                  rejected in one round trip.

  Both rail effects use the :query uncertainty policy (design 29): a payment whose
  outcome is unknown is asked about, because a blind resend could pay twice. The
  account debit and its reversal are retry-safe under an idempotency key.

  This is a profile, not kernel logic. Nothing in the kernel knows what a rail is;
  it reads these node types, states, effects, counters and constraints out of a
  compiled artifact (design 12).

  Orchestration idioms:

    * A parent that creates children records their ids in `:children`, so it can
      fan a downward command out to each (`command-each` in the handlers).
    * A child bubbles a single settle event upward per milestone (design 31); the
      parent aggregates with a counter and `:on-unsatisfied :ignore`, so a
      not-yet-complete parent simply waits rather than rejecting.
    * A worker-owned step is an effect: its completion or failure event drives the
      next transition. A platform-owned step is an internal self-emit or an
      aggregate.
    * A phase entered with nothing left to wait for moves itself on
      (`BatchNoPendingWork`, `FileNoPendingWork`): an aggregate that no child will
      ever trigger is a dead tree with every invariant intact (found by the
      simulator, D16)."
  (:require [voucha.profile :as profile]))

(def profile-name "file-batch-transaction")
(def profile-version "v3")

(def events
  #{;; --- File ----------------------------------------------------------------
    "FileReceived" "ReceiveFileWritten" "ReceiveFileWriteFailed"
    "BatchSettled" "FileNoPendingWork" "ResultFileWritten" "ResultFileWriteFailed"
    ;; --- Batch ---------------------------------------------------------------
    "BatchStartCommanded" "BatchValidated" "BatchRejected"
    "TransactionReady" "TransactionPaid" "TransactionFailedSettled" "BatchNoPendingWork"
    ;; --- Transaction ---------------------------------------------------------
    "TransactionStartCommanded" "TransactionValidated" "TransactionValidationFailed"
    "TransactionScreeningStart" "TransactionScreeningCleared" "TransactionScreeningFailed"
    "TransactionScreeningRetry" "TransactionScreeningGaveUp" "TransactionCancelled"
    "TransactionPayCommanded" "AttemptSucceeded" "AttemptFailed"
    "TransactionRetry" "TransactionGaveUp"
    ;; --- Attempt -------------------------------------------------------------
    "AttemptCommanded" "AccountDebited" "AccountDebitFailed"
    "AttemptSendInst" "AttemptSubmitSct"
    "InstPaymentSent" "InstPaymentAccepted" "InstPaymentRejected"
    "SctPaymentAccepted" "SctPaymentRejected"
    "DebitReversed" "DebitReversalFailed"})

(def effects
  {;; --- Sanctions screening, per transaction -------------------------------
   ;; A transient failure of the screening service is retried as a new cycle, so
   ;; `:attempt` is part of the key: the same node re-issuing the effect must get
   ;; a new intent, not the old failed one (design 25).
   "screening.check"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id :attempt] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "TransactionScreeningCleared"
    :failure-event "TransactionScreeningFailed"}

   ;; --- Debtor account, per attempt ----------------------------------------
   ;; Debit before sending; the attempt id already names the retry cycle.
   "account.debit"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "AccountDebited"
    :failure-event "AccountDebitFailed"}

   ;; The compensating reversal when the rail rejects a payment already debited.
   ;; Idempotent, so a transient failure is safe to retry.
   "account.reverse"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "DebitReversed"
    :failure-event "DebitReversalFailed"}

   ;; --- Rails --------------------------------------------------------------
   ;; SCT Inst: asynchronous. The send leaves and the scheme's answer returns
   ;; later as a callback correlated by the attempt's key. An uncertain send is
   ;; resolved by a status inquiry, never by resending a payment (design 29).
   "rail.inst.send"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :query :status-query "rail.inst.status"
    :dispatch-event "InstPaymentSent"
    :completion-event "InstPaymentAccepted"
    :failure-event "InstPaymentRejected"}

   ;; SCT: synchronous submission. One round trip yields accepted or rejected; an
   ;; uncertain outcome is resolved by querying, because a blind resend could
   ;; pay twice.
   "rail.sct.submit"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :query :status-query "rail.sct.status"
    :completion-event "SctPaymentAccepted"
    :failure-event "SctPaymentRejected"}

   ;; --- File I/O (store effects) -------------------------------------------
   "file.writeReceive"
   {:version "v1" :kind :store :adapter "file-store"
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "ReceiveFileWritten"
    :failure-event "ReceiveFileWriteFailed"}

   "file.writeResult"
   {:version "v1" :kind :store :adapter "file-store"
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "ResultFileWritten"
    :failure-event "ResultFileWriteFailed"}})

;; A transaction may pay only while its batch is actively paying, and an attempt
;; may run only while its transaction is paying -- the constraints that stop a
;; late callback from moving a node under a finished parent (design 16).
(def ^:private under-paying-batch {:constraint :parent-state :allowed ["BATCH_PAYING"]})
(def ^:private under-paying-transaction {:constraint :parent-state :allowed ["TX_PAYING"]})   ; the composite: both sub-states

(def node-types
  {"File"
   {:may-contain ["Batch"]
    :initial-state "FILE_NEW"
    :states ["FILE_NEW" "WRITING_RECEIVE_FILE" "PROCESSING_BATCHES"
             "WRITING_RESULT_FILE" "FILE_COMPLETED" "FILE_PERMANENT_FAILURE"]
    :terminal-states ["FILE_COMPLETED" "FILE_PERMANENT_FAILURE"]
    :failure-state "FILE_PERMANENT_FAILURE"
    :may-emit-effects ["file.writeReceive" "file.writeResult"]
    :counters {:batches-completed {:child-type "Batch" :when-child-enters ["BATCH_COMPLETED"]}
               :batches-rejected  {:child-type "Batch" :when-child-enters ["BATCH_REJECTED"]}}
    :child-states-allowed {"FILE_COMPLETED" {"Batch" ["BATCH_COMPLETED" "BATCH_REJECTED"]}}}

   "Batch"
   {:may-contain ["Transaction"]
    :initial-state "BATCH_NEW"
    ;; BATCH_PROCESSING is a composite state: preparing, then paying. A batch
    ;; with nothing left to wait for leaves it from either sub-state with one
    ;; transition declared on the composite.
    :states ["BATCH_NEW" "BATCH_VALIDATING"
             {:name "BATCH_PROCESSING" :initial "BATCH_PREPARING" :states ["BATCH_PREPARING" "BATCH_PAYING"]}
             "BATCH_COMPLETED" "BATCH_REJECTED"]
    :terminal-states ["BATCH_COMPLETED" "BATCH_REJECTED"]
    :failure-state "BATCH_REJECTED"
    :may-emit-effects []
    :counters {:tx-ready  {:child-type "Transaction" :when-child-enters ["TX_SCREENED"]}
               :tx-paid   {:child-type "Transaction" :when-child-enters ["TX_COMPLETED"]}
               :tx-failed {:child-type "Transaction" :when-child-enters ["TX_FAILED"]}}
    :child-states-allowed {"BATCH_COMPLETED" {"Transaction" ["TX_COMPLETED" "TX_FAILED"]}
                           "BATCH_REJECTED"  {"Transaction" []}}}

   "Transaction"
   {:may-contain ["Attempt"]
    :initial-state "TX_NEW"
    ;; Screening and paying are composite states, each holding a call and a
    ;; retry wait. Entering one starts its call; an operator cancel is declared
    ;; once on TX_SCREENING and applies in both of its sub-states.
    :states ["TX_NEW" "TX_VALIDATING" "TX_VALIDATED"
             {:name "TX_SCREENING" :initial "TX_SCREENING_CHECKING"
              :states ["TX_SCREENING_CHECKING" "TX_SCREENING_RETRY_WAIT"]}
             "TX_SCREENED"
             {:name "TX_PAYING" :initial "TX_PAYING_ATTEMPTING"
              :states ["TX_PAYING_ATTEMPTING" "TX_PAYING_RETRY_WAIT"]}
             "TX_COMPLETED" "TX_FAILED"]
    :terminal-states ["TX_COMPLETED" "TX_FAILED"]
    :failure-state "TX_FAILED"
    :may-emit-effects ["screening.check"]
    :child-states-allowed {"TX_COMPLETED" {"Attempt" ["ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]}
                           "TX_FAILED"    {"Attempt" ["ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]}}}

   "Attempt"
   {:may-contain []
    :may-emit-effects ["account.debit" "account.reverse" "rail.inst.send" "rail.sct.submit"]
    :initial-state "ATTEMPT_NEW"
    :states ["ATTEMPT_NEW" "ATTEMPT_DEBITING" "ATTEMPT_DEBITED"
             "ATTEMPT_INST_SENDING" "ATTEMPT_INST_WAITING" "ATTEMPT_SCT_SUBMITTING"
             "ATTEMPT_REVERSING" "ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]
    :terminal-states ["ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]
    :failure-state "ATTEMPT_FAILED"}})

(def transitions
  [;; ============================ File ==================================
   {:node-type "File" :from "FILE_NEW" :on "FileReceived" :to "WRITING_RECEIVE_FILE"
    :handler 'file/received
    :effects ["file.writeReceive"] :await ["ReceiveFileWritten"]}
   {:node-type "File" :from "WRITING_RECEIVE_FILE" :on "ReceiveFileWritten" :to "PROCESSING_BATCHES"
    :handler 'file/start-batches}
   {:node-type "File" :from "WRITING_RECEIVE_FILE" :on "ReceiveFileWriteFailed" :to "FILE_PERMANENT_FAILURE"
    :handler 'file/fail}
   ;; Aggregate: every batch has completed or been rejected.
   {:node-type "File" :from "PROCESSING_BATCHES" :on "BatchSettled" :to "WRITING_RESULT_FILE"
    :handler 'file/write-result
    :effects ["file.writeResult"] :await ["ResultFileWritten"]
    :requires [{:constraint :counters-cover-children :counters [:batches-completed :batches-rejected]}]}
   ;; A file with no batches has nothing to wait for.
   {:node-type "File" :from "PROCESSING_BATCHES" :on "FileNoPendingWork" :to "WRITING_RESULT_FILE"
    :handler 'file/write-result
    :effects ["file.writeResult"] :await ["ResultFileWritten"]}
   {:node-type "File" :from "WRITING_RESULT_FILE" :on "ResultFileWritten" :to "FILE_COMPLETED"
    :handler 'file/complete}
   {:node-type "File" :from "WRITING_RESULT_FILE" :on "ResultFileWriteFailed" :to "FILE_PERMANENT_FAILURE"
    :handler 'file/fail}

   ;; ============================ Batch =================================
   ;; The control sum and transaction count must agree with the records; a batch
   ;; that fails this is rejected as a whole, before any transaction exists.
   {:node-type "Batch" :from "BATCH_NEW" :on "BatchStartCommanded" :to "BATCH_VALIDATING"
    :handler 'batch/start-validation
    :emit ["BatchValidated" "BatchRejected"]
    :requires [{:constraint :ancestor-state :node-type "File" :forbidden ["FILE_PERMANENT_FAILURE"]}]}
   {:node-type "Batch" :from "BATCH_VALIDATING" :on "BatchValidated" :to "BATCH_PROCESSING"
    :handler 'batch/prepare}
   {:node-type "Batch" :from "BATCH_VALIDATING" :on "BatchRejected" :to "BATCH_REJECTED"
    :handler 'batch/rejected
    :emit ["BatchSettled"]}
   ;; Aggregate: every transaction is screened (ready) or has failed.
   {:node-type "Batch" :from "BATCH_PREPARING" :on "TransactionReady" :to "BATCH_PAYING"
    :handler 'batch/start-paying
    :requires [{:constraint :counters-cover-children :counters [:tx-ready :tx-failed]}]}
   {:node-type "Batch" :from "BATCH_PREPARING" :on "TransactionFailedSettled" :to "BATCH_PAYING"
    :handler 'batch/start-paying
    :requires [{:constraint :counters-cover-children :counters [:tx-ready :tx-failed]}]}
   ;; Aggregate: every transaction is paid or failed.
   {:node-type "Batch" :from "BATCH_PAYING" :on "TransactionPaid" :to "BATCH_COMPLETED"
    :handler 'batch/completed
    :emit ["BatchSettled"]
    :requires [{:constraint :counters-cover-children :counters [:tx-paid :tx-failed]}]}
   {:node-type "Batch" :from "BATCH_PAYING" :on "TransactionFailedSettled" :to "BATCH_COMPLETED"
    :handler 'batch/completed
    :emit ["BatchSettled"]
    :requires [{:constraint :counters-cover-children :counters [:tx-paid :tx-failed]}]}
   ;; Nothing left to wait for: an empty batch, or every transaction already
   ;; settled before the paying phase. Declared on the composite, so it applies
   ;; in both BATCH_PREPARING and BATCH_PAYING.
   {:node-type "Batch" :from "BATCH_PROCESSING" :on "BatchNoPendingWork" :to "BATCH_COMPLETED"
    :handler 'batch/completed
    :emit ["BatchSettled"]}

   ;; ========================= Transaction =============================
   {:node-type "Transaction" :from "TX_NEW" :on "TransactionStartCommanded" :to "TX_VALIDATING"
    :handler 'tx/start-validation
    :emit ["TransactionValidated" "TransactionValidationFailed"]}
   {:node-type "Transaction" :from "TX_VALIDATING" :on "TransactionValidated" :to "TX_VALIDATED"
    :handler 'tx/validated
    :emit ["TransactionScreeningStart"]}
   {:node-type "Transaction" :from "TX_VALIDATING" :on "TransactionValidationFailed" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}
   ;; Entering the TX_SCREENING composite enters TX_SCREENING_CHECKING.
   {:node-type "Transaction" :from "TX_VALIDATED" :on "TransactionScreeningStart" :to "TX_SCREENING"
    :handler 'tx/start-screening
    :effects ["screening.check"] :await ["TransactionScreeningCleared"]}
   {:node-type "Transaction" :from "TX_SCREENING_CHECKING" :on "TransactionScreeningCleared" :to "TX_SCREENED"
    :handler 'tx/screening-cleared
    :emit ["TransactionReady"]}
   {:node-type "Transaction" :from "TX_SCREENING_CHECKING" :on "TransactionScreeningFailed" :to "TX_SCREENING_RETRY_WAIT"
    :handler 'tx/screening-decide
    :emit ["TransactionScreeningRetry" "TransactionScreeningGaveUp"]}
   {:node-type "Transaction" :from "TX_SCREENING_RETRY_WAIT" :on "TransactionScreeningRetry" :to "TX_SCREENING_CHECKING"
    :handler 'tx/start-screening
    :effects ["screening.check"] :await ["TransactionScreeningCleared"]}
   {:node-type "Transaction" :from "TX_SCREENING_RETRY_WAIT" :on "TransactionScreeningGaveUp" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}
   ;; An operator may cancel a transaction while it is being screened, whether a
   ;; check is in flight or it is waiting to retry: one transition, on the composite.
   {:node-type "Transaction" :from "TX_SCREENING" :on "TransactionCancelled" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}
   ;; Pay: one Attempt per cycle inside the TX_PAYING composite; a rejected
   ;; attempt is retried up to a bound.
   {:node-type "Transaction" :from "TX_SCREENED" :on "TransactionPayCommanded" :to "TX_PAYING"
    :handler 'tx/start-paying
    :requires [under-paying-batch]}
   {:node-type "Transaction" :from "TX_PAYING_ATTEMPTING" :on "AttemptSucceeded" :to "TX_COMPLETED"
    :handler 'tx/paid
    :emit ["TransactionPaid"]}
   {:node-type "Transaction" :from "TX_PAYING_ATTEMPTING" :on "AttemptFailed" :to "TX_PAYING_RETRY_WAIT"
    :handler 'tx/decide-retry
    :emit ["TransactionRetry" "TransactionGaveUp"]}
   {:node-type "Transaction" :from "TX_PAYING_RETRY_WAIT" :on "TransactionRetry" :to "TX_PAYING_ATTEMPTING"
    :handler 'tx/start-paying
    :requires [under-paying-batch]}
   {:node-type "Transaction" :from "TX_PAYING_RETRY_WAIT" :on "TransactionGaveUp" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}

   ;; =========================== Attempt ===============================
   ;; Debit the debtor account first; the rail is chosen once the debit holds.
   {:node-type "Attempt" :from "ATTEMPT_NEW" :on "AttemptCommanded" :to "ATTEMPT_DEBITING"
    :handler 'attempt/debit
    :effects ["account.debit"] :await ["AccountDebited"]
    :requires [under-paying-transaction]}
   {:node-type "Attempt" :from "ATTEMPT_DEBITING" :on "AccountDebited" :to "ATTEMPT_DEBITED"
    :handler 'attempt/debited
    :emit ["AttemptSendInst" "AttemptSubmitSct"]}
   ;; Nothing was debited, so there is nothing to reverse.
   {:node-type "Attempt" :from "ATTEMPT_DEBITING" :on "AccountDebitFailed" :to "ATTEMPT_FAILED"
    :handler 'attempt/failed
    :emit ["AttemptFailed"]}
   ;; SCT Inst: asynchronous send, then wait for the scheme's answer.
   {:node-type "Attempt" :from "ATTEMPT_DEBITED" :on "AttemptSendInst" :to "ATTEMPT_INST_SENDING"
    :handler 'attempt/send-inst
    :effects ["rail.inst.send"] :await ["InstPaymentSent"]}
   {:node-type "Attempt" :from "ATTEMPT_INST_SENDING" :on "InstPaymentSent" :to "ATTEMPT_INST_WAITING"
    :handler 'attempt/inst-sent}
   {:node-type "Attempt" :from "ATTEMPT_INST_WAITING" :on "InstPaymentAccepted" :to "ATTEMPT_SUCCEEDED"
    :handler 'attempt/succeeded
    :emit ["AttemptSucceeded"]}
   {:node-type "Attempt" :from "ATTEMPT_INST_WAITING" :on "InstPaymentRejected" :to "ATTEMPT_REVERSING"
    :handler 'attempt/reverse
    :effects ["account.reverse"] :await ["DebitReversed"]}
   ;; SCT: synchronous submission.
   {:node-type "Attempt" :from "ATTEMPT_DEBITED" :on "AttemptSubmitSct" :to "ATTEMPT_SCT_SUBMITTING"
    :handler 'attempt/submit-sct
    :effects ["rail.sct.submit"] :await ["SctPaymentAccepted"]}
   {:node-type "Attempt" :from "ATTEMPT_SCT_SUBMITTING" :on "SctPaymentAccepted" :to "ATTEMPT_SUCCEEDED"
    :handler 'attempt/succeeded
    :emit ["AttemptSucceeded"]}
   {:node-type "Attempt" :from "ATTEMPT_SCT_SUBMITTING" :on "SctPaymentRejected" :to "ATTEMPT_REVERSING"
    :handler 'attempt/reverse
    :effects ["account.reverse"] :await ["DebitReversed"]}
   ;; The reversal restores the account; a reversal that fails is recorded for
   ;; reconciliation out of band -- the attempt is over either way.
   {:node-type "Attempt" :from "ATTEMPT_REVERSING" :on "DebitReversed" :to "ATTEMPT_FAILED"
    :handler 'attempt/failed
    :emit ["AttemptFailed"]}
   {:node-type "Attempt" :from "ATTEMPT_REVERSING" :on "DebitReversalFailed" :to "ATTEMPT_FAILED"
    :handler 'attempt/failed-unreversed
    :emit ["AttemptFailed"]}])

(def routing
  [;; Transaction -> Batch
   {:event "TransactionReady" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "TransactionPaid" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "TransactionFailedSettled" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   ;; Attempt -> Transaction
   {:event "AttemptSucceeded" :from-node-type "Attempt" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   {:event "AttemptFailed" :from-node-type "Attempt" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   ;; Batch -> File
   {:event "BatchSettled" :from-node-type "Batch" :to-node-type "File"
    :scope :upward :on-unsatisfied :ignore}])

(def chain-views
  {"PaymentChain"
   {:node-type "Transaction"
    ;; A composite state names all of its sub-states here, as everywhere.
    :steps [{:name "Validate"
             :active-states ["TX_NEW" "TX_VALIDATING"]
             :complete-states ["TX_VALIDATED" "TX_SCREENING" "TX_SCREENED" "TX_PAYING" "TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}
            {:name "Screen"
             :active-states ["TX_SCREENING"]
             :complete-states ["TX_SCREENED" "TX_PAYING" "TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}
            {:name "Pay"
             :active-states ["TX_PAYING"]
             :complete-states ["TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}]}

   "BatchChain"
   {:node-type "Batch"
    :steps [{:name "Validate"
             :active-states ["BATCH_NEW" "BATCH_VALIDATING"]
             :complete-states ["BATCH_PROCESSING" "BATCH_COMPLETED"]
             :failed-states ["BATCH_REJECTED"]}
            {:name "Prepare"
             :active-states ["BATCH_PREPARING"]
             :complete-states ["BATCH_PAYING" "BATCH_COMPLETED"]
             :progress-counters [:tx-ready :tx-failed]}
            {:name "Pay"
             :active-states ["BATCH_PAYING"]
             :complete-states ["BATCH_COMPLETED"]
             :progress-counters [:tx-paid :tx-failed]}]}})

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
