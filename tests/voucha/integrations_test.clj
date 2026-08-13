(ns voucha.integrations-test
  "The two reference integration styles, expressed on the payment engine:

    fcm.screen / provision.reserve   synchronous REST -- answers in one round trip
    rail.ip.send                     a queue send -- answers later, on another
                                     channel, with no request id to correlate on

  Between them these exercise every branch of the dispatcher's outcome handling
  from a real process rather than a unit test: :completed, :failed, :dispatched,
  :acknowledged, and an uncertain outcome resolved under each policy. A rail is a
  :query effect (never resent, only asked); FCM screening is :retry-safe (resent
  under the same key when the outcome is unknown)."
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
(defn- declined-provision [_req] {:status 422 :body {:reason "insufficient funds"}})

(defn- flaky-screening
  "503 on the first call, 200 afterwards. The first outcome is unknown: the
  request left, and the service may have acted on it."
  [calls]
  (fn [_req]
    (if (zero? (first (swap-vals! calls inc)))
      {:status 503 :body {}}
      {:status 200 :body {:result "clear" :reference "SCR-RETRY"}})))

(defn- ip-response
  "The rail's consumer answers a send with the reference it minted."
  [body] {:outcome :completed :payload {:rail-ref (str "IP-REF-" (:attempt body))}})

(defn- ip-reject [_body] {:outcome :failed :payload {:error "rail declined the payment"}})

;; --- runtime -------------------------------------------------------------------------

(defn- completed [] {:outcome :completed})

(defn- rt
  [{:keys [screening provision broker]}]
  (runtime/runtime
   {:handlers app/handlers
    :effect-adapters (cond-> {"provision.reserve"          (fake/effect-adapter [(completed)])
                              "provision.releaseAndCredit" (fake/effect-adapter [(completed)])
                              "fcm.screen"                 (fake/effect-adapter [(completed)])
                              "liquidity.reserve"          (fake/effect-adapter [(completed)])
                              "liquidity.release"          (fake/effect-adapter [(completed)])
                              "rail.ip.send"               (fake/effect-adapter [{:outcome :dispatched}])
                              "rail.sml.debit"             (fake/effect-adapter [(completed)])}
                       screening (assoc "fcm.screen" screening)
                       provision (assoc "provision.reserve" provision)
                       broker    (assoc "rail.ip.send" (ext/broker-adapter broker)))
    :store-adapters {"file.writeReceive" (fake/store-adapter)
                     "file.writeResult"  (fake/store-adapter)}
    :config {:dispatcher {:batch-size 10 :backoff-ms 40 :max-attempts 3}}}))

(defn- install! []
  (db/in-tx [tx *ds*]
    (let [a (compiler/compile-definition fbt/definition)]
      (artifact/insert! tx a) (:artifact-id a))))

(defn- new-tree! []
  (let [aid (install!)]
    (db/in-tx [tx *ds*]
      (kernel/create-tree! tx {:tree-id tree-id :artifact-id aid :root-node-id "F1"
                               :root-node-type "File"
                               :profile-name fbt/profile-name :profile-version fbt/profile-version}))))

(defn- receive-file! [batches]
  (db/in-tx [tx *ds*]
    (kernel/submit-event! tx {:event-id (str (gensym "fr")) :tree-id tree-id :target-node-id "F1"
                              :event-type "FileReceived" :payload {:name "p.csv" :batches batches}})))

(defn- state-of [node-id]
  (:local-state (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- data-of [node-id]
  (:local-data (db/in-tx [tx *ds*] (node/fetch tx tree-id node-id))))

(defn- effect-of [node-id nm]
  (first (filter #(= nm (:effect-name %))
                 (db/in-tx [tx *ds*] (effect/by-owner tx tree-id node-id)))))

(defn- a-batch-provisioning!
  "Drive B1 to BATCH_PROVISIONING with a provision.reserve intent created but not
  yet dispatched. The receive-file write is completed by the dispatcher, so the
  provisioning call is the only thing outstanding."
  [r]
  (new-tree!)
  (receive-file! [{:batch-id "B1" :transactions [{:tx-id "TX1" :amount 100 :payment-type "IP"}]}])
  (kernel/drain! *ds* r)          ; F1 -> WRITING_RECEIVE_FILE
  (dispatcher/run-once! *ds* r)   ; receive-file write commits
  (kernel/drain! *ds* r))         ; F1 -> PROCESSING_BATCHES, B1 -> BATCH_PROVISIONING

(defn- a-transaction-in-fcm!
  "Drive TX1 to TX_FCM with a fcm.screen intent created but not yet dispatched.
  File-write and provisioning are completed properly by the dispatcher, so the
  screening under test is the only thing left outstanding."
  [r]
  (new-tree!)
  (receive-file! [{:batch-id "B1" :transactions [{:tx-id "TX1" :amount 100 :payment-type "IP"}]}])
  (kernel/drain! *ds* r)          ; F1 -> WRITING_RECEIVE_FILE
  (dispatcher/run-once! *ds* r)   ; receive-file write commits
  (kernel/drain! *ds* r)          ; F1 -> PROCESSING_BATCHES, B1 -> BATCH_PROVISIONING
  (dispatcher/run-once! *ds* r)   ; provision.reserve completes
  (kernel/drain! *ds* r))         ; B1 -> BATCH_PREPARING, TX1 -> TX_FCM (fcm.screen created)

(defn- an-ip-attempt!
  "Drive an IP transaction down to an Attempt whose rail.ip.send intent is created
  but not yet dispatched. Retry-safe effects along the way are completed by the
  dispatcher; the loop stops the instant the attempt node appears, before the rail
  send leaves."
  [r]
  (new-tree!)
  (receive-file! [{:batch-id "B1" :transactions [{:tx-id "TX1" :amount 100 :payment-type "IP"}]}])
  (loop [i 0]
    (kernel/drain! *ds* r)
    (cond
      (some? (state-of "TX1-P-A0")) :ready
      (> i 30) (throw (ex-info "did not reach the IP attempt" {:file (state-of "F1")}))
      :else (do (dispatcher/run-once! *ds* r) (recur (inc i))))))

;; --- REST: synchronous request/response ---------------------------------------------------

(deftest a-rest-effect-completes-in-one-round-trip
  (let [screening (ext/rest-service clear-screening)
        r (rt {:screening screening})]
    (a-transaction-in-fcm! r)
    (is (= "TX_FCM" (state-of "TX1")))
    (let [e (effect-of "TX1" "fcm.screen")]
      (is (= "CREATED" (:status e)) "the transition created an intent, not a call")
      (is (empty? (ext/rest-calls screening)) "no HTTP happened inside the transaction"))

    (dispatcher/run-once! *ds* r)
    (testing "a synchronous endpoint goes straight to COMPLETED: there is no ack state"
      (is (= "COMPLETED" (:status (effect-of "TX1" "fcm.screen"))))
      (is (= 1 (count (ext/rest-calls screening)))))

    (kernel/drain! *ds* r)
    (is (= "TX_PAYING" (state-of "TX1")) "the cleared transaction advanced to payment")
    (testing "the endpoint's answer is durably recorded on the effect"
      (let [e (effect-of "TX1" "fcm.screen")]
        (is (= "clear" (:result (:completion-payload e))))
        (is (= "SCR-1" (:reference (:completion-payload e))))))))

(deftest a-rest-4xx-is-a-definite-failure
  ;; The service understood the request and refused it. That is an answer, and it
  ;; drives the batch to its terminal state through its declared failure event.
  (let [r (rt {:provision (ext/rest-service declined-provision)})]
    (a-batch-provisioning! r)
    (dispatcher/run-once! *ds* r)
    (is (= "FAILED" (:status (effect-of "B1" "provision.reserve"))))
    (kernel/drain! *ds* r)
    (is (= "BATCH_COMPLETED" (state-of "B1")) "the batch closed on the funding refusal")
    (is (nil? (state-of "TX1")) "no transaction was ever created")
    (kernel/drain! *ds* r)
    (is (= 1 (get-in (data-of "F1") [:counters :batches-completed]))
        "and the refusal is folded into the file's aggregate")))

(deftest a-rest-5xx-is-an-unknown-outcome-not-a-failure
  ;; The request left our process. Whether the service acted on it is unknown.
  ;; fcm.screen is :retry-safe, so it is sent again under the same key.
  (let [calls (atom 0)
        screening (ext/rest-service (flaky-screening calls))
        r (rt {:screening screening})]
    (a-transaction-in-fcm! r)

    (dispatcher/run-once! *ds* r)
    (let [e (effect-of "TX1" "fcm.screen")]
      (is (= "DISPATCH_FAILED" (:status e)) "not FAILED: nobody knows what happened")
      (is (= 1 (:retry-count e)))
      (is (= "TX_FCM" (state-of "TX1")) "the transaction waits, it does not fail"))

    (Thread/sleep 100)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)
    (is (= "COMPLETED" (:status (effect-of "TX1" "fcm.screen"))))
    (is (= "TX_PAYING" (state-of "TX1")) "the cleared transaction advanced to payment")
    (testing "both sends carried the same idempotency key"
      (let [keys* (map :idempotency-key (ext/rest-calls screening))]
        (is (= 2 (count keys*)))
        (is (apply = keys*))))))

;; --- queue: send now, answer later ----------------------------------------------------------

(deftest a-queue-effect-rests-in-dispatched-until-the-consumer-answers
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (an-ip-attempt! r)

    (testing "the payment delegates to an Attempt on the IP rail"
      (is (= "PAYMENT_ATTEMPTING_IP" (state-of "TX1-P")))
      (is (= "ATTEMPT_IP_SENDING" (state-of "TX1-P-A0"))))

    (testing "the send returns only the fact that the message left"
      (dispatcher/run-once! *ds* r)
      (is (= 1 (ext/depth broker)) "the message is on the queue")
      (let [e (effect-of "TX1-P-A0" "rail.ip.send")]
        (is (= "DISPATCHED" (:status e)))
        (is (nil? (:external-request-id e))
            "a queue send returns no request id -- correlation must not depend on one"))
      (kernel/drain! *ds* r)
      (is (= "ATTEMPT_IP_WAITING" (state-of "TX1-P-A0"))
          "IpPaymentSent bubbled the attempt to waiting"))

    (testing "the consumer acknowledges receipt, then publishes the result"
      (ext/drain! *ds* broker ip-response)
      (let [e (effect-of "TX1-P-A0" "rail.ip.send")]
        (is (= "COMPLETED" (:status e)))
        (is (= "ledger-poster" (:consumer (:ack-payload e)))
            "the acknowledgement landed on the effect on its way through"))
      (kernel/drain! *ds* r)
      (is (= "ATTEMPT_SUCCEEDED" (state-of "TX1-P-A0")))
      (is (= "IP-REF-TX1-P-A0" (:rail-ref (data-of "TX1-P-A0")))
          "the completion payload landed in node state"))

    (testing "completion aggregates upward: attempt -> payment -> transaction -> batch"
      (is (= "PAYMENT_COMPLETED" (state-of "TX1-P")))
      (is (= "TX_COMPLETED" (state-of "TX1")))
      (is (= 1 (get-in (data-of "B1") [:counters :tx-paid]))))))

(deftest a-queue-effect-is-correlated-without-a-request-id
  ;; The consumer knows only the key that travelled with the message.
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (an-ip-attempt! r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)

    (let [msg (first (:inbound @broker))]
      (is (= "TX1-P-A0" (:correlation-key msg)) "the attempt node's id travelled with it")
      (is (= "rail.ip.send" (:effect-name msg))))

    (testing "delivering by correlation key alone resolves the effect"
      (dispatcher/deliver-callback! *ds* {:tree-id tree-id
                                          :correlation-key "TX1-P-A0"
                                          :effect-name "rail.ip.send"
                                          :outcome :acknowledged
                                          :payload {:consumer "c1"}})
      (is (= "ACKNOWLEDGED" (:status (effect-of "TX1-P-A0" "rail.ip.send")))))

    (testing "an unknown correlation key is refused rather than guessed"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"could not be correlated"
           (dispatcher/deliver-callback! *ds* {:tree-id tree-id
                                               :correlation-key "nobody"
                                               :effect-name "rail.ip.send"
                                               :outcome :completed}))))

    (testing "a second completion for an already-terminal effect is refused"
      (dispatcher/deliver-callback! *ds* {:tree-id tree-id :correlation-key "TX1-P-A0"
                                          :effect-name "rail.ip.send"
                                          :outcome :completed :payload {:rail-ref "R1"}})
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"already terminal"
           (dispatcher/deliver-callback! *ds* {:tree-id tree-id :correlation-key "TX1-P-A0"
                                               :effect-name "rail.ip.send"
                                               :outcome :completed :payload {:rail-ref "R1"}}))))))

