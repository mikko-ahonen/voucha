(ns voucha.cli
  "The `txsm` command line (design 60).

    txsm compile    compile a definition to an artifact
    txsm profiles   list profiles in stored artifacts
    txsm inspect    node and tree state, with blocked transitions
    txsm history    transition log for a node
    txsm chain      profile-defined chain view over a tree
    txsm graph      Graphviz export of a compiled artifact
    txsm send-event submit an event to a node
    txsm replay     reconstruct or verify past execution

  Commands that read a tree read its *pinned* artifact, so `inspect` on an old
  tree explains it under the rules that actually governed it."
  (:require [clojure.pprint :as pp]
            [clojure.string :as str]
            [voucha.codec :as codec]
            [voucha.compiler :as compiler]
            [voucha.config :as config]
            [voucha.db :as db]
            [voucha.graph :as graph]
            [voucha.inspect :as inspect]
            [voucha.kernel :as kernel]
            [voucha.replay :as replay]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.tree :as tree])
  (:gen-class))

(def ^:private step-marks
  {:complete "[x]" :active "[~]" :failed "[!]" :pending "[ ]"})

(defn- load-definition
  "Resolve a definition var, e.g. voucha.profiles.file-batch-transaction/definition."
  [sym-str]
  (let [sym (symbol sym-str)]
    (require (symbol (namespace sym)))
    @(resolve sym)))

(defn- with-db [f]
  (let [cfg (config/load-config)
        ds (db/pool (:db cfg))]
    (try (db/in-tx [tx ds] (f tx))
         (finally (db/close-pool! ds)))))

;; --- commands ------------------------------------------------------------------

(defn cmd-compile
  [[definition-sym]]
  (let [d (load-definition definition-sym)
        {:keys [artifact-id specs] :as a} (compiler/compile-definition d)]
    (with-db #(artifact/insert! % a))
    (println "artifact-id:" artifact-id)
    (println "profile:" (get-in specs [:manifest :profile]))
    (println "node types:" (str/join ", " (keys (:node-types specs))))
    (println "transitions:" (count (:transitions specs)))
    (println "effects:" (str/join ", " (keys (:effects specs))))))

(defn cmd-profiles
  [_]
  (doseq [p (with-db inspect/profiles)]
    (println (format "%-28s %-6s %s"
                     (or (:profile-name p) "-")
                     (or (:profile-version p) "-")
                     (subs (:artifact-id p) 0 16)))))

(defn cmd-inspect
  [[tree-id node-id]]
  (let [v (with-db #(if node-id
                      (inspect/node-view % tree-id node-id)
                      (inspect/tree-view % tree-id)))]
    (pp/pprint v)))

(defn cmd-why
  [[tree-id node-id]]
  (let [{:keys [local-state blocked-transitions allowed-next-events outstanding-effects
                parked-events counters]}
        (with-db #(inspect/why-stuck % tree-id node-id))]
    (println (format "%s is in %s" node-id local-state))
    (when (seq counters) (println "counters:" counters))
    (if (seq allowed-next-events)
      (println "can advance on:" (str/join ", " allowed-next-events))
      (println "cannot advance on any event"))
    (doseq [{:keys [event to blocked-by]} blocked-transitions]
      (println (format "  blocked: %s -> %s" event to))
      (doseq [r blocked-by] (println "    -" r)))
    (doseq [e outstanding-effects]
      (println (format "  outstanding effect: %s (%s%s)"
                       (:effect-name e) (:status e)
                       (if-let [r (:external-request-id e)] (str ", request " r) ""))))
    (doseq [e parked-events]
      (println (format "  parked event: %s (%s)" (:event-type e) (:last-error e))))))

(defn cmd-history
  [[tree-id node-id]]
  (doseq [h (with-db #(inspect/history % tree-id node-id))]
    (println (format "%s  %-22s %s -> %s  [%s]"
                     (:created-at h) (:handler-name h)
                     (:from-state h) (:to-state h)
                     (subs (:artifact-id h) 0 12)))
    (when (seq (:state-patch h)) (println "    patch:" (pr-str (:state-patch h))))
    (when (seq (:created-effects h)) (println "    effects:" (:created-effects h)))
    (when (:context-read-set h) (println "    context:" (:context-read-set h)))))

(defn cmd-chain
  [[tree-id view node-id]]
  (let [v (with-db #(inspect/chain-view % tree-id view node-id))]
    (println (format "%s %s (%s)" (:node-type v) (:node-id v) (:local-state v)))
    (println)
    (doseq [s (:steps v)]
      (println (format "%s %s" (step-marks (:status s)) (:name s)))
      (when-let [p (:progress s)]
        (doseq [[k n] (dissoc p :total)]
          (println (format "      %s: %s" (name k) n)))
        (println (format "      total: %s" (:total p)))))))

(defn cmd-graph
  [[definition-sym & {:strs [--hierarchy]}]]
  (let [specs (:specs (compiler/compile-definition (load-definition definition-sym)))]
    (println (if --hierarchy (graph/hierarchy-dot specs) (graph/to-dot specs)))))

(defn cmd-send-event
  [[tree-id node-id event-type & {:strs [--operator --reason]}]]
  (with-db (fn [tx]
             (kernel/submit-event! tx {:event-id (codec/sha256 (str (random-uuid)))
                                       :tree-id tree-id :target-node-id node-id
                                       :event-type event-type
                                       :operator-id --operator
                                       :operator-reason --reason})))
  (println "submitted" event-type "to" node-id))

(defn cmd-replay
  [[tree-id node-id]]
  (let [r (with-db #(if node-id
                      (replay/audit % tree-id node-id)
                      (replay/audit-tree % tree-id)))]
    (pp/pprint r)))

(defn cmd-verify
  [[tree-id definition-sym]]
  (let [handlers (:handlers (load-definition definition-sym))
        result (with-db #(replay/verify-deterministic % tree-id handlers))]
    (if (:ok? result)
      (println (format "deterministic replay OK: %d transitions reproduced"
                       (:checked result)))
      (do (println "DETERMINISTIC REPLAY FAILED")
          (doseq [d (:divergences result)] (pp/pprint d))
          (System/exit 1)))))

(def commands
  {"compile" cmd-compile
   "profiles" cmd-profiles
   "inspect" cmd-inspect
   "why" cmd-why
   "history" cmd-history
   "chain" cmd-chain
   "graph" cmd-graph
   "send-event" cmd-send-event
   "replay" cmd-replay
   "verify" cmd-verify})

(defn -main
  [& args]
  (let [[cmd & rest*] args]
    (if-let [f (get commands cmd)]
      (try (f (vec rest*))
           (catch clojure.lang.ExceptionInfo e
             (binding [*out* *err*] (println (ex-message e)))
             (System/exit 1)))
      (do (println "usage: txsm <command> [args]")
          (println "commands:" (str/join " " (sort (keys commands))))
          (System/exit 2)))))
