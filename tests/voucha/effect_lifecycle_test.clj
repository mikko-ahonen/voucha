(ns voucha.effect-lifecycle-test
  "Phase 9, audit finding F2: the effect lifecycle must terminate.

  Design 27 declares statuses the runtime never wrote, and design 16 asks for
  cancellation propagation that had no mechanism. Two holes follow from that:

    - A node that fails leaves its outstanding effects outstanding forever. They
      sit in the operator's backlog, and nothing will ever resolve them.
    - An effect the external system acknowledged and then never completed has no
      timeout of its own. `timeout_schedule` times out a *transition*; it is
      disarmed the moment the node moves on, which dispatch/acknowledgement does.

  Cancelling an effect does not undo it. The external system is not assumed to
  have forgotten the work, which is why an effect cancelled after it may have
  been sent is flagged for an operator rather than quietly closed.

  On the payment-engine profile these properties live on the rails: `rail.ip.send`
  is an asynchronous :query effect that sits DISPATCHED while it waits for a
  callback, owned by an Attempt. An Attempt driven to ATTEMPT_FAILED while its
  send is still DISPATCHED is exactly the audit's example. The reference profile
  declares no effect-level completion timeout, so the timeout tests compile a
  variant that arms one on `rail.ip.send` -- the timeout machinery under test is
  the kernel's, not the profile's."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.adapter :as adapter]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.batch :as app]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.metrics :as metrics]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.node :as node]
            [voucha.repo.outbox :as outbox]
            [voucha.test-db :as tdb :refer [*ds*]])
  (:import (java.sql Timestamp)
           (java.time Instant)))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

;; The reference profile does not arm a completion timeout on any effect (the
;; rails resolve by callback or query). This variant declares one on the IP send,
;; so `fire-effect-timeouts!` -- kernel machinery, not profile policy -- can be
;; exercised. Its timeout event is the rail's own failure event, so an elapsed
;; send drives the attempt to ATTEMPT_FAILED just as a rejection would.
(def ^:private ip-completion-timeout-ms 1800000)

(def ^:private definition-with-ip-timeout
  (-> fbt/definition
      (assoc-in [:effects "rail.ip.send" :completion-timeout-ms] ip-completion-timeout-ms)
      (assoc-in [:effects "rail.ip.send" :timeout-event] "IpPaymentFailed")))

(defn- runtime
  [{:keys [adapters store] :or {store (fake/store-adapter)}}]
  {:handlers app/handlers
   :event {:max-attempts 3}
   :dispatcher {:batch-size 10 :backoff-ms 60 :max-attempts 3}
   :effect-adapters (merge {"liquidity.reserve"          (fake/effect-adapter [{:outcome :completed}])
                            "liquidity.release"          (fake/effect-adapter [{:outcome :completed}])
                            "fcm.screen"                 (fake/effect-adapter [{:outcome :completed}])
                            "provision.reserve"          (fake/effect-adapter [{:outcome :completed}])
                            "provision.releaseAndCredit" (fake/effect-adapter [{:outcome :completed}])
                            "rail.ip.send"               (fake/effect-adapter [{:outcome :dispatched}])
                            "rail.sml.debit"             (fake/effect-adapter [{:outcome :completed}])}
                           adapters)
   :store-adapters {"file.writeReceive" store
                    "file.writeResult"  (fake/store-adapter)}})

(defn- compile-tree! []
  (let [aid (db/in-tx [tx *ds*]
              (let [a (compiler/compile-definition definition-with-ip-timeout)]
                (artifact/insert! tx a) (:artifact-id a)))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"}))
    aid))

(defn- new-tree! [] (compile-tree!))

(defn- payment-tree!
  "File -> Batch -> Transaction -> Payment, built directly, so a Payment can be
  driven through its rails. The Attempt is created by the profile as `P1-A0`."
  []
  (let [aid (compile-tree!)]
    (db/in-tx [tx *ds*]
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "B1" :node-id "TX1" :node-type "Transaction"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "TX1" :node-id "P1" :node-type "Payment"}))
    aid))

