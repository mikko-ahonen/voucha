(ns voucha.integration-test
  "Phase 8: hardening.

  Everything here is about what happens when the world misbehaves -- concurrent
  workers, crashed processes, wide trees, artifacts that moved on. The unit
  tests prove the kernel is correct when it is left alone; these prove it is
  correct when it is not."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.batch :as app]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.metrics]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.event :as event]
            [voucha.repo.node :as node]
            [voucha.repo.transition-log :as tlog]
            [voucha.runtime :as runtime]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def tree-id "T")

(defn- rt
  ([] (rt {}))
  ([{:keys [mainframe store]}]
   (runtime/runtime {:handlers app/handlers
                     :effect-adapters {"mainframe.submitBatch"
                                       (or mainframe (fake/effect-adapter
                                                      [{:outcome :acknowledged
                                                        :external-request-id "MF-1"}]))}
                     :store-adapters {"enrichment.store" (or store (fake/store-adapter))}
                     :config {:dispatcher {:batch-size 20 :backoff-ms 30 :max-attempts 3}
                              :event {:max-attempts 5}}})))

(defn- install! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition fbt/definition)]
      (artifact/insert! tx a) (:artifact-id a))))

(defn- batch-with-transactions!
  "A batch in ENRICHMENT_PENDING with `n` transactions ready to enrich."
  [r n]
  (let [aid (install!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"}))
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "e1" :tree-id tree-id :target-node-id "F1"
                                :event-type "FileParseRequested" :payload {:filename "f"}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "e2" :tree-id tree-id :target-node-id "F1"
                                :event-type "FileParsed" :payload {:record-count n}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "e3" :tree-id tree-id :target-node-id "F1"
                                :event-type "BatchesCreated" :payload {:batch-ids ["B1"]}}))
    (kernel/drain! *ds* r)
    (let [tx-ids (mapv #(str "TX" %) (range n))]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "e4" :tree-id tree-id :target-node-id "B1"
                                  :event-type "BatchValidationRequested"}))
      (kernel/drain! *ds* r)
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "e5" :tree-id tree-id :target-node-id "B1"
                                  :event-type "BatchValidated"
                                  :payload {:transaction-ids tx-ids}}))
      (kernel/drain! *ds* r)
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id "e6" :tree-id tree-id :target-node-id "B1"
                                  :event-type "BatchEnrichmentRequested"}))
      (kernel/drain! *ds* r)
      ;; Walk every transaction to ENRICHING.
      (doseq [t tx-ids
              [i ev] (map-indexed vector ["TransactionValidationRequested"
                                          "TransactionValidated"
                                          "TransactionEnrichmentRequested"])]
        (db/in-tx [tx *ds*]
          (kernel/submit-event! tx {:event-id (str t "-" i) :tree-id tree-id
                                    :target-node-id t :event-type ev})))
      (kernel/drain! *ds* r)
      tx-ids)))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- counters-of [node-id]
  (get-in (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id)) [:local-data :counters]))

;; --- concurrency -------------------------------------------------------------------

(deftest concurrent-siblings-serialise-through-the-parent-lock
  ;; Two transactions finish enrichment at the same instant. Each folds itself
  ;; into the batch's counters, so both contend on the batch row. One must lose,
  ;; retry, and land -- never be silently dropped.
  (let [r (rt)
        tx-ids (batch-with-transactions! r 2)]
    (doseq [t tx-ids]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id (str "enrich-" t) :tree-id tree-id
                                  :target-node-id t
                                  :event-type "TransactionEnrichmentCompleted"
                                  :payload {:enrichment {}}})))

    (let [results (mapv deref
                        [(future (kernel/drain! *ds* r))
                         (future (kernel/drain! *ds* r))])]
      (is (every? some? results)))

    ;; Any event that lost the race stays RECEIVED and is picked up on the next pass.
    (kernel/drain! *ds* r)

    (is (every? #(= "ENRICHED" (state-of %)) tx-ids))
    (is (= 2 (:tx-enriched (counters-of "B1")))
        "both children are counted exactly once")
    (is (= "ENRICHED" (state-of "B1"))
        "the aggregate rule fired once every child was accounted for")))

