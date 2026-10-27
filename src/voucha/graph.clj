(ns voucha.graph
  "Graph export of a compiled artifact (design 60, `voucha graph`).

  Emits Graphviz DOT: one cluster per node type, terminal states doubled,
  transitions labelled by event. Transitions carrying hierarchical constraints
  are drawn dashed, because those are the edges that can be refused at runtime."
  (:require [clojure.string :as str]))

(defn- quoted [s] (str \" (str/replace (str s) "\"" "\\\"") \"))

(defn- node-id [nt state] (quoted (str nt "." state)))

(defn to-dot
  [specs]
  (let [lines (atom ["digraph artifact {" "  rankdir=LR;" "  node [shape=box];"])
        add! #(swap! lines conj %)]
    (doseq [[nt {:keys [states terminal-states initial-state]}] (:node-types specs)]
      (add! (format "  subgraph %s {" (quoted (str "cluster_" nt))))
      (add! (format "    label=%s;" (quoted nt)))
      (doseq [s states]
        (add! (format "    %s [label=%s%s];"
                      (node-id nt s) (quoted s)
                      (cond
                        (contains? (set terminal-states) s) " peripheries=2"
                        (= initial-state s) " style=bold"
                        :else ""))))
      (add! "  }"))

    (doseq [{:keys [node-type from to on requires effects]} (:transitions specs)]
      (add! (format "  %s -> %s [label=%s%s%s];"
                    (node-id node-type from) (node-id node-type to)
                    (quoted (str on (when (seq effects) (str "\\n+" (str/join "," effects)))))
                    (if (seq requires) " style=dashed" "")
                    (if (seq effects) " color=blue" ""))))

    (doseq [{:keys [event from-node-type to-node-type scope]} (:routing specs)]
      (when (= :upward scope)
        (add! (format "  %s -> %s [label=%s style=dotted color=gray constraint=false];"
                      (quoted (str "cluster_" from-node-type))
                      (quoted (str "cluster_" to-node-type))
                      (quoted event)))))

    (add! "}")
    (str/join "\n" @lines)))

(defn hierarchy-dot
  "The node-type containment hierarchy alone -- the shape a profile defines."
  [specs]
  (str/join "\n"
            (concat ["digraph hierarchy {" "  rankdir=TB;" "  node [shape=box];"]
                    (for [[nt {:keys [may-contain]}] (:node-types specs)
                          child may-contain]
                      (format "  %s -> %s;" (quoted nt) (quoted child)))
                    ["}"])))

;; --- nested state diagrams: Mermaid and PlantUML ---------------------------------
;; Both notations draw a composite state the same way, so one walk over the
;; containment hierarchy serves both. A node type becomes a composite state
;; holding its own machine and, nested inside it, the machines of the types it
;; may contain -- which is what a hierarchical state machine looks like.

(defn- root-types
  "Node types no other type contains."
  [specs]
  (let [contained (into #{} (mapcat :may-contain) (vals (:node-types specs)))]
    (remove contained (keys (:node-types specs)))))

(defn- transition-label
  [{:keys [on effects requires]}]
  (str on
       (when (seq effects) (str " / " (str/join ", " effects)))
       (when (seq requires) " (guarded)")))

(defn- nested-lines
  "The lines of one node type's composite state, children nested, indented."
  [specs nt depth]
  (let [{:keys [states terminal-states initial-state may-contain]} (get-in specs [:node-types nt])
        pad (apply str (repeat (* 2 depth) " "))
        in (str pad "  ")
        order (into {} (map-indexed (fn [i s] [s i])) states)
        ;; In the order the states are declared, so the diagram reads top to bottom.
        transitions (sort-by (juxt #(order (:from %)) #(order (:to %)) :on)
                             (filter #(= nt (:node-type %)) (:transitions specs)))]
    (concat
     [(str pad "state " nt " {")]
     [(str in "[*] --> " initial-state)]
     (for [t transitions]
       (str in (:from t) " --> " (:to t) " : " (transition-label t)))
     (for [s states :when (contains? (set terminal-states) s)]
       (str in s " --> [*]"))
     (mapcat #(nested-lines specs % (inc depth)) may-contain)
     [(str pad "}")])))

(defn to-mermaid
  "A Mermaid `stateDiagram-v2`, which GitHub and most Markdown renderers draw
  inline. Nested composite states show the containment hierarchy."
  [specs]
  (str/join "\n" (concat ["stateDiagram-v2" "  direction LR"]
                         (mapcat #(nested-lines specs % 1) (root-types specs)))))

(defn to-plantuml
  "The same diagram as PlantUML."
  [specs]
  (str/join "\n" (concat ["@startuml" "hide empty description" "left to right direction"]
                         (mapcat #(nested-lines specs % 0) (root-types specs))
                         ["@enduml"])))