(defn- send!
  ([rt node-id event-type] (send! rt node-id event-type {}))
  ([rt node-id event-type payload]
   (db/in-tx [tx *ds*]
     (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id "T"
                               :target-node-id node-id :event-type event-type :payload payload}))
   (kernel/drain! *ds* rt)))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx "T" node-id))))

(defn- the-effect [owner name*]
  (first (filter #(= name* (:effect-name %))
                 (db/in-tx [tx *ds*] (effect/by-owner tx "T" owner)))))

(defn- attempts-of [owner name*]
  (db/in-tx [tx *ds*] (effect/attempts tx (:effect-instance-id (the-effect owner name*)))))

(defn- an-hour-from-now [] (Timestamp/from (.plusSeconds (Instant/now) 3600)))
(defn- now-ts [] (Timestamp/from (Instant/now)))

(defn- to-store-effect! [rt]
  (send! rt "F1" "FileReceived" {:name "f" :batches []}))

(defn- to-ip-send-effect!
  "Drive Payment P1 down the IP rail: P1-A0 in ATTEMPT_IP_SENDING with `rail.ip.send`
  still CREATED."
  [rt]
  (send! rt "P1" "PaymentStartCommanded" {:payment-type "IP" :amount 100})
  (dispatcher/run-once! *ds* rt)
  (kernel/drain! *ds* rt))

(defn- to-sml-debit-effect!
  "Drive Payment P1 down the SML rail: P1-A0 in ATTEMPT_SML_DEBITING with
  `rail.sml.debit` still CREATED."
  [rt]
  (send! rt "P1" "PaymentStartCommanded" {:payment-type "SML" :amount 200})
  (dispatcher/run-once! *ds* rt)
  (kernel/drain! *ds* rt))

