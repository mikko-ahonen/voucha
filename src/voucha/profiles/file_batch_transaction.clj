(ns voucha.profiles.file-batch-transaction
  "A comprehensive payment-engine process profile (design 11), modelled after a
  reference payment engine:

      File -> Batch -> Transaction -> Payment -> Attempt

  A File of Batches of Transactions is written to a receive file, then each Batch
  is funded (bulk provisioning), its Transactions validated and screened for
  financial crime (FCM), and each Transaction paid through a Payment. A Payment
  reserves liquidity and then attempts one of two rails:

    * IP  -- an instant-payment rail: an asynchronous send, then an out-of-band
             response that arrives later as a callback (a queued effect whose
             outcome is delivered on a separate channel).
    * SML -- a settlement rail: a synchronous debit that succeeds or fails in one
             round trip.

  Reserved liquidity is released as a compensating step (idempotent, so it is
  safe on the retry and the release-if-reserved paths). At the Batch level a bulk
  provisioner reserves funds up front and performs a release-and-credit afterward.
  Both rail effects use the :query uncertainty policy (design 29): a payment whose
  outcome is unknown is resolved by asking the rail, never by resending it.

  This is a profile, not kernel logic. Nothing in the kernel knows what a rail is;
  it reads these node types, states, effects, counters and constraints out of a
  compiled artifact (design 12).

  Orchestration idioms:

    * A parent that creates children records their ids in `:children`, so it can
      fan a downward command out to each (`command-children` in the handlers).
    * A child bubbles a single settle event upward per milestone (design 31); the
      parent aggregates with a counter and `:on-unsatisfied :ignore`, so a
      not-yet-complete parent simply waits rather than rejecting.
    * A worker-owned step is an effect: its completion or failure event drives the
      next transition. A PE-owned step is an internal self-emit or an aggregate.

  Simplification vs. the reference engine: the File- and Batch-level validation
  and FCM *phases* are expressed as autonomous child flow plus parent aggregation
  rather than strict lockstep phase choreography, which keeps the orchestration
  legible while preserving the five-level hierarchy, the dual rails, liquidity and
  provisioning compensation, and bounded retry."
  (:require [voucha.profile :as profile]))

(def profile-name "file-batch-transaction")
(def profile-version "v2")

(def events
  #{;; --- File ----------------------------------------------------------------
    "FileReceived" "ReceiveFileWritten" "ReceiveFileWriteFailed"
    "BatchSettled" "FileNoPendingWork" "ResultFileWritten" "ResultFileWriteFailed"
    ;; --- Batch ---------------------------------------------------------------
    "BatchStartCommanded" "BatchProvisioned" "BatchProvisionDeclined"
    "TransactionReady" "TransactionPaid" "TransactionFailedSettled" "BatchNoPendingWork"
    "BatchReleaseCredited" "BatchReleaseCreditFailed" "BatchReleaseRetry" "BatchReleaseGaveUp"
    ;; --- Transaction ---------------------------------------------------------
    "TransactionStartCommanded" "TransactionValidated" "TransactionValidationFailed"
    "TransactionFcmStart" "TransactionFcmCleared" "TransactionFcmFailed"
    "TransactionFcmRetry" "TransactionFcmGaveUp"
    "TransactionPayCommanded" "PaymentSettled" "PaymentFailedSettled"
    ;; --- Payment -------------------------------------------------------------
    "PaymentStartCommanded" "LiquidityReserved" "LiquidityReserveFailed"
    "PaymentAttemptIp" "PaymentAttemptSml"
    "AttemptSucceeded" "AttemptFailed"
    "LiquidityReleased" "LiquidityReleaseFailed"
    "PaymentRetry" "PaymentGaveUp"
    ;; --- Attempt -------------------------------------------------------------
    "IpAttemptCommanded" "SmlAttemptCommanded"
    "IpPaymentSent" "IpPaymentResponseReceived" "IpPaymentFailed"
    "SmlDebitSucceeded" "SmlDebitFailed"})

