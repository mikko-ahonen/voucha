(ns voucha.example.batch
  "Reference application on the payment-engine profile (design 67).

  This proves the profile, not a hard-coded kernel. Every rule these handlers
  rely on -- that a transaction pays only under an actively-paying batch, that a
  rail attempt runs only under a payment attempting that rail, that a file
  finalizes only when every batch is terminal -- lives in the artifact.

  Handlers are deterministic: they read `ctx` and the event, and return a plan.
  They never call a database, a clock, or a payment rail. Anything from the
  outside world arrives as an event payload; anything sent to it is an effect the
  plan declares and a dispatcher runs after commit."
  (:require [voucha.plan :as plan]
            [voucha.profiles.file-batch-transaction :as fbt]))

(def ^:private max-retries 3)

(defn- node-id [ctx] (get-in ctx [:node :node-id]))
(defn- data [ctx] (get-in ctx [:node :local-data]))
(defn- payload [ev k] (get-in ev [:payload k]))
(defn- retries [ctx k] (get (data ctx) k 0))

(defn- command-each
  "Fan a downward command out to every existing child id in `ids` (design 31)."
  ([p ids event-type] (command-each p ids event-type (constantly {})))
  ([p ids event-type payload-fn]
   (reduce (fn [p id] (plan/emit-to p id event-type (payload-fn id))) p ids)))

(defn- create-and-command
  "Create a child per spec and command it into its first phase. `id-fn` names the
  child from its spec; `payload-fn` builds the command payload."
  [p specs node-type event-type id-fn payload-fn]
  (reduce (fn [p spec]
            (let [id (id-fn spec)]
              (-> p (plan/child id node-type) (plan/emit-to id event-type (payload-fn spec)))))
          p specs))

;; ============================== File =================================

(defn file-received
  "The inbound file is written to a receive file before anything is processed.
  The batch/transaction structure travels on the event payload."
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "WRITING_RECEIVE_FILE")
      (plan/patch (list 'assoc-in [:batches] (payload ev :batches)))
      (plan/store "file.writeReceive" {:name (payload ev :name)
                                       :batch-count (count (payload ev :batches))})
      (plan/await* "ReceiveFileWritten")))

(defn file-start-batches
  "Create one Batch child per batch in the file and set each one going. A file
  with no batches has nothing to wait for, so it moves itself on."
  [ctx _ev]
  (let [batches (:batches (data ctx))]
    (cond-> (-> (plan/plan)
                (plan/state "PROCESSING_BATCHES")
                (plan/patch (list 'assoc-in [:children] (mapv :batch-id batches)))
                (create-and-command batches "Batch" "BatchStartCommanded"
                                    :batch-id (fn [b] {:transactions (:transactions b)})))
      (empty? batches) (plan/emit-to (node-id ctx) "FileNoPendingWork"))))

(defn file-write-result
  "Every batch is terminal (the artifact's aggregate rule holds). Write the result
  file summarising the outcome."
  [ctx _ev]
  (let [{:keys [counters]} (data ctx)]
    (-> (plan/plan)
        (plan/state "WRITING_RESULT_FILE")
        (plan/store "file.writeResult" {:completed (get counters :batches-completed 0)
                                        :failed (get counters :batches-failed 0)})
        (plan/await* "ResultFileWritten"))))

(defn file-complete [_ctx _ev] (-> (plan/plan) (plan/state "FILE_COMPLETED")))

(defn file-fail
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "FILE_PERMANENT_FAILURE")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) "file I/O failed")))))

;; ============================== Batch ================================

