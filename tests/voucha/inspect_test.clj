(ns voucha.inspect-test
  "Phase 5: inspection, chain view, harness, graph export.
   Phase 7: replay.

  Design 63 asks that the system answer 'why is this node stuck?' and
  'which parent condition blocks it?'. These tests hold it to that."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.fake :as fake]
            [voucha.graph :as graph]
            [voucha.harness :as h]
            [voucha.inspect :as inspect]
            [voucha.kernel-test :as kt]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.replay :as replay]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(defn- harness []
  (h/for-artifact *ds* fbt/definition
                  {:handlers kt/handlers
                   :effect-adapters {"mainframe.submitBatch"
                                     (fake/effect-adapter [{:outcome :acknowledged
                                                            :external-request-id "MF-1"}])}
                   :store-adapters {"enrichment.store" (fake/store-adapter)}}))

(def ^:private a-tree
  [{:id "F1" :type "File" :state "BATCHES_CREATED"}
   {:id "B1" :type "Batch" :state "VALIDATING" :parent "F1"}
   {:id "TX1" :type "Transaction" :state "ENRICHED" :parent "B1"}
   {:id "TX2" :type "Transaction" :state "CREATED" :parent "B1"}])

;; --- the harness ------------------------------------------------------------------

(deftest harness-rejects-a-transition-the-hierarchy-forbids
  ;; The design-62 example, verbatim in intent: a transaction that is locally
  ;; ready to post, under a batch that is not.
  (-> (harness)
      (h/given-tree a-tree)
      (h/when-event "TX1" "TransactionReadyForPosting")
      (h/expect-rejected-transition #"parent is VALIDATING, must be one of")
      (h/expect-state "TX1" "ENRICHED")))

(deftest harness-derives-parent-counters-from-the-given-tree
  (let [hh (-> (harness) (h/given-tree a-tree))]
    (h/expect-counter hh "B1" :tx-enriched 1)
    (h/expect-counter hh "B1" :tx-failed 0)))

(deftest harness-asserts-effects-and-awaits
  ;; The other design-62 example: an enriched batch creates a mainframe effect
  ;; and awaits its acknowledgement.
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission")
      (h/expect-transitioned)
      (h/expect-state "B1" "SUBMISSION_PENDING")
      (h/expect-effect "B1" "mainframe.submitBatch:v1")
      (h/expect-await "B1" "MainframeBatchAcknowledged")))

(deftest harness-runs-fake-dispatchers
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission")
      (h/dispatch-effects!)
      (h/expect-state "B1" "SUBMITTED")))

(deftest harness-failures-are-legible
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"Expected TX1 to be in state POSTING, but it is ENRICHED"
       (-> (harness) (h/given-tree a-tree) (h/expect-state "TX1" "POSTING")))))

;; --- inspection --------------------------------------------------------------------

(deftest why-stuck-names-the-blocking-parent-condition
  (-> (harness) (h/given-tree a-tree))
  (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx "test-tree" "TX1"))]
    (is (= "ENRICHED" (:local-state w)))
    (is (empty? (:allowed-next-events w)) "nothing can advance TX1 right now")
    (let [[blocked] (:blocked-transitions w)]
      (is (= "TransactionReadyForPosting" (:event blocked)))
      (is (= "POSTING" (:to blocked)))
      (is (re-find #"parent is VALIDATING" (first (:blocked-by blocked)))))))

(deftest allowed-next-events-reflects-the-live-hierarchy
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}
                     {:id "TX1" :type "Transaction" :state "ENRICHED" :parent "B1"}]))
  (is (= ["TransactionReadyForPosting"]
         (db/in-tx [tx *ds*] (inspect/allowed-next-events tx "test-tree" "TX1")))
      "the same transition that was blocked is now allowed, because the batch moved"))

(deftest inspection-reports-outstanding-effects-and-their-external-ids
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission"))
  (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx "test-tree" "B1"))
        [e] (:outstanding-effects w)]
    (is (= "mainframe.submitBatch" (:effect-name e)))
    (is (= "CREATED" (:status e)))))

(deftest a-file-completes-and-is-reported-terminal
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "VALIDATING" :parent "F1"}])
      (h/when-event "B1" "BatchRejected")
      (h/expect-state "F1" "COMPLETED"))
  (let [w (db/in-tx [tx *ds*] (inspect/why-stuck tx "test-tree" "F1"))]
    (is (true? (:terminal? w)))
    (is (empty? (:allowed-next-events w)))))

(deftest history-records-the-pinned-artifact-and-read-set
  (-> (harness) (h/given-tree a-tree) (h/when-event "B1" "BatchValidated"))
  (let [[entry] (db/in-tx [tx *ds*] (inspect/history tx "test-tree" "B1"))]
    (is (= "VALIDATING" (:from-state entry)))
    (is (= "VALIDATED" (:to-state entry)))
    (is (string? (:artifact-id entry)))))

;; --- chain view ----------------------------------------------------------------------

