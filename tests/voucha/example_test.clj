(ns voucha.example-test
  "Phase 7: the reference batch application, end to end (design 67).

  One test walks the whole scenario list the design asks the reference app to
  demonstrate. The others cover the failure paths it also asks for: partial
  completion, retryable dispatch failure, timeout, manual reprocess."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.batch :as app]
            [voucha.fake :as fake]
            [voucha.inspect :as inspect]
            [voucha.kernel :as kernel]
            [voucha.lint :as lint]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.replay :as replay]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.node :as node]
            [voucha.runtime :as runtime]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def tree-id "FILE-2026-07-09")

(defn- rt
  [{:keys [mainframe store] :or {store (fake/store-adapter)}}]
  (runtime/runtime {:handlers app/handlers
                    :effect-adapters {"mainframe.submitBatch"
                                      (or mainframe
                                          (fake/effect-adapter
                                           [{:outcome :acknowledged :external-request-id "MF-REQ-77"}]))}
                    :store-adapters {"enrichment.store" store}
                    :config {:dispatcher {:batch-size 10 :backoff-ms 40 :max-attempts 3}
                             :event {:max-attempts 3}}}))

(defn- receive-file! []
  (let [aid (db/in-tx [tx *ds*]
              (let [a (compiler/compile-definition fbt/definition)]
                (artifact/insert! tx a) (:artifact-id a)))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"
                               :profile-name fbt/profile-name
                               :profile-version fbt/profile-version}))
    aid))