(defn batch-provision
  "Reserve funds for the whole batch before paying any transaction. A DECLINED
  decision comes back as this effect's failure."
  [_ctx ev]
  (let [txns (payload ev :transactions)]
    (-> (plan/plan)
        (plan/state "BATCH_PROVISIONING")
        (plan/patch (list 'assoc-in [:transactions] txns))
        (plan/call "provision.reserve" {:amount (reduce + 0 (map :amount txns))
                                        :count (count txns)})
        (plan/await* "BatchProvisioned"))))

(defn batch-prepare
  "Funding approved: create a Transaction child per record and start each. An
  empty batch has nothing to wait for, so it moves itself on."
  [ctx _ev]
  (let [txns (:transactions (data ctx))]
    (cond-> (-> (plan/plan)
                (plan/state "BATCH_PREPARING")
                (plan/patch (list 'assoc-in [:children] (mapv :tx-id txns)))
                (create-and-command txns "Transaction" "TransactionStartCommanded"
                                    :tx-id identity))
      (empty? txns) (plan/emit-to (node-id ctx) "BatchNoPendingWork"))))

(defn batch-declined
  [_ctx _ev]
  (-> (plan/plan) (plan/state "BATCH_COMPLETED")
      (plan/patch (list 'assoc-in [:outcome] "declined"))
      (plan/emit "BatchSettled")))

(defn batch-start-paying
  "Every transaction is screened or has failed: command the survivors to pay. If
  none survived, no payment will ever settle, so the batch moves itself on --
  the kernel's `tx-ready` counter says how many are waiting to pay."
  [ctx _ev]
  (cond-> (-> (plan/plan)
              (plan/state "BATCH_PAYING")
              (command-each (:children (data ctx)) "TransactionPayCommanded"))
    (zero? (get-in (data ctx) [:counters :tx-ready] 0))
    (plan/emit-to (node-id ctx) "BatchNoPendingWork")))

(defn batch-release-and-credit
  "Every transaction is settled: release the reservation and credit. Re-entered
  on retry, where `:release-retries` has already advanced the cycle."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "BATCH_RELEASE_AND_CREDIT")
      (plan/call "provision.releaseAndCredit" {:attempt (retries ctx :release-retries)})
      (plan/await* "BatchReleaseCredited")))

(defn batch-completed
  [ctx _ev]
  (let [{:keys [counters]} (data ctx)]
    (-> (plan/plan) (plan/state "BATCH_COMPLETED")
        (plan/patch (list 'assoc-in [:paid] (get counters :tx-paid 0))
                    (list 'assoc-in [:failed] (get counters :tx-failed 0)))
        (plan/emit "BatchSettled"))))

(defn batch-release-decide
  "Release-and-credit failed transiently: wait and retry, up to a bound."
  [ctx _ev]
  (let [n (retries ctx :release-retries)]
    (if (< n max-retries)
      (-> (plan/plan) (plan/state "BATCH_RELEASE_RETRY_WAIT")
          (plan/patch (list 'inc-in [:release-retries] 1))
          (plan/emit-to (node-id ctx) "BatchReleaseRetry"))
      (-> (plan/plan) (plan/state "BATCH_RELEASE_RETRY_WAIT")
          (plan/emit-to (node-id ctx) "BatchReleaseGaveUp")))))

(defn batch-fail
  [_ctx _ev]
  (-> (plan/plan) (plan/state "BATCH_PERMANENT_FAILURE")
      (plan/patch (list 'assoc-in [:error] "release-and-credit exhausted its retries"))
      (plan/emit "BatchSettled")))

;; ========================== Transaction ==============================

(defn tx-start-validation
  "Validate deterministically from the record: a non-positive amount is invalid.
  The command was addressed to this node, so `:target-node-id` is its own id."
  [ctx ev]
  (let [amount (payload ev :amount)
        ptype (payload ev :payment-type)]
    (-> (plan/plan)
        (plan/state "TX_VALIDATING")
        (plan/patch (list 'assoc-in [:amount] amount)
                    (list 'assoc-in [:payment-type] ptype))
        (plan/emit-to (node-id ctx)
                      (if (and (number? amount) (pos? amount))
                        "TransactionValidated"
                        "TransactionValidationFailed")))))

(defn tx-validated
  [ctx _ev]
  (-> (plan/plan) (plan/state "TX_VALIDATED")
      (plan/emit-to (node-id ctx) "TransactionFcmStart")))

(defn tx-start-fcm
  "Screen the transaction for financial crime. Synchronous external check."
  [ctx _ev]
  (-> (plan/plan) (plan/state "TX_FCM")
      (plan/call "fcm.screen" {:tx-id (node-id ctx) :amount (:amount (data ctx))
                               :attempt (retries ctx :fcm-retries)})
      (plan/await* "TransactionFcmCleared")))

(defn tx-fcm-cleared
  [_ctx _ev]
  (-> (plan/plan) (plan/state "TX_FCM_COMPLETE") (plan/emit "TransactionReady")))

(defn tx-fcm-decide
  "A transient FCM error retries; a persistent one fails the transaction."
  [ctx _ev]
  (let [n (retries ctx :fcm-retries)]
    (if (< n max-retries)
      (-> (plan/plan) (plan/state "TX_FCM_RETRY_WAIT")
          (plan/patch (list 'inc-in [:fcm-retries] 1))
          (plan/emit-to (node-id ctx) "TransactionFcmRetry"))
      (-> (plan/plan) (plan/state "TX_FCM_RETRY_WAIT")
          (plan/emit-to (node-id ctx) "TransactionFcmGaveUp")))))

(defn tx-start-paying
  "Create the Payment child and start it. Payment happens one level down."
  [ctx _ev]
  (let [pid (str (node-id ctx) "-P")]
    (-> (plan/plan) (plan/state "TX_PAYING")
        (plan/child pid "Payment")
        (plan/emit-to pid "PaymentStartCommanded"
                      {:payment-type (:payment-type (data ctx)) :amount (:amount (data ctx))}))))

(defn tx-paid [_ctx _ev]
  (-> (plan/plan) (plan/state "TX_COMPLETED") (plan/emit "TransactionPaid")))

(defn tx-payment-failed [_ctx _ev]
  (-> (plan/plan) (plan/state "TX_FAILED") (plan/emit "TransactionFailedSettled")))

(defn tx-fail
  [_ctx ev]
  (-> (plan/plan) (plan/state "TX_FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :reason) "validation/screening failed")))
      (plan/emit "TransactionFailedSettled")))

;; ============================ Payment ================================

(defn payment-reserve
  "Reserve liquidity for this payment. Re-entered on retry, where the payment's
  data is already local."
  [ctx ev]
  (cond-> (-> (plan/plan) (plan/state "PAYMENT_RESERVING")
              (plan/call "liquidity.reserve" {:amount (or (:amount (data ctx)) (payload ev :amount))
                                              :attempt (retries ctx :attempts)})
              (plan/await* "LiquidityReserved"))
    (payload ev :payment-type)
    (plan/patch (list 'assoc-in [:payment-type] (payload ev :payment-type))
                (list 'assoc-in [:amount] (payload ev :amount)))))

(defn payment-reserved
  "Reservation held: route to the rail the record asked for."
  [ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_RESERVED")
      (plan/emit-to (node-id ctx)
                    (if (= "SML" (:payment-type (data ctx))) "PaymentAttemptSml" "PaymentAttemptIp"))))

(defn payment-attempt-ip
  [ctx _ev]
  (let [n (retries ctx :attempts)
        aid (str (node-id ctx) "-A" n)]
    (-> (plan/plan) (plan/state "PAYMENT_ATTEMPTING_IP")
        (plan/child aid "Attempt")
        (plan/emit-to aid "IpAttemptCommanded" {:amount (:amount (data ctx))}))))

(defn payment-attempt-sml
  [ctx _ev]
  (let [n (retries ctx :attempts)
        aid (str (node-id ctx) "-A" n)]
    (-> (plan/plan) (plan/state "PAYMENT_ATTEMPTING_SML")
        (plan/child aid "Attempt")
        (plan/emit-to aid "SmlAttemptCommanded" {:amount (:amount (data ctx))}))))

(defn payment-release
  "Release this cycle's reservation: the same `:attempt` the reserve carried."
  [ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_RELEASING")
      (plan/call "liquidity.release" {:attempt (retries ctx :attempts)})
      (plan/await* "LiquidityReleased")))

(defn payment-release-if-reserved
  [ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_RELEASING_IF_RESERVED")
      (plan/call "liquidity.release" {:attempt (retries ctx :attempts)})
      (plan/await* "LiquidityReleased")))

(defn payment-completed [_ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_COMPLETED") (plan/emit "PaymentSettled")))

(defn payment-completed-unreleased [_ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_COMPLETED")
      (plan/patch (list 'assoc-in [:hold-unreleased] true))
      (plan/emit "PaymentSettled")))

(defn payment-decide-retry
  "A reserve or attempt failure retries the whole payment, up to a bound, then
  gives up permanently."
  [ctx _ev]
  (let [n (retries ctx :attempts)]
    (if (< n max-retries)
      (-> (plan/plan) (plan/state "PAYMENT_RETRY_WAIT")
          (plan/patch (list 'inc-in [:attempts] 1))
          (plan/emit-to (node-id ctx) "PaymentRetry"))
      (-> (plan/plan) (plan/state "PAYMENT_RETRY_WAIT")
          (plan/emit-to (node-id ctx) "PaymentGaveUp")))))

(defn payment-fail [_ctx _ev]
  (-> (plan/plan) (plan/state "PAYMENT_PERMANENT_FAILURE") (plan/emit "PaymentFailedSettled")))

;; ============================ Attempt ================================

(defn attempt-ip-send
  [ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_IP_SENDING")
      (plan/call "rail.ip.send" {:amount (payload ev :amount) :attempt (node-id ctx)})
      (plan/await* "IpPaymentSent")))

(defn attempt-ip-sent [_ctx _ev] (-> (plan/plan) (plan/state "ATTEMPT_IP_WAITING")))

(defn attempt-sml-debit
  [ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_SML_DEBITING")
      (plan/call "rail.sml.debit" {:amount (payload ev :amount) :attempt (node-id ctx)})
      (plan/await* "SmlDebitSucceeded")))

(defn attempt-succeeded [_ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_SUCCEEDED")
      (plan/patch (list 'assoc-in [:rail-ref] (payload ev :rail-ref)))
      (plan/emit "AttemptSucceeded")))

(defn attempt-failed [_ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) "rail rejected the payment")))
      (plan/emit "AttemptFailed")))

;; ============================ registry ===============================

(def handlers
  {'file/received file-received
   'file/start-batches file-start-batches
   'file/write-result file-write-result
   'file/complete file-complete
   'file/fail file-fail

   'batch/provision batch-provision
   'batch/prepare batch-prepare
   'batch/declined batch-declined
   'batch/start-paying batch-start-paying
   'batch/release-and-credit batch-release-and-credit
   'batch/completed batch-completed
   'batch/release-decide batch-release-decide
   'batch/fail batch-fail

   'tx/start-validation tx-start-validation
   'tx/validated tx-validated
   'tx/start-fcm tx-start-fcm
   'tx/fcm-cleared tx-fcm-cleared
   'tx/fcm-decide tx-fcm-decide
   'tx/start-paying tx-start-paying
   'tx/paid tx-paid
   'tx/payment-failed tx-payment-failed
   'tx/fail tx-fail

   'payment/reserve payment-reserve
   'payment/reserved payment-reserved
   'payment/attempt-ip payment-attempt-ip
   'payment/attempt-sml payment-attempt-sml
   'payment/release payment-release
   'payment/release-if-reserved payment-release-if-reserved
   'payment/completed payment-completed
   'payment/completed-unreleased payment-completed-unreleased
   'payment/decide-retry payment-decide-retry
   'payment/fail payment-fail

   'attempt/ip-send attempt-ip-send
   'attempt/ip-sent attempt-ip-sent
   'attempt/sml-debit attempt-sml-debit
   'attempt/succeeded attempt-succeeded
   'attempt/failed attempt-failed})

(def app
  "A definition, the handlers implementing its transitions, and (empty) adapter
  maps -- `txsm dev` fakes every effect the profile declares, which is what makes
  the reference application runnable without a payment rail."
  {:definition fbt/definition
   :handlers handlers
   :effect-adapters {}
   :store-adapters {}})
