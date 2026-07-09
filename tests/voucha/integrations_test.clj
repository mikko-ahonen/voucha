(ns voucha.integrations-test
  "The two reference integrations the mainframe effect does not cover:

    screening.check       synchronous REST -- answers in one round trip
    ledger.postInstruction  a queue send -- answers later, on another channel,
                            with no request id to correlate on

  Between them these exercise every branch of the dispatcher's outcome handling
  from a real process rather than a unit test: :completed, :failed, :dispatched,
  :acknowledged, and an uncertain outcome resolved under each policy."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.compiler :as compiler]
            [voucha.db :as db]
            [voucha.dispatcher :as dispatcher]
            [voucha.example.batch :as app]
            [voucha.example.integrations :as ext]
            [voucha.fake :as fake]
            [voucha.kernel :as kernel]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.replay :as replay]
            [voucha.repo.artifact :as artifact]
            [voucha.repo.effect :as effect]
            [voucha.repo.node :as node]
            [voucha.runtime :as runtime]
            [voucha.test-db :as tdb :refer [*ds*]]))

(use-fixtures :once tdb/with-db)
(use-fixtures :each tdb/clean-db)

(def tree-id "T")

;; --- external systems ---------------------------------------------------------------

(defn- clear-screening [_req] {:status 200 :body {:result "clear" :reference "SCR-1"}})
(defn- blocked-screening [_req] {:status 422 :body {:reason "sanctions hit"}})

(defn- flaky-screening
  "503 on the first call, 200 afterwards. The first outcome is unknown: the
  request left, and the service may have acted on it."
  [calls]
  (fn [_req]
    (if (zero? (first (swap-vals! calls inc)))
      {:status 503 :body {}}
      {:status 200 :body {:result "clear" :reference "SCR-RETRY"}})))

(defn- ledger-work [body] {:outcome :completed
                           :payload {:posting-id (str "LEDGER-" (:attempt-id body))}})

(defn- ledger-rejects [_body] {:outcome :failed :payload {:error "account closed"}})

;; --- runtime -------------------------------------------------------------------------

(defn- rt
  [{:keys [screening broker]}]
  (runtime/runtime
   {:handlers app/handlers
    :effect-adapters (cond-> {"mainframe.submitBatch"
                              (fake/effect-adapter [{:outcome :acknowledged
                                                     :external-request-id "MF-1"}])}
                       screening (assoc "screening.check" screening)
                       broker (assoc "ledger.postInstruction" (ext/broker-adapter broker)))
    :store-adapters {"enrichment.store" (fake/store-adapter)}
    :config {:dispatcher {:batch-size 10 :backoff-ms 40 :max-attempts 3}}}))

(defn- install! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition fbt/definition)]
      (artifact/insert! tx a) (:artifact-id a))))

(defn- send! [r node-id event-type]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id tree-id
                              :target-node-id node-id :event-type event-type}))
  (kernel/drain! *ds* r))

