(ns voucha.model-apalache
  "The typed TLA+ specification of a compiled definition, for Apalache: the
  symbolic checker, and the induction check that is the step from a bounded
  instance to every size (docs/design/handler-ir.md).

  The same model as `voucha.model-tla`, but every value typed, which Apalache
  requires and which is why it can reason symbolically: node data is a record
  whose fields come from the node types' `:data` schemas, a payload a record
  from the `:payloads` schemas, a node id a triple of base, tag and number.
  There is no absent value: a field has its type's default, and a field a
  handler asks about with `:nil?` is declared `[:maybe T]` and carried as a
  record with a `some` flag. Loops and sums are folds; the ancestor walk is
  unrolled to the depth of the hierarchy; there is no recursion and no CHOOSE,
  which Apalache does not take.

  Two uses. `check` runs the bounded symbolic check: every behaviour of up to
  `length` steps from the initial state, for the instance given, which is a
  different kind of coverage from TLC's enumeration. `induction` runs the
  three checks of an inductive invariant: the initial state satisfies it, one
  step from any state satisfying it stays in it, and it implies the
  properties. The invariant is generated as the well-formedness of the state
  plus the properties plus the application's own lemmas; when a step breaks
  it, Apalache prints the state it broke from, which is what to strengthen
  the lemmas from. A proof by induction holds for every size, which no
  enumeration does."
  (:require [clojure.string :as str]))

;; --- names ---------------------------------------------------------------------------

