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