(defn- send-payload! [r node-id event-type payload]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id (str (gensym "ev")) :tree-id tree-id
                              :target-node-id node-id :event-type event-type
                              :payload payload}))
  (kernel/drain! *ds* r))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- data-of [node-id]
  (:local-data (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- effect-of [node-id nm]
  (first (filter #(= nm (:effect-name %))
                 (db/in-tx [tx *ds*] (effect/by-owner tx tree-id node-id)))))

(defn- a-validated-transaction!
  "A file with one batch and one validated transaction, ready to screen."
  [r]
  (let [aid (install!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"}))
    (send-payload! r "F1" "FileParseRequested" {:filename "p.csv"})
    (send-payload! r "F1" "FileParsed" {:record-count 1})
    (send-payload! r "F1" "BatchesCreated" {:batch-ids ["B1"]})
    (send! r "B1" "BatchValidationRequested")
    (send-payload! r "B1" "BatchValidated" {:transaction-ids ["TX1"]})
    (send! r "B1" "BatchEnrichmentRequested")
    (send! r "TX1" "TransactionValidationRequested")
    (send! r "TX1" "TransactionValidated")))

(defn- a-posting-transaction!
  "Drive TX1 all the way to POSTING, where the queue send happens."
  [r]
  (a-validated-transaction! r)
  (send! r "TX1" "TransactionEnrichmentRequested")
  (send-payload! r "TX1" "TransactionEnrichmentCompleted" {:enrichment {}})
  (send! r "B1" "BatchEnrichmentStoreRequested")
  (dispatcher/run-once! *ds* r)
  (kernel/drain! *ds* r)
  (send! r "TX1" "TransactionReadyForPosting"))

;; --- REST: synchronous request/response ---------------------------------------------------

(deftest a-rest-effect-completes-in-one-round-trip
  (let [screening (ext/rest-service clear-screening)
        r (rt {:screening screening})]
    (a-validated-transaction! r)

    (send! r "TX1" "TransactionScreeningRequested")
    (is (= "SCREENING" (state-of "TX1")))
    (let [e (effect-of "TX1" "screening.check")]
      (is (= "CREATED" (:status e)) "the transition created an intent, not a call")
      (is (empty? (ext/rest-calls screening)) "no HTTP happened inside the transaction"))

    (dispatcher/run-once! *ds* r)
    (testing "a synchronous endpoint goes straight to COMPLETED: there is no ack state"
      (is (= "COMPLETED" (:status (effect-of "TX1" "screening.check"))))
      (is (= 1 (count (ext/rest-calls screening)))))

    (kernel/drain! *ds* r)
    (is (= "ENRICHING" (state-of "TX1")))
    (is (= "clear" (:screening-result (data-of "TX1"))))
    (is (= "SCR-1" (:screening-reference (data-of "TX1"))))))

(deftest a-rest-4xx-is-a-definite-failure
  ;; The service understood the request and refused it. That is an answer, and it
  ;; drives the transaction to REJECTED through its declared failure event.
  (let [r (rt {:screening (ext/rest-service blocked-screening)})]
    (a-validated-transaction! r)
    (send! r "TX1" "TransactionScreeningRequested")
    (dispatcher/run-once! *ds* r)
    (is (= "FAILED" (:status (effect-of "TX1" "screening.check"))))
    (kernel/drain! *ds* r)
    (is (= "REJECTED" (state-of "TX1")))
    (is (= 1 (get-in (data-of "B1") [:counters :tx-failed]))
        "and the rejection is folded into the batch's aggregate")))

(deftest a-rest-5xx-is-an-unknown-outcome-not-a-failure
  ;; The request left our process. Whether the service acted on it is unknown.
  ;; screening.check is :retry-safe, so it is sent again under the same key.
  (let [calls (atom 0)
        screening (ext/rest-service (flaky-screening calls))
        r (rt {:screening screening})]
    (a-validated-transaction! r)
    (send! r "TX1" "TransactionScreeningRequested")

    (dispatcher/run-once! *ds* r)
    (let [e (effect-of "TX1" "screening.check")]
      (is (= "DISPATCH_FAILED" (:status e)) "not FAILED: nobody knows what happened")
      (is (= 1 (:retry-count e)))
      (is (= "SCREENING" (state-of "TX1")) "the transaction waits, it does not fail"))

    (Thread/sleep 100)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "COMPLETED" (:status (effect-of "TX1" "screening.check"))))
    (is (= "ENRICHING" (state-of "TX1")))
    (testing "both sends carried the same idempotency key"
      (let [keys* (map :idempotency-key (ext/rest-calls screening))]
        (is (= 2 (count keys*)))
        (is (apply = keys*))))))

;; --- queue: send now, answer later ----------------------------------------------------------

(deftest a-queue-effect-rests-in-dispatched-until-the-consumer-answers
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (a-posting-transaction! r)

    (testing "posting delegates to an Operation and an Attempt"
      (is (= "POSTING" (state-of "TX1")))
      (is (= "WAITING_FOR_ATTEMPT" (state-of "OP-TX1")))
      (is (= "DISPATCHING" (state-of "OP-TX1-A1"))))

    (testing "the send returns only the fact that the message left"
      (dispatcher/run-once! *ds* r)
      (is (= 1 (ext/depth broker)) "the message is on the queue")
      (let [e (effect-of "OP-TX1-A1" "ledger.postInstruction")]
        (is (= "DISPATCHED" (:status e)))
        (is (nil? (:external-request-id e))
            "a queue send returns no request id -- correlation must not depend on one"))
      (kernel/drain! *ds* r)
      (is (= "DISPATCHED" (state-of "OP-TX1-A1")))
      (is (= "WAITING_FOR_EFFECT" (state-of "OP-TX1"))
          "AttemptDispatched bubbled to the operation"))

    (testing "the consumer acknowledges receipt, then publishes the result"
      (ext/drain! *ds* broker ledger-work)
      (let [e (effect-of "OP-TX1-A1" "ledger.postInstruction")]
        (is (= "COMPLETED" (:status e))))
      (kernel/drain! *ds* r)
      (is (= "COMPLETED" (state-of "OP-TX1-A1")))
      (is (= "ledger-poster" (:consumer (data-of "OP-TX1-A1")))
          "the acknowledgement landed in node state on its way through")
      (is (= "LEDGER-OP-TX1-A1" (:ledger-posting-id (data-of "OP-TX1-A1")))))

    (testing "completion aggregates upward: attempt -> operation -> transaction -> batch"
      (is (= "COMPLETED" (state-of "OP-TX1")))
      (is (= "POSTED" (state-of "TX1")))
      (is (= 1 (get-in (data-of "B1") [:counters :tx-posted]))))))