(defn- q [s] (str "\"" (str/replace (str s) "\"" "'") "\""))
(defn- tla-bool [b] (if b "TRUE" "FALSE"))
(defn- tla-seq [xs] (if (empty? xs) "<<>>" (str "<<" (str/join ", " xs) ">>")))
(defn- tla-set [xs] (str "{" (str/join ", " xs) "}"))
(defn- tla-record [pairs] (str "[" (str/join ", " (map (fn [[k v]] (str k " |-> " v)) pairs)) "]"))
(defn- fname
  "A schema field as a TLA+ record field: an identifier."
  [k] (str/replace (name k) #"[^A-Za-z0-9_]" "_"))
(defn- ident [s] (str/replace (str s) #"[^A-Za-z0-9_]" "_"))

(defn- fail [what & [x]]
  (throw (ex-info (str what (when x (str ": " (pr-str x)))) {:type ::unsupported :expr x})))

;; --- schemas ---------------------------------------------------------------------------

(defn- maybe? [t] (and (vector? t) (= :maybe (first t))))
(defn- set-type? [t] (and (vector? t) (= :set (first t))))

(defn- tla-type
  "A schema type as an Apalache type."
  [t]
  (cond
    (= :int t) "Int"
    (= :str t) "Str"
    (= :bool t) "Bool"
    (= :id t) "$id"
    (maybe? t) (str "{ some: Bool, v: " (tla-type (second t)) " }")
    (set-type? t) (str "Set(" (tla-type (second t)) ")")
    (map? t) (str "{ " (str/join ", " (map (fn [[k v]] (str (fname k) ": " (tla-type v))) (sort-by (comp name key) t))) " }")
    :else (fail "schema type not modelled" t)))

(defn- default-of
  "The value a field has when a handler has not set it."
  [t]
  (cond
    (= :int t) "0"
    (= :str t) "\"\""
    (= :bool t) "FALSE"
    (= :id t) "NoId"
    (maybe? t) (str "[some |-> FALSE, v |-> " (default-of (second t)) "]")
    (set-type? t) "{}"
    (map? t) (tla-record (map (fn [[k v]] [(fname k) (default-of v)]) (sort-by (comp name key) t)))
    :else (fail "schema type not modelled" t)))

(defn- union-schema
  "One record schema for several: the same field must have the same type."
  [schemas what]
  (reduce (fn [acc [k t]]
            (if (and (contains? acc k) (not= (get acc k) t))
              (fail (str what " field " k " has two types") [(get acc k) t])
              (assoc acc k t)))
          {} (mapcat seq schemas)))

(defn- schemas
  "The node data schema (the union over node types), the payload schema (the
  union over events), and the per-type and per-event schemas."
  [specs]
  (let [by-type (into {} (map (fn [[nt s]] [nt (or (:data s) {})])) (:node-types specs))
        by-event (or (:payloads specs) {})]
    (when (every? empty? (vals by-type))
      (fail "the definition declares no :data schemas; the typed specification needs them"))
    {:data (union-schema (vals by-type) "data")
     :payload (union-schema (vals by-event) "payload")
     :by-type by-type
     :by-event by-event}))

;; --- plans: typed translation ------------------------------------------------------------

(declare expr->apa)

(defn- field-type [schema k] (get schema k))

(defn- type-of
  "The schema type of a plan expression, or nil when it is not a value from the
  schemas (a bool, an int from arithmetic, an id)."
  [x env]
  (cond
    (vector? x)
    (let [[op & args] x]
      (case op
        ;; a field the node type or the event does not declare still exists in the union
        ;; record, with its default: a handler may read a field another writer sets
        :data (reduce (fn [t k] (when (map? t) (or (get t k) (get (:data-union env) k)))) (:data-type env) args)
        :payload (reduce (fn [t k] (when (map? t) (or (get t k) (get (:payload-union env) k)))) (:payload-type env) args)
        :var (get-in env [:vars (first args)])
        :get (let [t (type-of (first args) env)] (when (map? t) (get t (second args))))
        :select :payload
        :map (let [t (type-of (first args) env)]
               (when (set-type? t) [:set (get (second t) (second args))]))
        (:count :sum :+ :- :* :counter) :int
        (:= :< :<= :> :>= :and :not :nil? :opaque) :bool
        :or (let [t (type-of (first args) env)] (if (maybe? t) (second t) t))
        :if (type-of (second args) env)
        (:str :node-id) :id
        nil))
    (string? x) :str
    (number? x) :int
    (boolean? x) :bool
    :else nil))

(defn- cond->apa [x env] (expr->apa x env))

(defn- present
  "An expression's value with absence resolved: a maybe becomes its value."
  [x env]
  (if (maybe? (type-of x env))
    (str "(" (expr->apa x env) ").v")
    (expr->apa x env)))

(defn- expr->apa
  [x env]
  (cond
    (vector? x)
    (let [[op & args] x
          a (fn [i] (present (nth args i) env))]
      (case op
        :data (str/join "." (cons "d0" (map fname args)))
        :payload (str/join "." (cons "payload" (map fname args)))
        :node-id "node"
        :counter (str "CounterValueIn(ns, node, " (q (name (first args))) ")")
        :var (str "v_" (ident (name (first args))))
        :get (str "(" (expr->apa (first args) env) ")." (fname (second args)))
        :select (let [e (expr->apa (first args) env)]
                  (str "[DefaultPayload EXCEPT "
                       (str/join ", " (map (fn [k] (str "!." (fname k) " = (" e ")." (fname k))) (second args))) "]"))
        :count (str "Cardinality(" (a 0) ")")
        :sum (if (= 2 (count args))
               (let [t (type-of (first args) env)
                     et (if (set-type? t) (second t) (fail ":sum over something that is not a set in the schema" x))]
                 (str "(LET \\* @type: (Int, " (tla-type et) ") => Int;\n        Add(acc, x) == acc + x." (fname (second args))
                      "\n    IN ApaFoldSet(Add, 0, " (a 0) "))"))
               (let [[sym coll term] args
                     t (type-of coll env)
                     et (if (set-type? t) (second t) (fail ":sum over something that is not a set in the schema" x))
                     env* (assoc-in env [:vars sym] et)]
                 (str "(LET \\* @type: (Int, " (tla-type et) ") => Int;\n        Add(acc, v_" (ident (name sym)) ") == acc + (" (present term env*) ")"
                      "\n    IN ApaFoldSet(Add, 0, " (present coll env) "))")))
        :map (str "{ x." (fname (second args)) " : x \\in " (a 0) " }")
        :+ (str "(" (a 0) " + " (a 1) ")")
        :- (str "(" (a 0) " - " (a 1) ")")
        :* (str "(" (a 0) " * " (a 1) ")")
        ;; an id: <<base, tag, number>>
        :str (let [[first* & rest*] args]
               (cond
                 (= [:node-id] first*)
                 (case (count rest*)
                   0 "node"
                   2 (let [[tag n] rest*]
                       (when-not (string? tag) (fail "an id built from an id takes a literal tag and a number" x))
                       (str "<<node[1], " (q tag) ", " (present n env) ">>"))
                   (fail "an id built from an id takes a literal tag and a number" x))
                 (empty? rest*) (str "<<" (a 0) ", \"\", 0>>")
                 :else (fail "an id is a string, or an id with a literal tag and a number" x)))
        := (str "(" (a 0) " = " (a 1) ")")
        :< (str "(" (a 0) " < " (a 1) ")")
        :<= (str "(" (a 0) " <= " (a 1) ")")
        :> (str "(" (a 0) " > " (a 1) ")")
        :>= (str "(" (a 0) " >= " (a 1) ")")
        :and (str "(" (str/join " /\\ " (map #(cond->apa % env) args)) ")")
        :or (let [[f & more] args t (type-of f env)]
              (cond
                (= :bool t) (str "(" (str/join " \\/ " (map #(cond->apa % env) args)) ")")
                (maybe? t) (str "(IF (" (expr->apa f env) ").some THEN (" (expr->apa f env) ").v ELSE " (present (if (= 1 (count more)) (first more) (into [:or] more)) env) ")")
                (nil? t) (fail "the type of the first alternative of :or is unknown" x)
                :else (str "(IF " (expr->apa f env) " /= " (default-of t) " THEN " (expr->apa f env) " ELSE " (present (if (= 1 (count more)) (first more) (into [:or] more)) env) ")")))
        :not (str "(~" (cond->apa (first args) env) ")")
        :nil? (let [t (type-of (first args) env)]
                (cond (maybe? t) (str "(~(" (expr->apa (first args) env) ").some)")
                      (nil? t) (fail "the type of a :nil? operand is unknown" x)
                      :else (str "(" (expr->apa (first args) env) " = " (default-of t) ")")))
        :if (str "(IF " (cond->apa (first args) env) " THEN " (a 1) " ELSE " (a 2) ")")
        :opaque (fail "opaque functions are not modelled" x)
        (fail "unknown expression" x)))
    (string? x) (q x)
    (nil? x) (fail "nil has no type; declare the field [:maybe T] and test it with :nil?")
    (boolean? x) (tla-bool x)
    (number? x) (str (long x))
    :else (fail "literal not modelled" x)))

(defn- payload->apa
  "A payload as the payload record: a map literal fills its fields, a record
  value copies the fields it shares with the payload schema, nothing is the
  default."
  [m env schemas*]
  (cond
    (nil? m) "DefaultPayload"
    (map? m) (if (empty? m) "DefaultPayload"
                 (str "[DefaultPayload EXCEPT "
                      (str/join ", " (map (fn [[k v]] (str "!." (fname k) " = " (present v env))) m)) "]"))
    (and (vector? m) (= :select (first m))) (expr->apa m env)
    :else (let [t (type-of m env)]
            (if (map? t)
              (let [shared (filter #(contains? (:payload schemas*) %) (keys t))
                    e (expr->apa m env)]
                (if (empty? shared) "DefaultPayload"
                    (str "[DefaultPayload EXCEPT " (str/join ", " (map (fn [k] (str "!." (fname k) " = (" e ")." (fname k))) shared)) "]")))
              (fail "a payload must be a map, a :select, or a record from the schemas" m)))))

(defn- id-of
  "An id expression: an id as it is, a string wrapped."
  [x env]
  (case (type-of x env)
    :id (expr->apa x env)
    :str (str "<<" (expr->apa x env) ", \"\", 0>>")
    (fail "a node id must be a string or an id" x)))

(defn- timeout-of [specs t eff]
  (or (get-in specs [:effects eff :timeout-event]) (get-in t [:timeout :event]) ""))

(declare ops->apa)

(defn- op->apa [specs schemas* t op acc env]
  (let [[kind & args] op
        data-type (:data-type env)]
    (case kind
      :set (let [[path x] args]
             (when (not= 1 (count path)) (fail "a :set path deeper than one key is not modelled in the typed specification" op))
             (let [k (first path) ft (field-type data-type k)]
               (when-not ft (fail (str "data field " k " is not in the node type's :data schema") op))
               (str "[" acc " EXCEPT !.data = [@ EXCEPT !." (fname k) " = "
                    (if (maybe? ft)
                      (if (maybe? (type-of x env)) (expr->apa x env) (str "[some |-> TRUE, v |-> " (present x env) "]"))
                      (present x env))
                    "]]")))
      :inc (let [[path x] args k (first path)]
             (when-not (= :int (field-type data-type k)) (fail (str "data field " k " is not an :int in the schema") op))
             (str "[" acc " EXCEPT !.data = [@ EXCEPT !." (fname k) " = @ + " (present x env) "]]"))
      (:call :store) (str "[" acc " EXCEPT !.effects = Append(@, [spec |-> " (q (first args)) ", timeout |-> " (q (timeout-of specs t (first args))) "])]")
      (:await :timeout) acc
      :emit (str "[" acc " EXCEPT !.events = Append(@, [target |-> EmitTarget(ns, node, " (q (first args)) "), evt |-> " (q (first args))
                 ", auto |-> FALSE, source |-> node, sourceType |-> ns[node].type, payload |-> " (payload->apa (second args) env schemas*) "])]")
      :emit-to (let [[target event payload] args
                     tgt (if (= :self target) "node" (id-of target env))]
                 (str "[" acc " EXCEPT !.events = Append(@, [target |-> " tgt ", evt |-> " (q event)
                      ", auto |-> FALSE, source |-> node, sourceType |-> ns[node].type, payload |-> " (payload->apa payload env schemas*) "])]"))
      :child (str "[" acc " EXCEPT !.children = @ \\cup {[id |-> " (id-of (first args) env) ", type |-> " (q (second args)) "]}]")
      :each (let [[sym coll & body] args
                  ct (type-of coll env)
                  et (if (set-type? ct) (second ct) (fail ":each over something that is not a set in the schema" op))
                  env* (assoc-in env [:vars sym] et)
                  v (str "v_" (ident (name sym)))]
              (str "(LET \\* @type: ($acc, " (tla-type et) ") => $acc;\n        Step(acc, " v ") == " (ops->apa specs schemas* t (vec body) "acc" env*)
                   "\n    IN ApaFoldSet(Step, " acc ", " (present coll env) "))"))
      :let (let [[bindings & body] args
                 env* (reduce (fn [env [sym x]] (assoc-in env [:vars sym] (type-of x env))) env bindings)]
             (str "(LET " (str/join " " (map (fn [[sym x]] (str "v_" (ident (name sym)) " == " (expr->apa x env))) bindings))
                  " IN " (ops->apa specs schemas* t (vec body) acc env*) ")"))
      :when (let [[c & body] args]
              (str "(IF " (cond->apa c env) " THEN " (ops->apa specs schemas* t (vec body) acc env) " ELSE " acc ")"))
      :if (let [[c then else] args]
            (str "(IF " (cond->apa c env) " THEN " (ops->apa specs schemas* t then acc env) " ELSE " (ops->apa specs schemas* t else acc env) ")"))
      (fail "unknown op" op))))

(def ^:dynamic ^:private *fresh* nil)

(defn- ops->apa [specs schemas* t ops acc env]
  (if (empty? ops)
    acc
    (let [names (vec (repeatedly (count ops) #(str "a" (swap! *fresh* inc))))
          steps (map vector names ops (cons acc names))]
      (str "(" (str/join " " (map (fn [[nm op prev]] (str "LET " nm " == " (op->apa specs schemas* t op prev env) " IN")) steps))
           " " (last names) ")"))))

(defn- plan-operators [specs schemas*]
  (binding [*fresh* (atom 0)]
   (let [planned (keep-indexed (fn [i t] (when (:plan t) [(inc i) t])) (:transitions specs))
        bodies (mapv (fn [[i t]]
                      (let [env {:data-type (get-in schemas* [:by-type (:node-type t)])
                                 :payload-type (get-in schemas* [:by-event (:on t)] {})
                                 :data-union (:data schemas*)
                                 :payload-union (:payload schemas*)
                                 :vars {}}]
                        (str "\\* " (:node-type t) "." (:from t) " -on " (:on t) "-> " (:to t) "\n"
                             "\\* @type: ($id, $data, $payload, $id -> $node) => $acc;\n"
                             "Plan_" i "(node, d0, payload, ns) == " (ops->apa specs schemas* t (:plan t) "Acc0(d0)" env) "\n")))
                    planned)]
    (str (str/join "\n" bodies) "\n"
         "\\* @type: (Int, $id, $data, $payload, $id -> $node) => $acc;\n"
         "RunPlan(ti, node, d0, payload, ns) ==\n"
         (if (empty? planned)
           "  Acc0(d0)\n"
           (str "  CASE " (str/join "\n    [] " (map (fn [[i _]] (str "ti = " i " -> Plan_" i "(node, d0, payload, ns)")) planned))
                "\n    [] OTHER -> Acc0(d0)\n"))))))

;; --- the tables ------------------------------------------------------------------------

(defn- constraint-record [c]
  (let [kind (case (:constraint c)
               :parent-state "parent" :ancestor-state "ancestor" :counter "counter"
               :counters-cover-children "cover" :no-outstanding-effects "noeffects"
               (fail "constraint not modelled" c))]
    (tla-record [["kind" (q kind)] ["ntype" (q (or (:node-type c) ""))]
                 ["allowed" (tla-set (map q (:allowed c)))] ["forbidden" (tla-set (map q (:forbidden c)))]
                 ["cname" (q (or (some-> (:counter c) name) ""))] ["op" (q (or (some-> (:op c) name) ""))]
                 ["value" (str (long (or (:value c) 0)))] ["cnames" (tla-seq (map (comp q name) (:counters c)))]
                 ["subtree" (tla-bool (= :subtree (:scope c)))]])))

(defn- transition-record [i {:keys [node-type from on to auto plan effects emit creates commands requires timeout]}]
  (tla-record [["idx" (str (inc i))] ["ntype" (q node-type)] ["src" (q from)] ["evt" (q on)] ["dst" (q to)]
               ["auto" (tla-bool auto)] ["hasPlan" (tla-bool (some? plan))]
               ["effects" (tla-seq (map q effects))] ["emits" (tla-seq (map q emit))]
               ["spawns" (tla-seq (map q creates))] ["cmds" (tla-seq (map q commands))]
               ["guards" (tla-seq (map constraint-record requires))]
               ["timeout" (q (or (:event timeout) ""))]]))

(defn- fun-literal [pairs empty-type]
  (if (empty? pairs)
    (str "[x \\in {} |-> " empty-type "]")
    (str/join " @@ " (map (fn [[k v]] (str "(" k " :> " v ")")) pairs))))

(defn- tables [specs]
  (let [nts (sort-by key (:node-types specs))]
    (str
     "\\* @type: Seq($transition);\n"
     "T == " (tla-seq (map-indexed transition-record (:transitions specs))) "\n\n"
     "\\* @type: Str -> Str;\n"
     "Initial == " (fun-literal (for [[nt s] nts] [(q nt) (q (:initial-state s))]) "\"\"") "\n"
     "\\* @type: Str -> Set(Str);\n"
     "TerminalOf == " (fun-literal (for [[nt s] nts] [(q nt) (tla-set (map q (:terminal-states s)))]) "{}") "\n"
     "\\* @type: Str -> Set(Str);\n"
     "StatesOf == " (fun-literal (for [[nt s] nts] [(q nt) (tla-set (map q (:states s)))]) "{}") "\n"
     "Types == " (tla-set (map (comp q key) nts)) "\n"
     "Events == " (tla-set (map q (sort (:events specs)))) "\n"
     "\\* @type: Seq({ ntype: Str, cname: Str, childType: Str, states: Set(Str) });\n"
     "Counters == " (tla-seq (for [[nt {:keys [counters]}] nts, [cname {:keys [child-type when-child-enters]}] (sort-by key counters)]
                               (tla-record [["ntype" (q nt)] ["cname" (q (name cname))] ["childType" (q child-type)]
                                            ["states" (tla-set (map q when-child-enters))]]))) "\n"
     "\\* @type: Seq({ ntype: Str, pstate: Str, childType: Str, states: Set(Str) });\n"
     "Allowed == " (tla-seq (for [[nt {:keys [child-states-allowed]}] nts, [ps by-child] (sort-by key child-states-allowed), [ct states] (sort-by key by-child)]
                              (tla-record [["ntype" (q nt)] ["pstate" (q ps)] ["childType" (q ct)] ["states" (tla-set (map q states))]]))) "\n"
     "\\* @type: Set(<<Str, Str, Str>>);\n"
     "Ignored == " (tla-set (for [[nt {:keys [ignores]}] nts, [s evs] (sort-by key ignores), e evs] (tla-seq [(q nt) (q s) (q e)]))) "\n"
     "\\* @type: Seq({ evt: Str, fromType: Str, toType: Str, ignoreUnsat: Bool });\n"
     "Routes == " (tla-seq (for [{:keys [event from-node-type to-node-type on-unsatisfied]} (:routing specs)]
                             (tla-record [["evt" (q event)] ["fromType" (q from-node-type)] ["toType" (q to-node-type)]
                                          ["ignoreUnsat" (tla-bool (= :ignore on-unsatisfied))]]))) "\n"
     "\\* @type: Str -> { dispatch: Str, completion: Str, failure: Str, timeout: Str };\n"
     "Especs == " (fun-literal (for [[n e] (sort-by key (:effects specs))]
                                 [(q n) (tla-record [["dispatch" (q (or (:dispatch-event e) ""))]
                                                     ["completion" (q (or (:completion-event e) ""))]
                                                     ["failure" (q (or (:failure-event e) ""))]
                                                     ["timeout" (q (or (:timeout-event e) ""))]])])
                               "[dispatch |-> \"\", completion |-> \"\", failure |-> \"\", timeout |-> \"\"]") "\n")))

;; --- the module -------------------------------------------------------------------------

(defn- aliases [{:keys [data payload]}]
  (str "\\* @typeAlias: id = <<Str, Str, Int>>;\n"
       "\\* @typeAlias: data = " (tla-type data) ";\n"
       "\\* @typeAlias: payload = " (tla-type payload) ";\n"
       "\\* @typeAlias: node = { type: Str, state: Str, parent: $id, data: $data };\n"
       "\\* @typeAlias: queued = { target: $id, evt: Str, auto: Bool, source: $id, sourceType: Str, payload: $payload };\n"
       "\\* @typeAlias: effect = { owner: $id, spec: Str, status: Str, timeout: Str };\n"
       "\\* @typeAlias: peffect = { spec: Str, timeout: Str };\n"
       "\\* @typeAlias: child = { id: $id, type: Str };\n"
       "\\* @typeAlias: acc = { data: $data, children: Set($child), events: Seq($queued), effects: Seq($peffect) };\n"
       "\\* @typeAlias: guard = { kind: Str, ntype: Str, allowed: Set(Str), forbidden: Set(Str), cname: Str, op: Str, value: Int, cnames: Seq(Str), subtree: Bool };\n"
       "\\* @typeAlias: transition = { idx: Int, ntype: Str, src: Str, evt: Str, dst: Str, auto: Bool, hasPlan: Bool, effects: Seq(Str), emits: Seq(Str), spawns: Seq(Str), cmds: Seq(Str), guards: Seq($guard), timeout: Str };\n"
       "Aliases == TRUE\n"))

(defn- unrolled
  "An ancestor walk unrolled `depth` times: no recursion for Apalache."
  [depth]
  (letfn [(anc [k] (if (zero? k)
                     "NoId"
                     (str "(LET p" k " == ns[" (if (= k depth) "n" (str "p" (inc k))) "].parent IN IF p" k " = NoId THEN NoId ELSE IF ns[p" k "].type = t THEN p" k " ELSE " (anc (dec k)) ")")))
          (desc [k] (if (zero? k)
                      "FALSE"
                      (str "(LET p" k " == ns[" (if (= k depth) "n" (str "p" (inc k))) "].parent IN IF p" k " = NoId THEN FALSE ELSE IF p" k " = a THEN TRUE ELSE " (desc (dec k)) ")")))]
    (str "\\* @type: ($id -> $node, $id, Str) => $id;\n"
         "AncestorIn(ns, n, t) == " (anc depth) "\n"
         "\\* @type: ($id -> $node, $id, $id) => Bool;\n"
         "DescendsIn(ns, n, a) == " (desc depth) "\n")))

(defn- runtime-defaults [{:keys [data payload]}]
  (str "
NoId == <<\"\", \"\", 0>>
\\* @type: () => $data;
DefaultData == " (default-of data) "
\\* @type: () => $payload;
DefaultPayload == " (default-of payload) "
\\* @type: ($data) => $acc;
Acc0(d0) == [data |-> d0, children |-> {}, events |-> <<>>, effects |-> <<>>]
\\* @type: (Seq(a), Int) => Seq(a);
Remove(s, i) == SubSeq(s, 1, i - 1) \\o SubSeq(s, i + 1, Len(s))

"))

(defn- runtime-rules [depth]
  (str "
\\* --- the tree ---
\\* @type: ($id -> $node, $id) => Set($id);
ChildrenIn(ns, n) == {c \\in DOMAIN ns : ns[c].parent = n}
" (unrolled depth) "
\\* @type: ($id -> $node, $id) => Bool;
IsTerminalIn(ns, n) == ns[n].state \\in TerminalOf[ns[n].type]

\\* @type: ($id -> $node, $id, Str) => Int;
CounterValueIn(ns, n, cname) ==
  LET specs == {j \\in DOMAIN Counters : Counters[j].ntype = ns[n].type /\\ Counters[j].cname = cname}
  IN Cardinality({c \\in ChildrenIn(ns, n) :
                   \\E j \\in specs : ns[c].type = Counters[j].childType /\\ ns[c].state \\in Counters[j].states})

\\* @type: ($id -> $node, $id, Str, Str) => Bool;
ParentAllowsIn(ns, parent, childType, childState) ==
  parent = NoId \\/
  \\A j \\in DOMAIN Allowed :
    (Allowed[j].ntype = ns[parent].type /\\ Allowed[j].pstate = ns[parent].state /\\ Allowed[j].childType = childType)
      => childState \\in Allowed[j].states

Live == {\"CREATED\", \"DISPATCHED\"}
\\* @type: ($id -> $node, Seq($effect), $id, Bool) => Int;
LiveEffectsIn(ns, efs, n, subtree) ==
  Cardinality({j \\in DOMAIN efs : efs[j].status \\in Live /\\ (efs[j].owner = n \\/ (subtree /\\ DescendsIn(ns, efs[j].owner, n)))})

\\* @type: ($id -> $node, $id, Seq(Str)) => Int;
CountersSum(ns, n, cnames) ==
  LET \\* @type: (Int, Str) => Int;
      Add(acc, c) == acc + CounterValueIn(ns, n, c)
  IN ApaFoldSeqLeft(Add, 0, cnames)

\\* --- hierarchy rules ---
\\* @type: ($id -> $node, Seq($effect), $guard, $id) => Bool;
GuardHoldsIn(ns, efs, g, n) ==
  CASE g.kind \\in {\"parent\", \"ancestor\"} ->
         (LET other == IF g.kind = \"parent\" THEN ns[n].parent ELSE AncestorIn(ns, n, g.ntype)
          IN other /= NoId
             /\\ (g.allowed = {} \\/ ns[other].state \\in g.allowed)
             /\\ (g.forbidden = {} \\/ ns[other].state \\notin g.forbidden))
    [] g.kind = \"counter\" ->
         (LET v == CounterValueIn(ns, n, g.cname)
          IN (CASE g.op = \"<\" -> v < g.value [] g.op = \"<=\" -> v <= g.value [] g.op = \"=\" -> v = g.value
                [] g.op = \">=\" -> v >= g.value [] g.op = \">\" -> v > g.value [] OTHER -> v /= g.value))
    [] g.kind = \"cover\" -> (CountersSum(ns, n, g.cnames) = Cardinality(ChildrenIn(ns, n)))
    [] OTHER -> (LiveEffectsIn(ns, efs, n, g.subtree) = 0)
\\* @type: ($id -> $node, Seq($effect), Int, $id) => Bool;
GuardsHoldIn(ns, efs, ti, n) == \\A j \\in DOMAIN T[ti].guards : GuardHoldsIn(ns, efs, T[ti].guards[j], n)

\\* @type: (Str, Str, Str) => Set(Int);
TransitionsFor(nt, st, ev) == {ti \\in DOMAIN T : T[ti].ntype = nt /\\ T[ti].src = st /\\ T[ti].evt = ev /\\ ~T[ti].auto}
\\* @type: (Set(Int)) => Int;
Least(S) == LET \\* @type: (Int, Int) => Int;
                Min(a, x) == IF a = 0 \\/ x < a THEN x ELSE a
            IN ApaFoldSet(Min, 0, S)
\\* @type: ($id -> $node, Seq($effect), $id) => Int;
DecideAutoIn(ns, efs, n) ==
  Least({ti \\in DOMAIN T : T[ti].ntype = ns[n].type /\\ T[ti].src = ns[n].state /\\ T[ti].auto /\\ GuardsHoldIn(ns, efs, ti, n)})

\\* @type: (Str, Str, Str) => Bool;
Ignores(nt, st, ev) == <<nt, st, ev>> \\in Ignored
\\* @type: (Str, Str) => Set(Int);
RouteFor(ev, fromType) == {j \\in DOMAIN Routes : Routes[j].evt = ev /\\ Routes[j].fromType = fromType}
\\* @type: (Str, Str) => Bool;
RouteIgnorable(ev, fromType) == \\E j \\in RouteFor(ev, fromType) : Routes[j].ignoreUnsat
Dropped == <<\"\", \"drop\", 0>>
Unrouted == <<\"\", \"!\", 0>>
\\* @type: ($id -> $node, $id, Str) => $id;
EmitTarget(ns, node, ev) ==
  LET R == RouteFor(ev, ns[node].type) IN
  IF R = {} THEN node
  ELSE LET r == Routes[Least(R)]
           a == AncestorIn(ns, node, r.toType)
       IN IF a /= NoId THEN a ELSE IF r.ignoreUnsat THEN Dropped ELSE Unrouted

\\* --- the handler is code: everything the definition says it may do (one emit per step) ---
\\* @type: ($acc, $id, Seq(Str)) => $acc;
Spawn(acc, node, spawns) ==
  LET \\* @type: ($acc, Str) => $acc;
      One(a, tp) == LET n == IF tp \\in DOMAIN ChildCount THEN ChildCount[tp] ELSE 1
                    IN [a EXCEPT !.children = @ \\cup { [id |-> <<node[1], tp, k>>, type |-> tp] : k \\in {k \\in 1..MaxChildren : k <= n} }]
  IN ApaFoldSeqLeft(One, acc, spawns)
\\* @type: (Int, $id, $id -> $node, Str) => $acc;
Abstract(ti, node, ns, ev) ==
  LET t == T[ti]
      a1 == Spawn(Acc0(ns[node].data), node, t.spawns)
      targets == IF a1.children /= {} THEN { c.id : c \\in a1.children } ELSE ChildrenIn(ns, node)
      \\* @type: (Seq($queued), Str) => Seq($queued);
      Cmd(acc, c) == LET \\* @type: (Seq($queued), $id) => Seq($queued);
                         To(acc2, tg) == Append(acc2, [target |-> tg, evt |-> c, auto |-> FALSE, source |-> node, sourceType |-> ns[node].type, payload |-> DefaultPayload])
                     IN ApaFoldSet(To, acc, targets)
      cmds == ApaFoldSeqLeft(Cmd, <<>>, t.cmds)
      \\* @type: (Seq($peffect), Str) => Seq($peffect);
      Eff(acc, e) == Append(acc, [spec |-> e, timeout |-> t.timeout])
      a2 == [a1 EXCEPT !.events = cmds, !.effects = ApaFoldSeqLeft(Eff, <<>>, t.effects)]
  IN IF ev = \"\" THEN a2
     ELSE [a2 EXCEPT !.events = Append(@, [target |-> EmitTarget(ns, node, ev), evt |-> ev, auto |-> FALSE, source |-> node,
                                             sourceType |-> ns[node].type, payload |-> DefaultPayload])]

"))

(def ^:private runtime-steps "
\\* --- the state ---
VARIABLES
  \\* @type: $id -> $node;
  nodes,
  \\* @type: Seq($queued);
  queue,
  \\* @type: Seq($effect);
  effects,
  \\* @type: Bool;
  bad,
  \\* @type: <<$id, Int>> -> Int;
  fired
vars == <<nodes, queue, effects, bad, fired>>

Quiescent == queue = <<>> /\\ \\A j \\in DOMAIN effects : effects[j].status \\notin Live
\\* @type: (Int) => Bool;
Eligible(i) == \\A j \\in DOMAIN queue : j < i => queue[j].target /= queue[i].target

\\* Auto requests for the nodes in `ids`, one pending per node at most.
\\* @type: ($id -> $node, Seq($effect), Seq($queued), Set($id)) => Seq($queued);
Pokes(ns, efs, q0, ids) ==
  LET \\* @type: (Seq($queued), $id) => Seq($queued);
      Poke(q, n) == LET ti == DecideAutoIn(ns, efs, n)
                        pending == \\E j \\in DOMAIN q : q[j].target = n /\\ q[j].auto
                    IN IF ti = 0 \\/ pending THEN q
                       ELSE Append(q, [target |-> n, evt |-> T[ti].evt, auto |-> TRUE, source |-> n, sourceType |-> ns[n].type, payload |-> DefaultPayload])
  IN ApaFoldSet(Poke, q0, ids)

\\* @type: (<<$id, Int>>) => Int;
Fired(key) == IF key \\in DOMAIN fired THEN fired[key] ELSE 0

\\* @type: ($id, Int, $payload, Seq($queued), Str) => Bool;
Apply(id, ti, payload, rest, ev) ==
  LET t == T[ti]
      n == nodes[id]
      r == IF t.hasPlan THEN RunPlan(ti, id, n.data, payload, nodes) ELSE Abstract(ti, id, nodes, ev)
      nodes1 == [nodes EXCEPT ![id] = [@ EXCEPT !.state = t.dst, !.data = r.data]]
      dup == \\E c \\in r.children : c.id \\in DOMAIN nodes
      \\* @type: ($id -> $node, $child) => $id -> $node;
      AddKid(ns, c) == ns @@ (c.id :> [type |-> c.type, state |-> Initial[c.type], parent |-> id, data |-> DefaultData])
      nodes2 == ApaFoldSet(AddKid, nodes1, r.children)
      \\* @type: ($effect) => $effect;
      Cancel(e) == IF e.owner = id /\\ e.status \\in Live THEN [e EXCEPT !.status = \"CANCELLED\"] ELSE e
      \\* @type: (Seq($effect), $effect) => Seq($effect);
      Cancelled(acc, e) == Append(acc, Cancel(e))
      effects1 == IF t.dst \\in TerminalOf[n.type] THEN ApaFoldSeqLeft(Cancelled, <<>>, effects) ELSE effects
      \\* @type: (Seq($effect), $peffect) => Seq($effect);
      Created(acc, e) == Append(acc, [owner |-> id, spec |-> e.spec, status |-> \"CREATED\", timeout |-> e.timeout])
      effects2 == ApaFoldSeqLeft(Created, effects1, r.effects)
      \\* @type: ($queued) => Bool;
      Kept(e) == e.target /= Dropped
      kept == SelectSeq(r.events, Kept)
      unknownTarget == \\E j \\in DOMAIN kept : kept[j].target = Unrouted \\/ kept[j].target \\notin DOMAIN nodes2
      queue1 == rest \\o kept
      key == <<id, ti>>
  IN /\\ nodes' = nodes2
     /\\ queue' = Pokes(nodes2, effects2, queue1, {id} \\cup { c.id : c \\in r.children })
     /\\ effects' = effects2
     /\\ fired' = (IF t.hasPlan THEN fired ELSE [x \\in (DOMAIN fired) \\cup {key} |-> IF x = key THEN Fired(key) + 1 ELSE fired[x]])
     /\\ bad' = (bad \\/ ~ParentAllowsIn(nodes, n.parent, n.type, t.dst) \\/ dup \\/ unknownTarget)

\\* @type: (Int, $id) => Set(Str);
EmitChoices(ti, id) ==
  LET t == T[ti] key == <<id, ti>> IN
  IF t.hasPlan \\/ t.emits = <<>> THEN {\"\"}
  ELSE IF Fired(key) >= MaxRepeat THEN {t.emits[Len(t.emits)]}
  ELSE {t.emits[j] : j \\in DOMAIN t.emits}

\\* @type: (Int) => Bool;
ProcessEvent(i) ==
  LET q == queue[i]
      rest == Remove(queue, i)
      n == nodes[q.target]
      S == TransitionsFor(n.type, n.state, q.evt)
      ti == IF q.auto THEN DecideAutoIn(nodes, effects, q.target) ELSE Least(S)
      ignorable == q.auto \\/ Ignores(n.type, n.state, q.evt) \\/ RouteIgnorable(q.evt, q.sourceType)
  IN IF ti = 0
     THEN /\\ queue' = rest
          /\\ bad' = (bad \\/ ~ignorable)
          /\\ UNCHANGED <<nodes, effects, fired>>
     ELSE IF ~q.auto /\\ ~GuardsHoldIn(nodes, effects, ti, q.target)
     THEN /\\ queue' = rest
          /\\ bad' = (bad \\/ ~RouteIgnorable(q.evt, q.sourceType))
          /\\ UNCHANGED <<nodes, effects, fired>>
     ELSE \\E ev \\in EmitChoices(ti, q.target) : Apply(q.target, ti, q.payload, rest, ev)

\\* --- effects: what a dispatcher, a rail or a callback would do ---
\\* @type: (Int, Str, Str) => Bool;
Outcome(i, status, ev) ==
  /\\ effects' = [effects EXCEPT ![i].status = status]
  /\\ queue' = (IF ev = \"\" THEN queue
               ELSE Append(queue, [target |-> effects[i].owner, evt |-> ev, auto |-> FALSE,
                                   source |-> NoId, sourceType |-> \"\", payload |-> DefaultPayload]))
  /\\ UNCHANGED <<nodes, bad, fired>>
\\* @type: (Int) => Bool;
EffectMove(i) ==
  LET e == effects[i] es == Especs[e.spec] IN
  \\/ e.status = \"CREATED\" /\\ es.dispatch /= \"\" /\\ Outcome(i, \"DISPATCHED\", es.dispatch)
  \\/ /\\ e.status \\in Live /\\ ~(e.status = \"CREATED\" /\\ es.dispatch /= \"\")
     /\\ \\/ Outcome(i, \"COMPLETED\", es.completion)
        \\/ es.failure /= \"\" /\\ Outcome(i, \"FAILED\", es.failure)
        \\/ AllowDrop /\\ Outcome(i, \"LOST\", e.timeout)

Init ==
  /\\ nodes = [x \\in {RootId} |-> [type |-> RootType, state |-> Initial[RootType], parent |-> NoId, data |-> DefaultData]]
  /\\ queue = << [target |-> RootId, evt |-> FirstEvent, auto |-> FALSE, source |-> NoId, sourceType |-> \"\", payload |-> FirstPayload] >>
  /\\ effects = <<>>
  /\\ bad = FALSE
  /\\ fired = [x \\in {} |-> 0]

Next ==
  /\\ ~bad
  /\\ \\/ \\E i \\in DOMAIN queue : Eligible(i) /\\ ProcessEvent(i)
     \\/ \\E i \\in DOMAIN effects : EffectMove(i)

\\* --- what must hold ---
NoRejection == ~bad
ChildrenAllowed == \\A n \\in DOMAIN nodes : ParentAllowsIn(nodes, nodes[n].parent, nodes[n].type, nodes[n].state)
NotDead == Quiescent => IsTerminalIn(nodes, RootId)
Properties == NoRejection /\\ ChildrenAllowed /\\ NotDead

")

(def ^:private runtime-induction "
\\* --- the inductive invariant: a well-formed state, the properties, and the application's lemmas ---
WellFormed ==
  /\\ RootId \\in DOMAIN nodes
  /\\ nodes[RootId].parent = NoId /\\ nodes[RootId].type = RootType
  /\\ \\A n \\in DOMAIN nodes : nodes[n].type \\in Types /\\ nodes[n].state \\in StatesOf[nodes[n].type]
  /\\ \\A n \\in DOMAIN nodes : n /= RootId => (nodes[n].parent \\in DOMAIN nodes /\\ nodes[n].parent /= n /\\ nodes[nodes[n].parent].parent /= n)
  /\\ \\A j \\in DOMAIN queue : queue[j].target \\in DOMAIN nodes /\\ queue[j].evt \\in Events
  /\\ \\A j \\in DOMAIN effects : effects[j].owner \\in DOMAIN nodes /\\ effects[j].spec \\in DOMAIN Especs
                               /\\ effects[j].status \\in {\"CREATED\", \"DISPATCHED\", \"COMPLETED\", \"FAILED\", \"CANCELLED\", \"LOST\"}
TypeOK ==
  /\\ nodes = Gen(NodeBound)
  /\\ queue = Gen(QueueBound)
  /\\ effects = Gen(EffectBound)
  /\\ bad \\in BOOLEAN
  /\\ fired = Gen(NodeBound)
\\* The invariant to prove inductive, and the states the step check starts from: any
\\* state of the bounded shapes that satisfies it (Gen chooses an arbitrary value).
IndInv == WellFormed /\\ Properties /\\ Lemmas
IndInit == TypeOK /\\ IndInv
")

(defn- value->apa
  "A payload value as a typed TLA+ value, following the schema."
  [v t]
  (cond
    (maybe? t) (if (nil? v)
                 (default-of t)
                 (str "[some |-> TRUE, v |-> " (value->apa v (second t)) "]"))
    (map? t) (tla-record (map (fn [[k ft]] [(fname k) (value->apa (get v k) ft)]) (sort-by (comp name key) t)))
    (set-type? t) (if (nil? v) "{}" (tla-set (map #(value->apa % (second t)) v)))
    (= :int t) (str (long (or v 0)))
    (= :str t) (q (or v ""))
    (= :bool t) (tla-bool (boolean v))
    :else (fail "schema type not modelled" t)))

(defn- driver [schemas* {:keys [root-type root-id first-event first-payload children max-repeat allow-drop bounds]}]
  (let [event-schema (get-in schemas* [:by-event first-event] {})
        {:keys [nodes queue effects] :or {nodes 6 queue 6 effects 6}} bounds]
    (str "RootType == " (q root-type) "\n"
         "\\* @type: () => $id;\n"
         "RootId == <<" (q root-id) ", \"\", 0>>\n"
         "FirstEvent == " (q first-event) "\n"
         "\\* @type: () => $payload;\n"
         "FirstPayload == [DefaultPayload EXCEPT "
         (if (empty? event-schema)
           "!.evt = \"\"]"   ; replaced below when the schema is empty
           (str (str/join ", " (map (fn [[k t]] (str "!." (fname k) " = " (value->apa (get first-payload k) t))) (sort-by (comp name key) event-schema))) "]"))
         "\n"
         "\\* @type: Str -> Int;\n"
         "ChildCount == " (fun-literal (for [[nt n] (sort-by key children)] [(q nt) (str (long n))]) "0") "\n"
         "MaxRepeat == " (long (or max-repeat 3)) "\n"
         "MaxChildren == " (long (reduce max 1 (vals children))) "\n"
         "AllowDrop == " (tla-bool allow-drop) "\n"
         "NodeBound == " nodes "\nQueueBound == " queue "\nEffectBound == " effects "\n")))

(defn module-name [specs] (str (ident (or (get-in specs [:manifest :profile :name]) "voucha")) "_typed"))

(defn generate
  "The typed TLA+ module for an artifact and a run configuration
  `{:root-type :root-id :first-event :first-payload :children :max-repeat
  :allow-drop :bounds {:nodes :queue :effects} :lemmas \"TLA+\"}`."
  [{:keys [artifact-id specs]} {:keys [root-type first-event lemmas] :as config}]
  (when-not (get-in specs [:node-types root-type])
    (throw (ex-info (str "unknown root node type " root-type) {:type ::bad-config})))
  (when-not (contains? (set (:events specs)) first-event)
    (throw (ex-info (str "unknown event " first-event) {:type ::bad-config})))
  (let [schemas* (schemas specs)
        name* (module-name specs)
        depth (count (:node-types specs))
        config (update config :root-id #(or % "root"))
        driver-src (str/replace (driver schemas* config) "[DefaultPayload EXCEPT !.evt = \"\"]" "DefaultPayload")]
    {(str name* ".tla")
     (str "---- MODULE " name* " ----\n"
          "\\* Generated by voucha from artifact " artifact-id "\n"
          "\\* Profile: " (get-in specs [:manifest :profile :name]) " " (get-in specs [:manifest :profile :version])
          ". Regenerate on every change.\n"
          "EXTENDS Integers, Sequences, FiniteSets, TLC, Apalache\n\n"
          (aliases schemas*) "\n"
          "\\* --- the definition's tables ---\n"
          (tables specs) "\n"
          (runtime-defaults schemas*)
          "\n\\* --- the run ---\n"
          driver-src "\n"
          (runtime-rules depth)
          "\n\\* --- the handlers that are plans ---\n"
          (plan-operators specs schemas*)
          runtime-steps
          "\n\\* --- the application's lemmas, for the induction ---\n"
          "Lemmas == " (or lemmas "TRUE") "\n"
          runtime-induction
          "====\n")}))

(defn write! [dir files]
  (doall (for [[rel content] (sort-by key files)
               :let [f (java.io.File. ^String dir ^String rel)]]
           (do (.mkdirs (.getParentFile f)) (spit f content) (.getPath f)))))

;; --- running Apalache ------------------------------------------------------------------

(defn apalache
  "The Apalache launcher: `APALACHE_MC`, else the usual places."
  []
  (some #(when (and % (.canExecute (java.io.File. ^String %))) %)
        (concat [(System/getenv "APALACHE_MC") "/opt/apalache/bin/apalache-mc"]
                (map str (sort (filter #(.isFile ^java.io.File %)
                                       (map #(java.io.File. ^java.io.File % "bin/apalache-mc")
                                            (or (.listFiles (java.io.File. (str (System/getProperty "user.home") "/.local/opt/apalache")))
                                                []))))))))

(defn- run! [dir args]
  (let [launcher (apalache)]
    (if-not launcher
      {:exit 2 :out "apalache-mc not found: set APALACHE_MC or install it under ~/.local/opt/apalache"}
      (let [pb (doto (ProcessBuilder. ^java.util.List (into [launcher] args))
                 (.directory (java.io.File. ^String dir))
                 (.redirectErrorStream true))
            proc (.start pb)
            out (slurp (.getInputStream proc))]
        {:exit (.waitFor proc) :out out}))))

(defn- counterexample [dir out]
  (when-let [f (some->> (re-find #"(?m)^.*Check the counterexample in:\s*\n?\s*(\S+counterexample\S*\.tla)" out) second)]
    (let [file (java.io.File. ^String f)
          file (if (.isAbsolute file) file (java.io.File. ^String dir f))]
      (when (.isFile file) (slurp file)))))

(defn- outcome [dir r]
  (let [out (:out r)]
    (cond
      (not (zero? (:exit r)))
      (if (re-find #"EXITCODE: ERROR \(12\)" out)
        {:ok? false :violated? true :out out :counterexample (counterexample dir out)}
        {:ok? false :error (or (some->> (re-find #"(?m)^(.*(?:rror|Error).*)$" out) second) "apalache failed") :out out})
      :else {:ok? true :out out})))

(defn typecheck! [dir name*]
  (outcome dir (run! dir ["typecheck" (str name* ".tla")])))

(defn check!
  "The bounded symbolic check: every behaviour of up to `length` steps."
  [dir name* {:keys [length] :or {length 8}}]
  (outcome dir (run! dir ["check" "--init=Init" "--next=Next" "--inv=Properties" (str "--length=" length) (str name* ".tla")])))

(defn induction!
  "The three checks of the inductive invariant. Returns a map of :init :step
  :implies, each an outcome, and :proven? when all three hold."
  [dir name*]
  (let [init (outcome dir (run! dir ["check" "--init=Init" "--next=Next" "--inv=IndInv" "--length=0" (str name* ".tla")]))
        step (outcome dir (run! dir ["check" "--init=IndInit" "--next=Next" "--inv=IndInv" "--length=1" (str name* ".tla")]))
        implies (outcome dir (run! dir ["check" "--init=IndInit" "--next=Next" "--inv=Properties" "--length=0" (str name* ".tla")]))]
    {:init init :step step :implies implies
     :proven? (and (:ok? init) (:ok? step) (:ok? implies))}))
