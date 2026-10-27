(ns voucha.order-example-test
  "The small order example, end to end: the happy path, a short order, a
  declined payment, and an empty order."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.order :as order]
            [voucha.fake :as fake]
            [voucha.invariants :as inv]
            [voucha.kernel :as kernel]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.node :as node]
            [voucha.runtime :as runtime]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def ^:private tree-id "O")

(defn- ok [] {:outcome :completed})

(defn- rt
  "Every effect succeeds unless `overrides` says otherwise."
  ([] (rt {}))
  ([overrides]
   (runtime/runtime
    {:handlers order/handlers
     :effect-adapters (merge {"inventory.reserve" (fake/effect-adapter [{:outcome :completed :payload {:reservation "R1"}}])
                              "inventory.release" (fake/effect-adapter [(ok)])
                              "payment.charge"    (fake/effect-adapter [{:outcome :completed :payload {:payment-ref "PAY-1"}}])
                              "shipping.dispatch" (fake/effect-adapter [{:outcome :completed :payload {:tracking "TRK-1"}}])}
                             overrides)
     :config {:dispatcher {:batch-size 25 :backoff-ms 20 :max-attempts 3} :event {:max-attempts 3}}})))

(defn- place-order! [items]
  (let [aid (db/in-tx [tx *ds*]
              (let [a (compiler/compile-definition order/definition)]
                (artifact/insert! tx a) (:artifact-id a)))]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "O1" :root-node-type "Order"})
      (kernel/submit-event! tx {:event-id "placed" :tree-id tree-id :target-node-id "O1"
                                :event-type "OrderPlaced"
                                :payload {:customer "C-9" :items items}}))))

(defn- state-of [nid] (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id nid))))
(defn- data-of [nid] (:local-data (db/in-tx [tx *ds*] (node/fetch tx tree-id nid))))

(def ^:private two-lines
  [{:item-id "O1-L1" :sku "SKU-A" :qty 2 :price 10}
   {:item-id "O1-L2" :sku "SKU-B" :qty 1 :price 25}])

(deftest the-definition-compiles
  (is (empty? (compiler/validate order/definition)) (compiler/explain (compiler/validate order/definition))))

(deftest an-order-is-reserved-charged-and-shipped
  (let [r (rt)]
    (place-order! two-lines)
    (runtime/settle! *ds* r)
    (is (= "ORDER_COMPLETED" (state-of "O1")))
    (is (= "ITEM_RESERVED" (state-of "O1-L1")))
    (is (= "ITEM_RESERVED" (state-of "O1-L2")))
    (testing "the handlers recorded what the outside world told them"
      (is (= 45 (:total (data-of "O1"))))
      (is (= "PAY-1" (:payment-ref (data-of "O1"))))
      (is (= "TRK-1" (:tracking (data-of "O1"))))
      (is (= "R1" (:reservation (data-of "O1-L1")))))
    (testing "the order's counters came from the kernel"
      (is (= 2 (get-in (data-of "O1") [:counters :items-reserved])))
      (is (= 0 (get-in (data-of "O1") [:counters :items-unavailable] 0))))
    (is (:ok? (db/in-tx [tx *ds*] (inv/check-all tx :handlers order/handlers))))))

