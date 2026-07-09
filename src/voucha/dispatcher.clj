(ns voucha.dispatcher
  "Effect and store-effect dispatchers, and the timeout scheduler.

  A dispatcher is the mirror image of the kernel. The kernel performs no I/O and
  commits atomically; the dispatcher performs I/O and never touches node state.
  Between them sits the effect lifecycle (design 27):

      CREATED -> DISPATCHING -> DISPATCHED -> ACKNOWLEDGED -> COMPLETED

  Every outcome an adapter reports becomes an event, and the kernel decides
  whether it advances the node. An adapter that throws has produced an *unknown*
  outcome, which is resolved by the effect's declared uncertainty policy
  (decision D8), never by blindly calling the endpoint again."
  (:require [voucha.adapter :as adapter]
            [voucha.codec :as codec]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.event :as event]
            [voucha.repo.outbox :as outbox]
            [voucha.repo.tree :as tree])
  (:import (java.sql Timestamp)
           (java.time Instant)))

(def ^:private default-backoff-ms 500)
(def ^:private max-dispatch-attempts 5)

(defn- now [] (Instant/now))

(defn- backoff-at
  [retry-count backoff-ms]
  (Timestamp/from (.plusMillis (now) (* (long backoff-ms) (bit-shift-left 1 (min retry-count 6))))))

(defn- specs-for
  [conn effect]
  (let [t (tree/fetch conn (:tree-id effect))]
    (:specs (artifact/fetch conn (:artifact-id t)))))

(defn- emit-effect-event!
  "Turn an adapter outcome into an event addressed at the effect's owner node.
  This is the only way an external system can influence the tree."
  [conn effect event-type payload]
  (when event-type
    (event/insert! conn {:event-id (codec/sha256 (str (:effect-instance-id effect) ":" event-type))
                         :tree-id (:tree-id effect)
                         :target-node-id (:owner-node-id effect)
                         :event-type event-type
                         :correlation-key (:correlation-key effect)
                         :causation-id (:effect-instance-id effect)
                         :payload (merge payload
                                         {:effect-instance-id (:effect-instance-id effect)
                                          :request-id (:external-request-id effect)})})))

;; --- outcome application -----------------------------------------------------

(defn- apply-outcome!
  "Record an adapter outcome durably and emit the event it implies.

  Runs in its own transaction, after the external call. If the process dies
  between the call and this commit, the effect stays DISPATCHING and is later
  resolved as uncertain -- which is exactly right, because we do not know."
  [conn spec effect {:keys [outcome external-request-id payload]}]
  (let [effect (cond-> effect external-request-id (assoc :external-request-id external-request-id))]
    (case outcome
      ;; Sent, with no acknowledgement yet -- a fire-and-forget queue send. The
      ;; broker told us the message left, nothing more; the consumer will answer
      ;; later on a different channel.
      :dispatched
      (do (effect/set-status! conn (:effect-instance-id effect) effect/status-dispatched
                              {:external-request-id external-request-id})
          (emit-effect-event! conn effect (:dispatch-event spec) payload))

      :acknowledged
      (do (effect/set-status! conn (:effect-instance-id effect) effect/status-acknowledged
                              {:external-request-id external-request-id :ack-payload payload})
          (emit-effect-event! conn effect (:ack-event spec) payload))

      :completed
      (do (effect/set-status! conn (:effect-instance-id effect) effect/status-completed
                              {:external-request-id external-request-id :completion-payload payload})
          (emit-effect-event! conn effect (:completion-event spec) payload))

      :failed
      (do (effect/set-status! conn (:effect-instance-id effect) effect/status-failed
                              {:external-request-id external-request-id :failure-payload payload})
          (emit-effect-event! conn effect (:failure-event spec) payload)))
    outcome))

(defn- resolve-uncertain!
  "The adapter threw. We do not know whether the external system received the
  request, so the effect's declared policy decides (design 29, decision D8)."
  [ds runtime spec effect error]
  (let [policy (keyword (:uncertainty-policy effect))
        backoff (get-in runtime [:dispatcher :backoff-ms] default-backoff-ms)
        max-attempts (get-in runtime [:dispatcher :max-attempts] max-dispatch-attempts)]
    (case policy
      ;; Safe to send again: the idempotency key protects the external system.
      :retry-safe
      (db/in-tx [tx ds]
        (if (>= (:retry-count effect) max-attempts)
          (do (effect/set-status! tx (:effect-instance-id effect) effect/status-failed
                                  {:failure-payload {:error error :attempts (:retry-count effect)}})
              (emit-effect-event! tx effect (:failure-event spec) {:error error})
              :failed)
          (do (effect/schedule-retry! tx (:effect-instance-id effect)
                                      (backoff-at (:retry-count effect) backoff) error)
              :retry-scheduled)))

      ;; Ask, never resubmit. Resubmitting a request the mainframe already holds
      ;; would double-post. An inconclusive answer leaves the effect in
      ;; DISPATCHED, which only the reconciliation path can claim.
      :query
      (let [adapter* (adapter/adapter-for runtime effect)
            result (try (adapter/query-status adapter* effect)
                        (catch Exception e {:outcome :unknown :error (ex-message e)}))]
        (if (= :unknown (:outcome result))
          (db/in-tx [tx ds]
            (effect/schedule-reconciliation! tx (:effect-instance-id effect)
                                             (backoff-at (:retry-count effect) backoff)
                                             (str "outcome unknown: " error))
            :query-inconclusive)
          (db/in-tx [tx ds]
            (apply-outcome! tx spec effect result)
            (:outcome result))))

      ;; Neither safe to retry nor answerable: a human decides.
      :manual
      (db/in-tx [tx ds]
        (effect/park-uncertain! tx (:effect-instance-id effect) error)
        :parked))))