(def effects
  {;; --- Batch-level financial provisioning ---------------------------------
   ;; Reserve funds for the whole batch before any transaction is paid. A DECLINED
   ;; funding decision arrives as this effect's *failure* -- a business outcome,
   ;; not a runtime error -- and closes the batch without paying.
   "provision.reserve"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "BatchProvisioned"
    :failure-event "BatchProvisionDeclined"}

   ;; Post-payment: release the batch reservation and credit the beneficiary.
   ;; Idempotent, so a transient failure is safe to retry (design 25). The retry
   ;; is a new cycle, so `:attempt` is part of the key: the same node re-issuing
   ;; the effect must get a new intent, not the old failed one.
   "provision.releaseAndCredit"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id :attempt] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "BatchReleaseCredited"
    :failure-event "BatchReleaseCreditFailed"}

   ;; --- Financial-crime screening (FCM), per transaction -------------------
   "fcm.screen"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id :attempt] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "TransactionFcmCleared"
    :failure-event "TransactionFcmFailed"}

   ;; --- Liquidity reservation / release (per payment) ----------------------
   ;; Reserve and release are re-issued per retry cycle of the payment, so each
   ;; cycle's pair is keyed by `:attempt`.
   "liquidity.reserve"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id :attempt] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "LiquidityReserved"
    :failure-event "LiquidityReserveFailed"}

   ;; The compensating release. Safe to repeat and safe to call even when nothing
   ;; was reserved -- the release-if-reserved path relies on that idempotence.
   "liquidity.release"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id :attempt] :correlation-key :node-id
    :uncertainty-policy :retry-safe
    :completion-event "LiquidityReleased"
    :failure-event "LiquidityReleaseFailed"}

   ;; --- Payment rails ------------------------------------------------------
   ;; IP: asynchronous. The send leaves and the outcome returns later as a
   ;; callback correlated by the attempt's key. An uncertain send is resolved by
   ;; asking the rail, never by resending a payment (design 29).
   "rail.ip.send"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :query :status-query "rail.ip.status"
    :dispatch-event "IpPaymentSent"
    :completion-event "IpPaymentResponseReceived"
    :failure-event "IpPaymentFailed"}

   ;; SML: synchronous debit. One round trip yields success or failure; an
   ;; uncertain outcome is resolved by querying, because a blind resend would
   ;; double-debit.
   "rail.sml.debit"
   {:version "v1" :kind :external
    :idempotency-key [:tree-id :node-id] :correlation-key :node-id
    :uncertainty-policy :query :status-query "rail.sml.status"
    :completion-event "SmlDebitSucceeded"
    :failure-event "SmlDebitFailed"}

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
;; may run only while its payment is attempting the matching rail -- the
;; constraints that stop a late callback from moving a node under a finished
;; parent (design 16).
(def ^:private under-paying-batch {:constraint :parent-state :allowed ["BATCH_PAYING"]})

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
               :batches-failed    {:child-type "Batch" :when-child-enters ["BATCH_PERMANENT_FAILURE"]}}
    :child-states-allowed {"FILE_COMPLETED" {"Batch" ["BATCH_COMPLETED" "BATCH_PERMANENT_FAILURE"]}}}

   "Batch"
   {:may-contain ["Transaction"]
    :initial-state "BATCH_NEW"
    :states ["BATCH_NEW" "BATCH_PROVISIONING" "BATCH_PREPARING" "BATCH_PAYING"
             "BATCH_RELEASE_AND_CREDIT" "BATCH_RELEASE_RETRY_WAIT"
             "BATCH_COMPLETED" "BATCH_PERMANENT_FAILURE"]
    :terminal-states ["BATCH_COMPLETED" "BATCH_PERMANENT_FAILURE"]
    :failure-state "BATCH_PERMANENT_FAILURE"
    :may-emit-effects ["provision.reserve" "provision.releaseAndCredit"]
    :counters {:tx-ready  {:child-type "Transaction" :when-child-enters ["TX_FCM_COMPLETE"]}
               :tx-paid   {:child-type "Transaction" :when-child-enters ["TX_COMPLETED"]}
               :tx-failed {:child-type "Transaction" :when-child-enters ["TX_FAILED"]}}
    :child-states-allowed {"BATCH_COMPLETED"         {"Transaction" ["TX_COMPLETED" "TX_FAILED"]}
                           "BATCH_PERMANENT_FAILURE" {"Transaction" ["TX_COMPLETED" "TX_FAILED"]}}}

   "Transaction"
   {:may-contain ["Payment"]
    :initial-state "TX_NEW"
    :states ["TX_NEW" "TX_VALIDATING" "TX_VALIDATED"
             "TX_FCM" "TX_FCM_RETRY_WAIT" "TX_FCM_COMPLETE"
             "TX_PAYING" "TX_COMPLETED" "TX_FAILED"]
    :terminal-states ["TX_COMPLETED" "TX_FAILED"]
    :failure-state "TX_FAILED"
    :may-emit-effects ["fcm.screen"]
    :child-states-allowed {"TX_COMPLETED" {"Payment" ["PAYMENT_COMPLETED" "PAYMENT_PERMANENT_FAILURE"]}
                           "TX_FAILED"    {"Payment" ["PAYMENT_COMPLETED" "PAYMENT_PERMANENT_FAILURE"]}}}

   "Payment"
   {:may-contain ["Attempt"]
    :initial-state "PAYMENT_NEW"
    :states ["PAYMENT_NEW" "PAYMENT_RESERVING" "PAYMENT_RESERVED"
             "PAYMENT_ATTEMPTING_IP" "PAYMENT_ATTEMPTING_SML"
             "PAYMENT_RELEASING" "PAYMENT_RELEASING_IF_RESERVED" "PAYMENT_RETRY_WAIT"
             "PAYMENT_COMPLETED" "PAYMENT_PERMANENT_FAILURE"]
    :terminal-states ["PAYMENT_COMPLETED" "PAYMENT_PERMANENT_FAILURE"]
    :failure-state "PAYMENT_PERMANENT_FAILURE"
    :may-emit-effects ["liquidity.reserve" "liquidity.release"]
    :child-states-allowed {"PAYMENT_COMPLETED"         {"Attempt" ["ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]}
                           "PAYMENT_PERMANENT_FAILURE" {"Attempt" ["ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]}}}

   "Attempt"
   {:may-contain []
    :may-emit-effects ["rail.ip.send" "rail.sml.debit"]
    :initial-state "ATTEMPT_NEW"
    :states ["ATTEMPT_NEW" "ATTEMPT_IP_SENDING" "ATTEMPT_IP_WAITING"
             "ATTEMPT_SML_DEBITING" "ATTEMPT_SUCCEEDED" "ATTEMPT_FAILED"]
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
   ;; Aggregate: every batch has completed or permanently failed.
   {:node-type "File" :from "PROCESSING_BATCHES" :on "BatchSettled" :to "WRITING_RESULT_FILE"
    :handler 'file/write-result
    :effects ["file.writeResult"] :await ["ResultFileWritten"]
    :requires [{:constraint :counters-cover-children :counters [:batches-completed :batches-failed]}]}
   ;; A file with no batches has nothing to wait for: the aggregate above would be
   ;; vacuously satisfied by an event that never comes (found by the simulator, D16).
   {:node-type "File" :from "PROCESSING_BATCHES" :on "FileNoPendingWork" :to "WRITING_RESULT_FILE"
    :handler 'file/write-result
    :effects ["file.writeResult"] :await ["ResultFileWritten"]}
   {:node-type "File" :from "WRITING_RESULT_FILE" :on "ResultFileWritten" :to "FILE_COMPLETED"
    :handler 'file/complete}
   {:node-type "File" :from "WRITING_RESULT_FILE" :on "ResultFileWriteFailed" :to "FILE_PERMANENT_FAILURE"
    :handler 'file/fail}

   ;; ============================ Batch =================================
   ;; Provision first: the funding decision gates whether the batch pays at all.
   {:node-type "Batch" :from "BATCH_NEW" :on "BatchStartCommanded" :to "BATCH_PROVISIONING"
    :handler 'batch/provision
    :effects ["provision.reserve"] :await ["BatchProvisioned"]
    :requires [{:constraint :ancestor-state :node-type "File" :forbidden ["FILE_PERMANENT_FAILURE"]}]}
   {:node-type "Batch" :from "BATCH_PROVISIONING" :on "BatchProvisioned" :to "BATCH_PREPARING"
    :handler 'batch/prepare}
   {:node-type "Batch" :from "BATCH_PROVISIONING" :on "BatchProvisionDeclined" :to "BATCH_COMPLETED"
    :handler 'batch/declined
    :emit ["BatchSettled"]}
   ;; Aggregate: every transaction is screened (ready) or has failed.
   {:node-type "Batch" :from "BATCH_PREPARING" :on "TransactionReady" :to "BATCH_PAYING"
    :handler 'batch/start-paying
    :requires [{:constraint :counters-cover-children :counters [:tx-ready :tx-failed]}]}
   {:node-type "Batch" :from "BATCH_PREPARING" :on "TransactionFailedSettled" :to "BATCH_PAYING"
    :handler 'batch/start-paying
    :requires [{:constraint :counters-cover-children :counters [:tx-ready :tx-failed]}]}
   ;; Aggregate: every transaction is paid or failed -> release funds and credit.
   {:node-type "Batch" :from "BATCH_PAYING" :on "TransactionPaid" :to "BATCH_RELEASE_AND_CREDIT"
    :handler 'batch/release-and-credit
    :effects ["provision.releaseAndCredit"] :await ["BatchReleaseCredited"]
    :requires [{:constraint :counters-cover-children :counters [:tx-paid :tx-failed]}]}
   {:node-type "Batch" :from "BATCH_PAYING" :on "TransactionFailedSettled" :to "BATCH_RELEASE_AND_CREDIT"
    :handler 'batch/release-and-credit
    :effects ["provision.releaseAndCredit"] :await ["BatchReleaseCredited"]
    :requires [{:constraint :counters-cover-children :counters [:tx-paid :tx-failed]}]}
   ;; Nothing left to pay -- an empty batch, or every transaction already settled
   ;; before the paying phase -- so no bubble will ever arrive: the batch moves
   ;; itself (found by the simulator, D16: a dead tree with every invariant intact).
   {:node-type "Batch" :from "BATCH_PREPARING" :on "BatchNoPendingWork" :to "BATCH_RELEASE_AND_CREDIT"
    :handler 'batch/release-and-credit
    :effects ["provision.releaseAndCredit"] :await ["BatchReleaseCredited"]}
   {:node-type "Batch" :from "BATCH_PAYING" :on "BatchNoPendingWork" :to "BATCH_RELEASE_AND_CREDIT"
    :handler 'batch/release-and-credit
    :effects ["provision.releaseAndCredit"] :await ["BatchReleaseCredited"]}
   {:node-type "Batch" :from "BATCH_RELEASE_AND_CREDIT" :on "BatchReleaseCredited" :to "BATCH_COMPLETED"
    :handler 'batch/completed
    :emit ["BatchSettled"]}
   {:node-type "Batch" :from "BATCH_RELEASE_AND_CREDIT" :on "BatchReleaseCreditFailed" :to "BATCH_RELEASE_RETRY_WAIT"
    :handler 'batch/release-decide
    :emit ["BatchReleaseRetry" "BatchReleaseGaveUp"]}
   {:node-type "Batch" :from "BATCH_RELEASE_RETRY_WAIT" :on "BatchReleaseRetry" :to "BATCH_RELEASE_AND_CREDIT"
    :handler 'batch/release-and-credit
    :effects ["provision.releaseAndCredit"] :await ["BatchReleaseCredited"]}
   {:node-type "Batch" :from "BATCH_RELEASE_RETRY_WAIT" :on "BatchReleaseGaveUp" :to "BATCH_PERMANENT_FAILURE"
    :handler 'batch/fail
    :emit ["BatchSettled"]}

   ;; ========================= Transaction =============================
   {:node-type "Transaction" :from "TX_NEW" :on "TransactionStartCommanded" :to "TX_VALIDATING"
    :handler 'tx/start-validation
    :emit ["TransactionValidated" "TransactionValidationFailed"]}
   {:node-type "Transaction" :from "TX_VALIDATING" :on "TransactionValidated" :to "TX_VALIDATED"
    :handler 'tx/validated
    :emit ["TransactionFcmStart"]}
   {:node-type "Transaction" :from "TX_VALIDATING" :on "TransactionValidationFailed" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}
   {:node-type "Transaction" :from "TX_VALIDATED" :on "TransactionFcmStart" :to "TX_FCM"
    :handler 'tx/start-fcm
    :effects ["fcm.screen"] :await ["TransactionFcmCleared"]}
   {:node-type "Transaction" :from "TX_FCM" :on "TransactionFcmCleared" :to "TX_FCM_COMPLETE"
    :handler 'tx/fcm-cleared
    :emit ["TransactionReady"]}
   {:node-type "Transaction" :from "TX_FCM" :on "TransactionFcmFailed" :to "TX_FCM_RETRY_WAIT"
    :handler 'tx/fcm-decide
    :emit ["TransactionFcmRetry" "TransactionFcmGaveUp"]}
   {:node-type "Transaction" :from "TX_FCM_RETRY_WAIT" :on "TransactionFcmRetry" :to "TX_FCM"
    :handler 'tx/start-fcm
    :effects ["fcm.screen"] :await ["TransactionFcmCleared"]}
   {:node-type "Transaction" :from "TX_FCM_RETRY_WAIT" :on "TransactionFcmGaveUp" :to "TX_FAILED"
    :handler 'tx/fail
    :emit ["TransactionFailedSettled"]}
   {:node-type "Transaction" :from "TX_FCM_COMPLETE" :on "TransactionPayCommanded" :to "TX_PAYING"
    :handler 'tx/start-paying
    :requires [under-paying-batch]}
   {:node-type "Transaction" :from "TX_PAYING" :on "PaymentSettled" :to "TX_COMPLETED"
    :handler 'tx/paid
    :emit ["TransactionPaid"]}
   {:node-type "Transaction" :from "TX_PAYING" :on "PaymentFailedSettled" :to "TX_FAILED"
    :handler 'tx/payment-failed
    :emit ["TransactionFailedSettled"]}

   ;; =========================== Payment ===============================
   {:node-type "Payment" :from "PAYMENT_NEW" :on "PaymentStartCommanded" :to "PAYMENT_RESERVING"
    :handler 'payment/reserve
    :effects ["liquidity.reserve"] :await ["LiquidityReserved"]}
   {:node-type "Payment" :from "PAYMENT_RESERVING" :on "LiquidityReserved" :to "PAYMENT_RESERVED"
    :handler 'payment/reserved
    :emit ["PaymentAttemptIp" "PaymentAttemptSml"]}
   {:node-type "Payment" :from "PAYMENT_RESERVING" :on "LiquidityReserveFailed" :to "PAYMENT_RETRY_WAIT"
    :handler 'payment/decide-retry
    :emit ["PaymentRetry" "PaymentGaveUp"]}
   {:node-type "Payment" :from "PAYMENT_RESERVED" :on "PaymentAttemptIp" :to "PAYMENT_ATTEMPTING_IP"
    :handler 'payment/attempt-ip}
   {:node-type "Payment" :from "PAYMENT_RESERVED" :on "PaymentAttemptSml" :to "PAYMENT_ATTEMPTING_SML"
    :handler 'payment/attempt-sml}
   ;; IP rail: a completed attempt completes the payment directly; a failed
   ;; attempt releases the reservation if it took.
   {:node-type "Payment" :from "PAYMENT_ATTEMPTING_IP" :on "AttemptSucceeded" :to "PAYMENT_COMPLETED"
    :handler 'payment/completed
    :emit ["PaymentSettled"]}
   {:node-type "Payment" :from "PAYMENT_ATTEMPTING_IP" :on "AttemptFailed" :to "PAYMENT_RELEASING_IF_RESERVED"
    :handler 'payment/release-if-reserved
    :effects ["liquidity.release"] :await ["LiquidityReleased"]}
   ;; SML rail: success releases the reservation before completing; failure
   ;; releases-if-reserved before deciding whether to retry.
   {:node-type "Payment" :from "PAYMENT_ATTEMPTING_SML" :on "AttemptSucceeded" :to "PAYMENT_RELEASING"
    :handler 'payment/release
    :effects ["liquidity.release"] :await ["LiquidityReleased"]}
   {:node-type "Payment" :from "PAYMENT_ATTEMPTING_SML" :on "AttemptFailed" :to "PAYMENT_RELEASING_IF_RESERVED"
    :handler 'payment/release-if-reserved
    :effects ["liquidity.release"] :await ["LiquidityReleased"]}
   {:node-type "Payment" :from "PAYMENT_RELEASING" :on "LiquidityReleased" :to "PAYMENT_COMPLETED"
    :handler 'payment/completed
    :emit ["PaymentSettled"]}
   ;; A release that fails on the success path is best-effort: complete anyway,
   ;; recording that the hold must be reconciled out of band.
   {:node-type "Payment" :from "PAYMENT_RELEASING" :on "LiquidityReleaseFailed" :to "PAYMENT_COMPLETED"
    :handler 'payment/completed-unreleased
    :emit ["PaymentSettled"]}
   {:node-type "Payment" :from "PAYMENT_RELEASING_IF_RESERVED" :on "LiquidityReleased" :to "PAYMENT_RETRY_WAIT"
    :handler 'payment/decide-retry
    :emit ["PaymentRetry" "PaymentGaveUp"]}
   {:node-type "Payment" :from "PAYMENT_RELEASING_IF_RESERVED" :on "LiquidityReleaseFailed" :to "PAYMENT_RETRY_WAIT"
    :handler 'payment/decide-retry
    :emit ["PaymentRetry" "PaymentGaveUp"]}
   {:node-type "Payment" :from "PAYMENT_RETRY_WAIT" :on "PaymentRetry" :to "PAYMENT_RESERVING"
    :handler 'payment/reserve
    :effects ["liquidity.reserve"] :await ["LiquidityReserved"]}
   {:node-type "Payment" :from "PAYMENT_RETRY_WAIT" :on "PaymentGaveUp" :to "PAYMENT_PERMANENT_FAILURE"
    :handler 'payment/fail
    :emit ["PaymentFailedSettled"]}

   ;; =========================== Attempt ===============================
   ;; IP rail: asynchronous send, then wait for the rail's response callback.
   {:node-type "Attempt" :from "ATTEMPT_NEW" :on "IpAttemptCommanded" :to "ATTEMPT_IP_SENDING"
    :handler 'attempt/ip-send
    :effects ["rail.ip.send"] :await ["IpPaymentSent"]
    :requires [{:constraint :parent-state :allowed ["PAYMENT_ATTEMPTING_IP"]}]}
   {:node-type "Attempt" :from "ATTEMPT_IP_SENDING" :on "IpPaymentSent" :to "ATTEMPT_IP_WAITING"
    :handler 'attempt/ip-sent}
   {:node-type "Attempt" :from "ATTEMPT_IP_WAITING" :on "IpPaymentResponseReceived" :to "ATTEMPT_SUCCEEDED"
    :handler 'attempt/succeeded
    :emit ["AttemptSucceeded"]}
   {:node-type "Attempt" :from "ATTEMPT_IP_WAITING" :on "IpPaymentFailed" :to "ATTEMPT_FAILED"
    :handler 'attempt/failed
    :emit ["AttemptFailed"]}
   ;; SML rail: synchronous debit.
   {:node-type "Attempt" :from "ATTEMPT_NEW" :on "SmlAttemptCommanded" :to "ATTEMPT_SML_DEBITING"
    :handler 'attempt/sml-debit
    :effects ["rail.sml.debit"] :await ["SmlDebitSucceeded"]
    :requires [{:constraint :parent-state :allowed ["PAYMENT_ATTEMPTING_SML"]}]}
   {:node-type "Attempt" :from "ATTEMPT_SML_DEBITING" :on "SmlDebitSucceeded" :to "ATTEMPT_SUCCEEDED"
    :handler 'attempt/succeeded
    :emit ["AttemptSucceeded"]}
   {:node-type "Attempt" :from "ATTEMPT_SML_DEBITING" :on "SmlDebitFailed" :to "ATTEMPT_FAILED"
    :handler 'attempt/failed
    :emit ["AttemptFailed"]}])

(def routing
  [;; Transaction -> Batch
   {:event "TransactionReady" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "TransactionPaid" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   {:event "TransactionFailedSettled" :from-node-type "Transaction" :to-node-type "Batch"
    :scope :upward :on-unsatisfied :ignore}
   ;; Payment -> Transaction
   {:event "PaymentSettled" :from-node-type "Payment" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   {:event "PaymentFailedSettled" :from-node-type "Payment" :to-node-type "Transaction"
    :scope :upward :on-unsatisfied :ignore}
   ;; Attempt -> Payment
   {:event "AttemptSucceeded" :from-node-type "Attempt" :to-node-type "Payment"
    :scope :upward :on-unsatisfied :ignore}
   {:event "AttemptFailed" :from-node-type "Attempt" :to-node-type "Payment"
    :scope :upward :on-unsatisfied :ignore}
   ;; Batch -> File
   {:event "BatchSettled" :from-node-type "Batch" :to-node-type "File"
    :scope :upward :on-unsatisfied :ignore}])

(def chain-views
  {"PaymentChain"
   {:node-type "Transaction"
    :steps [{:name "Validate"
             :active-states ["TX_NEW" "TX_VALIDATING"]
             :complete-states ["TX_VALIDATED" "TX_FCM" "TX_FCM_RETRY_WAIT" "TX_FCM_COMPLETE"
                               "TX_PAYING" "TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}
            {:name "Screen (FCM)"
             :active-states ["TX_FCM" "TX_FCM_RETRY_WAIT"]
             :complete-states ["TX_FCM_COMPLETE" "TX_PAYING" "TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}
            {:name "Pay"
             :active-states ["TX_PAYING"]
             :complete-states ["TX_COMPLETED"]
             :failed-states ["TX_FAILED"]}]}

   "BatchChain"
   {:node-type "Batch"
    :steps [{:name "Provision"
             :active-states ["BATCH_NEW" "BATCH_PROVISIONING"]
             :complete-states ["BATCH_PREPARING" "BATCH_PAYING" "BATCH_RELEASE_AND_CREDIT"
                               "BATCH_COMPLETED"]
             :failed-states ["BATCH_PERMANENT_FAILURE"]}
            {:name "Prepare"
             :active-states ["BATCH_PREPARING"]
             :complete-states ["BATCH_PAYING" "BATCH_RELEASE_AND_CREDIT" "BATCH_COMPLETED"]
             :progress-counters [:tx-ready :tx-failed]}
            {:name "Pay"
             :active-states ["BATCH_PAYING"]
             :complete-states ["BATCH_RELEASE_AND_CREDIT" "BATCH_COMPLETED"]
             :progress-counters [:tx-paid :tx-failed]}
            {:name "Release & credit"
             :active-states ["BATCH_RELEASE_AND_CREDIT" "BATCH_RELEASE_RETRY_WAIT"]
             :complete-states ["BATCH_COMPLETED"]
             :failed-states ["BATCH_PERMANENT_FAILURE"]}]}})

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
