(ns voucha.example.order
  "A small example: an order and its line items.

      Order -> Item

  An order is placed with a list of items. Each item reserves its stock; when
  every item has either reserved or turned out to be unavailable, the order
  either charges the customer and ships, or releases what was reserved and is
  cancelled. Two levels, four effects, one aggregation. The SEPA example in
  `voucha.example.batch` is the full-size one; this is the one to read first.

  The definition and the handlers live in one file, which is all a small process
  needs: `(def app ...)` at the bottom is what `voucha dev` and `voucha compile`
  take."
  (:require [voucha.plan :as plan]))

;; --- the definition -----------------------------------------------------------

(def definition
  {:profile {:name "order" :version "v1"}

   :events #{;; Order
             "OrderPlaced" "OrderValid" "OrderRejected"
             "ItemSettled" "OrderAllReserved" "OrderShort"
             "PaymentCharged" "PaymentDeclined"
             "OrderShipped" "ShippingFailed"
             "StockReleased" "StockReleaseFailed"
             ;; Item
             "ItemReserveCommanded" "ItemReserved" "ItemOutOfStock"}

   :effects
   {;; Reserve one line's stock. Safe to resend: the warehouse deduplicates on
    ;; the item id we send, so an unknown outcome is simply tried again.
    "inventory.reserve"
    {:version "v1" :kind :external
     :idempotency-key [:tree-id :node-id] :correlation-key :node-id
     :uncertainty-policy :retry-safe
     :completion-event "ItemReserved"
     :failure-event    "ItemOutOfStock"}

    ;; Release everything reserved for an order. Keyed by order, so the handler
    ;; need not know which lines succeeded.
    "inventory.release"
    {:version "v1" :kind :external
     :idempotency-key [:tree-id :node-id] :correlation-key :node-id
     :uncertainty-policy :retry-safe
     :completion-event "StockReleased"
     :failure-event    "StockReleaseFailed"}

    ;; Charging twice is the one thing that must never happen, so an unknown
    ;; outcome is resolved by asking the payment provider, never by resending.
    "payment.charge"
    {:version "v1" :kind :external
     :idempotency-key [:tree-id :node-id] :correlation-key :node-id
     :uncertainty-policy :query :status-query "payment.status"
     :completion-event "PaymentCharged"
     :failure-event    "PaymentDeclined"}

    "shipping.dispatch"
    {:version "v1" :kind :external
     :idempotency-key [:tree-id :node-id] :correlation-key :node-id
     :uncertainty-policy :retry-safe
     :completion-event "OrderShipped"
     :failure-event    "ShippingFailed"}}

   :node-types
   {"Order"
    {:may-contain ["Item"]
     :initial-state "ORDER_NEW"
     :states ["ORDER_NEW" "ORDER_VALIDATING" "ORDER_RESERVING" "ORDER_DECIDING"
              "ORDER_CHARGING" "ORDER_SHIPPING" "ORDER_RELEASING"
              "ORDER_COMPLETED" "ORDER_CANCELLED" "ORDER_REJECTED" "ORDER_SHIPPING_FAILED"]
     :terminal-states ["ORDER_COMPLETED" "ORDER_CANCELLED" "ORDER_REJECTED" "ORDER_SHIPPING_FAILED"]
     :failure-state "ORDER_CANCELLED"
     :may-emit-effects ["inventory.release" "payment.charge" "shipping.dispatch"]
     ;; What the order knows about its items: how many reserved, how many could not.
     :counters {:items-reserved    {:child-type "Item" :when-child-enters ["ITEM_RESERVED"]}
                :items-unavailable {:child-type "Item" :when-child-enters ["ITEM_UNAVAILABLE"]}}}

    "Item"
    {:may-contain []
     :initial-state "ITEM_NEW"
     :states ["ITEM_NEW" "ITEM_RESERVING" "ITEM_RESERVED" "ITEM_UNAVAILABLE"]
     :terminal-states ["ITEM_RESERVED" "ITEM_UNAVAILABLE"]
     :failure-state "ITEM_UNAVAILABLE"
     :may-emit-effects ["inventory.reserve"]}}

   :transitions
   [;; An order with no lines is rejected before anything is reserved.
    {:node-type "Order" :from "ORDER_NEW" :on "OrderPlaced" :to "ORDER_VALIDATING"
     :handler 'order/placed :emit ["OrderValid" "OrderRejected"]}
    {:node-type "Order" :from "ORDER_VALIDATING" :on "OrderRejected" :to "ORDER_REJECTED"
     :handler 'order/rejected}
    ;; One Item child per line, each told to reserve its stock.
    {:node-type "Order" :from "ORDER_VALIDATING" :on "OrderValid" :to "ORDER_RESERVING"
     :handler 'order/reserve}
    ;; Every item has settled one way or the other: decide.
    {:node-type "Order" :from "ORDER_RESERVING" :on "ItemSettled" :to "ORDER_DECIDING"
     :handler 'order/decide :emit ["OrderAllReserved" "OrderShort"]
     :requires [{:constraint :counters-cover-children :counters [:items-reserved :items-unavailable]}]}
    {:node-type "Order" :from "ORDER_DECIDING" :on "OrderAllReserved" :to "ORDER_CHARGING"
     :handler 'order/charge :effects ["payment.charge"] :await ["PaymentCharged"]}
    {:node-type "Order" :from "ORDER_DECIDING" :on "OrderShort" :to "ORDER_RELEASING"
     :handler 'order/release :effects ["inventory.release"] :await ["StockReleased"]}
    {:node-type "Order" :from "ORDER_CHARGING" :on "PaymentCharged" :to "ORDER_SHIPPING"
     :handler 'order/ship :effects ["shipping.dispatch"] :await ["OrderShipped"]}
    {:node-type "Order" :from "ORDER_CHARGING" :on "PaymentDeclined" :to "ORDER_RELEASING"
     :handler 'order/release :effects ["inventory.release"] :await ["StockReleased"]}
    {:node-type "Order" :from "ORDER_SHIPPING" :on "OrderShipped" :to "ORDER_COMPLETED"
     :handler 'order/completed}
    ;; Charged but not shipped: a person has to sort this one out.
    {:node-type "Order" :from "ORDER_SHIPPING" :on "ShippingFailed" :to "ORDER_SHIPPING_FAILED"
     :handler 'order/shipping-failed}
    {:node-type "Order" :from "ORDER_RELEASING" :on "StockReleased" :to "ORDER_CANCELLED"
     :handler 'order/cancelled}
    ;; The release itself failed: the order is still cancelled, and the stock
    ;; is flagged for someone to reconcile. A failure must still end the order.
    {:node-type "Order" :from "ORDER_RELEASING" :on "StockReleaseFailed" :to "ORDER_CANCELLED"
     :handler 'order/cancelled-unreleased}

    {:node-type "Item" :from "ITEM_NEW" :on "ItemReserveCommanded" :to "ITEM_RESERVING"
     :handler 'item/reserve :effects ["inventory.reserve"] :await ["ItemReserved"]
     :requires [{:constraint :parent-state :allowed ["ORDER_RESERVING"]}]}
    {:node-type "Item" :from "ITEM_RESERVING" :on "ItemReserved" :to "ITEM_RESERVED"
     :handler 'item/reserved :emit ["ItemSettled"]}
    {:node-type "Item" :from "ITEM_RESERVING" :on "ItemOutOfStock" :to "ITEM_UNAVAILABLE"
     :handler 'item/unavailable :emit ["ItemSettled"]}]

   ;; An item's settle event goes up to its order; until every item has
   ;; settled, the order's rule is not met and the event is ignored, not rejected.
   :routing [{:event "ItemSettled" :from-node-type "Item" :to-node-type "Order"
              :scope :upward :on-unsatisfied :ignore}]

   :chain-views
   {"OrderChain"
    {:node-type "Order"
     :steps [{:name "Validate" :active-states ["ORDER_NEW" "ORDER_VALIDATING"]
              :complete-states ["ORDER_RESERVING" "ORDER_DECIDING" "ORDER_CHARGING" "ORDER_SHIPPING"
                                "ORDER_RELEASING" "ORDER_COMPLETED" "ORDER_CANCELLED" "ORDER_SHIPPING_FAILED"]
              :failed-states ["ORDER_REJECTED"]}
             {:name "Reserve" :active-states ["ORDER_RESERVING" "ORDER_DECIDING"]
              :complete-states ["ORDER_CHARGING" "ORDER_SHIPPING" "ORDER_COMPLETED" "ORDER_SHIPPING_FAILED"]
              :failed-states ["ORDER_RELEASING" "ORDER_CANCELLED"]
              :progress-counters [:items-reserved :items-unavailable]}
             {:name "Charge" :active-states ["ORDER_CHARGING"]
              :complete-states ["ORDER_SHIPPING" "ORDER_COMPLETED" "ORDER_SHIPPING_FAILED"]
              :failed-states ["ORDER_RELEASING" "ORDER_CANCELLED"]}
             {:name "Ship" :active-states ["ORDER_SHIPPING"]
              :complete-states ["ORDER_COMPLETED"]
              :failed-states ["ORDER_SHIPPING_FAILED"]}]}}})

;; --- the handlers ---------------------------------------------------------------
;; Each one is a pure function of the context and the event, returning a plan.

(defn- node-id [ctx] (get-in ctx [:node :node-id]))
(defn- data    [ctx] (get-in ctx [:node :local-data]))
(defn- counter [ctx k] (get-in (data ctx) [:counters k] 0))

(defn placed
  "Remember the lines and the customer; an order with no lines is rejected."
  [ctx ev]
  (let [{:keys [customer items]} (:payload ev)]
    (-> (plan/plan)
        (plan/state "ORDER_VALIDATING")
        (plan/patch (list 'assoc-in [:customer] customer)
                    (list 'assoc-in [:items] (vec items)))
        (plan/emit-to (node-id ctx) (if (seq items) "OrderValid" "OrderRejected")))))

(defn rejected [_ctx _ev]
  (-> (plan/plan) (plan/state "ORDER_REJECTED")
      (plan/patch (list 'assoc-in [:reason] "an order needs at least one line"))))

(defn reserve
  "One Item child per line, each commanded to reserve. The children are created
  and commanded in this same plan; the kernel creates them before the command
  is delivered."
  [ctx _ev]
  (reduce (fn [p {:keys [item-id] :as line}]
            (-> p
                (plan/child item-id "Item")
                (plan/emit-to item-id "ItemReserveCommanded" line)))
          (-> (plan/plan) (plan/state "ORDER_RESERVING"))
          (:items (data ctx))))

(defn decide
  "Every item has settled. All reserved: charge. Any unavailable: release and
  cancel. The counters are the kernel's; the handler only reads them."
  [ctx _ev]
  (-> (plan/plan)
      (plan/state "ORDER_DECIDING")
      (plan/emit-to (node-id ctx)
                    (if (zero? (counter ctx :items-unavailable)) "OrderAllReserved" "OrderShort"))))

(defn charge [ctx _ev]
  (let [total (reduce + 0 (map #(* (:qty %) (:price %)) (:items (data ctx))))]
    (-> (plan/plan)
        (plan/state "ORDER_CHARGING")
        (plan/patch (list 'assoc-in [:total] total))
        (plan/call "payment.charge" {:order-id (node-id ctx) :customer (:customer (data ctx)) :amount total})
        (plan/await* "PaymentCharged"))))

(defn ship [ctx ev]
  (-> (plan/plan)
      (plan/state "ORDER_SHIPPING")
      (plan/patch (list 'assoc-in [:payment-ref] (get-in ev [:payload :payment-ref])))
      (plan/call "shipping.dispatch" {:order-id (node-id ctx) :items (:items (data ctx))})
      (plan/await* "OrderShipped")))

(defn completed [_ctx ev]
  (-> (plan/plan) (plan/state "ORDER_COMPLETED")
      (plan/patch (list 'assoc-in [:tracking] (get-in ev [:payload :tracking])))))

(defn shipping-failed [_ctx ev]
  (-> (plan/plan) (plan/state "ORDER_SHIPPING_FAILED")
      (plan/patch (list 'assoc-in [:reason] (get-in ev [:payload :error])))))

(defn release
  "Used both when stock was short and when the payment was declined: the plan is
  the same, release whatever this order reserved."
  [ctx ev]
  (-> (plan/plan)
      (plan/state "ORDER_RELEASING")
      (plan/patch (list 'assoc-in [:cancel-reason] (or (get-in ev [:payload :error]) "stock unavailable")))
      (plan/call "inventory.release" {:order-id (node-id ctx)})
      (plan/await* "StockReleased")))

(defn cancelled [_ctx _ev]
  (-> (plan/plan) (plan/state "ORDER_CANCELLED")))

(defn cancelled-unreleased [_ctx _ev]
  (-> (plan/plan) (plan/state "ORDER_CANCELLED")
      (plan/patch (list 'assoc-in [:stock-release-pending] true))))

(defn item-reserve [ctx ev]
  (let [{:keys [sku qty]} (:payload ev)]
    (-> (plan/plan)
        (plan/state "ITEM_RESERVING")
        (plan/patch (list 'assoc-in [:sku] sku) (list 'assoc-in [:qty] qty))
        (plan/call "inventory.reserve" {:item-id (node-id ctx) :sku sku :qty qty})
        (plan/await* "ItemReserved"))))

(defn item-reserved [_ctx ev]
  (-> (plan/plan) (plan/state "ITEM_RESERVED")
      (plan/patch (list 'assoc-in [:reservation] (get-in ev [:payload :reservation])))
      (plan/emit "ItemSettled")))

(defn item-unavailable [_ctx _ev]
  (-> (plan/plan) (plan/state "ITEM_UNAVAILABLE") (plan/emit "ItemSettled")))

(def handlers
  {'order/placed placed
   'order/rejected rejected
   'order/reserve reserve
   'order/decide decide
   'order/charge charge
   'order/ship ship
   'order/completed completed
   'order/shipping-failed shipping-failed
   'order/release release
   'order/cancelled cancelled
   'order/cancelled-unreleased cancelled-unreleased
   'item/reserve item-reserve
   'item/reserved item-reserved
   'item/unavailable item-unavailable})

(def app
  "`voucha dev voucha.example.order/app` runs it with every effect faked."
  {:definition definition
   :handlers handlers
   :effect-adapters {}
   :store-adapters {}})