(deftest a-lost-race-does-not-lose-the-event
  (let [r (rt)
        tx-ids (batch-with-transactions! r 3)]
    (doseq [t tx-ids]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id (str "enrich-" t) :tree-id tree-id
                                  :target-node-id t
                                  :event-type "TransactionEnrichmentCompleted"
                                  :payload {:enrichment {}}})))
    (mapv deref (repeatedly 3 #(future (kernel/drain! *ds* r))))
    (dotimes [_ 3] (kernel/drain! *ds* r))

    (is (= 3 (:tx-enriched (counters-of "B1"))))
    (is (zero? (count (db/in-tx [tx *ds*] (event/parked tx tree-id))))
        "no event was parked: contention is retried, not treated as poison")
    (testing "each event produced exactly one checkpoint"
      (doseq [t tx-ids]
        (is (= 1 (count (filter #(= "transaction/enriched" (:handler-name %))
                                (db/in-tx [tx *ds*] (tlog/history tx tree-id t))))))))))

(deftest two-runtime-nodes-never-double-transition
  ;; Design 64: identical runtime nodes over one database, claiming with
  ;; FOR UPDATE SKIP LOCKED.
  (let [r (rt)
        tx-ids (batch-with-transactions! r 6)]
    (doseq [t tx-ids]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id (str "enrich-" t) :tree-id tree-id
                                  :target-node-id t
                                  :event-type "TransactionEnrichmentCompleted"
                                  :payload {:enrichment {}}})))
    (mapv deref (repeatedly 4 #(future (kernel/drain! *ds* r))))
    (dotimes [_ 4] (kernel/drain! *ds* r))

    (is (= 6 (:tx-enriched (counters-of "B1"))))
    (is (= "ENRICHED" (state-of "B1")))
    (testing "the batch's own transition happened once, not once per worker"
      (is (= 1 (count (filter #(= "batch/enriched" (:handler-name %))
                              (db/in-tx [tx *ds*] (tlog/history tx tree-id "B1")))))))))