(deftest a-queue-effect-is-correlated-without-a-request-id
  ;; The consumer knows only the key that travelled with the message.
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (a-posting-transaction! r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)

    (let [msg (first (:inbound @broker))]
      (is (= "OP-TX1-A1" (:correlation-key msg)) "the attempt node's id travelled with it")
      (is (= "ledger.postInstruction" (:effect-name msg))))

    (testing "delivering by correlation key alone resolves the effect"
      (dispatcher/deliver-callback! *ds* {:tree-id tree-id
                                          :correlation-key "OP-TX1-A1"
                                          :effect-name "ledger.postInstruction"
                                          :outcome :acknowledged
                                          :payload {:consumer "c1"}})
      (is (= "ACKNOWLEDGED" (:status (effect-of "OP-TX1-A1" "ledger.postInstruction")))))

    (testing "an unknown correlation key is refused rather than guessed"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"could not be correlated"
           (dispatcher/deliver-callback! *ds* {:tree-id tree-id
                                               :correlation-key "nobody"
                                               :effect-name "ledger.postInstruction"
                                               :outcome :completed}))))

    (testing "a second completion for an already-terminal effect is refused"
      (dispatcher/deliver-callback! *ds* {:tree-id tree-id :correlation-key "OP-TX1-A1"
                                          :effect-name "ledger.postInstruction"
                                          :outcome :completed :payload {:posting-id "L1"}})
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"already terminal"
           (dispatcher/deliver-callback! *ds* {:tree-id tree-id :correlation-key "OP-TX1-A1"
                                               :effect-name "ledger.postInstruction"
                                               :outcome :completed :payload {:posting-id "L1"}}))))))

