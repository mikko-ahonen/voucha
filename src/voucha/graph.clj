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

;; --- hierarchical state diagrams: Mermaid and PlantUML ------------------------------
;; Two kinds of hierarchy, drawn differently because they mean different things:
;;
;;   * Sub-states (`voucha.substates`): a composite state and the states inside
;;     it belong to the same node. Drawn as nested states, and a transition the
;;     author declared on the composite is drawn once, from the composite.
;;   * Containment: a node type's machine is one region of a composite state;
;;     the machine of each type it may contain is a further, orthogonal region,
;;     labelled "each Child (0..n)". Orthogonal regions run concurrently, which
;;     is the relationship between a parent node's lifecycle and those of its
;;     children: separate instances, any number of them.
;;
;; A child's event that bubbles up is shown on the child's transition as ^Event
;; and appears again as the event of the parent transition it drives.

(defn- root-types
  [specs]
  (let [contained (into #{} (mapcat :may-contain) (vals (:node-types specs)))]
    (remove contained (keys (:node-types specs)))))

(defn- bubbling-events
  [specs nt]
  (into #{} (comp (filter #(and (= nt (:from-node-type %)) (= :upward (:scope %))))
                  (map :event))
        (:routing specs)))

(defn- transition-label
  [{:keys [on effects requires emit]} bubbling]
  (str on
       (when (seq effects) (str " / " (str/join ", " effects)))
       (when-let [up (seq (filter bubbling emit))] (str " ^" (str/join " ^" up)))
       (when (seq requires) " (guarded)")))

(defn- ancestry
  "For every state name in a tree, the chain of composites above it, outermost
  first; a composite's own chain stops at its parent."
  [tree]
  (letfn [(walk [entries chain acc]
            (reduce (fn [acc e]
                      (if (map? e)
                        (walk (:states e) (conj chain (:name e)) (assoc acc (:name e) chain))
                        (assoc acc e chain)))
                    acc entries))]
    (walk tree [] {})))

(defn- common-prefix [a b]
  (vec (map first (take-while (fn [[x y]] (= x y)) (map vector a b)))))

(defn- drawn-transitions
  "Transitions as the author declared them: one from a composite, not one per
  leaf; into a composite, not into its initial."
  [specs nt]
  (distinct (map (fn [t] (-> t
                             (assoc :from (or (:from-composite t) (:from t))
                                    :to (or (:to-composite t) (:to t)))
                             (select-keys [:from :to :on :effects :requires :emit])))
                 (filter #(= nt (:node-type %)) (:transitions specs)))))

(defn- tree-lines
  "The states of one tree level and the edges that belong at this level: an
  edge is drawn inside the innermost composite that contains both its ends, so
  a composite's block holds its own machine and renders as a container."
  [entries here edges-at initial terminal order pad]
  (concat
   (mapcat (fn [s]
             (if (map? s)
               (let [inner (conj here (:name s))]
                 (concat [(str pad "state " (:name s) " {")
                          (str pad "  [*] --> " (:initial s))]
                         (tree-lines (:states s) inner edges-at nil terminal order (str pad "  "))
                         [(str pad "}")]))
               (cond-> []
                 (= s initial) (conj (str pad "[*] --> " s))
                 (contains? terminal s) (conj (str pad s " --> [*]")))))
           entries)
   (for [t (sort-by (juxt #(order (:from %) -1) #(order (:to %) -1) :on) (edges-at here))]
     (str pad (:from t) " --> " (:to t) " : " (transition-label t (:bubbling (meta edges-at)))))))

(defn- machine-lines
  "One node type as a composite state: its own machine with sub-states nested,
  then one region per contained type, recursively."
  [specs nt title depth]
  (let [{:keys [state-tree states terminal-states initial-state may-contain]} (get-in specs [:node-types nt])
        pad (apply str (repeat (* 2 depth) " "))
        in (str pad "  ")
        tree (or state-tree states)
        anc (ancestry tree)
        leaf-order (into {} (map-indexed (fn [i s] [s i])) states)
        composites (letfn [(walk [t] (mapcat #(when (map? %) (cons % (walk (:states %)))) t))] (walk tree))
        order (into leaf-order (map (fn [c] [(:name c) (leaf-order (:initial c) -1)])) composites)
        by-level (group-by (fn [t] (common-prefix (anc (:from t) []) (anc (:to t) [])))
                           (drawn-transitions specs nt))
        edges-at (with-meta (fn [here] (get by-level here [])) {:bubbling (bubbling-events specs nt)})]
    (concat
     [(format "%sstate \"%s\" as %s {" pad title nt)]
     (tree-lines tree [] edges-at initial-state (set terminal-states) order in)
     (mapcat (fn [child]
               (cons (str in "--")
                     (machine-lines specs child (str "each " child " (0..n)") (inc depth))))
             may-contain)
     [(str pad "}")])))

(defn to-mermaid
  "A Mermaid `stateDiagram-v2`, which GitHub and most Markdown renderers draw
  inline: sub-states nested, contained node types as concurrent regions."
  [specs]
  (str/join "\n" (concat ["stateDiagram-v2" "  direction TB"]
                         (mapcat #(machine-lines specs % % 1) (root-types specs)))))

(defn to-plantuml
  "The same diagram as PlantUML."
  [specs]
  (str/join "\n" (concat ["@startuml" "hide empty description"]
                         (mapcat #(machine-lines specs % % 0) (root-types specs))
                         ["@enduml"])))