;; --- external effects ---------------------------------------------------------

(defn- dispatch-external!
  [ds runtime effect spec]
  ;; Mark DISPATCHED before the call would be a lie; mark after, and a crash
  ;; leaves DISPATCHING. DISPATCHING is the honest state for "we may have sent it".
  (let [adapter* (adapter/adapter-for runtime effect)
        attempt-no (inc (:retry-count effect))
        result (try {:ok (adapter/dispatch adapter* effect)}
                    (catch Exception e {:error (ex-message e)}))]
    (if-let [r (:ok result)]
      (db/in-tx [tx ds]
        (effect/record-attempt! tx {:attempt-id (codec/sha256 (str (:effect-instance-id effect) ":" attempt-no))
                                    :effect-instance-id (:effect-instance-id effect)
                                    :attempt-no attempt-no
                                    :status (name (:outcome r))
                                    :external-request-id (:external-request-id r)
                                    :response-payload (:payload r)})
        (apply-outcome! tx spec effect r))
      (do (db/in-tx [tx ds]
            (effect/record-attempt! tx {:attempt-id (codec/sha256 (str (:effect-instance-id effect) ":" attempt-no))
                                        :effect-instance-id (:effect-instance-id effect)
                                        :attempt-no attempt-no
                                        :status "ERROR"
                                        :error-detail (:error result)}))
          (resolve-uncertain! ds runtime spec effect (:error result))))))

;; --- store effects -------------------------------------------------------------

(defn- dispatch-store!
  [ds runtime effect spec]
  (let [adapter* (adapter/adapter-for runtime effect)
        attempt-no (inc (:retry-count effect))
        result (try {:ok (adapter/write adapter* effect)}
                    (catch Exception e {:error (ex-message e)}))]
    (if-let [{:keys [target record-key payload]} (:ok result)]
      (db/in-tx [tx ds]
        (effect/write-logged! tx {:write-id (codec/sha256 (str (:effect-instance-id effect) ":" target ":" record-key))
                                  :effect-instance-id (:effect-instance-id effect)
                                  :target target :record-key record-key :payload payload})
        (effect/record-attempt! tx {:attempt-id (codec/sha256 (str (:effect-instance-id effect) ":" attempt-no))
                                    :effect-instance-id (:effect-instance-id effect)
                                    :attempt-no attempt-no :status "completed"})
        (apply-outcome! tx spec effect {:outcome :completed :payload {:target target :record-key record-key}}))
      (do (db/in-tx [tx ds]
            (effect/record-attempt! tx {:attempt-id (codec/sha256 (str (:effect-instance-id effect) ":" attempt-no))
                                        :effect-instance-id (:effect-instance-id effect)
                                        :attempt-no attempt-no :status "ERROR"
                                        :error-detail (:error result)}))
          (resolve-uncertain! ds runtime spec effect (:error result))))))

;; --- the dispatcher loop --------------------------------------------------------

(defn- reconcile-uncertain!
  "Resolve a possibly-sent request by asking the external system, keyed by the
  identifier it returned. This path never calls `dispatch`."
  [ds runtime effect spec]
  (let [adapter* (adapter/adapter-for runtime effect)
        backoff (get-in runtime [:dispatcher :backoff-ms] default-backoff-ms)
        result (try (adapter/query-status adapter* effect)
                    (catch Exception e {:outcome :unknown :error (ex-message e)}))]
    (if (= :unknown (:outcome result))
      (db/in-tx [tx ds]
        (effect/schedule-reconciliation! tx (:effect-instance-id effect)
                                         (backoff-at (:retry-count effect) backoff)
                                         "outcome still unknown")
        :query-inconclusive)
      (db/in-tx [tx ds] (apply-outcome! tx spec effect result)))))

