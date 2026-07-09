(ns voucha.kernel
  "The transactional execution kernel (design 52).

  One event, one database transaction, one checkpoint. Inside the transaction
  the kernel loads the node and exactly the hierarchical context the transition
  declares it needs, validates local and hierarchical rules against the pinned
  artifact, runs the deterministic handler, and persists everything the handler
  decided: the state patch, internal events, effect intents, timeouts, outbox
  rows, and the transition log. It performs no external I/O.

  The kernel is generic. It reads node types, states, constraints, counters and
  routes out of the artifact. It has no idea what a Batch is."
  (:require [clojure.string :as str]
            [voucha.codec :as codec]
            [voucha.compiler :as compiler]
            [voucha.constraint :as constraint]
            [voucha.db :as db]
            [voucha.facts :as facts]
            [voucha.patch :as patch]
            [voucha.plan :as plan]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.event :as event]
            [voucha.repo.node :as node]
            [voucha.repo.outbox :as outbox]
            [voucha.repo.transition-log :as tlog]
            [voucha.repo.tree :as tree])
  (:import (java.sql Timestamp)
           (java.time Instant OffsetDateTime)))

(def ^:private aggregate-handler "kernel/aggregate")
(def ^:private child-added-handler "kernel/child-added")

(defn- ->instant
  [t]
  (condp instance? t
    Instant t
    Timestamp (.toInstant ^Timestamp t)
    OffsetDateTime (.toInstant ^OffsetDateTime t)
    (throw (ex-info "Unsupported timestamp type" {:value t :class (class t)}))))

;; --- context loading ---------------------------------------------------------

