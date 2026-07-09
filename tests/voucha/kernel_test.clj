(ns voucha.kernel-test
  "Phase 3: the transactional kernel.

  The last deftest in this namespace walks the core invariant list from design
  65 explicitly. The rest of the tests exercise the mechanisms those invariants
  depend on."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.kernel :as kernel]
            [voucha.plan :as plan]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.event :as event]
            [voucha.repo.node :as node]
            [voucha.repo.transition-log :as tlog]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

;; --- handlers for the standard profile ---------------------------------------
;;
;; Handlers are deterministic: they receive context and an event, and return a
;; plan. None of them performs I/O.

(defn- to [s] (fn [_ctx _ev] (-> (plan/plan) (plan/state s))))

(defn- to-emit
  [s & events]
  (fn [_ctx _ev] (reduce plan/emit (-> (plan/plan) (plan/state s)) events)))

(def handlers
  {'file/start-parse (to "PARSING")
   'file/parsed (to "PARSED")
   'file/parse-failed (to "FAILED")
   'file/batches-created (to "BATCHES_CREATED")
   'file/complete (to "COMPLETED")
   'file/fail (to "FAILED")

   'batch/start-validation (to "VALIDATING")
   'batch/validated (to "VALIDATED")
   'batch/rejected (to-emit "REJECTED" "BatchCompleted")
   'batch/start-enrichment (to "ENRICHMENT_PENDING")
   'batch/enriched (to "ENRICHED")
   'batch/store-enrichment
   (fn [ctx _ev]
     (-> (plan/plan)
         (plan/state "ENRICHMENT_STORING")
         (plan/store "enrichment.store" {:batch-id (get-in ctx [:node :node-id])})
         (plan/await* "EnrichmentStored")))
   'batch/enrichment-stored (to "ENRICHMENT_STORED")
   'batch/submit
   (fn [ctx _ev]
     (-> (plan/plan)
         (plan/state "SUBMISSION_PENDING")
         (plan/call "mainframe.submitBatch" {:batch-id (get-in ctx [:node :node-id])})
         (plan/await* "MainframeBatchAcknowledged")
         (plan/timeout-after fbt/submit-timeout-ms "MainframeBatchTimedOut")))
   'batch/acknowledged
   (fn [_ctx ev]
     (-> (plan/plan)
         (plan/state "SUBMITTED")
         (plan/patch (list 'assoc-in [:mainframe-request-id]
                           (get-in ev [:payload :request-id])))))
   'batch/completed (to-emit "COMPLETED" "BatchCompleted")
   'batch/partially-completed (to-emit "PARTIALLY_COMPLETED" "BatchCompleted")
   'batch/failed (to-emit "FAILED" "BatchCompleted")
   'batch/submit-timed-out (to-emit "FAILED" "BatchCompleted")

   'transaction/start-validation (to "VALIDATING")
   'transaction/validated (to "VALIDATED")
   'transaction/rejected (to-emit "REJECTED" "TransactionCompleted")
   'transaction/start-enrichment (to "ENRICHING")
   'transaction/enriched (to-emit "ENRICHED" "TransactionEnriched")
   'transaction/failed (to-emit "FAILED" "TransactionCompleted")
   'transaction/post (to "POSTING")
   'transaction/posted (to-emit "POSTED" "TransactionCompleted")

   'operation/started (to "WAITING_FOR_ATTEMPT")
   'operation/attempt-dispatched (to "WAITING_FOR_EFFECT")
   'operation/completed (to-emit "COMPLETED" "OperationCompleted")
   'operation/failed (to-emit "FAILED" "OperationFailed")
   'operation/cancelled (to-emit "CANCELLED" "OperationFailed")

   'attempt/start-dispatch (to "DISPATCHING")
   'attempt/dispatched (to-emit "DISPATCHED" "AttemptDispatched")
   'attempt/acknowledged (to "ACKNOWLEDGED")
   'attempt/completed (to-emit "COMPLETED" "AttemptCompleted")
   'attempt/failed (to-emit "FAILED" "AttemptFailed")
   'attempt/timed-out (to-emit "TIMED_OUT" "AttemptFailed")})

(def runtime {:handlers handlers :event {:max-attempts 3}})

;; --- fixtures ----------------------------------------------------------------

(defn- install-artifact! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition fbt/definition)]
      (artifact/insert! tx a)
      (:artifact-id a))))

