(ns voucha.concurrency-test
  "Phase 9, audit finding F1: hierarchical constraint reads must be locked.

  Design 54: \"If a hierarchical transition depends on parent or aggregate state,
  the runtime must also lock or validate the relevant context version.\"

  The optimistic lock on `state_node` protects a node against a concurrent writer
  of *itself*. It says nothing about the ancestors a transition validated against.
  A transition that reads its parent and then commits minutes later has validated
  against a parent that may no longer exist in that state.

  Note what these tests do *not* assert. `Attempt CREATED -> DISPATCHING` under a
  `WAITING_FOR_ATTEMPT` operation, followed by `Operation -> CANCELLED`, is a
  legal serial history: the resulting pair of states is reachable either way. The
  defect is not the end state, it is that the two transactions interleave -- each
  validating against a context the other invalidates before commit. So the test
  asserts the guarantee itself: while a child holds a constraint read on its
  parent, the parent cannot move."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.example.batch :as app]
            [voucha.kernel :as kernel]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.node :as node]
            [voucha.test-db :as tdb :refer [*ds*]])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def ^:private tree-id "T")

(def ^:private runtime {:handlers app/handlers :event {:max-attempts 5}})

(defn- install! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition fbt/definition)]
      (artifact/insert! tx a)
      (:artifact-id a))))

(defn- given-nodes!
  "Place a tree in the state a test needs. States are set directly: these tests
  are about two transactions meeting, not about the history that led there."
  [nodes]
  (let [aid (install!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid
                               :root-node-id (:id (first nodes))
                               :root-node-type (:type (first nodes))})
      (doseq [{:keys [id type state parent]} (rest nodes)]
        (node/insert! tx {:tree-id tree-id :node-id id :parent-node-id parent
                          :node-type type :local-state state
                          :local-data {:child-count 0 :counters {}}}))
      (doseq [{:keys [id state]} nodes
              :let [n (node/fetch tx tree-id id)
                    kids (count (node/children tx tree-id id))]]
        (node/update-state! tx (assoc n
                                      :local-state state
                                      :local-data {:child-count kids :counters {}}))))))

(defn- submit! [event-id node-id event-type]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id event-id :tree-id tree-id
                              :target-node-id node-id :event-type event-type})))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- process-with-lock-timeout
  "Process one event in a transaction that refuses to wait. Returns the outcome,
  or the exception a blocked row lock raised."
  [rt event-id]
  (try
    (db/in-tx [tx *ds*]
      (db/execute-one! tx ["SET LOCAL lock_timeout = '750ms'"])
      (kernel/process-event! tx rt event-id))
    (catch Exception e e)))

;; --- F1: a parent read by a constraint cannot move under the child ------------

(deftest a-parent-read-by-a-constraint-cannot-move-before-the-child-commits
  ;; `Attempt CREATED -> DISPATCHING` requires its parent Operation to be none of
  ;; CANCELLED / FAILED / COMPLETED (design 14). Neither CREATED nor DISPATCHING
  ;; is a counted state, so the incidental parent CAS in `update-parent-counters!`
  ;; never fires and nothing else protects the read.
  (given-nodes! [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                 {:id "B1" :type "Batch" :state "SUBMITTED" :parent "F1"}
                 {:id "TX0" :type "Transaction" :state "POSTING" :parent "B1"}
                 {:id "OP1" :type "Operation" :state "WAITING_FOR_ATTEMPT" :parent "TX0"}
                 {:id "A1" :type "Attempt" :state "CREATED" :parent "OP1"}])
  (submit! "ev-dispatch" "A1" "AttemptDispatchRequested")
  (submit! "ev-cancel" "OP1" "OperationCancelled")

  (let [reached-handler (promise)
        release (promise)
        paused (assoc-in runtime [:handlers 'attempt/start-dispatch]
                         (fn [ctx ev]
                           ;; Past constraint evaluation, before commit: exactly the
                           ;; window in which the audit's race commits the cancel.
                           (deliver reached-handler true)
                           (deref release 10000 :timed-out)
                           (app/at-start-dispatch ctx ev)))
        attempt (future (db/in-tx [tx *ds*] (kernel/process-event! tx paused "ev-dispatch")))]

    (is (deref reached-handler 10000 false)
        "the attempt's transition validated its parent and is mid-flight")

    (let [cancel (process-with-lock-timeout runtime "ev-cancel")]
      (is (instance? Exception cancel)
          "OperationCancelled must not commit while a child holds the parent state it validated against")
      (is (re-find #"lock timeout" (str (ex-message cancel)))
          "it is blocked by a row lock, not by some other failure"))

    (deliver release true)
    (is (= :transitioned (:outcome @attempt)))
    (is (= "DISPATCHING" (state-of "A1")))
    (is (= "WAITING_FOR_ATTEMPT" (state-of "OP1"))
        "the cancel rolled back entirely"))

  (testing "once the child has committed, the cancel applies"
    (kernel/drain! *ds* runtime)
    (is (= "CANCELLED" (state-of "OP1")))))

;; --- F1: the fix must not serialise siblings ----------------------------------

(deftest siblings-that-only-read-their-parent-still-run-in-parallel
  ;; Guard against the fix quietly reintroducing a bottleneck. `Transaction
  ;; CREATED -> VALIDATING` reads its Batch (every transition does, for the
  ;; child-state allowance in design 16) but writes none of its counters. Two such
  ;; siblings must be able to sit inside their transitions at the same moment.
  (given-nodes! [{:id "F1" :type "File" :state "BATCHES_CREATED"}
                 {:id "B1" :type "Batch" :state "VALIDATED" :parent "F1"}
                 {:id "TX0" :type "Transaction" :state "CREATED" :parent "B1"}
                 {:id "TX1" :type "Transaction" :state "CREATED" :parent "B1"}])
  (submit! "ev-0" "TX0" "TransactionValidationRequested")
  (submit! "ev-1" "TX1" "TransactionValidationRequested")

  (let [both-inside (CountDownLatch. 2)
        overlapped (atom 0)
        rt (assoc-in runtime [:handlers 'transaction/start-validation]
                     (fn [ctx ev]
                       (.countDown both-inside)
                       (when (.await both-inside 5 TimeUnit/SECONDS)
                         (swap! overlapped inc))
                       (app/tx-start-validation ctx ev)))
        outcomes (mapv deref
                       [(future (db/in-tx [tx *ds*] (kernel/process-event! tx rt "ev-0")))
                        (future (db/in-tx [tx *ds*] (kernel/process-event! tx rt "ev-1")))])]
    (is (= 2 @overlapped)
        "both siblings held a constraint read on the same parent concurrently")
    (is (every? #(= :transitioned (:outcome %)) outcomes))
    (is (= ["VALIDATING" "VALIDATING"] [(state-of "TX0") (state-of "TX1")]))))
