(ns voucha.simulate-test
  "D16: the simulation executor explores interleavings the kernel could produce
  and checks invariants, liveness at quiescence, and expected states -- with no
  database. It finds what the compiler cannot: a handler that never emits the
  event its own retry state waits for."
  (:require [clojure.test :refer [deftest is testing]]
            [voucha.compiler :as compiler]
            [voucha.example.batch :as app]
            [voucha.plan :as plan]
            [voucha.profiles.file-batch-transaction :as fbt]
            [voucha.simulate :as sim]
            [voucha.workload :as w]))

(def ^:private specs (:specs (compiler/compile-definition fbt/definition)))

(defn- small-workload [seed opts]
  (w/generate seed (merge {:files 1 :batches [1 1] :transactions [2 2]
                           :p-invalid 0 :p-rejected 0 :p-screening-transient 0 :p-rail-fail-once 0 :p-rail-permanent 0}
                          opts)))

(defn- root [wl] (:root-node-id (first (:files wl))))

(deftest every-interleaving-of-a-two-rail-file-completes-with-the-expected-states
  (let [wl (small-workload 1 {})
        r (sim/explore (sim/world-for specs wl) app/handlers (sim/workload-script wl) (root wl)
                       {:expected (:expected wl) :absent (:absent wl)})]
    (is (:complete? r) (str "explored " (:explored r) " worlds without finishing"))
    (is (> (:explored r) 1) "there is more than one interleaving")
    (is (pos? (:terminal r)) "some worlds are quiescent")
    (is (empty? (:violations r)) (pr-str (take 3 (:violations r))))))

(deftest under-an-adversarial-world-every-interleaving-stays-consistent
  ;; Every effect may succeed or fail, in any order. Invariants must hold in
  ;; every world and every quiescent world must be a finished file -- with
  ;; both successful and failed transactions reachable.
  (let [wl (small-workload 2 {})
        r (sim/explore (sim/world-for specs wl) app/handlers sim/any-outcome (root wl) {:max-worlds 40000})]
    (is (empty? (filter #(not= :I11 (:property %)) (:violations r))) (pr-str (take 3 (:violations r))))
    (is (empty? (:violations r)) "no quiescent world is unfinished")
    (is (> (:explored r) 100))))

(deftest seeded-random-walks-over-a-larger-workload-find-nothing
  (let [wl (w/generate 3 {:files 1 :batches [2 3] :transactions [2 4]
                          :p-invalid 0.2 :p-rejected 0.2 :p-screening-transient 0.2 :p-rail-fail-once 0.2 :p-rail-permanent 0.1})
        script (sim/workload-script wl)]
    (doseq [seed (range 50)]
      (let [r (sim/random-walk (sim/world-for specs wl) app/handlers script (root wl) seed
                               {:steps 2000 :expected (:expected wl) :absent (:absent wl)})]
        (is (empty? (:violations r)) (str "seed " seed ": " (pr-str (take 2 (:violations r)))))
        (is (:quiescent? r) (str "seed " seed " did not reach quiescence in " (:steps r) " steps"))))))

(deftest a-handler-that-never-emits-its-retry-decision-is-caught-as-a-dead-tree
  ;; The transition TX_SCREENING_RETRY_WAIT -> TX_SCREENING exists, so the compiler is
  ;; satisfied; but this handler lands in the wait state and emits nothing, so a
  ;; transiently failing screening strands the transaction. The simulator sees
  ;; the quiescent, unfinished tree.
  (let [broken (assoc app/handlers 'tx/screening-decide (fn [_ctx _ev] (-> (plan/plan) (plan/state "TX_SCREENING_RETRY_WAIT"))))
        wl (small-workload 4 {:p-screening-transient 1.0})
        r (sim/explore (sim/world-for specs wl) app/handlers (sim/workload-script wl) (root wl) {})
        r* (sim/explore (sim/world-for specs wl) broken (sim/workload-script wl) (root wl) {})]
    (is (empty? (:violations r)) "the real handler retries and the file completes")
    (is (some #(= :I11 (:property %)) (:violations r*)) "the broken handler leaves a dead tree")
    (is (some #(re-find #"TransactionScreeningFailed" (str (:path %))) (:violations r*))
        "and the path shows the transient failure that was never retried")))
