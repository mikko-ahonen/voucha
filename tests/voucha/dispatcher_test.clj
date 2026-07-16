(ns voucha.dispatcher-test
  "Phase 4: the effect lifecycle, uncertainty policies, and timeouts.

  The kernel proved that effects are created as intents. These tests prove what
  happens after commit: that dispatch is idempotent, that acknowledgement is a
  distinct state from completion, and -- the point of decision D8 -- that an
  unknown outcome is never resolved by blindly calling the endpoint again."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.kernel-test :as kt]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.event :as event]
            [voucha.repo.node :as node]
            [voucha.test-db :as tdb :refer [*ds*]])
  (:import (java.sql Timestamp)
           (java.time Instant)))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(defn- runtime
  [{:keys [mainframe store] :or {store (fake/store-adapter)}}]
  {:handlers kt/handlers
   :event {:max-attempts 3}
   :dispatcher {:batch-size 10 :backoff-ms 60 :max-attempts 3}
   :effect-adapters {"mainframe.submitBatch" mainframe}
   :store-adapters {"enrichment.store" store}})

(defn- new-tree! []
  (let [aid (db/in-tx [tx *ds*]
              (let [a (compiler/compile-definition fbt/definition)]
                (artifact/insert! tx a) (:artifact-id a)))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"}))
    aid))

(defn- send! [rt node-id event-type]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id "T"
                              :target-node-id node-id :event-type event-type}))
  (kernel/drain! *ds* rt))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx "T" node-id))))