(deftest concurrent-dispatchers-send-an-effect-once
  (let [mainframe (fake/effect-adapter [{:outcome :acknowledged :external-request-id "MF-1"}])
        r (rt {:mainframe mainframe})]
    (batch-with-transactions! r 1)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "en" :tree-id tree-id :target-node-id "TX0"
                                :event-type "TransactionEnrichmentCompleted" :payload {}}))
    (kernel/drain! *ds* r)
    (doseq [[i ev] (map-indexed vector ["BatchEnrichmentStoreRequested"])]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id (str "b" i) :tree-id tree-id :target-node-id "B1"
                                  :event-type ev})))
    (kernel/drain! *ds* r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "sub" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchReadyForSubmission"}))
    (kernel/drain! *ds* r)

    (mapv deref (repeatedly 4 #(future (dispatcher/dispatch-once! *ds* r))))
    (is (= 1 (count (filter #(= :dispatch (:op %)) (fake/calls mainframe))))
        "four dispatchers, one external call")))

;; --- crash and restart ----------------------------------------------------------------

(deftest a-crash-after-the-external-call-leaves-an-uncertain-effect
  ;; The dispatcher sent the request and died before recording the outcome. The
  ;; effect must not be resent blindly: the mainframe may hold it.
  (let [mainframe (fake/effect-adapter [{:throw "process died mid-call"}]
                                       {:outcome :acknowledged :external-request-id "MF-RECOVERED"})
        r (rt {:mainframe mainframe})]
    (batch-with-transactions! r 1)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "en" :tree-id tree-id :target-node-id "TX0"
                                :event-type "TransactionEnrichmentCompleted" :payload {}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "st" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchEnrichmentStoreRequested"}))
    (kernel/drain! *ds* r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "sub" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchReadyForSubmission"}))
    (kernel/drain! *ds* r)

    (dispatcher/run-once! *ds* r)
    (let [e (first (filter #(= "mainframe.submitBatch" (:effect-name %))
                           (db/in-tx [tx *ds*] (effect/by-owner tx tree-id "B1"))))]
      (is (= "ACKNOWLEDGED" (:status e)) "resolved by asking, not by resending")
      (is (= "MF-RECOVERED" (:external-request-id e))))
    (is (= 1 (count (filter #(= :dispatch (:op %)) (fake/calls mainframe))))
        "the request was sent exactly once, despite the crash")))

(deftest restart-resumes-from-the-last-checkpoint
  ;; Design 20: restart is not rerunning the chain, it is resuming from committed
  ;; state. A completed store effect is not rewritten.
  (let [store (fake/store-adapter)
        r (rt {:store store})]
    (batch-with-transactions! r 1)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "en" :tree-id tree-id :target-node-id "TX0"
                                :event-type "TransactionEnrichmentCompleted" :payload {}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "st" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchEnrichmentStoreRequested"}))
    (kernel/drain! *ds* r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "ENRICHMENT_STORED" (state-of "B1")))
    (is (= 1 (count (fake/writes store))))

    (testing "a fresh runtime resumes without redoing completed work"
      (let [r2 (rt {:store store})]
        (kernel/drain! *ds* r2)
        (dispatcher/run-once! *ds* r2)
        (dispatcher/run-once! *ds* r2)
        (is (= 1 (count (fake/writes store))) "the store effect was not rewritten")
        (is (= "ENRICHMENT_STORED" (state-of "B1")) "and the batch did not move backwards")))))

(deftest an-interrupted-drain-leaves-no-partial-transition
  (let [r (rt)
        broken (assoc r :handlers (assoc app/handlers 'batch/store-enrichment
                                         (fn [_ _] (throw (RuntimeException. "killed mid-transition")))))]
    (batch-with-transactions! r 1)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "en" :tree-id tree-id :target-node-id "TX0"
                                :event-type "TransactionEnrichmentCompleted" :payload {}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "st" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchEnrichmentStoreRequested"}))
    (kernel/drain! *ds* broken)

    (is (= "ENRICHED" (state-of "B1")) "no state change")
    (is (empty? (db/in-tx [tx *ds*] (effect/by-owner tx tree-id "B1"))) "no effect intent")
    (is (zero? (:n (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM outbox"]))))
        "no outbox row")

    (testing "and a healthy runtime picks the event straight back up"
      (kernel/drain! *ds* r)
      (is (= "ENRICHMENT_STORING" (state-of "B1"))))))

;; --- scale -------------------------------------------------------------------------------

(deftest a-wide-parent-aggregates-without-counting-children
  ;; Design 68 asked how large child sets stay efficient. Counters are held on
  ;; the parent, so the aggregate rule reads one row, not N.
  (let [r (rt)
        n 150
        tx-ids (batch-with-transactions! r n)]
    (doseq [t tx-ids]
      (db/in-tx [tx *ds*]
        (kernel/submit-event! tx {:event-id (str "enrich-" t) :tree-id tree-id
                                  :target-node-id t
                                  :event-type "TransactionEnrichmentCompleted"
                                  :payload {}})))
    (let [start (System/nanoTime)]
      (dotimes [_ 3] (kernel/drain! *ds* r))
      (let [elapsed-ms (/ (- (System/nanoTime) start) 1e6)]
        (is (= n (:tx-enriched (counters-of "B1"))))
        (is (= "ENRICHED" (state-of "B1")))
        (is (= n (get-in (db/in-tx [tx *ds*] (node/fetch tx tree-id "B1"))
                         [:local-data :child-count])))
        (println (format "  [scale] %d children enriched in %.0f ms" n elapsed-ms))))))

;; --- artifact pinning across versions -------------------------------------------------------

(deftest trees-pinned-to-different-artifacts-coexist
  ;; Decision D10: no migration in the MVP. An old tree runs its own artifact to
  ;; completion while new trees start on the new one.
  (let [r (rt)
        old-aid (install!)
        new-def (assoc-in fbt/definition [:profile :version] "v2")
        new-aid (db/in-tx [tx *ds*]
                  (let [a (compiler/compile-definition new-def)]
                    (artifact/insert! tx a) (:artifact-id a)))]
    (is (not= old-aid new-aid))

    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "old" :artifact-id old-aid :root-node-id "F1"
                               :root-node-type "File" :profile-version "v1"})
      (kernel/create-tree! tx {:tree-id "new" :artifact-id new-aid :root-node-id "F1"
                               :root-node-type "File" :profile-version "v2"})
      (kernel/submit-event! tx {:event-id "o1" :tree-id "old" :target-node-id "F1"
                                :event-type "FileParseRequested" :payload {:filename "old.csv"}})
      (kernel/submit-event! tx {:event-id "n1" :tree-id "new" :target-node-id "F1"
                                :event-type "FileParseRequested" :payload {:filename "new.csv"}}))
    (kernel/drain! *ds* r)

    (let [old-entry (first (db/in-tx [tx *ds*] (tlog/history tx "old" "F1")))
          new-entry (first (db/in-tx [tx *ds*] (tlog/history tx "new" "F1")))]
      (is (= old-aid (:artifact-id old-entry)))
      (is (= new-aid (:artifact-id new-entry)))
      (is (= "PARSING" (:to-state old-entry)))
      (is (= "PARSING" (:to-state new-entry))))))

;; --- settle ---------------------------------------------------------------------------------

(deftest the-runtime-settles
  (let [r (rt)]
    (batch-with-transactions! r 2)
    (db/in-tx [tx *ds*]
      (doseq [t ["TX0" "TX1"]]
        (kernel/submit-event! tx {:event-id (str "en-" t) :tree-id tree-id :target-node-id t
                                  :event-type "TransactionEnrichmentCompleted" :payload {}})))
    (runtime/settle! *ds* r)
    (is (= "ENRICHED" (state-of "B1")))
    (is (empty? (db/in-tx [tx *ds*] (event/claim-pending tx 10)))
        "settle leaves no unprocessed events")))

;; --- observability ------------------------------------------------------------------------

(deftest metrics-report-what-an-operator-must-act-on
  (let [store (fake/store-adapter [{:throw "store down"}])
        r (rt {:store store})]
    (batch-with-transactions! r 1)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "en" :tree-id tree-id :target-node-id "TX0"
                                :event-type "TransactionEnrichmentCompleted" :payload {}}))
    (kernel/drain! *ds* r)
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "st" :tree-id tree-id :target-node-id "B1"
                                :event-type "BatchEnrichmentStoreRequested"}))
    (kernel/drain! *ds* r)
    (dispatcher/run-once! *ds* r)

    (let [snap (db/in-tx [tx *ds*] (voucha.metrics/snapshot tx))]
      (is (zero? (:event-backlog snap)))
      (is (zero? (:parked-events snap)))
      (testing "the failing store effect shows in the backlog"
        (let [[b] (:effect-backlog snap)]
          (is (= "enrichment.store" (:effect-name b)))
          (is (= "DISPATCH_FAILED" (:status b)))
          (is (= 1 (:count b))))))

    (testing "an uncertain effect awaiting an operator is listed separately"
      (db/in-tx [tx *ds*]
        (db/execute-one! tx ["UPDATE effect_instance SET uncertainty_policy = 'manual'"]))
      (Thread/sleep 60)
      (dispatcher/run-once! *ds* r)
      (is (= 1 (count (db/in-tx [tx *ds*] (voucha.metrics/uncertain-effects tx))))))

    (testing "a parked event is reported with its error"
      ;; B1 is ENRICHMENT_STORING, so EnrichmentStoreFailed has a transition to
      ;; run -- and a handler that always throws parks it.
      (let [broken (assoc r :handlers (assoc app/handlers 'batch/failed
                                             (fn [_ _] (throw (RuntimeException. "boom")))))]
        (db/in-tx [tx *ds*]
          (kernel/submit-event! tx {:event-id "p" :tree-id tree-id :target-node-id "B1"
                                    :event-type "EnrichmentStoreFailed"}))
        (dotimes [_ 6] (kernel/drain! *ds* broken))
        (let [parked (db/in-tx [tx *ds*] (voucha.metrics/parked-events tx))]
          (is (= 1 (count parked)))
          (is (re-find #"boom" (:last-error (first parked)))))))

    (testing "the health snapshot renders as one structured log line"
      (is (re-find #":metric \"voucha.health\""
                   (voucha.metrics/log-line (db/in-tx [tx *ds*] (voucha.metrics/snapshot tx))))))))