(defn dispatch-once!
  "Claim and dispatch up to `n` ready effects, then reconcile up to `n` effects
  whose outcome is unknown. Returns their outcomes.

  The claim commits before any adapter runs, so the external call never happens
  inside a transaction (design 52)."
  ([ds runtime] (dispatch-once! ds runtime (get-in runtime [:dispatcher :batch-size] 50)))
  ([ds runtime n]
   (let [at (Timestamp/from (now))
         [claimed reconcilable]
         (db/in-tx [tx ds] [(effect/claim-dispatchable! tx at n)
                            (effect/claim-reconcilable! tx at n)])
         all (concat claimed reconcilable)
         specs (when (seq all) (db/in-tx [tx ds] (specs-for tx (first all))))
         run (fn [reconcile?]
               (fn [e]
                 (let [spec (compiler/effect-spec specs (:effect-name e))]
                   {:effect-instance-id (:effect-instance-id e)
                    :effect-name (:effect-name e)
                    :outcome (cond
                               reconcile? (reconcile-uncertain! ds runtime e spec)
                               (= "store" (:effect-kind e)) (dispatch-store! ds runtime e spec)
                               :else (dispatch-external! ds runtime e spec))})))]
     (into (mapv (run false) claimed) (mapv (run true) reconcilable)))))

(defn- correlate
  "Find the effect an inbound outcome belongs to.

  A request id is the strongest correlation, but a queue send returns none: the
  consumer knows only the correlation key that travelled with the message. In
  that case the effect name disambiguates, since one node may own several
  effects sharing a correlation key (design 28, 30)."
  [conn {:keys [effect-instance-id external-request-id tree-id correlation-key effect-name]}]
  (cond
    effect-instance-id
    (effect/fetch conn effect-instance-id)

    external-request-id
    (effect/by-external-request-id conn external-request-id)

    (and tree-id correlation-key)
    (let [candidates (cond->> (effect/by-correlation-key conn tree-id correlation-key)
                       effect-name (filter #(= effect-name (:effect-name %))))
          live (remove #(contains? effect/terminal-statuses (:status %)) candidates)]
      (when (> (count live) 1)
        (throw (ex-info "Correlation key matches more than one live effect"
                        {:type ::ambiguous-correlation
                         :correlation-key correlation-key
                         :effects (mapv :effect-name live)})))
      ;; Fall back to a settled effect when nothing is live, so a duplicate
      ;; delivery is reported as "already terminal" rather than as an
      ;; uncorrelated callback. They are different problems, and an operator
      ;; chasing a missing message must not be told the key is unknown.
      (or (first live) (first candidates)))))

(defn deliver-callback!
  "Deliver an asynchronous outcome from an external system -- a callback, a queue
  response, a reconciliation result -- to the effect that requested it.

  This is how an ACKNOWLEDGED effect reaches COMPLETED: the mainframe answers
  later, correlated by the request id it handed back, or a queue consumer answers
  correlated by the key that travelled with the message (design 28, 30). The
  resulting event drives the owner node like any other."
  [ds {:keys [outcome payload] :as delivery}]
  (db/in-tx [tx ds]
    (let [e (correlate tx delivery)]
      (when-not e
        (throw (ex-info "Callback could not be correlated to any effect"
                        {:type ::uncorrelated-callback
                         :delivery (dissoc delivery :payload)})))
      (when (contains? effect/terminal-statuses (:status e))
        (throw (ex-info "Effect is already terminal; refusing to re-apply an outcome"
                        {:type ::effect-already-terminal
                         :effect-instance-id (:effect-instance-id e)
                         :status (:status e)})))
      (let [spec (compiler/effect-spec (specs-for tx e) (:effect-name e))]
        (apply-outcome! tx spec e {:outcome outcome
                                   :external-request-id (:external-request-id e)
                                   :payload payload})))))

(defn drain-outbox!
  "Mark outbox rows dispatched. The outbox exists so that 'an effect was created'
  is observable outside the kernel transaction without polling effect_instance."
  [ds]
  (db/in-tx [tx ds]
    (let [rows (outbox/claim-pending tx 100)]
      (doseq [r rows] (outbox/mark-dispatched! tx (:outbox-id r)))
      (count rows))))

;; --- timeouts --------------------------------------------------------------------

(defn fire-due-timeouts!
  "Turn elapsed timeouts into events. A timeout is not a failure; it is an event
  the artifact may or may not have a transition for."
  ([ds] (fire-due-timeouts! ds (Timestamp/from (now))))
  ([ds at]
   (db/in-tx [tx ds]
     (let [due (outbox/claim-due tx at 100)]
       (doseq [{:keys [timeout-id tree-id node-id event-type payload effect-instance-id]} due]
         (outbox/mark-fired! tx timeout-id)
         (event/insert! tx {:event-id (codec/sha256 (str "timeout:" timeout-id))
                            :tree-id tree-id
                            :target-node-id node-id
                            :event-type event-type
                            :causation-id timeout-id
                            :payload (merge payload
                                            (when effect-instance-id
                                              {:effect-instance-id effect-instance-id}))}))
       (count due)))))

(defn run-once!
  "One full turn of the outside world: dispatch ready effects, fire due timeouts,
  drain the outbox."
  [ds runtime]
  {:dispatched (dispatch-once! ds runtime)
   :timeouts (fire-due-timeouts! ds)
   :outbox (drain-outbox! ds)})
