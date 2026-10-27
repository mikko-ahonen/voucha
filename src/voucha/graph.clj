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

(defn- state-lines
  "The states of a tree (leaves and composites, nested), as lines."
  [tree initial terminal pad]
  (mapcat (fn [s]
            (if (map? s)
              (concat [(str pad "state " (:name s) " {")
                       (str pad "  [*] --> " (:initial s))]
                      (state-lines (:states s) nil terminal (str pad "  "))
                      [(str pad "}")])
              (cond-> []
                (= s initial) (conj (str pad "[*] --> " s))
                (contains? terminal s) (conj (str pad s " --> [*]")))))
          tree))

(defn- edge-lines
  "Transitions as edges. Those expanded from a composite are drawn once, from
  the composite; those into a composite point at the composite."
  [specs nt bubbling pad]
  (let [{:keys [states state-tree]} (get-in specs [:node-types nt])
        leaf-order (into {} (map-indexed (fn [i s] [s i])) states)
        composites (letfn [(walk [tree] (mapcat #(when (map? %) (cons % (walk (:states %)))) tree))]
                     (walk (or state-tree states)))
        ;; A composite sorts where its initial sub-state does.
        order (into leaf-order (map (fn [c] [(:name c) (leaf-order (:initial c) -1)])) composites)
        ts (filter #(= nt (:node-type %)) (:transitions specs))
        drawn (distinct (map (fn [t] (-> t
                                         (assoc :from (or (:from-composite t) (:from t))
                                                :to (or (:to-composite t) (:to t)))
                                         (select-keys [:from :to :on :effects :requires :emit])))
                             ts))]
    (for [t (sort-by (juxt #(order (:from %) -1) #(order (:to %) -1) :on) drawn)]
      (str pad (:from t) " --> " (:to t) " : " (transition-label t bubbling)))))

(defn- machine-lines
  "One node type as a composite state: its own machine, then one region per
  contained type, recursively."
  [specs nt title depth]
  (let [{:keys [state-tree states terminal-states initial-state may-contain]} (get-in specs [:node-types nt])
        pad (apply str (repeat (* 2 depth) " "))
        in (str pad "  ")
        tree (or state-tree states)]
    (concat
     [(format "%sstate \"%s\" as %s {" pad title nt)]
     (state-lines tree initial-state (set terminal-states) in)
     (edge-lines specs nt (bubbling-events specs nt) in)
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
