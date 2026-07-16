(ns voucha.dev-test
  "Phase 9, audit finding F4: `txsm dev` and the admin API.

  Design 61 asks for a local runtime in which the whole lifecycle can be driven
  without a network: kernel, dispatchers, fake adapters, simulation controls, and
  an API to inspect what happened. The pieces existed as libraries; nothing
  assembled them.

  This test boots the real thing -- an embedded PostgreSQL, migrations, a compiled
  artifact, worker threads, fakes, an HTTP server -- and drives the reference
  application through it over HTTP, exactly as a developer would."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [voucha.dev :as dev]
            [voucha.example.batch :as app]
            [voucha.intercept :as intercept]
            [voucha.scaffold :as scaffold])
  (:import (java.io File)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:dynamic *instance* nil)

(defn with-dev-runtime
  [f]
  (let [instance (dev/start! {:app app/app :port 0})]
    (try
      (binding [*instance* instance] (f))
      (finally ((:stop instance))))))

(use-fixtures :once with-dev-runtime)
;; Debug interceptors live in a process-global registry; clear it after each test
;; so a test that installs one cannot leak into another.
(use-fixtures :each (fn [f] (try (f) (finally (intercept/reset!)))))

;; --- an HTTP client, because the API's contract is HTTP -----------------------

(def ^:private client (HttpClient/newHttpClient))

(defn- url [path] (URI/create (str "http://127.0.0.1:" (:admin-port *instance*) path)))

(defn- send*
  [^HttpRequest request]
  (let [response (.send client request (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode response)
     :body (json/read-str (.body response) :key-fn keyword)}))

(defn- GET [path]
  (send* (.. (HttpRequest/newBuilder (url path)) GET build)))

(defn- POST [path body]
  (send* (.. (HttpRequest/newBuilder (url path))
             (header "Content-Type" "application/json")
             (POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))
             build)))

(defn- event! [node-id event-type payload]
  (POST "/event" {:tree-id "dev-tree" :node-id node-id
                  :event-type event-type :payload payload}))

;; --- boot ---------------------------------------------------------------------

(deftest dev-mode-boots-a-complete-runtime
  (is (str/starts-with? (:jdbc-url *instance*) "jdbc:postgresql:")
      "the JDBC url is printed so txsm inspect can reach this instance")
  (is (pos? (:admin-port *instance*)))
  (is (= #{"enrichment.store" "ledger.postInstruction" "mainframe.submitBatch" "screening.check"}
         (set (:faked-effects *instance*)))
      "every effect without a real adapter got a fake, and dev mode says which")
  (is (= 200 (:status (GET "/health")))))

;; --- the §61 checklist, over HTTP ----------------------------------------------