(defn- effect-scope-needed
  "Effect counts are the expensive part of context loading, so only the
  transitions whose constraints ask for them pay (design 53)."
  [constraints]
  (reduce (fn [acc {:keys [constraint scope]}]
            (if (= :no-outstanding-effects constraint)
              (conj acc (if (= :subtree scope) :subtree :node))
              acc))
          #{} constraints))

(defn- load-context
  "Ancestors are always loaded when the node has a parent: parent-state child
  allowances (design 16) are enforced on every transition, not only on those
  that happen to declare a :parent-state constraint."
  [conn node constraints]
  (let [scopes (effect-scope-needed constraints)
        ancestors (when (:parent-node-id node)
                    (node/ancestors conn (:tree-id node) (:node-id node)))]
    (cond-> {:node node
             :parent (first ancestors)
             :ancestors (into {} (map (juxt :node-type identity)) ancestors)}
      (contains? scopes :node)
      (assoc-in [:outstanding-effects :node]
                (effect/outstanding-count conn (:tree-id node) (:node-id node)))
      (contains? scopes :subtree)
      (assoc-in [:outstanding-effects :subtree]
                (effect/outstanding-count-subtree conn (:tree-id node) (:node-id node))))))

;; --- counters (decision D6) --------------------------------------------------

(defn- counter-deltas
  "Counter changes a parent must apply because a child moved between states.

  A counter is the *current* number of children in a set of states, so a child
  leaving a counted state decrements and a child entering one increments. Were
  it increment-only, a transaction that went ENRICHED and later FAILED would be
  counted twice and its batch would never reconcile."
  [specs parent-type child-type from-state to-state]
  (let [leaving (set (compiler/counters-watching specs parent-type child-type from-state))
        entering (set (compiler/counters-watching specs parent-type child-type to-state))]
    (concat (map (fn [c] (list 'inc-in [:counters c] -1)) (sort (remove entering leaving)))
            (map (fn [c] (list 'inc-in [:counters c] 1)) (sort (remove leaving entering))))))

;; --- plan application --------------------------------------------------------

(defn- effect-intent
  [specs {:keys [tree-id node-id artifact-id]} facts* {:keys [effect request]} kind]
  (let [spec (compiler/effect-spec specs effect)
        ctx {:tree-id tree-id :node-id node-id}
        idem (->> (:idempotency-key spec)
                  (map #(get ctx % (name %)))
                  (str/join ":"))]
    {:effect-instance-id (facts/next-id facts*)
     :tree-id tree-id
     :owner-node-id node-id
     :effect-kind kind
     :effect-name effect
     :effect-version (:version spec)
     :artifact-id artifact-id
     :idempotency-key (str effect ":" (:version spec) ":" idem)
     :correlation-key (str (get ctx (:correlation-key spec)))
     :uncertainty-policy (:uncertainty-policy spec)
     :request-payload request}))

(defn- validate-plan-against-artifact!
  [specs node p]
  (let [nt (:node-type node)
        nt-spec (compiler/node-type-spec specs nt)
        permitted (set (:may-emit-effects nt-spec))]
    (when-not (contains? (set (:states nt-spec)) (:state p))
      (throw (ex-info (format "Plan targets state %s, which %s does not define" (:state p) nt)
                      {:type ::invalid-target-state :node-type nt :state (:state p)})))
    (doseq [{:keys [effect]} (concat (:call p) (:store p))]
      (when-not (contains? permitted effect)
        ;; Invariant (design 65): no effect emitted where the artifact does not permit it.
        (throw (ex-info (format "%s may not emit effect %s" nt effect)
                        {:type ::effect-not-permitted :node-type nt :effect effect}))))
    (doseq [{:keys [node-type]} (:child p)]
      (when-not (contains? (set (:may-contain nt-spec)) node-type)
        (throw (ex-info (format "%s may not contain %s" nt node-type)
                        {:type ::illegal-child-type :node-type nt :child-type node-type}))))
    p))

(defn- parent-state-allows-child?
  "Design 16: a parent state constrains which states its children may occupy."
  [specs parent child-to-state]
  (if-let [allowed (and parent
                        (compiler/child-states-allowed specs (:node-type parent)
                                                       (:local-state parent)
                                                       (:node-type child-to-state)))]
    (contains? (set allowed) (:state child-to-state))
    true))

;; --- the transition ----------------------------------------------------------

(defn- update-parent-counters!
  "Fold a child's state change into its parent's aggregate counters, in the same
  transaction as the child's own transition.

  The kernel does this itself rather than relying on a handler to emit a
  bubbling event: counters are runtime-owned state, and a domain author who
  forgot to emit would silently produce a parent that can never reconcile. The
  parent row's lock_version still serialises concurrent siblings -- one wins,
  the other retries against fresh counters.

  The update is a state change, so it is checkpointed like any other."
  [conn specs parent child ev facts* from-state to-state]
  (when parent
    (let [deltas (counter-deltas specs (:node-type parent) (:node-type child) from-state to-state)]
      (when (seq deltas)
        (let [ops (vec deltas)
              new-data (patch/apply-patch (:local-data parent) ops)]
          (node/update-state! conn (assoc parent :local-data new-data))
          (tlog/append! conn {:transition-id (facts/next-id facts*)
                              :tree-id (:tree-id parent)
                              :node-id (:node-id parent)
                              :artifact-id (:artifact-id ev)
                              :triggering-event-id (:event-id ev)
                              :from-state (:local-state parent)
                              :to-state (:local-state parent)
                              :handler-name aggregate-handler
                              :state-patch ops}))))))

(defn- persist-plan!
  [conn specs node parent ev facts* p read-set]
  (let [;; A child creation changes the parent's :child-count, so it rides in the
        ;; parent's own patch rather than being a second, unlogged write.
        ops (cond-> (vec (:patch p))
              (seq (:child p)) (conj (list 'inc-in [:child-count] (count (:child p)))))
        new-data (patch/apply-patch (:local-data node) ops)
        to-state (:state p)
        terminal? (compiler/terminal? specs (:node-type node) to-state)
        effects (mapv #(effect-intent specs (assoc node :artifact-id (:artifact-id ev))
                                      facts* % :external)
                      (:call p))
        stores (mapv #(effect-intent specs (assoc node :artifact-id (:artifact-id ev))
                                     facts* % :store)
                     (:store p))
        transition-id (facts/next-id facts*)]

    ;; 1. runtime-owned node state, under optimistic lock
    (node/update-state! conn (assoc node
                                    :local-state to-state
                                    :local-data new-data
                                    :status (if terminal? node/status-terminal node/status-active)))

    ;; 2. children this transition decided to create
    (doseq [{:keys [node-id node-type]} (:child p)]
      (node/insert! conn {:tree-id (:tree-id node)
                          :node-id node-id
                          :parent-node-id (:node-id node)
                          :node-type node-type
                          :local-state (get-in specs [:node-types node-type :initial-state])
                          :local-data {:child-count 0 :counters {}}}))

    ;; 3. leaving a state disarms the timeouts that state armed
    (when (not= to-state (:local-state node))
      (outbox/cancel-for-node! conn (:tree-id node) (:node-id node)))

    ;; 4. durable effect intents; dispatchers run them only after commit
    (doseq [e (concat effects stores)]
      (effect/insert! conn e)
      (outbox/enqueue! conn {:outbox-id (facts/next-id facts*)
                             :tree-id (:tree-id node)
                             :node-id (:node-id node)
                             :type (str "effect:" (name (:effect-kind e)))
                             :payload {:effect-instance-id (:effect-instance-id e)}}))

    ;; 5. timeout policy
    (when-let [{:keys [after-ms event]} (:timeout p)]
      (outbox/schedule-timeout!
       conn {:timeout-id (facts/next-id facts*)
             :tree-id (:tree-id node)
             :node-id (:node-id node)
             :timeout-kind "transition"
             :event-type event
             :fire-at (Timestamp/from (.plusMillis ^Instant (facts/transaction-time facts*)
                                                     (long after-ms)))}))

    ;; 6. internal events. An event with a target is a downward command to a
    ;;    named node; one without bubbles upward along the artifact's routes.
    (doseq [{:keys [event-type payload target-node-id]} (:emit p)]
      (event/insert! conn {:event-id (facts/next-id facts*)
                           :tree-id (:tree-id node)
                           :target-node-id target-node-id
                           :event-type event-type
                           :artifact-id (:artifact-id ev)
                           :causation-id (:event-id ev)
                           :correlation-key (:node-id node)
                           :payload (assoc payload
                                           :source-node-id (:node-id node)
                                           :source-node-type (:node-type node)
                                           :source-from-state (:local-state node)
                                           :source-to-state to-state)}))

    ;; 7. the parent's aggregate view of this child
    (update-parent-counters! conn specs parent node ev facts* (:local-state node) to-state)

    ;; 8. the checkpoint
    (tlog/append! conn {:transition-id transition-id
                        :tree-id (:tree-id node)
                        :node-id (:node-id node)
                        :artifact-id (:artifact-id ev)
                        :triggering-event-id (:event-id ev)
                        :from-state (:local-state node)
                        :to-state to-state
                        :handler-name (str (:handler p))
                        :context-read-set read-set
                        :state-patch ops
                        :emitted-events (mapv :event-type (:emit p))
                        :created-effects (mapv :effect-name effects)
                        :created-store-effects (mapv :effect-name stores)})

    {:outcome :transitioned
     :transition-id transition-id
     :node-id (:node-id node)
     :from-state (:local-state node)
     :to-state to-state
     :created-effects (mapv :effect-instance-id effects)
     :created-store-effects (mapv :effect-instance-id stores)
     :created-children (mapv :node-id (:child p))}))

;; --- event routing -----------------------------------------------------------

(defn- resolve-target
  "Resolve the node an event addresses. An event names its node directly, or
  bubbles from a source node to the nearest ancestor of the routed type
  (design 31)."
  [conn specs ev]
  (if-let [nid (:target-node-id ev)]
    (node/fetch conn (:tree-id ev) nid)
    (let [src-id (get-in ev [:payload :source-node-id])
          src-type (get-in ev [:payload :source-node-type])
          rule (compiler/routing-rule specs (:event-type ev) src-type)]
      (when (and rule src-id (= :upward (:scope rule)))
        (->> (node/ancestors conn (:tree-id ev) src-id)
             (filter #(= (:to-node-type rule) (:node-type %)))
             first)))))

(defn- ignorable?
  "Aggregating routes advance the parent only when its constraints are met. A
  batch that is not yet fully enriched simply does not move when one of its
  transactions finishes; that is progress, not an error."
  [specs ev source-node-type]
  (= :ignore (:on-unsatisfied (compiler/routing-rule specs (:event-type ev) source-node-type))))

;; --- public API --------------------------------------------------------------

(defn process-event!
  "Process one event inside one kernel transaction. Returns an outcome map.

  Outcomes:
    :transitioned  the node moved and a checkpoint was written
    :aggregated    the node's counters moved but no transition applied
    :ignored       nothing applied, and the route permits that
    :rejected      a rule forbade the transition; the reason is recorded"
  [conn {:keys [handlers] :as _runtime} event-id]
  (let [ev (event/fetch conn event-id)
        _ (when-not ev (throw (ex-info "Unknown event" {:type ::unknown-event :event-id event-id})))
        tree* (tree/fetch conn (:tree-id ev))
        _ (when-not tree* (throw (ex-info "Unknown tree" {:type ::unknown-tree :tree-id (:tree-id ev)})))
        ;; Execution is pinned: the tree's artifact governs, not the newest one (design 33).
        specs (:specs (artifact/fetch conn (:artifact-id tree*)))
        ev (assoc ev :artifact-id (:artifact-id tree*))
        ;; One clock reading per kernel transaction, taken from the database.
        tx-time (->instant (:now (db/execute-one! conn ["SELECT now() AS now"])))
        facts* (facts/facts tx-time event-id)
        target (resolve-target conn specs ev)
        source-type (get-in ev [:payload :source-node-type])]

    (cond
      (nil? target)
      (if (ignorable? specs ev source-type)
        (do (event/mark! conn event-id event/status-ignored)
            {:outcome :ignored :reason "no target node"})
        (do (event/mark-rejected! conn event-id "no target node for event")
            {:outcome :rejected :reason "no target node for event"}))

      :else
      (let [t (compiler/transition-for specs (:node-type target) (:local-state target) (:event-type ev))]
        (cond
          (nil? t)
          (if (ignorable? specs ev source-type)
            (do (event/mark! conn event-id event/status-ignored)
                {:outcome :ignored :node-id (:node-id target)
                 :reason "no transition for state and event"})
            (let [reason (format "%s has no transition from %s on %s"
                                 (:node-type target) (:local-state target) (:event-type ev))]
              (event/mark-rejected! conn event-id reason)
              {:outcome :rejected :reason reason}))

          :else
          (let [ctx (load-context conn target (:requires t))
                {:keys [ok? failures read-set]} (constraint/evaluate-all (:requires t) ctx)]
            (if-not ok?
              (let [reason (str "hierarchical constraint(s) not satisfied: "
                                (str/join "; " (map :reason failures)))]
                (if (ignorable? specs ev source-type)
                  ;; A bubbled child completion that does not yet satisfy the parent's
                  ;; aggregate is progress, not an error: the batch simply waits.
                  (do (event/mark! conn event-id event/status-ignored)
                      {:outcome :ignored :node-id (:node-id target)
                       :reason reason :blocked-by failures})
                  (do (event/mark-rejected! conn event-id reason)
                      {:outcome :rejected :reason reason :blocked-by failures})))

              (let [handler (get handlers (:handler t))
                    _ (when-not handler
                        (throw (ex-info (format "No handler registered for %s" (:handler t))
                                        {:type ::missing-handler :handler (:handler t)})))
                    p (-> (handler (assoc ctx :facts facts* :event ev) ev)
                          plan/validate!
                          (assoc :handler (:handler t)))
                    _ (validate-plan-against-artifact! specs target p)
                    _ (when-not (parent-state-allows-child?
                                 specs (:parent ctx)
                                 {:node-type (:node-type target) :state (:state p)})
                        (throw (ex-info (format "parent %s.%s does not allow child %s state %s"
                                                (:node-type (:parent ctx)) (:local-state (:parent ctx))
                                                (:node-type target) (:state p))
                                        {:type ::child-state-not-allowed})))
                    result (persist-plan! conn specs target (:parent ctx) ev facts* p read-set)]
                (event/mark! conn event-id event/status-processed)
                result))))))))

(defn submit-event!
  "Ingest an external event. It is durable before it is processed."
  [conn {:keys [event-id tree-id target-node-id event-type payload
                correlation-key operator-id operator-reason]}]
  (event/insert! conn {:event-id (or event-id (codec/sha256 (str tree-id target-node-id event-type
                                                                (pr-str payload))))
                       :tree-id tree-id
                       :target-node-id target-node-id
                       :event-type event-type
                       :payload (or payload {})
                       :correlation-key correlation-key
                       :operator-id operator-id
                       :operator-reason operator-reason}))

(defn drain!
  "Process pending events until none remain, in separate transactions.

  Each event gets its own transaction, so one poisonous event cannot roll back
  the work of its siblings. An event that fails is not retried within the same
  pass: retrying immediately would burn its whole attempt budget in a tight loop
  and park it, when the cause may be transient -- a sibling holding the parent's
  lock, say. It is left for the next pass, and parked only once its attempts are
  exhausted across passes (decision D7)."
  [ds runtime]
  (loop [outcomes [] failed #{} guard 0]
    (when (> guard 100000)
      (throw (ex-info "Event drain did not converge" {:type ::drain-runaway})))
    (let [pending (db/in-tx [tx ds]
                    (mapv :event-id (event/claim-pending tx (inc (count failed)))))
          event-id (first (remove failed pending))]
      (if (nil? event-id)
        outcomes
        (let [outcome (try
                        (db/in-tx [tx ds] (process-event! tx runtime event-id))
                        (catch Exception e
                          (db/in-tx [tx ds]
                            (event/record-failure! tx event-id (ex-message e)
                                                   (get-in runtime [:event :max-attempts] 5)))
                          {:outcome :failed :error (ex-message e)}))]
          (recur (conj outcomes (assoc outcome :event-id event-id))
                 (cond-> failed (= :failed (:outcome outcome)) (conj event-id))
                 (inc guard)))))))

;; --- tree construction -------------------------------------------------------

(defn create-tree!
  [conn {:keys [tree-id artifact-id root-node-id root-node-type profile-name profile-version]}]
  (let [specs (:specs (artifact/fetch conn artifact-id))
        initial (get-in specs [:node-types root-node-type :initial-state])]
    (tree/insert! conn {:tree-id tree-id :artifact-id artifact-id :root-node-id root-node-id
                        :profile-name profile-name :profile-version profile-version})
    (node/insert! conn {:tree-id tree-id :node-id root-node-id :node-type root-node-type
                        :local-state initial :local-data {:child-count 0 :counters {}}})
    tree-id))

(defn add-child!
  "Create a child node and account for it in its parent's :child-count.

  The parent's data changes, so this writes a checkpoint too -- otherwise a
  counter-based completion rule could be satisfied by a child the log never
  mentions."
  [conn {:keys [tree-id parent-node-id node-id node-type]}]
  (let [tree* (tree/fetch conn tree-id)
        specs (:specs (artifact/fetch conn (:artifact-id tree*)))
        parent (node/fetch conn tree-id parent-node-id)
        nt-spec (compiler/node-type-spec specs node-type)]
    (when-not (contains? (set (:may-contain (compiler/node-type-spec specs (:node-type parent)))) node-type)
      (throw (ex-info (format "%s may not contain %s" (:node-type parent) node-type)
                      {:type ::illegal-child-type})))
    (node/insert! conn {:tree-id tree-id :node-id node-id :parent-node-id parent-node-id
                        :node-type node-type :local-state (:initial-state nt-spec)
                        :local-data {:child-count 0 :counters {}}})
    (let [ops ['(inc-in [:child-count] 1)]
          new-data (patch/apply-patch (:local-data parent) ops)]
      (node/update-state! conn (assoc parent :local-data new-data))
      (tlog/append! conn {:transition-id (codec/sha256 (str tree-id node-id "child-added"))
                          :tree-id tree-id
                          :node-id parent-node-id
                          :artifact-id (:artifact-id tree*)
                          :triggering-event-id (str "child-added:" node-id)
                          :from-state (:local-state parent)
                          :to-state (:local-state parent)
                          :handler-name child-added-handler
                          :state-patch ops}))
    node-id))
