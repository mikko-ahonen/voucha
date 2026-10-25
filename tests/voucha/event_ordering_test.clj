(ns voucha.event-ordering-test
  "Events addressed to one node are processed in the order they were received.

  Found by the chaos harness under contention (test plan T3, seed 505). The
  dispatcher sends an IP payment: effect DISPATCHED, `IpPaymentSent` pending for
  the Attempt. The rail answers at once: `IpPaymentFailed` pending for the same
  Attempt. Two kernels: one claims `IpPaymentSent` and is slow inside its
  transaction, holding the event row; the other's SKIP LOCKED claim skips that
  row and takes the *younger* `IpPaymentFailed` -- against an Attempt still in
  ATTEMPT_IP_SENDING, which has no transition for it. Rejected, consumed. Then
  `IpPaymentSent` lands, the Attempt waits in ATTEMPT_IP_WAITING for an answer
  that was thrown away, forever. No invariant fired: nothing was inconsistent,
  only dead.

  The fix: a kernel never claims an event addressed to a node while an older
  event addressed to that node is still pending. Receipt order per node is a
  guarantee, like a queue's. Bubbled (untargeted) aggregation events are
  order-independent by design and unaffected."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.debug :as debug]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.batch :as app]
            [voucha.fake :as fake]
            [voucha.intercept :as intercept]
            [voucha.kernel :as kernel]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.node :as node]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each (fn [f] (tdb/clean-db #(try (f) (finally (intercept/reset!))))))

(defn- runtime []
  {:handlers app/handlers
   :event {:max-attempts 3}
   :dispatcher {:batch-size 10 :backoff-ms 50 :max-attempts 3}
   :effect-adapters {"liquidity.reserve" (fake/effect-adapter [{:outcome :completed}])
                     "liquidity.release" (fake/effect-adapter [{:outcome :completed}])
                     "rail.ip.send"      (fake/effect-adapter [{:outcome :dispatched}])}
   :store-adapters {}})

(defn- payment-tree! []
  (let [aid (db/in-tx [tx *ds*]
              (let [a (compiler/compile-definition fbt/definition)]
                (artifact/insert! tx a) (:artifact-id a)))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id "T" :artifact-id aid :root-node-id "F1" :root-node-type "File"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "F1" :node-id "B1" :node-type "Batch"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "B1" :node-id "TX1" :node-type "Transaction"})
      (kernel/add-child! tx {:tree-id "T" :parent-node-id "TX1" :node-id "P1" :node-type "Payment"}))))

(defn- state-of [nid] (:local-state (db/in-tx [tx *ds*] (node/fetch tx "T" nid))))
(defn- events [status]
  (db/in-tx [tx *ds*] (db/execute! tx ["SELECT event_type, target_node_id, last_error FROM event_log WHERE status = ?" status])))

(deftest a-younger-event-for-a-node-is-not-processed-while-an-older-one-is-in-flight
  (payment-tree!)
  (let [rt (runtime)]
    ;; P1 down the IP rail until the send is CREATED on attempt P1-A0.
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "start" :tree-id "T" :target-node-id "P1"
                                :event-type "PaymentStartCommanded" :payload {:payment-type "IP" :amount 100}}))
    (kernel/drain! *ds* rt)
    (dispatcher/run-once! *ds* rt)          ; liquidity.reserve completes
    (kernel/drain! *ds* rt)                 ; -> PAYMENT_ATTEMPTING_IP, P1-A0 ATTEMPT_IP_SENDING
    (is (= "ATTEMPT_IP_SENDING" (state-of "P1-A0")))

    ;; The send leaves: IpPaymentSent is now pending for P1-A0 ...
    (dispatcher/dispatch-once! *ds* rt)
    ;; ... and the rail answers before any kernel has processed it.
    (let [send (db/in-tx [tx *ds*]
                 (db/execute-one! tx ["SELECT effect_instance_id FROM effect_instance WHERE effect_name = 'rail.ip.send'"]))]
      (dispatcher/deliver-callback! *ds* {:effect-instance-id (:effect_instance_id send)
                                          :outcome :failed :payload {:error "rejected"}}))
    (is (= 2 (count (events "RECEIVED"))) "both events wait for P1-A0, in receipt order")

    ;; Kernel A takes the older event and stalls inside its transaction.
    (debug/block! :transition/before-commit :hold
                  :match #(= "IpPaymentSent" (get-in % [:plan :on] (:event-type (:event %) "IpPaymentSent"))))
    (let [kernel-a (future (kernel/drain! *ds* rt))]
      (Thread/sleep 400)                    ; A is parked at before-commit, holding the event row
      ;; Kernel B drains concurrently. It must NOT process the younger event.
      (kernel/drain! *ds* rt)
      (is (empty? (events "REJECTED"))
          "the younger IpPaymentFailed was not taken while IpPaymentSent was still in flight")
      (debug/signal :hold)
      @kernel-a)

    ;; Now the younger event is processed, in order, against the right state.
    (kernel/drain! *ds* rt)
    (is (= "ATTEMPT_FAILED" (state-of "P1-A0")) "the response was applied after the send, as received")
    (is (empty? (events "RECEIVED")) "nothing left pending")
    (is (empty? (events "REJECTED")) "nothing was thrown away")))
