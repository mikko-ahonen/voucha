(ns voucha.example.order
  "A small example written in Java: an order and its line items.

      Order -> Item

  The definition is `example.OrderProfile` and the handlers are
  `example.OrderHandlers`, both under `java-src/`. This namespace assembles them
  into what `voucha dev`, `voucha compile` and the tests take, and adds the chain
  view, a presentation detail. The SEPA example in `voucha.example.batch` is the
  full-size one, in Clojure; this is the one to read first.

  Compile the Java sources with `clojure -T:build javac` before loading this."
  (:require [voucha.sdk.java :as jsdk])
  (:import (example OrderHandlers OrderProfile)))

(def chain-views
  {"OrderChain"
   {:node-type "Order"
    :steps [{:name "Validate" :active-states ["ORDER_NEW" "ORDER_VALIDATING"]
             :complete-states ["ORDER_RESERVE_ITEMS" "ORDER_RESERVING" "ORDER_CHARGING" "ORDER_CHARGE_RETRY_WAIT" "ORDER_SHIPPING"
                               "ORDER_RELEASING" "ORDER_COMPLETED" "ORDER_CANCELLED" "ORDER_SHIPPING_FAILED"]
             :failed-states ["ORDER_REJECTED"]}
            {:name "Reserve" :active-states ["ORDER_RESERVE_ITEMS" "ORDER_RESERVING"]
             :complete-states ["ORDER_CHARGING" "ORDER_CHARGE_RETRY_WAIT" "ORDER_SHIPPING" "ORDER_COMPLETED" "ORDER_SHIPPING_FAILED"]
             :failed-states ["ORDER_RELEASING" "ORDER_CANCELLED"]
             :progress-counters [:items-reserved :items-unavailable]}
            {:name "Charge" :active-states ["ORDER_CHARGING" "ORDER_CHARGE_RETRY_WAIT"]
             :complete-states ["ORDER_SHIPPING" "ORDER_COMPLETED" "ORDER_SHIPPING_FAILED"]
             :failed-states ["ORDER_RELEASING" "ORDER_CANCELLED"]}
            {:name "Ship" :active-states ["ORDER_SHIPPING"]
             :complete-states ["ORDER_COMPLETED"]
             :failed-states ["ORDER_SHIPPING_FAILED"]}]}})

(def ^:private assembled
  (jsdk/definition {:profile (OrderProfile.)
                    :handler-classes [OrderHandlers]
                    :chain-views chain-views}))

(def definition (:definition assembled))
(def handlers (:handlers assembled))

(def app
  "`voucha dev voucha.example.order/app` runs it with every effect faked."
  {:definition definition
   :handlers handlers
   :effect-adapters {}
   :store-adapters {}})
