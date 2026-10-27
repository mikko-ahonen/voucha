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
;; Two kinds of hierarchy, drawn as one picture:
;;
;;   * Sub-states (`voucha.substates`): a composite state and the states inside
;;     it belong to the same node. Drawn as nested states, and a transition the
;;     author declared on the composite is drawn once, from the composite.
;;   * Containment: a parent node's children live while the parent is in some
;;     state -- a file processes its batches in PROCESSING_BATCHES, a batch runs
;;     its transactions throughout BATCH_PROCESSING. The child type's machine
;;     is drawn inside that state, which is found from the definition: it is the
;;     innermost state containing every parent transition driven by an event
;;     the child bubbles up.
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

(defn- common-state-prefix
  "The prefix every state of a node type shares up to an underscore, e.g. TX_."
  [states]
  (let [first* (first states)
        pref (loop [n (count first*)]
               (cond (zero? n) ""
                     (every? #(str/starts-with? % (subs first* 0 n)) states) (subs first* 0 n)
                     :else (recur (dec n))))
        cut (str/last-index-of pref "_")]
    (if cut (subs pref 0 (inc cut)) "")))

(defn- label-for
  "A readable label for a state: the shared prefix dropped, words spaced,
  first letter capitalised. The state's id is unchanged; only the drawing
  shows the label, so long names fit their boxes."
  [prefix s]
  (let [bare (if (and (seq prefix) (str/starts-with? s prefix) (> (count s) (count prefix)))
               (subs s (count prefix)) s)
        words (str/lower-case (str/replace bare "_" " "))]
    (str (str/upper-case (subs words 0 1)) (subs words 1))))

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

(defn- host-state
  "The parent state in which children of `child` live: the innermost state that
  contains every parent transition consuming an event the child bubbles up.
  Nil when the definition gives no such hint."
  [specs parent child anc]
  (let [events (into #{} (comp (filter #(and (= child (:from-node-type %)) (= parent (:to-node-type %))))
                               (map :event))
                     (:routing specs))
        froms (distinct (map :from (filter #(and (= parent (:node-type %)) (contains? events (:on %)))
                                           (:transitions specs))))]
    (when (seq froms)
      (if (= 1 (count froms))
        (first froms)
        (let [prefix (reduce common-prefix (map #(anc % []) froms))]
          (last prefix))))))

(defn- indent [pad lines] (map #(str pad %) lines))

(defn- tree-lines
  "The states of one tree level, the edges that belong at this level (an edge is
  drawn inside the innermost composite containing both its ends), and the
  machines of child node types inside the states that host them. Every state is
  declared with a readable label; transitions use the ids."
  [entries here edges-at hosted label initial terminal order pad]
  (concat
   (mapcat (fn [s]
             (let [name* (if (map? s) (:name s) s)
                   children (get hosted name*)
                   open (format "%sstate \"%s\" as %s {" pad (label name*) name*)]
               (cond
                 (map? s)
                 (let [inner (conj here name*)]
                   (concat [open (str pad "  [*] --> " (:initial s))]
                           (tree-lines (:states s) inner edges-at hosted label nil terminal order (str pad "  "))
                           (mapcat (fn [lines] (cons (str pad "  --") (indent (str pad "  ") lines))) children)
                           [(str pad "}")]))
                 ;; A leaf that hosts children becomes a container for their machines.
                 (seq children)
                 (concat (cond-> [] (= s initial) (conj (str pad "[*] --> " s)))
                         [open]
                         (apply concat (interpose [(str pad "  --")] (map #(indent (str pad "  ") %) children)))
                         [(str pad "}")]
                         (cond-> [] (contains? terminal s) (conj (str pad s " --> [*]"))))
                 :else
                 (cond-> [(format "%sstate \"%s\" as %s" pad (label name*) name*)]
                   (= s initial) (conj (str pad "[*] --> " s))
                   (contains? terminal s) (conj (str pad s " --> [*]"))))))
           entries)
   (for [t (sort-by (juxt #(order (:from %) -1) #(order (:to %) -1) :on) (edges-at here))]
     (str pad (:from t) " --> " (:to t) " : " (transition-label t (:bubbling (meta edges-at)))))))

(defn- machine-lines
  "One node type as a composite state, at indentation zero: its machine with
  sub-states nested, and each contained type's machine inside the state that
  hosts it."
  [specs nt]
  (let [{:keys [state-tree states terminal-states initial-state may-contain]} (get-in specs [:node-types nt])
        tree (or state-tree states)
        anc (ancestry tree)
        leaf-order (into {} (map-indexed (fn [i s] [s i])) states)
        composites (letfn [(walk [t] (mapcat #(when (map? %) (cons % (walk (:states %)))) t))] (walk tree))
        order (into leaf-order (map (fn [c] [(:name c) (leaf-order (:initial c) -1)])) composites)
        label (partial label-for (common-state-prefix states))
        by-level (group-by (fn [t] (common-prefix (anc (:from t) []) (anc (:to t) [])))
                           (drawn-transitions specs nt))
        edges-at (with-meta (fn [here] (get by-level here [])) {:bubbling (bubbling-events specs nt)})
        placements (map (fn [child] [(host-state specs nt child anc) (machine-lines specs child)]) may-contain)
        hosted (reduce (fn [m [host lines]] (if host (update m host (fnil conj []) lines) m)) {} placements)
        unhosted (keep (fn [[host lines]] (when-not host lines)) placements)]
    (concat
     [(format "state \"%s\" as %s {" nt nt)]
     (tree-lines tree [] edges-at hosted label initial-state (set terminal-states) order "  ")
     (mapcat (fn [lines] (cons "  --" (indent "  " lines))) unhosted)
     ["}"])))

(defn to-mermaid
  "A Mermaid `stateDiagram-v2`, which GitHub and most Markdown renderers draw
  inline: sub-states nested, and each contained node type's machine inside the
  parent state that hosts it."
  [specs]
  (str/join "\n" (concat ["stateDiagram-v2" "  direction TB"]
                         (mapcat #(indent "  " (machine-lines specs %)) (root-types specs)))))

(defn to-plantuml
  "The same diagram as PlantUML."
  [specs]
  (str/join "\n" (concat ["@startuml" "hide empty description"]
                         (mapcat #(machine-lines specs %) (root-types specs))
                         ["@enduml"])))
