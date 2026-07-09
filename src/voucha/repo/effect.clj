(ns voucha.repo.effect
  "Persistence for effect_instance.

  External effects and store effects share one table, discriminated by
  effect_kind (decision D5): the lifecycle, idempotency, retry, timeout and
  claiming machinery is identical, and 'which effects does this node still owe?'
  stays a single query.

  Effects are created inside the kernel transaction and executed by dispatchers
  strictly after it commits (design 26)."
  (:require [next.jdbc :as jdbc]
            [voucha.codec :as codec]
            [voucha.db :as db]))

(def status-created "CREATED")
(def status-dispatching "DISPATCHING")
(def status-dispatched "DISPATCHED")
(def status-acknowledged "ACKNOWLEDGED")
(def status-completed "COMPLETED")
(def status-dispatch-failed "DISPATCH_FAILED")
(def status-failed "FAILED")
(def status-timed-out "TIMED_OUT")
(def status-cancelled "CANCELLED")

(def terminal-statuses
  #{status-completed status-failed status-timed-out status-cancelled})

(def outstanding-statuses
  (into #{} (remove terminal-statuses)
        [status-created status-dispatching status-dispatched status-acknowledged]))

(defn- ->effect
  [row]
  (when row
    {:effect-instance-id (:effect_instance_id row)
     :tree-id (:tree_id row)
     :owner-node-id (:owner_node_id row)
     :effect-kind (:effect_kind row)
     :effect-name (:effect_name row)
     :effect-version (:effect_version row)
     :artifact-id (:artifact_id row)
     :status (:status row)
     :uncertainty-policy (:uncertainty_policy row)
     :idempotency-key (:idempotency_key row)
     :correlation-key (:correlation_key row)
     :external-request-id (:external_request_id row)
     :request-payload (codec/<-jsonb (:request_payload row))
     :ack-payload (codec/<-jsonb (:ack_payload row))
     :completion-payload (codec/<-jsonb (:completion_payload row))
     :failure-payload (codec/<-jsonb (:failure_payload row))
     :retry-count (:retry_count row)}))

(defn insert!
  "Create a durable effect intent. Returns the effect instance id.

  The unique index on (effect_name, effect_version, idempotency_key) means a
  replayed transition cannot create a second request for the same work; the
  existing row is returned instead."
  [conn {:keys [effect-instance-id tree-id owner-node-id effect-kind effect-name
                effect-version artifact-id idempotency-key correlation-key
                uncertainty-policy request-payload timeout-at]
         :or {request-payload {} uncertainty-policy "manual"}}]
  (let [res (jdbc/execute-one!
             conn
             ["INSERT INTO effect_instance
                (effect_instance_id, tree_id, owner_node_id, effect_kind, effect_name,
                 effect_version, artifact_id, status, uncertainty_policy, idempotency_key,
                 correlation_key, request_payload, request_payload_hash, timeout_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (effect_name, effect_version, idempotency_key) DO NOTHING
               RETURNING effect_instance_id"
              effect-instance-id tree-id owner-node-id (name effect-kind) effect-name
              effect-version artifact-id status-created (name uncertainty-policy)
              idempotency-key correlation-key
              (codec/->jsonb request-payload) (codec/content-hash request-payload)
              timeout-at]
             db/default-opts)]
    (or (:effect_instance_id res)
        ;; Idempotent re-creation: the original intent already exists.
        (:effect_instance_id
         (db/execute-one! conn
                          ["SELECT effect_instance_id FROM effect_instance
                             WHERE effect_name = ? AND effect_version = ? AND idempotency_key = ?"
                           effect-name effect-version idempotency-key])))))

(defn fetch
  [conn effect-instance-id]
  (->effect (db/execute-one! conn ["SELECT * FROM effect_instance WHERE effect_instance_id = ?"
                                   effect-instance-id])))

(defn by-owner
  [conn tree-id owner-node-id]
  (mapv ->effect (db/execute! conn ["SELECT * FROM effect_instance
                                      WHERE tree_id = ? AND owner_node_id = ?
                                      ORDER BY created_at" tree-id owner-node-id])))

(defn outstanding-count
  "Effects owned by one node that have not reached a terminal status."
  [conn tree-id node-id]
  (:n (db/execute-one!
       conn
       (into ["SELECT COUNT(*) AS n FROM effect_instance
                WHERE tree_id = ? AND owner_node_id = ? AND status NOT IN (?,?,?,?)"
              tree-id node-id]
             (vec terminal-statuses)))))

(defn outstanding-count-subtree
  "Effects owned by a node or any of its descendants."
  [conn tree-id node-id]
  (:n (db/execute-one!
       conn
       (into ["WITH RECURSIVE down AS (
                 SELECT node_id FROM state_node WHERE tree_id = ? AND node_id = ?
                 UNION ALL
                 SELECT c.node_id FROM state_node c
                   JOIN down ON c.parent_node_id = down.node_id
                  WHERE c.tree_id = ?
               )
               SELECT COUNT(*) AS n FROM effect_instance e
                JOIN down ON e.owner_node_id = down.node_id
                WHERE e.tree_id = ? AND e.status NOT IN (?,?,?,?)"
              tree-id node-id tree-id tree-id]
             (vec terminal-statuses)))))

(defn set-status!
  ([conn effect-instance-id status] (set-status! conn effect-instance-id status nil))
  ([conn effect-instance-id status extra]
   (db/execute-one!
    conn
    ["UPDATE effect_instance
        SET status = ?,
            external_request_id = COALESCE(?, external_request_id),
            ack_payload = COALESCE(?, ack_payload),
            completion_payload = COALESCE(?, completion_payload),
            failure_payload = COALESCE(?, failure_payload),
            updated_at = now()
      WHERE effect_instance_id = ?"
     status
     (:external-request-id extra)
     (some-> (:ack-payload extra) codec/->jsonb)
     (some-> (:completion-payload extra) codec/->jsonb)
     (some-> (:failure-payload extra) codec/->jsonb)
     effect-instance-id])))
