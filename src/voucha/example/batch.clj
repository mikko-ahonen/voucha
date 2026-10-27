(ns voucha.example.batch
  "The SEPA instant payment example: the reference application (design 67).

  This proves the profile, not a hard-coded kernel. Every rule these handlers
  rely on -- that a transaction pays only under an actively-paying batch, that an
  attempt runs only under a paying transaction, that a file finalizes only when
  every batch is terminal -- lives in the artifact.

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
  "The inbound file is archived to a receive file before anything is processed.
  The batch/transaction structure travels on the event payload."
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "WRITING_RECEIVE_FILE")
      (plan/patch (list 'assoc-in [:batches] (payload ev :batches)))
      (plan/store "file.writeReceive" {:name (payload ev :name)
                                       :batch-count (count (payload ev :batches))})
      (plan/await* "ReceiveFileWritten")))

(defn file-start-batches
  "Create one Batch child per batch in the file and set each one going. Whether
  there is anything to wait for is the decision state's business, not this
  handler's."
  [ctx _ev]
  (let [batches (:batches (data ctx))]
    (-> (plan/plan)
        (plan/state "FILE_PROCESS_BATCHES")
        (plan/patch (list 'assoc-in [:children] (mapv :batch-id batches)))
        (create-and-command batches "Batch" "BatchStartCommanded"
                            :batch-id (fn [b] (select-keys b [:transactions :control-sum :count]))))))

(defn file-write-result
  "Every batch is terminal (the artifact's aggregate rule holds). Write the
  status report summarising the outcome."
  [ctx _ev]
  (let [{:keys [counters]} (data ctx)]
    (-> (plan/plan)
        (plan/state "FILE_BATCHES_PROCESSED")
        (plan/store "file.writeResult" {:completed (get counters :batches-completed 0)
                                        :rejected (get counters :batches-rejected 0)})
        (plan/await* "ResultFileWritten"))))

(defn file-complete [_ctx _ev] (-> (plan/plan) (plan/state "FILE_COMPLETED")))

(defn file-fail
  [_ctx ev]
  (-> (plan/plan)
      (plan/state "FILE_PERMANENT_FAILURE")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) "file I/O failed")))))

;; ============================== Batch ================================

(defn- control-sum-agrees?
  "The batch's declared control sum and transaction count, when present, must
  agree with its records. A batch that declares neither is taken at face value."
  [txns control-sum n]
  (and (or (nil? control-sum) (= control-sum (reduce + 0 (map :amount txns))))
       (or (nil? n) (= n (count txns)))))

