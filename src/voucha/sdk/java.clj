(ns voucha.sdk.java
  "The Java SDK's Clojure side (design 36-42).

  Java is an authoring surface, not a second runtime. A `@Transition`-annotated
  method is read once, at compile time, into the same transition spec a Clojure
  definition produces, and its body is wrapped into the same handler signature.
  Once compiled, the artifact carries no trace of which language wrote it -- and
  the kernel, which only ever sees artifacts, cannot tell."
  (:require [clojure.string :as str])
  (:import (java.lang.reflect Method)
           (voucha.sdk Event NodeContext Transition ProfileBuilder ProcessProfile)))

(defn- handler-symbol
  "A stable name for a Java handler: Class/method, matching how Clojure handlers
  are named in the transition log."
  [^Class klass ^Method m]
  (symbol (str (.getSimpleName klass) "/" (.getName m))))

(defn- wrap-handler
  "Adapt a Java method to the kernel's handler signature.

  The kernel calls (handler ctx event) and expects plan data. The Java method
  receives typed wrappers and returns the same data via Plan.build()."
  [instance ^Method m]
  (fn [ctx ev]
    (.invoke m instance (object-array [(NodeContext. ctx) (Event. ev)]))))

(defn- ->transition-spec
  [^Class klass ^Method m ^Transition ann]
  (cond-> {:node-type (.nodeType ann)
           :from (.from ann)
           :on (.on ann)
           :to (.to ann)
           :handler (handler-symbol klass m)}
    (seq (.effects ann)) (assoc :effects (vec (.effects ann)))
    (seq (.await ann)) (assoc :await (vec (.await ann)))
    (seq (.emit ann)) (assoc :emit (vec (.emit ann)))))

(defn- annotated-methods
  [^Class klass]
  (keep (fn [^Method m]
          (when-let [ann (.getAnnotation m Transition)]
            [m ann]))
        (.getDeclaredMethods klass)))

(defn scan
  "Read a Java handler class into {:transitions [..] :handlers {sym fn}}.

  Methods are sorted by name so the emitted transition order -- and therefore the
  artifact id -- does not depend on JVM reflection order."
  [^Class klass]
  (let [instance (.newInstance (.getDeclaredConstructor klass (into-array Class []))
                               (object-array 0))
        pairs (sort-by (fn [[^Method m _]] (.getName m)) (annotated-methods klass))]
    {:transitions (mapv (fn [[m ann]] (->transition-spec klass m ann)) pairs)
     :handlers (into {} (map (fn [[^Method m _]]
                               [(handler-symbol klass m) (wrap-handler instance m)]))
                     pairs)}))

(defn scan-all
  [classes]
  (reduce (fn [acc k]
            (let [{:keys [transitions handlers]} (scan k)]
              (-> acc
                  (update :transitions into transitions)
                  (update :handlers merge handlers))))
          {:transitions [] :handlers {}}
          classes))

(defn- keywordize-keys
  [x]
  (cond
    (map? x) (into {} (map (fn [[k v]] [(if (string? k) (keyword k) k) (keywordize-keys v)])) x)
    (sequential? x) (mapv keywordize-keys x)
    :else x))

(defn profile-definition
  "Run a Java ProcessProfile and return its definition fragment as Clojure data.

  Counter names become keywords, matching the Clojure profile API, so the
  compiler's `:missing-counter` check reads the same either way."
  [^ProcessProfile profile]
  (let [b (ProfileBuilder.)]
    (.define profile b)
    {:profile {:name (.name b) :version (.version b)}
     :node-types (into {}
                       (map (fn [[nt spec]]
                              [nt (-> (keywordize-keys (into {} spec))
                                      (update :counters
                                              #(when % (into {} (map (fn [[k v]] [(keyword k) v])) %))))]))
                       (.nodeTypes b))}))

(defn definition
  "Assemble a full definition from a Java profile plus Java handler classes."
  [{:keys [profile handler-classes events effects routing chain-views node-types]}]
  (let [{:keys [transitions handlers]} (scan-all handler-classes)
        base (if profile (profile-definition profile) {})]
    {:definition (-> base
                     (assoc :events (set events)
                            :effects (or effects {})
                            :transitions transitions
                            :routing (vec routing)
                            :chain-views (or chain-views {}))
                     (update :node-types #(merge-with merge % node-types)))
     :handlers handlers}))