(defn- new-tree!
  "A file with one batch and `n` transactions."
  [n]
  (let [aid (install-artifact!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"
                               :profile-name fbt/profile-name
                               :profile-version fbt/profile-version})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"})
      (doseq [i (range n)]
        (kernel/add-child! tx {:tree-id "T" :parent-node-id "B1"
                               :node-id (str "TX" i) :node-type "Transaction"})))
    aid))

(defn- send!
  ([node-id event-type] (send! node-id event-type {}))
  ([node-id event-type payload]
   (db/in-tx [tx *ds*]
     (kernel/submit-event! tx {:event-id (str (gensym "ev"))
                               :tree-id "T" :target-node-id node-id
                               :event-type event-type :payload payload}))
   (kernel/drain! *ds* runtime)))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx "T" node-id))))

(defn- data-of [node-id]
  (:local-data (db/in-tx [tx *ds*] (node/fetch tx "T" node-id))))

(defn- advance-batch-to-enrichment! []
  (send! "B1" "BatchValidationRequested")
  (send! "B1" "BatchValidated")
  (send! "B1" "BatchEnrichmentRequested"))

(defn- enrich! [tx-id]
  (send! tx-id "TransactionValidationRequested")
  (send! tx-id "TransactionValidated")
  (send! tx-id "TransactionEnrichmentRequested")
  (send! tx-id "TransactionEnrichmentCompleted"))

;; --- tree construction --------------------------------------------------------

(deftest tree-starts-in-artifact-declared-initial-states
  (new-tree! 2)
  (is (= "RECEIVED" (state-of "F1")))
  (is (= "CREATED" (state-of "B1")))
  (is (= "CREATED" (state-of "TX0"))))