(defn- the-effect [name*]
  (first (filter #(= name* (:effect-name %))
                 (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1")))))

(defn- to-store-effect!
  "Drive the batch to the point where a store effect is outstanding."
  [rt]
  (send! rt "B1" "BatchValidationRequested")
  (send! rt "B1" "BatchValidated")
  (send! rt "B1" "BatchEnrichmentRequested")
  (send! rt "B1" "TransactionEnriched")     ; no children: aggregate vacuously satisfied
  (send! rt "B1" "BatchEnrichmentStoreRequested"))

(defn- to-submit-effect!
  [rt]
  (to-store-effect! rt)
  (dispatcher/run-once! *ds* rt)
  (kernel/drain! *ds* rt)
  (send! rt "B1" "BatchReadyForSubmission"))

;; --- store effects ---------------------------------------------------------------

(deftest a-store-effect-writes-then-completes-and-resumes-the-node
  (let [store (fake/store-adapter)
        rt (runtime {:store store})]
    (new-tree!)
    (to-store-effect! rt)
    (is (= "ENRICHMENT_STORING" (state-of "B1")))
    (is (= "CREATED" (:status (the-effect "enrichment.store"))))

    (dispatcher/run-once! *ds* rt)
    (is (= "COMPLETED" (:status (the-effect "enrichment.store"))))
    (is (= 1 (count (fake/writes store))))
    (is (= "ENRICHMENT_STORING" (state-of "B1"))
        "the node has not moved yet: the completion event exists but is unprocessed")

    (kernel/drain! *ds* rt)
    (is (= "ENRICHMENT_STORED" (state-of "B1"))
        "the completion event drives the transition, like any other event")))

(deftest a-store-write-is-recorded-and-idempotent
  (let [store (fake/store-adapter)
        rt (runtime {:store store})]
    (new-tree!)
    (to-store-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (let [e (the-effect "enrichment.store")
          writes (db/in-tx [tx *ds*] (effect/writes tx (:effect-instance-id e)))]
      (is (= 1 (count writes)))
      (testing "re-running the same write is a no-op under the unique constraint"
        (db/in-tx [tx *ds*]
          (effect/write-logged! tx {:write-id "other-id"
                                    :effect-instance-id (:effect-instance-id e)
                                    :target "enrichment_store" :record-key "B1"
                                    :payload {:different "payload"}}))
        (is (= 1 (count (db/in-tx [tx *ds*] (effect/writes tx (:effect-instance-id e))))))))))

;; --- acknowledgement is a distinct state ------------------------------------------

(deftest acknowledgement-precedes-completion
  ;; Design 27: systems that return a request id before finishing the work need
  ;; ACKNOWLEDGED as a first-class state, or the node advances on a promise.
  (let [mf (fake/effect-adapter [{:outcome :acknowledged :external-request-id "MF-REQ-1"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (is (= "SUBMISSION_PENDING" (state-of "B1")))

    (dispatcher/run-once! *ds* rt)
    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "ACKNOWLEDGED" (:status e)))
      (is (= "MF-REQ-1" (:external-request-id e))
          "the durable external identifier is stored, not hidden in the adapter"))

    (kernel/drain! *ds* rt)
    (is (= "SUBMITTED" (state-of "B1")))
    (is (= "MF-REQ-1" (:mainframe-request-id
                       (:local-data (db/in-tx [tx *ds*] (node/fetch tx "T" "B1")))))
        "the business identifier entered node state through a valid transition")))

(deftest an-effect-is-never-dispatched-twice-once-terminal
  (let [mf (fake/effect-adapter [{:outcome :completed :external-request-id "R1"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (is (= "COMPLETED" (:status (the-effect "mainframe.submitBatch"))))
    (dispatcher/run-once! *ds* rt)
    (dispatcher/run-once! *ds* rt)
    (is (= 1 (count (filter #(= :dispatch (:op %)) (fake/calls mf))))
        "a completed effect is never re-executed (design 29)")))

(deftest effect-intents-are-idempotent-under-the-same-key
  (let [rt (runtime {})]
    (new-tree!)
    (to-store-effect! rt)
    (let [e (the-effect "enrichment.store")]
      (testing "creating the same intent again returns the original row"
        (let [again (db/in-tx [tx *ds*]
                      (effect/insert! tx {:effect-instance-id "a-different-id"
                                          :tree-id "T" :owner-node-id "B1"
                                          :effect-kind :store :effect-name "enrichment.store"
                                          :effect-version "v1" :artifact-id (:artifact-id e)
                                          :idempotency-key (:idempotency-key e)
                                          :correlation-key "B1"
                                          :uncertainty-policy :retry-safe}))]
          (is (= (:effect-instance-id e) again))
          (is (= 1 (count (db/in-tx [tx *ds*] (effect/by-owner tx "T" "B1"))))))))))

;; --- dispatch failure and retry -----------------------------------------------------

(deftest a-retry-safe-effect-retries-with-the-same-idempotency-key
  (let [store (fake/store-adapter [{:throw "connection reset"} {}])
        ;; A backoff long enough that the assertion below is about the backoff and
        ;; not about how long a dispatcher turn happens to take on this machine.
        rt (assoc-in (runtime {:store store}) [:dispatcher :backoff-ms] 1000)]
    (new-tree!)
    (to-store-effect! rt)

    (dispatcher/run-once! *ds* rt)
    (let [e (the-effect "enrichment.store")]
      (is (= "DISPATCH_FAILED" (:status e)))
      (is (= 1 (:retry-count e)))
      (is (= "ENRICHMENT_STORING" (state-of "B1")) "the node waits; it does not fail"))

    (testing "the backoff must elapse before the effect is claimed again"
      (is (empty? (dispatcher/dispatch-once! *ds* rt))
          "claimed immediately, the retry would hammer the failing system"))

    (Thread/sleep 1100)
    (dispatcher/run-once! *ds* rt)
    (is (= "COMPLETED" (:status (the-effect "enrichment.store"))))
    (kernel/drain! *ds* rt)
    (is (= "ENRICHMENT_STORED" (state-of "B1")))))

(deftest a-retry-safe-effect-eventually-fails-terminally
  (let [store (fake/store-adapter [{:throw "still broken"}])
        rt (runtime {:store store})]
    (new-tree!)
    (to-store-effect! rt)
    (dotimes [i 6]
      (dispatcher/run-once! *ds* rt)
      (Thread/sleep (* 70 (inc i))))
    (let [e (the-effect "enrichment.store")]
      (is (= "FAILED" (:status e)))
      (is (<= 3 (:retry-count e))))
    (kernel/drain! *ds* rt)
    (is (= "FAILED" (state-of "B1"))
        "the failure event drives the batch to its declared failure state")
    (testing "every attempt is recorded for the operator"
      (is (<= 3 (count (db/in-tx [tx *ds*]
                         (effect/attempts tx (:effect-instance-id (the-effect "enrichment.store")))))))) ))

;; --- uncertainty (decision D8) ---------------------------------------------------

(deftest an-uncertain-query-policy-effect-asks-rather-than-resubmits
  ;; The mainframe throws after possibly receiving the request. Resubmitting
  ;; could double-post, so the adapter is asked what happened instead.
  (let [mf (fake/effect-adapter [{:throw "socket timeout after send"}]
                                {:outcome :acknowledged :external-request-id "MF-9"})
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)

    (let [ops (map :op (fake/calls mf))]
      (is (= [:dispatch :query-status] ops)
          "exactly one dispatch, then a status query -- never a second dispatch"))
    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "ACKNOWLEDGED" (:status e)))
      (is (= "MF-9" (:external-request-id e))))

    (kernel/drain! *ds* rt)
    (is (= "SUBMITTED" (state-of "B1"))
        "the batch advanced on what actually happened, not on an assumption")))

(deftest an-inconclusive-status-query-backs-off-and-asks-again
  (let [mf (fake/effect-adapter [{:throw "socket timeout"}] {:outcome :unknown})
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "DISPATCHED" (:status e))
          "possibly sent: the honest state, and one only the query path may claim")
      (is (true? (:uncertain (:failure-payload e)))))
    (is (= "SUBMISSION_PENDING" (state-of "B1")) "the node is not advanced on a guess")

    (testing "when the external system can finally answer, the effect resolves"
      (fake/set-status! mf {:outcome :completed :external-request-id "MF-LATE"})
      (Thread/sleep 150)
      (dispatcher/run-once! *ds* rt)
      (is (= "COMPLETED" (:status (the-effect "mainframe.submitBatch"))))
      (is (= 1 (count (filter #(= :dispatch (:op %)) (fake/calls mf))))
          "still only ever one dispatch"))))

(deftest a-manual-policy-effect-parks-for-an-operator
  (let [rt (runtime {})]
    (new-tree!)
    (to-store-effect! rt)
    ;; Rewrite the effect's policy to :manual to exercise the third branch.
    (db/in-tx [tx *ds*]
      (db/execute-one! tx ["UPDATE effect_instance SET uncertainty_policy = 'manual'"]))
    (let [rt (runtime {:store (fake/store-adapter [{:throw "unknown outcome"}])})]
      (dispatcher/run-once! *ds* rt)
      (let [e (the-effect "enrichment.store")]
        (is (= "DISPATCH_FAILED" (:status e)))
        (is (true? (:requires-operator (:failure-payload e))))
        (is (true? (:uncertain (:failure-payload e)))))
      (testing "a parked effect is not retried automatically"
        (Thread/sleep 150)
        (is (empty? (dispatcher/dispatch-once! *ds* rt))
            "no next_attempt_at, so nothing claims it")))))

;; --- timeouts ------------------------------------------------------------------------

(deftest a-due-timeout-becomes-an-event
  (let [mf (fake/effect-adapter [{:outcome :dispatched}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (is (= "SUBMISSION_PENDING" (state-of "B1")))
    (dispatcher/run-once! *ds* rt)
    (is (= "DISPATCHED" (:status (the-effect "mainframe.submitBatch")))
        "sent, with no acknowledgement yet")

    (testing "the timeout does not fire before it is due"
      (is (zero? (dispatcher/fire-due-timeouts! *ds*)))
      (is (= "SUBMISSION_PENDING" (state-of "B1"))))

    (testing "once due, it fires as an ordinary event"
      (is (= 1 (dispatcher/fire-due-timeouts!
                *ds* (Timestamp/from (.plusSeconds (Instant/now) 3600)))))
      (kernel/drain! *ds* rt)
      (is (= "FAILED" (state-of "B1"))))))

(deftest an-acknowledged-effect-disarms-its-timeout
  (let [mf (fake/effect-adapter [{:outcome :acknowledged :external-request-id "R"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (kernel/drain! *ds* rt)
    (is (= "SUBMITTED" (state-of "B1")))
    (is (zero? (dispatcher/fire-due-timeouts!
                *ds* (Timestamp/from (.plusSeconds (Instant/now) 3600))))
        "a stale timeout must not fire against a node that already moved on")))

;; --- crash safety ----------------------------------------------------------------------

(deftest a-duplicate-completion-event-is-absorbed
  ;; A dispatcher that crashes after the external call and before its own commit
  ;; will re-run. The event id is derived from the effect, so the second delivery
  ;; is a no-op rather than a second transition.
  (let [mf (fake/effect-adapter [{:outcome :completed :external-request-id "R"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (let [e (the-effect "mainframe.submitBatch")
          n-before (:n (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM event_log"])))]
      (db/in-tx [tx *ds*]
        (event/insert! tx {:event-id (voucha.codec/sha256
                                      (str (:effect-instance-id e) ":MainframeBatchCompleted"))
                           :tree-id "T" :target-node-id "B1"
                           :event-type "MainframeBatchCompleted"}))
      (is (= n-before (:n (db/in-tx [tx *ds*] (db/execute-one! tx ["SELECT COUNT(*) AS n FROM event_log"]))))
          "the duplicate event was absorbed by the event_log primary key"))))

(deftest run-once-is-safe-to-call-with-nothing-to-do
  (let [rt (runtime {})]
    (new-tree!)
    (is (= {:dispatched [] :timeouts 0 :effect-timeouts 0 :outbox 0}
           (dispatcher/run-once! *ds* rt)))))