(defn batch-start-validation
  "Check the batch as a whole before any transaction exists: a control-sum or
  count mismatch rejects it outright."
  [ctx ev]
  (let [txns (payload ev :transactions)]
    (-> (plan/plan)
        (plan/state "BATCH_VALIDATING")
        (plan/patch (list 'assoc-in [:transactions] txns))
        (plan/emit-to (node-id ctx)
                      (if (control-sum-agrees? txns (payload ev :control-sum) (payload ev :count))
                        "BatchValidated"
                        "BatchRejected")))))

(defn batch-prepare
  "Validated: create a Transaction child per record and start each, entering the
  screening phase's decision state."
  [ctx _ev]
  (let [txns (:transactions (data ctx))]
    (-> (plan/plan)
        (plan/state "BATCH_SCREEN_TRANSACTIONS")
        (plan/patch (list 'assoc-in [:children] (mapv :tx-id txns)))
        (create-and-command txns "Transaction" "TransactionStartCommanded"
                            :tx-id identity))))

(defn batch-rejected
  [_ctx _ev]
  (-> (plan/plan) (plan/state "BATCH_REJECTED")
      (plan/patch (list 'assoc-in [:outcome] "rejected")
                  (list 'assoc-in [:error] "control sum or count does not match the records"))
      (plan/emit "BatchSettled")))

(defn batch-start-paying
  "Every transaction is screened or has failed: command the survivors to pay,
  entering the paying phase's decision state. Whether any survived is that
  state's decision. A screening event arriving late can bring the batch here
  a second time; the commands go out once."
  [ctx _ev]
  (let [{:keys [children pay-commanded]} (data ctx)]
    (cond-> (-> (plan/plan) (plan/state "BATCH_PAY_TRANSACTIONS"))
      (not pay-commanded) (-> (plan/patch (list 'assoc-in [:pay-commanded] true))
                              (command-each children "TransactionPayCommanded")))))

(defn batch-completed
  [ctx _ev]
  (let [{:keys [counters]} (data ctx)]
    (-> (plan/plan) (plan/state "BATCH_COMPLETED")
        (plan/patch (list 'assoc-in [:paid] (get counters :tx-paid 0))
                    (list 'assoc-in [:failed] (get counters :tx-failed 0)))
        (plan/emit "BatchSettled"))))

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
      (plan/emit-to (node-id ctx) "TransactionScreeningStart")))

(defn tx-start-screening
  "Screen the transaction against the sanctions list. Re-entered on retry,
  where `:screening-retries` has already advanced the cycle."
  [ctx _ev]
  (-> (plan/plan) (plan/state "TX_SCREENING")
      (plan/call "screening.check" {:tx-id (node-id ctx) :amount (:amount (data ctx))
                                    :attempt (retries ctx :screening-retries)})
      (plan/await* "TransactionScreeningCleared")))

(defn tx-screening-cleared
  [_ctx _ev]
  (-> (plan/plan) (plan/state "TX_SCREENED") (plan/emit "TransactionReady")))

(defn tx-screening-decide
  "A transient screening error retries; a persistent one fails the transaction."
  [ctx _ev]
  (let [n (retries ctx :screening-retries)]
    (if (< n max-retries)
      (-> (plan/plan) (plan/state "TX_SCREEN_RETRY_WAIT")
          (plan/patch (list 'inc-in [:screening-retries] 1))
          (plan/emit-to (node-id ctx) "TransactionScreeningRetry"))
      (-> (plan/plan) (plan/state "TX_SCREEN_RETRY_WAIT")
          (plan/emit-to (node-id ctx) "TransactionScreeningGaveUp")))))

(defn tx-start-paying
  "Create this cycle's Attempt child and start it. Payment happens one level
  down; `:attempts` names the cycle, so a retry gets a fresh child."
  [ctx _ev]
  (let [aid (str (node-id ctx) "-A" (retries ctx :attempts))]
    (-> (plan/plan) (plan/state "TX_PAYING")
        (plan/child aid "Attempt")
        (plan/emit-to aid "AttemptCommanded"
                      {:payment-type (:payment-type (data ctx)) :amount (:amount (data ctx))}))))

(defn tx-paid [_ctx _ev]
  (-> (plan/plan) (plan/state "TX_COMPLETED") (plan/emit "TransactionPaid")))

(defn tx-decide-retry
  "A rejected attempt retries the payment with a new attempt, up to a bound,
  then gives up permanently."
  [ctx _ev]
  (let [n (retries ctx :attempts)]
    (if (< n max-retries)
      (-> (plan/plan) (plan/state "TX_PAY_RETRY_WAIT")
          (plan/patch (list 'inc-in [:attempts] 1))
          (plan/emit-to (node-id ctx) "TransactionRetry"))
      (-> (plan/plan) (plan/state "TX_PAY_RETRY_WAIT")
          (plan/emit-to (node-id ctx) "TransactionGaveUp")))))

(defn tx-reject
  "Failed before any payment was tried: the batch's screening phase counts it."
  [_ctx ev]
  (-> (plan/plan) (plan/state "TX_FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :reason) "validation or screening failed")))
      (plan/emit "TransactionRejected")))

(defn tx-fail
  [_ctx ev]
  (-> (plan/plan) (plan/state "TX_FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :reason) "payment failed")))
      (plan/emit "TransactionFailedSettled")))

;; ============================ Attempt ================================

(defn attempt-debit
  "Debit the debtor account for this attempt. The command carries the record."
  [ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_DEBITING")
      (plan/patch (list 'assoc-in [:amount] (payload ev :amount))
                  (list 'assoc-in [:payment-type] (payload ev :payment-type)))
      (plan/call "account.debit" {:amount (payload ev :amount) :attempt (node-id ctx)})
      (plan/await* "AccountDebited")))

(defn attempt-debited
  "Debit holds: route to the rail the record asked for."
  [ctx _ev]
  (-> (plan/plan) (plan/state "ATTEMPT_DEBITED")
      (plan/emit-to (node-id ctx)
                    (if (= "SCT" (:payment-type (data ctx))) "AttemptSubmitSct" "AttemptSendInst"))))

(defn attempt-send-inst
  [ctx _ev]
  (-> (plan/plan) (plan/state "ATTEMPT_INST_SENDING")
      (plan/call "rail.inst.send" {:amount (:amount (data ctx)) :attempt (node-id ctx)})
      (plan/await* "InstPaymentSent")))

(defn attempt-inst-sent [_ctx _ev] (-> (plan/plan) (plan/state "ATTEMPT_INST_WAITING")))

(defn attempt-submit-sct
  [ctx _ev]
  (-> (plan/plan) (plan/state "ATTEMPT_SCT_SUBMITTING")
      (plan/call "rail.sct.submit" {:amount (:amount (data ctx)) :attempt (node-id ctx)})
      (plan/await* "SctPaymentAccepted")))

(defn attempt-reverse
  "The rail rejected a payment already debited: reverse the debit."
  [ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_REVERSING")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) "rail rejected the payment")))
      (plan/call "account.reverse" {:amount (:amount (data ctx)) :attempt (node-id ctx)})
      (plan/await* "DebitReversed")))

(defn attempt-succeeded [_ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_SUCCEEDED")
      (plan/patch (list 'assoc-in [:rail-ref] (payload ev :rail-ref)))
      (plan/emit "AttemptSucceeded")))

(defn attempt-failed [ctx ev]
  (-> (plan/plan) (plan/state "ATTEMPT_FAILED")
      (plan/patch (list 'assoc-in [:error] (or (payload ev :error) (:error (data ctx)) "attempt failed")))
      (plan/emit "AttemptFailed")))

(defn attempt-failed-unreversed
  "The reversal itself failed: the attempt is over, and the debit must be
  reconciled out of band."
  [_ctx _ev]
  (-> (plan/plan) (plan/state "ATTEMPT_FAILED")
      (plan/patch (list 'assoc-in [:reversal-pending] true))
      (plan/emit "AttemptFailed")))

;; ============================ registry ===============================

(def handlers
  {'file/received file-received
   'file/start-batches file-start-batches
   'file/write-result file-write-result
   'file/complete file-complete
   'file/fail file-fail

   'batch/start-validation batch-start-validation
   'batch/prepare batch-prepare
   'batch/rejected batch-rejected
   'batch/start-paying batch-start-paying
   'batch/completed batch-completed

   'tx/start-validation tx-start-validation
   'tx/validated tx-validated
   'tx/start-screening tx-start-screening
   'tx/screening-cleared tx-screening-cleared
   'tx/screening-decide tx-screening-decide
   'tx/start-paying tx-start-paying
   'tx/paid tx-paid
   'tx/reject tx-reject
   'tx/decide-retry tx-decide-retry
   'tx/fail tx-fail

   'attempt/debit attempt-debit
   'attempt/debited attempt-debited
   'attempt/send-inst attempt-send-inst
   'attempt/inst-sent attempt-inst-sent
   'attempt/submit-sct attempt-submit-sct
   'attempt/reverse attempt-reverse
   'attempt/succeeded attempt-succeeded
   'attempt/failed attempt-failed
   'attempt/failed-unreversed attempt-failed-unreversed})

(def app
  "A definition, the handlers implementing its transitions, and (empty) adapter
  maps -- `voucha dev` fakes every effect the profile declares, which is what makes
  the reference application runnable without a payment rail."
  {:definition fbt/definition
   :handlers handlers
   :effect-adapters {}
   :store-adapters {}})