(deftest an-event-posted-over-the-admin-api-advances-a-node
  (testing "a tree is created over the API, pinned to the artifact dev mode compiled"
    (let [{:keys [status body]} (POST "/tree" {:tree-id "dev-tree" :root-node-id "F1"
                                               :root-node-type "File"})]
      (is (= 200 status))
      (is (= (get-in *instance* [:artifact :artifact-id]) (:artifact-id body)))))

  (testing "an event is validated against the pinned artifact like any other"
    (let [{:keys [status body]} (event! "F1" "FileParseRequested" {:filename "payments.csv"})]
      (is (= 200 status))
      (is (= "transitioned" (:outcome body)))))

  (testing "GET /node reports what the kernel actually wrote"
    (let [{:keys [body]} (GET "/node/dev-tree/F1")]
      (is (= "PARSING" (:local-state body)))
      (is (= "payments.csv" (get-in body [:local-data :filename])))))

  (testing "an event with no transition is rejected, with a reason"
    (let [{:keys [body]} (event! "F1" "BatchesCreated" {})]
      (is (= "rejected" (:outcome body)))
      (is (re-find #"no transition from PARSING" (:reason body)))))

  (testing "GET /why answers 'why is this node stuck?'"
    (let [{:keys [body]} (GET "/why/dev-tree/F1")]
      (is (= "PARSING" (:local-state body)))
      (is (= #{"FileParsed" "FileParseFailed"} (set (:allowed-next-events body))))))

  (testing "GET /tree walks the whole tree"
    (let [{:keys [body]} (GET "/tree/dev-tree")]
      (is (= "F1" (:root-node-id body)))
      (is (= ["F1"] (mapv :node-id (:nodes body))))))

  (testing "GET on an unknown route is a 404, not a 500"
    (is (= 404 (:status (GET "/nonsense/dev-tree"))))))

(deftest simulation-controls-drive-an-effect-to-completion-over-http
  (POST "/tree" {:tree-id "sim-tree" :root-node-id "F2" :root-node-type "File"})
  (let [ev (fn [node-id event-type payload]
             (POST "/event" {:tree-id "sim-tree" :node-id node-id
                             :event-type event-type :payload payload}))]
    (ev "F2" "FileParseRequested" {:filename "f"})
    (ev "F2" "FileParsed" {:record-count 1})
    (ev "F2" "BatchesCreated" {:batch-ids ["SB1"]})
    (ev "SB1" "BatchValidationRequested" {})
    (ev "SB1" "BatchValidated" {:transaction-ids []})
    (ev "SB1" "BatchEnrichmentRequested" {})
    (ev "SB1" "TransactionEnriched" {})
    (ev "SB1" "BatchEnrichmentStoreRequested" {})

    (testing "the fake store adapter completes the store effect and the node resumes"
      (let [settled (loop [n 0]
                      (let [{:keys [body]} (GET "/node/sim-tree/SB1")]
                        (if (or (= "ENRICHMENT_STORED" (:local-state body)) (> n 50))
                          (:local-state body)
                          (do (Thread/sleep 100) (recur (inc n))))))]
        (is (= "ENRICHMENT_STORED" settled)
            "the dispatcher worker ran the fake store adapter and its event drove the node")))

    (ev "SB1" "BatchReadyForSubmission" {})

    (testing "the fake mainframe stops at ACKNOWLEDGED, as its declared lifecycle says"
      (let [request-id (loop [n 0]
                         (let [{:keys [body]} (GET "/node/sim-tree/SB1")]
                           (if (or (= "SUBMITTED" (:local-state body)) (> n 50))
                             (get-in body [:local-data :mainframe-request-id])
                             (do (Thread/sleep 100) (recur (inc n))))))]
        (is (= "dev-mainframe.submitBatch" request-id)
            "the acknowledgement carried a durable external identifier into node state")))

    (testing "an operator injects the completion the fake never sends"
      (let [{:keys [status body]}
            (POST "/simulate/callback" {:external-request-id "dev-mainframe.submitBatch"
                                        :outcome "completed"
                                        :payload {:external-batch-id "MF-BATCH-9"}})]
        (is (= 200 status))
        (is (= "completed" (:applied body))))
      (let [{:keys [body]} (GET "/node/sim-tree/SB1")]
        (is (= "COMPLETED" (:local-state body)))
        (is (= "MF-BATCH-9" (get-in body [:local-data :external-batch-id])))))

    (testing "GET /chain projects the profile's chain view over the finished batch"
      (let [{:keys [body]} (GET "/chain/sim-tree/BatchChain/SB1")]
        (is (= ["Validate" "Enrich" "Store enrichment" "Submit" "Reconcile" "Complete"]
               (mapv :name (:steps body))))
        (is (every? #(= "complete" (:status %)) (:steps body)))))))

(deftest simulated-timeouts-fire-both-kinds
  (let [{:keys [status body]} (POST "/simulate/timeouts" {})]
    (is (= 200 status))
    (is (= 0 (:transition-timeouts body)))
    (is (= 0 (:effect-timeouts body))
        "both the transition-level and the effect-level scans are exposed (design 27)")))

;; --- the debug testing API, over HTTP ------------------------------------------

(defn- worker-tick-hits []
  (->> (:installed (:body (GET "/debug/hits")))
       (filter #(= "worker/tick" (:point %)))
       (map :hits)
       (reduce max 0)))

(defn- poll-until [pred timeout-ms]
  (loop [waited 0]
    (let [v (pred)]
      (cond v v
            (>= waited timeout-ms) nil
            :else (do (Thread/sleep 100) (recur (+ waited 100)))))))

(deftest the-debug-api-installs-an-observe-and-reads-hits-over-http
  (POST "/debug/reset" {})
  (testing "install returns an id, and the namespaced point round-trips intact"
    (let [{:keys [status body]} (POST "/debug/install" {:point "worker/tick" :action "observe"})]
      (is (= 200 status))
      (is (string? (:id body)))
      (is (= ["worker/tick"] (distinct (map :point (:installed (:body (GET "/debug/hits")))))))))

  (testing "the live worker's ticks are observed and counted over HTTP"
    (is (poll-until #(>= (worker-tick-hits) 2) 8000)
        "the dev worker fires :worker/tick; the observe records it"))

  (testing "reset clears the registry"
    (is (= 200 (:status (POST "/debug/reset" {}))))
    (is (empty? (:installed (:body (GET "/debug/hits")))))))

(deftest the-debug-api-blocks-a-worker-and-signals-it-over-http
  ;; The network testing API's headline: park a running worker at a seam, then
  ;; release it from outside the process. Scoped to the dispatcher worker so the
  ;; kernel worker keeps draining, with a timeout so it self-heals regardless.
  (POST "/debug/reset" {})
  (POST "/debug/install" {:point "worker/tick" :action "block" :sig "go"
                          :match [{:path ["worker"] :equals "voucha-dispatcher"}]
                          :timeout-ms 8000})

  (is (poll-until #(>= (worker-tick-hits) 1) 5000) "the dispatcher worker reached the seam")
  (Thread/sleep 600)
  (is (= 1 (worker-tick-hits)) "and parked there: no further ticks while blocked")

  (is (= 200 (:status (POST "/debug/signal" {:sig "go"}))))
  (is (poll-until #(>= (worker-tick-hits) 2) 5000)
      "signalled over HTTP, the worker resumes ticking")

  (POST "/debug/reset" {}))

;; --- txsm init -----------------------------------------------------------------

(deftest init-scaffolds-a-project-that-compiles
  (let [root (.toFile (Files/createTempDirectory "voucha-init" (into-array FileAttribute [])))
        paths (scaffold/init! root "payments-flow")]
    (is (= ["deps.edn" "README.md"
            "src/payments_flow/definition.clj"
            "src/payments_flow/handlers.clj"
            "tests/payments_flow/smoke_test.clj"]
           (mapv #(str/replace % (str (.getPath ^File root) "/") "") paths)))

    (testing "the scaffolded definition is a real definition on the standard profile"
      (let [src (slurp (File. root "src/payments_flow/definition.clj"))]
        (is (re-find #"\(ns payments-flow\.definition" src))
        (is (re-find #"profile/derive-definition" src))))

    (testing "init refuses to clobber an existing project"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refusing to overwrite"
                            (scaffold/init! root "payments-flow"))))))