(deftest adding-a-child-updates-the-parent-child-count-and-logs-it
  (new-tree! 2)
  (is (= 2 (:child-count (data-of "B1"))))
  (is (= 1 (:child-count (data-of "F1"))))
  (testing "the parent's data change is itself a checkpoint"
    (let [h (db/in-tx [tx *ds*] (tlog/history tx "T" "B1"))]
      (is (= 2 (count h)))
      (is (every? #(= "kernel/child-added" (:handler-name %)) h))
      (is (every? #(= (:from-state %) (:to-state %)) h)))))

(deftest illegal-child-types-are-refused
  (install-artifact!)
  (db/in-tx [tx *ds*]
    (kernel/create-tree! tx {:tree-id "T" :artifact-id (:artifact-id (compiler/compile-definition fbt/definition))
                             :root-node-id "F1" :root-node-type "File"}))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"File may not contain Transaction"
       (db/in-tx [tx *ds*]
         (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "X"
                                :node-type "Transaction"})))))

;; --- basic transitions --------------------------------------------------------

(deftest an-event-drives-a-transition-and-writes-a-checkpoint
  (new-tree! 1)
  (let [[outcome] (send! "F1" "FileParseRequested")]
    (is (= :transitioned (:outcome outcome)))
    (is (= "PARSING" (state-of "F1"))))
  (let [[entry] (filter #(= "file/start-parse" (:handler-name %))
                        (db/in-tx [tx *ds*] (tlog/history tx "T" "F1")))]
    (is (= "RECEIVED" (:from-state entry)))
    (is (= "PARSING" (:to-state entry)))
    (is (some? (:triggering-event-id entry)))))

(deftest an-event-with-no-matching-transition-is-rejected-with-a-reason
  (new-tree! 1)
  (let [[outcome] (send! "F1" "FileParsed")]
    (is (= :rejected (:outcome outcome)))
    (is (re-find #"File has no transition from RECEIVED on FileParsed" (:reason outcome))))
  (is (= "RECEIVED" (state-of "F1")) "a rejected event leaves state untouched")
  (is (= event/status-rejected
         (:status (db/in-tx [tx *ds*] (first (db/execute! tx ["SELECT * FROM event_log"])))))))

(deftest a-patch-mutates-runtime-owned-node-data
  (new-tree! 0)
  (advance-batch-to-enrichment!)
  ;; ENRICHMENT_PENDING with zero children: the counter constraint is vacuously true
  (send! "B1" "TransactionEnriched" {:source-node-type "Transaction"
                                     :source-from-state "ENRICHING"
                                     :source-to-state "ENRICHED"
                                     :source-node-id "none"})
  (send! "B1" "BatchEnrichmentStoreRequested")
  (send! "B1" "EnrichmentStored")
  (send! "B1" "BatchReadyForSubmission")
  (send! "B1" "MainframeBatchAcknowledged" {:request-id "REQ-42"})
  (is (= "SUBMITTED" (state-of "B1")))
  (is (= "REQ-42" (:mainframe-request-id (data-of "B1")))))

;; --- hierarchical validation ---------------------------------------------------

(deftest a-transaction-cannot-post-while-its-batch-is-not-yet-at-submission
  ;; Design 14's headline example. The transaction is locally ready; the
  ;; hierarchy forbids it.
  (new-tree! 1)
  (advance-batch-to-enrichment!)
  (enrich! "TX0")
  (is (= "ENRICHED" (state-of "TX0")))
  (is (= "ENRICHED" (state-of "B1")) "batch advanced once all transactions enriched")

  (let [[outcome] (send! "TX0" "TransactionReadyForPosting")]
    (is (= :rejected (:outcome outcome)))
    (is (re-find #"parent is ENRICHED, must be one of" (:reason outcome)))
    (is (= "ENRICHED" (state-of "TX0")) "the transaction did not move"))

  (testing "once the batch reaches submission, the same event succeeds"
    (send! "B1" "BatchEnrichmentStoreRequested")
    (send! "B1" "EnrichmentStored")
    (let [[outcome] (send! "TX0" "TransactionReadyForPosting")]
      (is (= :transitioned (:outcome outcome)))
      (is (= "POSTING" (state-of "TX0"))))))

(deftest a-rejected-transition-reports-every-blocking-rule
  (new-tree! 1)
  (advance-batch-to-enrichment!)
  (enrich! "TX0")
  (send! "B1" "BatchEnrichmentStoreRequested")
  (send! "B1" "EnrichmentStored")
  (send! "B1" "BatchReadyForSubmission")
  (send! "B1" "MainframeBatchAcknowledged" {:request-id "R"})
  ;; TX0 is still ENRICHED, and the submit effect is outstanding: two rules fail.
  (let [[outcome] (send! "B1" "MainframeBatchCompleted")]
    (is (= :rejected (:outcome outcome)))
    (is (= 2 (count (:blocked-by outcome)))
        "an operator asking why a node is stuck sees all blocking rules, not just the first")
    (is (re-find #"0 of 1 children" (:reason outcome)))
    (is (re-find #"outstanding effect" (:reason outcome)))))

(deftest an-attempt-cannot-dispatch-under-a-cancelled-operation
  ;; Design 14: "An attempt cannot be retried if its parent operation is CANCELLED."
  (install-artifact!)
  (db/in-tx [tx *ds*]
    (let [aid (:artifact-id (compiler/compile-definition fbt/definition))]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1" :root-node-type "File"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "B1" :node-id "TX0" :node-type "Transaction"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "TX0" :node-id "OP1" :node-type "Operation"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "OP1" :node-id "A1" :node-type "Attempt"})))
  (send! "OP1" "OperationStarted")
  (send! "OP1" "OperationCancelled")
  (is (= "CANCELLED" (state-of "OP1")))
  (let [[outcome] (send! "A1" "AttemptDispatchRequested")]
    (is (= :rejected (:outcome outcome)))
    (is (re-find #"parent is CANCELLED, which is forbidden" (:reason outcome)))
    (is (= "CREATED" (state-of "A1")))))

;; --- aggregation and bubbling --------------------------------------------------

(deftest child-completion-bubbles-and-updates-parent-counters
  (new-tree! 3)
  (advance-batch-to-enrichment!)

  (enrich! "TX0")
  (is (= 1 (get-in (data-of "B1") [:counters :tx-enriched])))
  (is (= "ENRICHMENT_PENDING" (state-of "B1"))
      "the batch waits: one of three transactions is enriched")

  (enrich! "TX1")
  (is (= 2 (get-in (data-of "B1") [:counters :tx-enriched])))
  (is (= "ENRICHMENT_PENDING" (state-of "B1")))

  (enrich! "TX2")
  (is (= 3 (get-in (data-of "B1") [:counters :tx-enriched])))
  (is (= "ENRICHED" (state-of "B1"))
      "the third enrichment satisfies the aggregate and the batch advances"))

(deftest counters-track-current-membership-not-cumulative-visits
  ;; Regression guard: a child that enters a counted state and later leaves it
  ;; must decrement. An increment-only counter would let a batch "reconcile"
  ;; with more accounted children than it has.
  (new-tree! 1)
  (advance-batch-to-enrichment!)
  (enrich! "TX0")
  (is (= 1 (get-in (data-of "B1") [:counters :tx-enriched])))

  (send! "B1" "BatchEnrichmentStoreRequested")
  (send! "B1" "EnrichmentStored")
  (send! "TX0" "TransactionReadyForPosting")
  (send! "TX0" "TransactionFailed")

  (let [counters (:counters (data-of "B1"))]
    (is (= 1 (:tx-failed counters)))
    (is (= 1 (:child-count (data-of "B1"))))
    (is (= 1 (+ (:tx-enriched counters 0) (:tx-posted counters 0) (:tx-failed counters 0)))
        "exactly one child is accounted for, not two")))

(deftest an-aggregating-event-that-does-not-satisfy-its-constraint-is-not-an-error
  (new-tree! 2)
  (advance-batch-to-enrichment!)
  (let [outcomes (enrich! "TX0")
        bubble (last outcomes)]
    (is (= :ignored (:outcome bubble))
        "a batch that is not yet fully enriched waits; that is progress, not a rejection")
    (is (seq (:blocked-by bubble)) "and it still explains what it is waiting for")
    (is (= 1 (get-in (data-of "B1") [:counters :tx-enriched]))
        "the counter advanced even though the parent transition did not")))

(deftest a-file-completes-only-when-every-batch-is-terminal
  (install-artifact!)
  (let [aid (:artifact-id (compiler/compile-definition fbt/definition))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1" :root-node-type "File"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B2" :node-type "Batch"})))
  (send! "F1" "FileParseRequested")
  (send! "F1" "FileParsed")
  (send! "F1" "BatchesCreated")

  (send! "B1" "BatchValidationRequested")
  (send! "B1" "BatchRejected")
  (is (= "REJECTED" (state-of "B1")))
  (is (= "BATCHES_CREATED" (state-of "F1")) "one batch terminal, one still open")
  (is (= 1 (get-in (data-of "F1") [:counters :batches-failed])))

  (send! "B2" "BatchValidationRequested")
  (send! "B2" "BatchRejected")
  (is (= "COMPLETED" (state-of "F1")) "both batches terminal, so the file completes"))

;; --- effects are intents -------------------------------------------------------

(deftest a-transition-creates-effect-intents-not-io
  (new-tree! 0)
  (advance-batch-to-enrichment!)
  (send! "B1" "TransactionEnriched" {:source-node-type "Transaction"
                                     :source-from-state "ENRICHING"
                                     :source-to-state "ENRICHED"
                                     :source-node-id "none"})
  (let [[outcome] (send! "B1" "BatchEnrichmentStoreRequested")]
    (is (= :transitioned (:outcome outcome)))
    (is (= 1 (count (:created-store-effects outcome)))))

  (let [effects (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1"))
        e (first effects)]
    (is (= 1 (count effects)))
    (is (= "CREATED" (:status e)) "the effect is an intent; no dispatcher has run")
    (is (= "store" (:effect-kind e)))
    (is (= "retry-safe" (:uncertainty-policy e)))
    (is (= "enrichment.store:v1:T:B1" (:idempotency-key e))))

  (testing "an outbox row accompanies the effect, inside the same transaction"
    (is (= 1 (:n (db/in-tx [tx *ds*]
                   (db/execute-one! tx ["SELECT COUNT(*) AS n FROM outbox WHERE status='PENDING'"]))))))

  (testing "the external submit effect carries the query uncertainty policy (D8)"
    (send! "B1" "EnrichmentStored")
    (send! "B1" "BatchReadyForSubmission")
    (let [e (first (filter #(= "mainframe.submitBatch" (:effect-name %))
                           (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1"))))]
      (is (= "query" (:uncertainty-policy e)))
      (is (= "external" (:effect-kind e))))))

(deftest a-timeout-is-scheduled-and-disarmed-on-leaving-the-state
  (new-tree! 0)
  (advance-batch-to-enrichment!)
  (send! "B1" "TransactionEnriched" {:source-node-type "Transaction" :source-from-state "ENRICHING"
                                     :source-to-state "ENRICHED" :source-node-id "none"})
  (send! "B1" "BatchEnrichmentStoreRequested")
  (send! "B1" "EnrichmentStored")
  (send! "B1" "BatchReadyForSubmission")
  (is (= 1 (:n (db/in-tx [tx *ds*]
                 (db/execute-one! tx ["SELECT COUNT(*) AS n FROM timeout_schedule WHERE status='PENDING'"])))))

  (send! "B1" "MainframeBatchAcknowledged" {:request-id "R"})
  (is (= 0 (:n (db/in-tx [tx *ds*]
                 (db/execute-one! tx ["SELECT COUNT(*) AS n FROM timeout_schedule WHERE status='PENDING'"]))))
      "leaving SUBMISSION_PENDING disarms the timeout that state armed"))

;; --- determinism ---------------------------------------------------------------

(deftest identifiers-are-derived-from-the-triggering-event
  (new-tree! 0)
  (advance-batch-to-enrichment!)
  (send! "B1" "TransactionEnriched" {:source-node-type "Transaction" :source-from-state "ENRICHING"
                                     :source-to-state "ENRICHED" :source-node-id "none"})
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id "fixed-event-id" :tree-id "T" :target-node-id "B1"
                              :event-type "BatchEnrichmentStoreRequested"}))
  (kernel/drain! *ds* runtime)
  (let [e (first (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1")))]
    (is (= (subs (voucha.codec/sha256 "fixed-event-id:1") 0 32)
           (:effect-instance-id e))
        "effect ids are a pure function of the event, so replay mints the same ids")))

;; --- poison events --------------------------------------------------------------

(deftest a-poison-event-is-retried-then-parked
  ;; Decision D7: bounded retry, then PARK. The node keeps its state; no
  ;; dead-letter table, no cascading failure into the tree.
  (new-tree! 0)
  (let [exploding (assoc runtime :handlers
                         (assoc handlers 'file/start-parse
                                (fn [_ _] (throw (RuntimeException. "handler exploded")))))]
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "poison" :tree-id "T" :target-node-id "F1"
                                :event-type "FileParseRequested"}))
    (dotimes [_ 3] (kernel/drain! *ds* exploding))

    (let [ev (db/in-tx [tx *ds*] (event/fetch tx "poison"))]
      (is (= event/status-parked (:status ev)))
      (is (= 3 (:attempt-count ev)))
      (is (re-find #"handler exploded" (:last-error ev))))
    (is (= "RECEIVED" (state-of "F1")) "the node never moved")
    (is (= 1 (count (db/in-tx [tx *ds*] (event/parked tx "T"))))))

  (testing "an operator resolves it with an explicit event carrying identity and reason"
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "manual" :tree-id "T" :target-node-id "F1"
                                :event-type "FileParseRequested"
                                :operator-id "ops@example.com"
                                :operator-reason "restarted parser after fix"}))
    (kernel/drain! *ds* runtime)
    (is (= "PARSING" (state-of "F1")))
    (let [ev (db/in-tx [tx *ds*] (event/fetch tx "manual"))]
      (is (= "ops@example.com" (:operator-id ev)))
      (is (= "restarted parser after fix" (:operator-reason ev))))))

;; --- artifact pinning ------------------------------------------------------------

(deftest execution-is-pinned-to-the-trees-artifact
  (let [aid (new-tree! 0)
        ;; A newer artifact exists, but this tree does not use it.
        newer (db/in-tx [tx *ds*]
                (artifact/insert! tx (compiler/compile-definition
                                      (assoc-in fbt/definition [:profile :version] "v2"))))]
    (is (not= aid newer))
    (send! "F1" "FileParseRequested")
    (let [entry (first (db/in-tx [tx *ds*] (tlog/history tx "T" "F1")))]
      (is (= aid (:artifact-id entry))
          "the checkpoint records the pinned artifact, not the newest one"))))

;; --- the invariant list (design 65) ------------------------------------------------

(deftest core-invariants
  (new-tree! 1)

  (testing "no node transition without a triggering event"
    (let [before (db/in-tx [tx *ds*] (count (tlog/tree-history tx "T")))]
      (kernel/drain! *ds* runtime)
      (is (= before (db/in-tx [tx *ds*] (count (tlog/tree-history tx "T"))))
          "draining an empty queue transitions nothing")))

  (testing "no runtime-owned state change without a node_transition_log entry"
    (send! "F1" "FileParseRequested")
    (let [h (db/in-tx [tx *ds*] (tlog/history tx "T" "F1"))]
      (is (= "PARSING" (:to-state (last h))))))

  (testing "no node transition without local state validation"
    (is (= :rejected (:outcome (first (send! "F1" "FileParseRequested"))))
        "the same event a second time finds no transition from PARSING"))

  (testing "no node transition without hierarchical context validation"
    (advance-batch-to-enrichment!)
    (enrich! "TX0")
    (is (= :rejected (:outcome (first (send! "TX0" "TransactionReadyForPosting"))))))

  (testing "no effect without an owner node and an idempotency key"
    (send! "B1" "BatchEnrichmentStoreRequested")
    (let [e (first (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1")))]
      (is (= "B1" (:owner-node-id e)))
      (is (seq (:idempotency-key e)))
      (is (seq (:correlation-key e)))))

  (testing "no external I/O inside the kernel transaction: effects stay CREATED"
    (is (every? #(= "CREATED" (:status %))
                (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1")))))

  (testing "no effect emitted where the artifact does not permit it"
    (let [bad (assoc runtime :handlers
                     (assoc handlers 'file/parsed
                            (fn [_ _] (-> (plan/plan) (plan/state "PARSED")
                                          (plan/call "mainframe.submitBatch" {})))))]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "illegal-effect" :tree-id "T" :target-node-id "F1"
                                  :event-type "FileParsed"}))
      (kernel/drain! *ds* bad)
      (is (= "PARSING" (state-of "F1")) "the transition was aborted")
      (is (empty? (db/in-tx [tx *ds*] (effect/by-owner tx "T" "F1"))))))

  (testing "no transition to a state the artifact does not define"
    (let [bad (assoc runtime :handlers
                     (assoc handlers 'file/parsed (fn [_ _] (-> (plan/plan) (plan/state "IMAGINARY")))))]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "illegal-state" :tree-id "T" :target-node-id "F1"
                                  :event-type "FileParsed"}))
      (kernel/drain! *ds* bad)
      (is (= "PARSING" (state-of "F1"))))))

(deftest a-failed-transition-rolls-back-entirely
  ;; Atomicity: the effect intent, the emitted event, the checkpoint and the node
  ;; state either all land or none do.
  (new-tree! 0)
  (let [bad (assoc runtime :handlers
                   (assoc handlers 'file/start-parse
                          (fn [_ _] (-> (plan/plan)
                                        (plan/state "PARSING")
                                        (plan/emit "FileParsed")
                                        (plan/call "mainframe.submitBatch" {})))))]
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "atomic" :tree-id "T" :target-node-id "F1"
                                :event-type "FileParseRequested"}))
    (kernel/drain! *ds* bad))
  (is (= "RECEIVED" (state-of "F1")))
  (is (empty? (filter #(= "file/start-parse" (:handler-name %))
                      (db/in-tx [tx *ds*] (tlog/history tx "T" "F1"))))
      "no checkpoint survived the rollback")
  (is (empty? (db/in-tx [tx *ds*] (effect/by-owner tx "T" "F1"))))
  (is (= 1 (:n (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM event_log"]))))
      "no emitted event survived the rollback"))
