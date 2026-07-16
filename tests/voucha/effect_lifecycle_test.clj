(ns voucha.effect-lifecycle-test
  "Phase 9, audit finding F2: the effect lifecycle must terminate.

  Design 27 declares statuses the runtime never wrote, and design 16 asks for
  cancellation propagation that had no mechanism. Two holes follow from that:

    - A node that fails leaves its outstanding effects outstanding forever. They
      sit in the operator's backlog, and nothing will ever resolve them.
    - An effect the external system acknowledged and then never completed has no
      timeout of its own. `timeout_schedule` times out a *transition*; it is
      disarmed the moment the node moves on, which acknowledgement does.

  Cancelling an effect does not undo it. The external system is not assumed to
  have forgotten the work, which is why an effect cancelled after it may have
  been sent is flagged for an operator rather than quietly closed."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.adapter :as adapter]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.kernel-test :as kt]
            [voucha.metrics :as metrics]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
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

(defn- attempts-of [name*]
  (db/in-tx [tx *ds*] (effect/attempts tx (:effect-instance-id (the-effect name*)))))

(defn- to-store-effect! [rt]
  (send! rt "B1" "BatchValidationRequested")
  (send! rt "B1" "BatchValidated")
  (send! rt "B1" "BatchEnrichmentRequested")
  (send! rt "B1" "TransactionEnriched")
  (send! rt "B1" "BatchEnrichmentStoreRequested"))

(defn- to-submit-effect! [rt]
  (to-store-effect! rt)
  (dispatcher/run-once! *ds* rt)
  (kernel/drain! *ds* rt)
  (send! rt "B1" "BatchReadyForSubmission"))

(defn- an-hour-from-now [] (Timestamp/from (.plusSeconds (Instant/now) 3600)))

(defn- stranded-effects
  "Effects still outstanding although the node that owns them is finished. Nothing
  will ever consume their outcome, so their existence is the bug F2 describes."
  []
  (db/in-tx [tx *ds*]
    (db/execute! tx (into ["SELECT e.effect_instance_id, e.status FROM effect_instance e
                              JOIN state_node n
                                ON n.tree_id = e.tree_id AND n.node_id = e.owner_node_id
                             WHERE n.status = 'TERMINAL' AND e.status NOT IN (?,?,?,?)"]
                          (vec effect/terminal-statuses)))))

;; --- cancellation on owner terminality ----------------------------------------

(deftest a-failing-node-cancels-an-effect-that-may-have-reached-the-outside-world
  ;; The audit's example: batch SUBMISSION_PENDING times out into FAILED while
  ;; `mainframe.submitBatch` sits in DISPATCHED. Before this fix the effect stayed
  ;; DISPATCHED forever, visible in the backlog and resolvable by nothing.
  (let [mf (fake/effect-adapter [{:outcome :dispatched}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (is (= "DISPATCHED" (:status (the-effect "mainframe.submitBatch"))))

    (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now))
    (kernel/drain! *ds* rt)
    (is (= "FAILED" (state-of "B1")))

    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "CANCELLED" (:status e)) "a terminal node owes no outstanding effects")
      (is (true? (:requires-operator (:failure-payload e)))
          "the mainframe may hold the request; cancelling here does not undo it there")
      (is (= "DISPATCHED" (:prior-status (:failure-payload e)))
          "the history records what it was cancelled out of"))

    (testing "the cancellation is an attempt, so the effect's history explains itself"
      (let [last-attempt (last (attempts-of "mainframe.submitBatch"))]
        (is (= "CANCELLED" (:status last-attempt)))
        (is (re-find #"DISPATCHED" (:error-detail last-attempt)))))

    (testing "an operator still sees the work the external system may hold"
      (let [unresolved (db/in-tx [tx *ds*] (metrics/unresolved-external-work tx))]
        (is (= ["mainframe.submitBatch"] (mapv :effect-name unresolved)))
        (is (= "B1" (:owner-node-id (first unresolved)))))
      (is (empty? (filter #(= "mainframe.submitBatch" (:effect-name %))
                          (db/in-tx [tx *ds*] (metrics/effect-backlog tx))))
          "but it has left the backlog: it is terminal, and nothing will resolve it"))

    (is (empty? (stranded-effects)))))

(deftest cancelling-an-effect-that-never-left-the-runtime-needs-no-operator
  (let [rt (runtime {})]
    (new-tree!)
    (to-store-effect! rt)
    (is (= "CREATED" (:status (the-effect "enrichment.store")))
        "an intent, not yet claimed by any dispatcher")

    (send! rt "B1" "EnrichmentStoreFailed")
    (is (= "FAILED" (state-of "B1")))
    (let [e (the-effect "enrichment.store")]
      (is (= "CANCELLED" (:status e)))
      (is (nil? (:requires-operator (:failure-payload e)))
          "nothing external happened, so nothing external needs reconciling"))
    (is (empty? (db/in-tx [tx *ds*] (metrics/unresolved-external-work tx))))
    (is (empty? (stranded-effects)))))

(deftest a-node-that-completes-normally-cancels-nothing
  (let [mf (fake/effect-adapter [{:outcome :completed :external-request-id "MF-1"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (kernel/drain! *ds* rt)
    (is (= "COMPLETED" (:status (the-effect "mainframe.submitBatch")))
        "a completed effect is never rewritten to CANCELLED")))

;; --- effect-level completion timeout ------------------------------------------

(deftest an-acknowledged-effect-that-never-completes-times-out-and-drives-the-node
  ;; Design 27: acknowledged-but-never-completed is its own path. The
  ;; transition-level timeout cannot cover it -- acknowledgement moved the batch to
  ;; SUBMITTED, which disarmed it.
  (let [mf (fake/effect-adapter [{:outcome :acknowledged :external-request-id "MF-7"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (kernel/drain! *ds* rt)
    (is (= "SUBMITTED" (state-of "B1")))
    (is (= "ACKNOWLEDGED" (:status (the-effect "mainframe.submitBatch"))))
    (is (zero? (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now)))
        "the transition-level timeout was disarmed when the batch left SUBMISSION_PENDING")

    (testing "the effect's own completion timeout has not elapsed yet"
      (is (zero? (dispatcher/fire-effect-timeouts! *ds*)))
      (is (= "ACKNOWLEDGED" (:status (the-effect "mainframe.submitBatch")))))

    (testing "once elapsed, the effect times out and its event drives the node"
      (is (= 1 (dispatcher/fire-effect-timeouts! *ds* (an-hour-from-now))))
      (is (= "TIMED_OUT" (:status (the-effect "mainframe.submitBatch"))))
      (kernel/drain! *ds* rt)
      (is (= "FAILED" (state-of "B1")))
      (is (empty? (stranded-effects))))))

(deftest a-completed-effect-is-never-timed-out
  (let [mf (fake/effect-adapter [{:outcome :completed :external-request-id "MF-2"}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (is (zero? (dispatcher/fire-effect-timeouts! *ds* (an-hour-from-now))))
    (is (= "COMPLETED" (:status (the-effect "mainframe.submitBatch"))))))

;; --- terminal effects refuse late outcomes -------------------------------------

(deftest a-callback-to-a-cancelled-effect-is-refused
  (let [mf (fake/effect-adapter [{:outcome :dispatched}])
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now))
    (kernel/drain! *ds* rt)
    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "CANCELLED" (:status e)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"already terminal"
           (dispatcher/deliver-callback! *ds* {:effect-instance-id (:effect-instance-id e)
                                               :outcome :completed
                                               :payload {:external-batch-id "MF-LATE"}}))
          "a late completion for cancelled work is an operator's problem, not a transition"))))

(deftest a-dispatcher-in-flight-cannot-resurrect-an-effect-cancelled-under-it
  ;; The adapter is called outside the transaction, by design. So an effect can be
  ;; cancelled -- its owner node having failed -- while its adapter is still
  ;; talking to the external system. When the adapter finally answers, applying
  ;; that outcome would move a terminal effect back to a live status, leaving a
  ;; non-terminal effect owned by a terminal node: precisely the F2 bug, rebuilt
  ;; out of a race.
  (let [calling (promise)
        answer (promise)
        ;; An adapter that is still out when the world changes under it.
        mf (reify adapter/EffectAdapter
             (dispatch [_ _]
               (deliver calling true)
               (deref answer 10000 nil)
               {:outcome :acknowledged :external-request-id "MF-LATE"})
             (query-status [_ _] {:outcome :unknown}))
        rt (runtime {:mainframe mf})]
    (new-tree!)
    (to-submit-effect! rt)

    (let [dispatching (future (dispatcher/dispatch-once! *ds* rt))]
      (is (deref calling 10000 false) "the adapter is mid-call")
      (is (= "DISPATCHING" (:status (the-effect "mainframe.submitBatch"))))

      ;; While the adapter is out, the batch times out, fails, and cancels the effect.
      (send! rt "B1" "MainframeBatchTimedOut")
      (is (= "FAILED" (state-of "B1")))
      (is (= "CANCELLED" (:status (the-effect "mainframe.submitBatch"))))

      (deliver answer true)
      @dispatching)

    (let [e (the-effect "mainframe.submitBatch")]
      (is (= "CANCELLED" (:status e))
          "a terminal effect refuses a late outcome; nothing resurrects it"))
    (is (empty? (stranded-effects))
        "otherwise a terminal batch owns a live effect again, and F2 is undone")))

;; --- the compiler validates the declaration -------------------------------------

(deftest an-effect-timeout-event-must-be-declared
  (let [bad (assoc-in fbt/definition [:effects "mainframe.submitBatch" :timeout-event]
                      "NobodyDeclaredThis")]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NobodyDeclaredThis"
                          (compiler/compile-definition bad)))))

(deftest an-effect-timeout-needs-both-a-duration-and-an-event
  (testing "a duration with no event could never fire"
    (let [bad (update-in fbt/definition [:effects "mainframe.submitBatch"] dissoc :timeout-event)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"timeout-event"
                            (compiler/compile-definition bad)))))
  (testing "an event with no duration could never fire either"
    (let [bad (update-in fbt/definition [:effects "mainframe.submitBatch"]
                         dissoc :completion-timeout-ms)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"completion-timeout-ms"
                            (compiler/compile-definition bad))))))
