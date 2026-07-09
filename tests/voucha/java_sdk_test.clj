(ns voucha.java-sdk-test
  "Phase 6: the Java SDK.

  The design's Java examples (sections 38-41) are compiled from real .java
  sources in java-src/ and executed against the real kernel. Run
  `clojure -T:build javac` first.

  The point of these tests is that Java is an authoring surface only: a Java
  handler compiles into the same transition spec, produces the same plan data,
  and lands in the same transition log as a Clojure one."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.replay :as replay]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.node :as node]
            [voucha.repo.transition-log :as tlog]
            [voucha.runtime :as runtime]
            [voucha.sdk.java :as jsdk]
            [voucha.test-db :as tdb :refer [*ds*]])
  (:import (example BatchTransitions)))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def tree-id "JT")

(def scanned (delay (jsdk/scan BatchTransitions)))

(defn- java-definition
  "The standard profile, with the Batch transitions the Java class declares
  substituted for the profile's own. Everything else stays as it was."
  []
  (let [java-transitions (:transitions @scanned)
        claimed (into #{} (map (juxt :node-type :from :on)) java-transitions)]
    (update fbt/definition :transitions
            (fn [ts] (into (vec (remove #(claimed ((juxt :node-type :from :on) %)) ts))
                           java-transitions)))))

(defn- clojure-handlers []
  ;; The non-Batch handlers still come from Clojure; only Batch is authored in Java.
  (require 'voucha.example.batch)
  @(resolve 'voucha.example.batch/handlers))

(defn- rt []
  (runtime/runtime
   {:handlers (merge (clojure-handlers) (:handlers @scanned))
    :effect-adapters {"mainframe.submitBatch"
                      (fake/effect-adapter [{:outcome :acknowledged
                                             :external-request-id "MF-JAVA-1"}])}
    :store-adapters {"enrichment.store" (fake/store-adapter)}
    :config {:dispatcher {:batch-size 10 :backoff-ms 20 :max-attempts 3}}}))

(defn- install! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition (java-definition))]
      (artifact/insert! tx a) (:artifact-id a))))

(defn- send! [r node-id event-type payload]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id tree-id
                              :target-node-id node-id :event-type event-type
                              :payload payload}))
  (kernel/drain! *ds* r))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- data-of [node-id]
  (:local-data (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

;; --- scanning ------------------------------------------------------------------

(deftest annotations-become-transition-specs
  (let [{:keys [transitions handlers]} @scanned
        submit (first (filter #(= "BatchReadyForSubmission" (:on %)) transitions))]
    (is (= 6 (count transitions)))
    (is (= {:node-type "Batch" :from "ENRICHMENT_STORED" :on "BatchReadyForSubmission"
            :to "SUBMISSION_PENDING"
            :handler 'BatchTransitions/submit
            :effects ["mainframe.submitBatch"]
            :await ["MainframeBatchAcknowledged"]}
           submit))
    (is (contains? handlers 'BatchTransitions/submit))))

(deftest scanning-is-order-stable
  (testing "the artifact id must not depend on JVM reflection order"
    (is (= (mapv :handler (:transitions (jsdk/scan BatchTransitions)))
           (mapv :handler (:transitions (jsdk/scan BatchTransitions)))))))

(deftest a-java-definition-compiles
  (let [errors (compiler/validate (java-definition))]
    (is (empty? errors) (compiler/explain errors))))

;; --- execution ------------------------------------------------------------------

(deftest java-handlers-run-on-the-kernel
  ;; The design's sections 38-41, executed.
  (let [r (rt)
        aid (install!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"}))
    (send! r "F1" "FileParseRequested" {:filename "java.csv"})
    (send! r "F1" "FileParsed" {:record-count 1})
    (send! r "F1" "BatchesCreated" {:batch-ids ["B1"]})

    (testing "a Java transition creates child nodes and reads its own patch back"
      (send! r "B1" "BatchValidationRequested" {})
      (send! r "B1" "BatchValidated" {:transaction-ids ["TX1"]})
      (is (= "VALIDATED" (state-of "B1")))
      (is (= 1 (:validated-count (data-of "B1"))))
      (is (= 1 (:child-count (data-of "B1"))))
      (is (= "CREATED" (state-of "TX1"))))

    (send! r "B1" "BatchEnrichmentRequested" {})
    (send! r "TX1" "TransactionValidationRequested" {})
    (send! r "TX1" "TransactionValidated" {})
    (send! r "TX1" "TransactionEnrichmentRequested" {})
    (send! r "TX1" "TransactionEnrichmentCompleted" {:enrichment {}})
    (is (= "ENRICHED" (state-of "B1")))

    (testing "design 41: .store(...) creates a store effect, it does not write"
      (send! r "B1" "BatchEnrichmentStoreRequested" {})
      (is (= "ENRICHMENT_STORING" (state-of "B1")))
      (let [[e] (db/in-tx [tx *ds*] (effect/by-owner tx tree-id "B1"))]
        (is (= "enrichment.store" (:effect-name e)))
        (is (= "CREATED" (:status e)))
        (is (= 1 (:enriched (:request-payload e)))
            "the Java handler read the kernel's aggregate counter"))
      (dispatcher/run-once! *ds* r)
      (kernel/drain! *ds* r)
      (is (= "ENRICHMENT_STORED" (state-of "B1"))))

    (testing "design 38: .call(...) creates an effect intent and arms a timeout"
      (send! r "B1" "BatchReadyForSubmission" {})
      (is (= "SUBMISSION_PENDING" (state-of "B1")))
      (let [e (first (filter #(= "mainframe.submitBatch" (:effect-name %))
                             (db/in-tx [tx *ds*] (effect/by-owner tx tree-id "B1"))))]
        (is (= "CREATED" (:status e)) "no I/O happened inside the transition")
        (is (= "B1" (:batch-id (:request-payload e)))))
      (is (= 1 (:n (db/in-tx [tx *ds*]
                     (db/execute-one! tx ["SELECT COUNT(*) AS n FROM timeout_schedule
                                            WHERE status = 'PENDING'"]))))))

    (testing "design 39: the acknowledgement's external id enters node state"
      (dispatcher/run-once! *ds* r)
      (kernel/drain! *ds* r)
      (is (= "SUBMITTED" (state-of "B1")))
      (is (= "MF-JAVA-1" (:mainframe-request-id (data-of "B1")))))

    (testing "design 40: completion, with the hierarchy still enforced"
      (send! r "TX1" "TransactionReadyForPosting" {})
      (send! r "TX1" "TransactionPosted" {:posting-id "L1"})
      ;; The mainframe answers later, carrying the external batch id. Its
      ;; callback becomes the MainframeBatchCompleted event the Java handler
      ;; consumes -- there is no separate manual step.
      (dispatcher/deliver-callback! *ds* {:external-request-id "MF-JAVA-1"
                                          :outcome :completed
                                          :payload {:external-batch-id "EXT-JAVA"}})
      (kernel/drain! *ds* r)
      (is (= "COMPLETED" (state-of "B1")))
      (is (= "EXT-JAVA" (:external-batch-id (data-of "B1"))))
      (is (= "COMPLETED" (state-of "F1")) "and it bubbled to the file"))

    (testing "the transition log names the Java handler like any other"
      (is (contains? (set (map :handler-name (db/in-tx [tx *ds*] (tlog/history tx tree-id "B1"))))
                     "BatchTransitions/submit")))

    (testing "Java handlers are deterministic and replay reproduces them"
      (let [result (db/in-tx [tx *ds*]
                     (replay/verify-deterministic
                      tx tree-id (merge (clojure-handlers) (:handlers @scanned))))]
        (is (:ok? result) (pr-str (:divergences result)))))))

(deftest a-java-handler-may-not-emit-an-unpermitted-effect
  ;; The artifact governs, whatever the language. Batch may emit these two;
  ;; nothing else, and no annotation can grant it.
  (let [specs (:specs (compiler/compile-definition (java-definition)))]
    (is (= ["enrichment.store" "mainframe.submitBatch"]
           (:may-emit-effects (compiler/node-type-spec specs "Batch"))))))

(deftest the-compiler-rejects-a-java-transition-that-lies
  ;; An annotation claiming an await the effect cannot produce is caught at
  ;; compile time, exactly as it would be for a Clojure definition.
  (let [d (update (java-definition) :transitions
                  (fn [ts] (mapv (fn [t] (if (= "BatchReadyForSubmission" (:on t))
                                           (assoc t :await ["EnrichmentStored"])
                                           t))
                                 ts)))
        codes (set (map :code (compiler/validate d)))]
    (is (contains? codes :invalid-effect-completion-mapping))))