(deftest the-broker-deduplicates-a-resent-message
  ;; An uncertain queue send is retried under the same idempotency key, which is
  ;; the message id. The broker must not enqueue it twice.
  (let [broker (ext/message-broker)
        adapter (ext/broker-adapter broker)
        r (assoc-in (rt {:broker broker}) [:effect-adapters "rail.ip.send"] adapter)]
    (an-ip-attempt! r)
    (dispatcher/run-once! *ds* r)
    (is (= 1 (ext/depth broker)))

    ;; Simulate a dispatcher that crashed after sending: the effect goes back to
    ;; CREATED and is claimed again.
    (db/in-tx [tx *ds*]
      (db/execute-one! tx ["UPDATE effect_instance SET status = 'CREATED'
                             WHERE effect_name = 'rail.ip.send'"]))
    (dispatcher/run-once! *ds* r)

    (is (= 2 (count (ext/broker-calls adapter))) "the adapter was called twice")
    (is (= 1 (ext/depth broker)) "but the broker holds one message")))

(deftest a-queue-consumer-failure-fails-the-attempt
  (let [broker (ext/message-broker)
        r (rt {:broker broker})]
    (an-ip-attempt! r)
    (dispatcher/run-once! *ds* r)
    (kernel/drain! *ds* r)

    (ext/drain! *ds* broker ip-reject)
    (kernel/drain! *ds* r)

    (is (= "FAILED" (:status (effect-of "TX1-P-A0" "rail.ip.send"))))
    (is (= "ATTEMPT_FAILED" (state-of "TX1-P-A0")))
    (testing "the payment does not fail on one rejected attempt"
      (is (= "PAYMENT_RELEASING_IF_RESERVED" (state-of "TX1-P"))
          "design 17 -- it releases its reservation and decides whether to retry"))
    (is (= "TX_PAYING" (state-of "TX1")) "and the transaction has not moved")))

;; --- a live queue processor ---------------------------------------------------------------

(deftest a-background-queue-processor-drives-the-tree-to-completion
  ;; The processor runs on its own thread and speaks to the kernel only through
  ;; deliver-callback!, exactly as an out-of-process consumer would.
  (let [broker (ext/message-broker)
        r (rt {:broker broker})
        stop (ext/start-processor! *ds* broker ip-response {:poll-interval-ms 10})]
    (try
      (an-ip-attempt! r)
      (let [deadline (+ (System/currentTimeMillis) 5000)]
        (loop []
          (dispatcher/run-once! *ds* r)
          (kernel/drain! *ds* r)
          (when (and (not= "FILE_COMPLETED" (state-of "F1"))
                     (< (System/currentTimeMillis) deadline))
            (Thread/sleep 20)
            (recur))))
      (is (= "FILE_COMPLETED" (state-of "F1")))
      (is (zero? (ext/depth broker)) "the queue drained")
      (is (= "COMPLETED" (:status (effect-of "TX1-P-A0" "rail.ip.send"))))
      (finally (stop)))))

;; --- both integrations, one transaction ------------------------------------------------------

(deftest screening-then-queue-posting-end-to-end
  (let [broker (ext/message-broker)
        screening (ext/rest-service clear-screening)
        r (rt {:screening screening :broker broker})]
    (new-tree!)
    (receive-file! [{:batch-id "B1" :transactions [{:tx-id "TX1" :amount 100 :payment-type "IP"}]}])

    ;; One transaction, screened over REST and paid over the queue rail, driven to
    ;; the file's terminal state. The dispatcher runs the synchronous effects; the
    ;; queue consumer answers the rail send out of band.
    (let [deadline (+ (System/currentTimeMillis) 5000)]
      (loop []
        (dispatcher/run-once! *ds* r)
        (kernel/drain! *ds* r)
        (ext/drain! *ds* broker ip-response)
        (kernel/drain! *ds* r)
        (when (and (not= "FILE_COMPLETED" (state-of "F1"))
                   (< (System/currentTimeMillis) deadline))
          (Thread/sleep 10)
          (recur))))

    (is (= "TX_COMPLETED" (state-of "TX1")))
    (is (= "BATCH_COMPLETED" (state-of "B1")))
    (is (= "FILE_COMPLETED" (state-of "F1")))
    (testing "the screening REST call happened exactly once"
      (is (= 1 (count (ext/rest-calls screening)))))

    (testing "two integration styles, one tree, and every handler replays"
      (let [result (db/in-tx [tx *ds*] (replay/verify-deterministic tx tree-id app/handlers))]
        (is (:ok? result) (pr-str (:divergences result)))))))