(deftest the-broker-deduplicates-a-resent-message
  ;; An uncertain queue send is retried under the same idempotency key, which is
  ;; the message id. The broker must not enqueue it twice.
  (let [broker (ext/message-broker)
        adapter (ext/broker-adapter broker)
        r (assoc-in (rt {:broker broker}) [:effect-adapters "ledger.postInstruction"] adapter)]
    (a-posting-transaction! r)
    (dispatcher/run-once! *ds* r)
    (is (= 1 (ext/depth broker)))

    ;; Simulate a dispatcher that crashed after sending: the effect goes back to
    ;; CREATED and is claimed again.
    (db/in-tx [tx *ds*]
      (db/execute-one! tx ["UPDATE effect_instance SET status = 'CREATED'
                             WHERE effect_name = 'ledger.postInstruction'"]))
    (dispatcher/run-once! *ds* r)

    (is (= 2 (count (ext/broker-calls adapter))) "the adapter was called twice")
    (is (= 1 (ext/depth broker)) "but the broker holds one message")))

(deftest a-queue-consumer-failure-fails-the-attempt
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (a-posting-transaction! r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)

    (ext/drain! *ds* broker ledger-rejects)
    (kernel/drain! *ds* r)

    (is (= "FAILED" (:status (effect-of "OP-TX1-A1" "ledger.postInstruction"))))
    (is (= "FAILED" (state-of "OP-TX1-A1")))
    (testing "the operation waits: one failed attempt is not an exhausted operation"
      (is (= "WAITING_FOR_EFFECT" (state-of "OP-TX1"))
          "design 17 -- an operation fails only once its attempts are exhausted")
      (is (= 1 (get-in (data-of "OP-TX1") [:counters :attempts-failed]))))
    (is (= "POSTING" (state-of "TX1")) "and the transaction has not moved")))

;; --- a live queue processor ---------------------------------------------------------------

(deftest a-background-queue-processor-drives-the-tree-to-completion
  ;; The processor runs on its own thread and speaks to the kernel only through
  ;; deliver-callback!, exactly as an out-of-process consumer would.
  (let [broker (ext/message-broker)
        r (rt {:broker broker})
        stop (ext/start-processor! *ds* broker ledger-work {:poll-interval-ms 10})]
    (try
      (a-posting-transaction! r)
      (let [deadline (+ (System/currentTimeMillis) 5000)]
        (loop []
          (dispatcher/run-once! *ds* r)
          (kernel/drain! *ds* r)
          (when (and (not= "POSTED" (state-of "TX1"))
                     (< (System/currentTimeMillis) deadline))
            (Thread/sleep 20)
            (recur))))
      (is (= "POSTED" (state-of "TX1")))
      (is (zero? (ext/depth broker)) "the queue drained")
      (is (= "COMPLETED" (:status (effect-of "OP-TX1-A1" "ledger.postInstruction"))))
      (finally (stop)))))

;; --- both integrations, one transaction ------------------------------------------------------

(deftest screening-then-queue-posting-end-to-end
  (let [broker (ext/message-broker)
        screening (ext/rest-service clear-screening)
        r (rt {:screening screening :broker broker})]
    (a-validated-transaction! r)

    ;; REST screening
    (send! r "TX1" "TransactionScreeningRequested")
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "ENRICHING" (state-of "TX1")))

    ;; enrichment and batch submission
    (send-payload! r "TX1" "TransactionEnrichmentCompleted" {:enrichment {}})
    (send! r "B1" "BatchEnrichmentStoreRequested")
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (send! r "B1" "BatchReadyForSubmission")
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "SUBMITTED" (state-of "B1")))

    ;; queue posting, two levels down
    (send! r "TX1" "TransactionReadyForPosting")
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (ext/drain! *ds* broker ledger-work)
    (kernel/drain! *ds* r)
    (is (= "POSTED" (state-of "TX1")))

    ;; the mainframe answers, and the batch closes
    (dispatcher/deliver-callback! *ds* {:external-request-id "MF-1" :outcome :completed
                                        :payload {:external-batch-id "EXT-1"}})
    (kernel/drain! *ds* r)
    (is (= "COMPLETED" (state-of "B1")))
    (is (= "COMPLETED" (state-of "F1")))

    (testing "three integration styles, one tree, and every handler replays"
      (let [result (db/in-tx [tx *ds*] (replay/verify-deterministic tx tree-id app/handlers))]
        (is (:ok? result) (pr-str (:divergences result)))))))