(deftest an-order-with-an-unavailable-line-releases-its-stock-and-is-cancelled
  (let [reserve (fake/effect-adapter [{:outcome :completed :payload {:reservation "R1"}}
                                      {:outcome :failed :payload {:error "out of stock"}}])
        release (fake/effect-adapter [(ok)])
        charge  (fake/effect-adapter [(ok)])
        r (rt {"inventory.reserve" reserve "inventory.release" release "payment.charge" charge})]
    (place-order! two-lines)
    (runtime/settle! *ds* r)
    (is (= "ORDER_CANCELLED" (state-of "O1")))
    (is (= #{"ITEM_RESERVED" "ITEM_UNAVAILABLE"} #{(state-of "O1-L1") (state-of "O1-L2")}))
    (is (= 1 (count (fake/calls release))) "whatever was reserved is released, by order")
    (is (empty? (fake/calls charge)) "and the customer is never charged")
    (is (:ok? (db/in-tx [tx *ds*] (inv/check-all tx :handlers order/handlers))))))

(deftest a-failed-charge-is-retried-inside-the-charging-state-then-given-up
  ;; ORDER_CHARGING is a composite: the failure, the wait and the retry all happen
  ;; inside it. Each retry is a new charge intent, keyed by attempt.
  (let [charge  (fake/effect-adapter [{:outcome :failed :payload {:error "provider unavailable"}}])
        release (fake/effect-adapter [(ok)])
        ship    (fake/effect-adapter [(ok)])
        r (rt {"payment.charge" charge "inventory.release" release "shipping.dispatch" ship})]
    (place-order! two-lines)
    (runtime/settle! *ds* r)
    (is (= "ORDER_CANCELLED" (state-of "O1")))
    (is (= "provider unavailable" (:cancel-reason (data-of "O1"))))
    (is (= 3 (count (filter #(= :dispatch (:op %)) (fake/calls charge)))) "the first charge and two retries")
    (is (= 1 (count (fake/calls release))))
    (is (empty? (fake/calls ship)))))

(deftest a-failed-charge-that-succeeds-on-retry-ships
  (let [charge (fake/effect-adapter [{:outcome :failed :payload {:error "provider unavailable"}}
                                     {:outcome :completed :payload {:payment-ref "PAY-2"}}])
        r (rt {"payment.charge" charge})]
    (place-order! two-lines)
    (runtime/settle! *ds* r)
    (is (= "ORDER_COMPLETED" (state-of "O1")))
    (is (= "PAY-2" (:payment-ref (data-of "O1"))))
    (is (= 1 (:charge-attempts (data-of "O1"))))))

(deftest an-operator-can-cancel-from-anywhere-inside-charging
  ;; One transition declared on the composite ORDER_CHARGING covers both of its
  ;; sub-states. Here the order is waiting to retry a charge; the cancel lands.
  (let [charge  (fake/effect-adapter [{:outcome :failed :payload {:error "provider unavailable"}}])
        release (fake/effect-adapter [(ok)])
        r (rt {"payment.charge" charge "inventory.release" release})]
    (place-order! two-lines)
    (kernel/drain! *ds* r)                       ; validated, items created and commanded
    (dispatcher/run-once! *ds* r) (kernel/drain! *ds* r)   ; reserved -> deciding -> CHARGE_CALLING
    (is (= "ORDER_CHARGE_CALLING" (state-of "O1")) "entering the composite entered its initial sub-state")
    (dispatcher/run-once! *ds* r) (kernel/drain! *ds* r)   ; the charge fails -> CHARGE_RETRY_WAIT -> retry -> CHARGE_CALLING
    (db/in-tx [tx *ds*]
      (kernel/submit-event! tx {:event-id "cancel" :tree-id tree-id :target-node-id "O1"
                                :event-type "OrderCancelRequested" :payload {:reason "customer called"}
                                :operator-id "alice" :operator-reason "customer called"}))
    (runtime/settle! *ds* r)
    (is (= "ORDER_CANCELLED" (state-of "O1")))
    (is (= "customer called" (:cancel-reason (data-of "O1"))))
    (is (= 1 (count (fake/calls release))))
    (is (:ok? (db/in-tx [tx *ds*] (inv/check-all tx :handlers order/handlers))))))

(deftest an-uncertain-charge-is-resolved-by-asking-never-by-charging-again
  (let [charge (fake/effect-adapter [{:throw "gateway timeout"}]
                                    {:outcome :completed :payload {:payment-ref "PAY-LATE"}})
        r (rt {"payment.charge" charge})]
    (place-order! two-lines)
    (runtime/settle! *ds* r)
    (is (= "ORDER_COMPLETED" (state-of "O1")))
    (is (= "PAY-LATE" (:payment-ref (data-of "O1"))))
    (is (= [:dispatch :query-status] (mapv :op (fake/calls charge)))
        "one charge, then a status query; the card was never charged twice")))

(deftest an-empty-order-is-rejected-before-anything-is-reserved
  (let [reserve (fake/effect-adapter [(ok)])
        r (rt {"inventory.reserve" reserve})]
    (place-order! [])
    (runtime/settle! *ds* r)
    (is (= "ORDER_REJECTED" (state-of "O1")))
    (is (empty? (fake/calls reserve)))))