(defn- dispatched-ip-send!
  "Get P1-A0 to ATTEMPT_IP_WAITING with `rail.ip.send` DISPATCHED, awaiting a
  callback that never comes."
  [rt]
  (to-ip-send-effect! rt)
  (dispatcher/run-once! *ds* rt)          ; rail.ip.send -> :dispatched (DISPATCHED), IpPaymentSent
  (kernel/drain! *ds* rt))                ; -> ATTEMPT_IP_WAITING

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
  ;; The audit's example: an Attempt in ATTEMPT_IP_WAITING times out into
  ;; ATTEMPT_FAILED while `rail.ip.send` sits in DISPATCHED. Before this fix the
  ;; effect stayed DISPATCHED forever, visible in the backlog and resolvable by
  ;; nothing.
  (let [rt (runtime {})]
    (payment-tree!)
    (dispatched-ip-send! rt)
    (is (= "ATTEMPT_IP_WAITING" (state-of "P1-A0")))
    (is (= "DISPATCHED" (:status (the-effect "P1-A0" "rail.ip.send"))))

    ;; A transition timeout fails the attempt while the send is still outstanding.
    (db/in-tx [tx *ds*]
      (outbox/schedule-timeout! tx {:timeout-id "TO-1" :tree-id "T" :node-id "P1-A0"
                                    :timeout-kind "transition" :event-type "IpPaymentFailed"
                                    :fire-at (now-ts)}))
    (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now))
    (kernel/drain! *ds* rt)
    (is (= "ATTEMPT_FAILED" (state-of "P1-A0")))

    (let [e (the-effect "P1-A0" "rail.ip.send")]
      (is (= "CANCELLED" (:status e)) "a terminal node owes no outstanding effects")
      (is (true? (:requires-operator (:failure-payload e)))
          "the rail may hold the request; cancelling here does not undo it there")
      (is (= "DISPATCHED" (:prior-status (:failure-payload e)))
          "the history records what it was cancelled out of"))

    (testing "the cancellation is an attempt, so the effect's history explains itself"
      (let [last-attempt (last (attempts-of "P1-A0" "rail.ip.send"))]
        (is (= "CANCELLED" (:status last-attempt)))
        (is (re-find #"DISPATCHED" (:error-detail last-attempt)))))

    (testing "an operator still sees the work the external system may hold"
      (let [unresolved (db/in-tx [tx *ds*] (metrics/unresolved-external-work tx))]
        (is (= ["rail.ip.send"] (mapv :effect-name unresolved)))
        (is (= "P1-A0" (:owner-node-id (first unresolved)))))
      (is (empty? (filter #(= "rail.ip.send" (:effect-name %))
                          (db/in-tx [tx *ds*] (metrics/effect-backlog tx))))
          "but it has left the backlog: it is terminal, and nothing will resolve it"))

    (is (empty? (stranded-effects)))))

(deftest cancelling-an-effect-that-never-left-the-runtime-needs-no-operator
  (let [rt (runtime {})]
    (new-tree!)
    (to-store-effect! rt)
    (is (= "CREATED" (:status (the-effect "F1" "file.writeReceive")))
        "an intent, not yet claimed by any dispatcher")

    (send! rt "F1" "ReceiveFileWriteFailed")
    (is (= "FILE_PERMANENT_FAILURE" (state-of "F1")))
    (let [e (the-effect "F1" "file.writeReceive")]
      (is (= "CANCELLED" (:status e)))
      (is (nil? (:requires-operator (:failure-payload e)))
          "nothing external happened, so nothing external needs reconciling"))
    (is (empty? (db/in-tx [tx *ds*] (metrics/unresolved-external-work tx))))
    (is (empty? (stranded-effects)))))

(deftest a-node-that-completes-normally-cancels-nothing
  (let [sml (fake/effect-adapter [{:outcome :completed :external-request-id "SML-1"}])
        rt (runtime {:adapters {"rail.sml.debit" sml}})]
    (payment-tree!)
    (to-sml-debit-effect! rt)
    (dispatcher/run-once! *ds* rt)
    (kernel/drain! *ds* rt)
    (is (= "ATTEMPT_SUCCEEDED" (state-of "P1-A0")))
    (is (= "COMPLETED" (:status (the-effect "P1-A0" "rail.sml.debit")))
        "a completed effect is never rewritten to CANCELLED")))

;; --- effect-level completion timeout ------------------------------------------

(deftest an-acknowledged-effect-that-never-completes-times-out-and-drives-the-node
  ;; Design 27: dispatched-but-never-completed is its own path. The
  ;; transition-level timeout cannot cover it -- the send being dispatched moved
  ;; the attempt to ATTEMPT_IP_WAITING, which disarms any transition timeout.
  (let [rt (runtime {})]
    (payment-tree!)
    (dispatched-ip-send! rt)
    (is (= "ATTEMPT_IP_WAITING" (state-of "P1-A0")))
    (is (= "DISPATCHED" (:status (the-effect "P1-A0" "rail.ip.send"))))
    (is (zero? (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now)))
        "no transition-level timeout covers a node that has left the state that armed one")

    (testing "the effect's own completion timeout has not elapsed yet"
      (is (zero? (dispatcher/fire-effect-timeouts! *ds*)))
      (is (= "DISPATCHED" (:status (the-effect "P1-A0" "rail.ip.send")))))

    (testing "once elapsed, the effect times out and its event drives the node"
      (is (= 1 (dispatcher/fire-effect-timeouts! *ds* (an-hour-from-now))))
      (is (= "TIMED_OUT" (:status (the-effect "P1-A0" "rail.ip.send"))))
      (kernel/drain! *ds* rt)
      (is (= "ATTEMPT_FAILED" (state-of "P1-A0")))
      (is (empty? (stranded-effects))))))

(deftest a-completed-effect-is-never-timed-out
  (let [rt (runtime {})]
    (payment-tree!)
    (dispatched-ip-send! rt)
    (dispatcher/deliver-callback! *ds* {:effect-instance-id (:effect-instance-id (the-effect "P1-A0" "rail.ip.send"))
                                        :outcome :completed
                                        :payload {:rail-ref "IP-REF"}})
    (kernel/drain! *ds* rt)
    (is (= "COMPLETED" (:status (the-effect "P1-A0" "rail.ip.send"))))
    (is (zero? (dispatcher/fire-effect-timeouts! *ds* (an-hour-from-now))))
    (is (= "COMPLETED" (:status (the-effect "P1-A0" "rail.ip.send"))))))

;; --- terminal effects refuse late outcomes -------------------------------------

(deftest a-callback-to-a-cancelled-effect-is-refused
  (let [rt (runtime {})]
    (payment-tree!)
    (dispatched-ip-send! rt)
    (db/in-tx [tx *ds*]
      (outbox/schedule-timeout! tx {:timeout-id "TO-1" :tree-id "T" :node-id "P1-A0"
                                    :timeout-kind "transition" :event-type "IpPaymentFailed"
                                    :fire-at (now-ts)}))
    (dispatcher/fire-due-timeouts! *ds* (an-hour-from-now))
    (kernel/drain! *ds* rt)
    (let [e (the-effect "P1-A0" "rail.ip.send")]
      (is (= "CANCELLED" (:status e)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"already terminal"
           (dispatcher/deliver-callback! *ds* {:effect-instance-id (:effect-instance-id e)
                                               :outcome :completed
                                               :payload {:rail-ref "IP-LATE"}}))
          "a late completion for cancelled work is an operator's problem, not a transition"))))

(deftest a-dispatcher-in-flight-cannot-resurrect-an-effect-cancelled-under-it
  ;; The adapter is called outside the transaction, by design. So an effect can be
  ;; cancelled -- its owner node having failed -- while its adapter is still
  ;; talking to the external system. When the adapter finally answers, applying
  ;; that outcome would move a terminal effect back to a live status, leaving a
  ;; non-terminal effect owned by a terminal node: precisely the F2 bug, rebuilt
  ;; out of a race. The SML rail is synchronous, so its debit can be caught
  ;; mid-call.
  (let [calling (promise)
        answer (promise)
        ;; An adapter that is still out when the world changes under it.
        sml (reify adapter/EffectAdapter
              (dispatch [_ _]
                (deliver calling true)
                (deref answer 10000 nil)
                {:outcome :completed :external-request-id "SML-LATE"})
              (query-status [_ _] {:outcome :unknown}))
        rt (runtime {:adapters {"rail.sml.debit" sml}})]
    (payment-tree!)
    (to-sml-debit-effect! rt)

    (let [dispatching (future (dispatcher/dispatch-once! *ds* rt))]
      (is (deref calling 10000 false) "the adapter is mid-call")
      (is (= "DISPATCHING" (:status (the-effect "P1-A0" "rail.sml.debit"))))

      ;; While the adapter is out, the attempt fails and cancels the effect.
      (send! rt "P1-A0" "SmlDebitFailed")
      (is (= "ATTEMPT_FAILED" (state-of "P1-A0")))
      (is (= "CANCELLED" (:status (the-effect "P1-A0" "rail.sml.debit"))))

      (deliver answer true)
      @dispatching)

    (let [e (the-effect "P1-A0" "rail.sml.debit")]
      (is (= "CANCELLED" (:status e))
          "a terminal effect refuses a late outcome; nothing resurrects it"))
    (is (empty? (stranded-effects))
        "otherwise a terminal attempt owns a live effect again, and F2 is undone")))

;; --- the compiler validates the declaration -------------------------------------

(deftest an-effect-timeout-event-must-be-declared
  ;; An effect that arms a completion timeout must name an event the artifact can
  ;; route when it elapses.
  (let [bad (-> fbt/definition
                (assoc-in [:effects "rail.ip.send" :completion-timeout-ms] 30000)
                (assoc-in [:effects "rail.ip.send" :timeout-event] "NobodyDeclaredThis"))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NobodyDeclaredThis"
                          (compiler/compile-definition bad)))))

(deftest an-effect-timeout-needs-both-a-duration-and-an-event
  (let [with-timeout (-> fbt/definition
                         (assoc-in [:effects "rail.ip.send" :completion-timeout-ms] 30000)
                         (assoc-in [:effects "rail.ip.send" :timeout-event] "IpPaymentFailed"))]
    (testing "a duration with no event could never fire"
      (let [bad (update-in with-timeout [:effects "rail.ip.send"] dissoc :timeout-event)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"timeout-event"
                              (compiler/compile-definition bad)))))
    (testing "an event with no duration could never fire either"
      (let [bad (update-in with-timeout [:effects "rail.ip.send"] dissoc :completion-timeout-ms)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"completion-timeout-ms"
                              (compiler/compile-definition bad)))))))