(defn- send!
  ([r node-id event-type] (send! r node-id event-type {}))
  ([r node-id event-type payload]
   (db/in-tx [tx *ds*]
     (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id tree-id
                               :target-node-id node-id :event-type event-type
                               :payload payload}))
   (kernel/drain! *ds* r)))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- data-of [node-id]
  (:local-data (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- parse-and-batch! [r]
  (send! r "F1" "FileParseRequested" {:filename "payments-2026-07-09.csv"})
  (send! r "F1" "FileParsed" {:record-count 2})
  (send! r "F1" "BatchesCreated" {:batch-ids ["B1"]}))

(defn- validate-batch! [r tx-ids]
  (send! r "B1" "BatchValidationRequested")
  (send! r "B1" "BatchValidated" {:transaction-ids tx-ids}))

(defn- enrich-transaction! [r tx-id]
  (send! r tx-id "TransactionValidationRequested")
  (send! r tx-id "TransactionValidated")
  (send! r tx-id "TransactionEnrichmentRequested")
  (send! r tx-id "TransactionEnrichmentCompleted" {:enrichment {:iban "FI21 1234"}}))

;; --- the full scenario ------------------------------------------------------------

(deftest the-reference-batch-scenario
  ;; Design 67, in order.
  (let [store (fake/store-adapter)
        mainframe (fake/effect-adapter [{:outcome :acknowledged :external-request-id "MF-REQ-77"}])
        r (rt {:mainframe mainframe :store store})]

    (testing "file received"
      (receive-file!)
      (is (= "RECEIVED" (state-of "F1"))))

    (testing "file parsed, batches created as child nodes by a transition"
      (parse-and-batch! r)
      (is (= "BATCHES_CREATED" (state-of "F1")))
      (is (= 2 (:record-count (data-of "F1"))))
      (is (= "CREATED" (state-of "B1")))
      (is (= 1 (:child-count (data-of "F1")))))

    (testing "batch validation creates transaction children"
      (validate-batch! r ["TX1" "TX2"])
      (is (= "VALIDATED" (state-of "B1")))
      (is (= 2 (:child-count (data-of "B1"))))
      (is (= "CREATED" (state-of "TX1"))))

    (send! r "B1" "BatchEnrichmentRequested")

    (testing "transaction validation and enrichment, aggregating into the batch"
      (enrich-transaction! r "TX1")
      (is (= "ENRICHMENT_PENDING" (state-of "B1")) "one of two enriched: the batch waits")
      (is (= 1 (get-in (data-of "B1") [:counters :tx-enriched])))

      (enrich-transaction! r "TX2")
      (is (= "ENRICHED" (state-of "B1")) "batch-level enrichment completes on aggregate")
      (is (= 2 (:enriched-count (data-of "B1")))))

    (testing "the enrichment store effect writes, then resumes the batch"
      (send! r "B1" "BatchEnrichmentStoreRequested")
      (is (= "ENRICHMENT_STORING" (state-of "B1")))
      (dispatcher/run-once! *ds* r)
      (is (= 1 (count (fake/writes store))))
      (kernel/drain! *ds* r)
      (is (= "ENRICHMENT_STORED" (state-of "B1")))
      (is (= "B1" (:enrichment-ref (data-of "B1")))))

    (testing "mainframe submit effect, acknowledged with an external request id"
      (send! r "B1" "BatchReadyForSubmission")
      (is (= "SUBMISSION_PENDING" (state-of "B1")))
      (dispatcher/run-once! *ds* r)
      (kernel/drain! *ds* r)
      (is (= "SUBMITTED" (state-of "B1")))
      (is (= "MF-REQ-77" (:mainframe-request-id (data-of "B1")))))

    (testing "parent-child constraint: a batch cannot close while a transaction is unposted"
      ;; The mainframe answers, correlated by the request id it handed back.
      (dispatcher/deliver-callback! *ds* {:external-request-id "MF-REQ-77"
                                          :outcome :completed
                                          :payload {:external-batch-id "EXT-BATCH-9"}})
      (let [[outcome] (kernel/drain! *ds* r)]
        (is (= :rejected (:outcome outcome)))
        (is (re-find #"0 of 2 children" (:reason outcome))))
      (is (= "SUBMITTED" (state-of "B1"))))

    (testing "transactions post now that the batch is submitted"
      (doseq [tx-id ["TX1" "TX2"]]
        (send! r tx-id "TransactionReadyForPosting")
        (send! r tx-id "TransactionPosted" {:posting-id (str "LEDGER-" tx-id)}))
      (is (= "POSTED" (state-of "TX1")))
      (is (= 2 (get-in (data-of "B1") [:counters :tx-posted]))))

    (testing "completion with an external batch id, bubbling up to the file"
      ;; The completion event was parked as rejected while a transaction was
      ;; unposted; the operator re-sends it now that the children are terminal.
      (send! r "B1" "MainframeBatchCompleted" {:external-batch-id "EXT-BATCH-9"})
      (is (= "COMPLETED" (state-of "B1")))
      (is (= "EXT-BATCH-9" (:external-batch-id (data-of "B1"))))
      (is (= "COMPLETED" (state-of "F1")) "the file completes when all batches are terminal"))

    (testing "inspection: the tree is terminal and explains itself"
      (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx tree-id "F1"))]
        (is (true? (:terminal? w)))
        (is (empty? (:outstanding-effects w)))))

    (testing "chain view shows every step complete"
      (let [v (db/in-tx [tx *ds*] (inspect/chain-view tx tree-id "BatchChain" "B1"))]
        (is (every? #(= :complete (:status %)) (:steps v)))
        (is (= {:total 2 :tx-posted 2 :tx-failed 0}
               (:progress (first (filter #(= "Reconcile" (:name %)) (:steps v))))))))

    (testing "replay reproduces every handler's output without dispatching effects"
      (let [result (db/in-tx [tx *ds*] (replay/verify-deterministic tx tree-id app/handlers))]
        (is (:ok? result) (pr-str (:divergences result)))
        (is (< 10 (:checked result)))))

    (testing "and only one dispatch ever reached the mainframe"
      (is (= 1 (count (filter #(= :dispatch (:op %)) (fake/calls mainframe))))))))

;; --- failure paths ----------------------------------------------------------------

(deftest partial-completion
  (let [r (rt {})]
    (receive-file!)
    (parse-and-batch! r)
    (validate-batch! r ["TX1" "TX2"])
    (send! r "B1" "BatchEnrichmentRequested")
    (enrich-transaction! r "TX1")

    (testing "one transaction fails enrichment"
      (send! r "TX2" "TransactionValidationRequested")
      (send! r "TX2" "TransactionValidated")
      (send! r "TX2" "TransactionEnrichmentRequested")
      (send! r "TX2" "TransactionFailed" {:error "unknown account"})
      (is (= "FAILED" (state-of "TX2")))
      (is (= 1 (get-in (data-of "B1") [:counters :tx-failed]))))

    (testing "the batch cannot enrich: one of two children is not enriched"
      (is (= "ENRICHMENT_PENDING" (state-of "B1")))
      (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx tree-id "B1"))
            blocked (first (filter #(= "TransactionEnriched" (:event %)) (:blocked-transitions w)))]
        (is (re-find #"1 of 2 children" (first (:blocked-by blocked))))))

    (testing "the batch fails, and the file completes with a failed batch counted"
      (send! r "B1" "BatchFailed" {:error "enrichment incomplete"})
      (is (= "FAILED" (state-of "B1")))
      (is (= "COMPLETED" (state-of "F1")))
      (is (= 1 (:batches-failed (data-of "F1")))))))

(deftest partially-completed-batch-requires-a-failed-transaction
  ;; PARTIALLY_COMPLETED is guarded by :counter tx-failed > 0. A batch with no
  ;; failures may not claim partial completion.
  (let [r (rt {})]
    (receive-file!)
    (parse-and-batch! r)
    (validate-batch! r ["TX1"])
    (send! r "B1" "BatchEnrichmentRequested")
    (enrich-transaction! r "TX1")
    (send! r "B1" "BatchEnrichmentStoreRequested")
    (dispatcher/run-once! *ds* r) (kernel/drain! *ds* r)
    (send! r "B1" "BatchReadyForSubmission")
    (dispatcher/run-once! *ds* r) (kernel/drain! *ds* r)
    (is (= "SUBMITTED" (state-of "B1")))
    (send! r "TX1" "TransactionReadyForPosting")
    (send! r "TX1" "TransactionPosted" {:posting-id "L1"})

    (let [[outcome] (send! r "B1" "MainframeBatchPartiallyCompleted" {:external-batch-id "E"})]
      (is (= :rejected (:outcome outcome)))
      (is (re-find #"counter tx-failed is 0, requires > 0" (:reason outcome))))))

(deftest retryable-dispatch-failure
  (let [store (fake/store-adapter [{:throw "enrichment store unavailable"} {}])
        r (rt {:store store})]
    (receive-file!)
    (parse-and-batch! r)
    (validate-batch! r ["TX1"])
    (send! r "B1" "BatchEnrichmentRequested")
    (enrich-transaction! r "TX1")
    (send! r "B1" "BatchEnrichmentStoreRequested")

    (dispatcher/run-once! *ds* r)
    (let [e (first (db/in-tx [tx *ds*] (effect/by-owner tx tree-id "B1")))]
      (is (= "DISPATCH_FAILED" (:status e)))
      (is (= "ENRICHMENT_STORING" (state-of "B1")) "the batch waits rather than failing"))

    (Thread/sleep 100)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "ENRICHMENT_STORED" (state-of "B1")) "the retry succeeded, under the same idempotency key")))

(deftest submission-timeout
  (let [mainframe (fake/effect-adapter [{:outcome :dispatched}])
        r (rt {:mainframe mainframe})]
    (receive-file!)
    (parse-and-batch! r)
    (validate-batch! r ["TX1"])
    (send! r "B1" "BatchEnrichmentRequested")
    (enrich-transaction! r "TX1")
    (send! r "B1" "BatchEnrichmentStoreRequested")
    (dispatcher/run-once! *ds* r) (kernel/drain! *ds* r)
    (send! r "B1" "BatchReadyForSubmission")
    (dispatcher/run-once! *ds* r)
    (is (= "SUBMISSION_PENDING" (state-of "B1")))

    (dispatcher/fire-due-timeouts!
     *ds* (java.sql.Timestamp/from (.plusSeconds (java.time.Instant/now) 3600)))
    (kernel/drain! *ds* r)
    (is (= "FAILED" (state-of "B1")))
    (is (= "mainframe submission timed out" (:error (data-of "B1"))))
    (is (= "COMPLETED" (state-of "F1")) "a failed batch still lets the file reconcile")))

(deftest manual-reprocess-after-a-parked-event
  (let [r (rt {})]
    (receive-file!)
    (let [broken (assoc r :handlers (assoc app/handlers 'file/start-parse
                                           (fn [_ _] (throw (RuntimeException. "parser crashed")))))]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "poison" :tree-id tree-id :target-node-id "F1"
                                  :event-type "FileParseRequested" :payload {:filename "f.csv"}}))
      (dotimes [_ 3] (kernel/drain! *ds* broken)))

    (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx tree-id "F1"))]
      (is (= 1 (count (:parked-events w))))
      (is (re-find #"parser crashed" (:last-error (first (:parked-events w))))))
    (is (= "RECEIVED" (state-of "F1")))

    (testing "an operator reprocesses with identity and reason recorded"
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "manual-1" :tree-id tree-id :target-node-id "F1"
                                  :event-type "FileParseRequested"
                                  :payload {:filename "f.csv"}
                                  :operator-id "ops@bank.example"
                                  :operator-reason "reprocessed after parser hotfix"}))
      (kernel/drain! *ds* r)
      (is (= "PARSING" (state-of "F1"))))))

;; --- determinism linting (design 58, decision D9) --------------------------------------

(deftest the-reference-app-handlers-are-deterministic
  (let [findings (lint/lint ['voucha.example.batch])]
    (is (empty? findings) (lint/report findings))))

(deftest the-linter-catches-forbidden-constructs
  (let [findings (lint/lint-source
                  "(defn h [ctx ev] (plan/patch p (list 'assoc-in [:at] (System/currentTimeMillis))))"
                  "handler")]
    (is (= 1 (count findings)))
    (is (re-find #"wall clock" (:why (first findings)))))

  (testing "a docstring naming a forbidden form is not a finding"
    (is (empty? (lint/lint-source "(defn h \"never call (Instant/now) here\" [ctx ev] nil)" "h"))))

  (testing "direct database access is a finding"
    (is (seq (lint/lint-source "(jdbc/execute! ds [\"UPDATE ...\"])" "h")))))

(deftest the-kernel-does-not-name-profile-concepts
  ;; Invariant (design 65), re-asserted now that a reference app exists that
  ;; does name them.
  (doseq [ns* ['voucha.kernel 'voucha.dispatcher 'voucha.compiler 'voucha.constraint]]
    (let [src (slurp (str "src/" (-> (str ns*) (str/replace "." "/") (str/replace "-" "_")) ".clj"))
          offenders (filter #(re-find (re-pattern (str "\\(=\\s+\"" % "\"")) src)
                            ["File" "Batch" "Transaction" "Operation" "Attempt"])]
      (is (empty? offenders) (format "%s special-cases %s" ns* offenders)))))