(deftest chain-view-projects-profile-steps-over-the-tree
  (-> (harness)
      (h/given-tree [{:id "B1" :type "Batch" :state "ENRICHMENT_PENDING"}
                     {:id "TX1" :type "Transaction" :state "ENRICHED" :parent "B1"}
                     {:id "TX2" :type "Transaction" :state "FAILED" :parent "B1"}
                     {:id "TX3" :type "Transaction" :state "ENRICHING" :parent "B1"}]))
  (let [v (db/in-tx [tx *ds*] (inspect/chain-view tx "test-tree" "BatchChain" "B1"))
        by-name (into {} (map (juxt :name identity)) (:steps v))]
    (is (= "ENRICHMENT_PENDING" (:local-state v)))
    (is (= :complete (:status (by-name "Validate"))))
    (is (= :active (:status (by-name "Enrich"))))
    (is (= :pending (:status (by-name "Submit"))))
    (testing "progress counts come from the same counters the kernel maintains"
      (is (= {:total 3 :tx-enriched 1 :tx-failed 1}
             (:progress (by-name "Enrich")))))))

(deftest chain-view-rejects-a-mismatched-node-type
  (-> (harness) (h/given-tree a-tree))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"defined over Batch, not File"
                        (db/in-tx [tx *ds*] (inspect/chain-view tx "test-tree" "BatchChain" "F1")))))

(deftest profiles-are-listed-from-compiled-artifacts
  (harness)
  (let [[p] (db/in-tx [tx *ds*] (inspect/profiles tx))]
    (is (= "file-batch-transaction" (:profile-name p)))
    (is (= "v1" (:profile-version p)))))

;; --- graph export ---------------------------------------------------------------------

(deftest graph-export-renders-the-artifact
  (let [dot (graph/to-dot (:specs (compiler/compile-definition fbt/definition)))]
    (is (str/starts-with? dot "digraph artifact {"))
    (is (str/includes? dot "\"Batch.SUBMITTED\" -> \"Batch.COMPLETED\""))
    (is (str/includes? dot "style=dashed") "constrained transitions are drawn dashed")
    (is (str/includes? dot "peripheries=2") "terminal states are doubled"))
  (let [dot (graph/hierarchy-dot (:specs (compiler/compile-definition fbt/definition)))]
    (is (str/includes? dot "\"File\" -> \"Batch\""))
    (is (str/includes? dot "\"Operation\" -> \"Attempt\""))))

;; --- replay (design 57) -----------------------------------------------------------------

(deftest audit-replay-reconstructs-history-from-the-log
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission")
      (h/dispatch-effects!))
  (let [r (db/in-tx [tx *ds*] (replay/audit tx "test-tree" "B1"))]
    (is (= "SUBMITTED" (:final-state r)))
    (is (= ["ENRICHMENT_STORED" "SUBMISSION_PENDING"] (mapv :from-state (:transitions r))))
    (is (= {:mainframe-request-id "MF-1"} (:final-data r))
        "folding the recorded patches reproduces the node's data")))

(deftest deterministic-replay-reproduces-handler-output
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission")
      (h/dispatch-effects!))
  (let [r (db/in-tx [tx *ds*] (replay/verify-deterministic tx "test-tree" kt/handlers))]
    (is (:ok? r) (pr-str (:divergences r)))
    (is (pos? (:checked r))))

  (testing "replay never dispatches an effect"
    (let [before (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM effect_attempt"]))]
      (db/in-tx [tx *ds*] (replay/verify-deterministic tx "test-tree" kt/handlers))
      (is (= before (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM effect_attempt"])))))))

(deftest deterministic-replay-detects-a-nondeterministic-handler
  ;; The point of design 58: a handler that reads the wall clock cannot be
  ;; replayed, and replay is what proves it.
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}])
      (h/when-event "B1" "BatchReadyForSubmission"))
  (let [naughty (assoc kt/handlers 'batch/submit
                       (fn [_ctx _ev]
                         (-> (voucha.plan/plan)
                             (voucha.plan/state "SUBMISSION_PENDING")
                             (voucha.plan/patch (list 'assoc-in [:at] (str (System/nanoTime)))))))
        r (db/in-tx [tx *ds*] (replay/verify-deterministic tx "test-tree" naughty))]
    (is (false? (:ok? r)))
    (is (= 1 (count (:divergences r))))
    (is (= "batch/submit" (:handler (first (:divergences r)))))))

(deftest investigation-replay-explains-a-past-transition
  (-> (harness)
      (h/given-tree [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                     {:id "B1" :type "Batch" :state "ENRICHMENT_STORED" :parent "F1"}
                     {:id "TX1" :type "Transaction" :state "ENRICHED" :parent "B1"}])
      (h/when-event "TX1" "TransactionReadyForPosting")
      (h/expect-transitioned))
  (let [tid (:transition-id (first (filter #(= "transaction/post" (:handler-name %))
                                           (db/in-tx [tx *ds*]
                                             (voucha.repo.transition-log/history tx "test-tree" "TX1")))))
        e (db/in-tx [tx *ds*] (replay/explain-transition tx "test-tree" "TX1" tid))]
    (is (= "POSTING" (:to-state e)))
    (is (true? (:context-hash-verified? e))
        "the recorded read-set still hashes to the recorded context hash")
    (is (= 1 (count (:constraints e))))
    (is (true? (:satisfied? (first (:constraints e)))))
    (is (= {:parent-state "ENRICHMENT_STORED"} (:context-recorded e))
        "the transition recorded exactly the parent state its rule read")))
