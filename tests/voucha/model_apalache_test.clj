(ns voucha.model-apalache-test
  "The typed TLA+ specification for Apalache: generated from the artifact and
  the schemas, and, when Apalache is installed, type-checked and run through
  the first induction check. Apalache is not assumed by CI."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [voucha.compiler :as compiler]
            [voucha.model-apalache :as apa]
            [voucha.profiles.file-batch-transaction :as fbt]))

(def ^:private sepa (compiler/compile-definition fbt/definition))
(def ^:private config {:root-type "File" :root-id "F1" :first-event "FileReceived"
                       :first-payload {:name "f" :batches [{:batch-id "B1" :control-sum 100 :count 1
                                                            :transactions [{:tx-id "T1" :amount 100 :payment-type "INST"}]}]}
                       :children {} :max-repeat 3 :allow-drop false})

(deftest the-typed-specification-follows-the-schemas
  (let [files (apa/generate sepa config)
        tla (get files "file_batch_transaction_typed.tla")]
    (is (= ["file_batch_transaction_typed.tla"] (keys files)))
    (testing "aliases from the schemas"
      (is (str/includes? tla "@typeAlias: id = <<Str, Str, Int>>;"))
      (is (re-find #"@typeAlias: data = \{ .*attempts: Int.*pay_commanded: Bool.*transactions: Set\(\{ amount: Int, payment_type: Str, tx_id: Str \}\)" tla))
      (is (re-find #"@typeAlias: payload = \{ .*control_sum: \{ some: Bool, v: Int \}" tla) "a maybe field is a record with a flag"))
    (testing "plans over typed records"
      (is (str/includes? tla "(~(payload.control_sum).some) \\/ ((payload.control_sum).v = ") "a :nil? test on a maybe field, and its value")
      (is (str/includes? tla "ApaFoldSet(Add, 0, payload.transactions)") "a sum is a fold")
      (is (str/includes? tla "!.children = @ \\cup {[id |-> <<(v_t).tx_id, \"\", 0>>, type |-> \"Transaction\"]}") "a child id from a record field")
      (is (str/includes? tla "<<node[1], \"-A\", (IF d0.attempts /= 0 THEN d0.attempts ELSE 0)>>") "an attempt id built from the transaction's"))
    (testing "the run and the invariant"
      (is (str/includes? tla "RootId == <<\"F1\", \"\", 0>>"))
      (is (str/includes? tla "control_sum |-> [some |-> TRUE, v |-> 100]"))
      (is (str/includes? tla "IndInv == WellFormed /\\ Properties /\\ Lemmas"))
      (is (str/includes? tla "Lemmas == TRUE")))
    (is (= files (apa/generate sepa config)) "deterministic")))

(deftest a-definition-without-schemas-is-refused
  (let [bare (compiler/compile-definition (-> fbt/definition
                                              (update :node-types (fn [nts] (into {} (map (fn [[k v]] [k (dissoc v :data)])) nts)))
                                              (dissoc :payloads)))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"declares no :data schemas" (apa/generate bare config)))))

(deftest the-typed-specification-type-checks-and-the-initial-state-is-in-the-invariant
  (if-not (apa/apalache)
    (println "  [skip] apalache-mc not found; the typed specification is generated but not checked")
    (let [dir (str "tmp/apa-test/sepa-" (System/nanoTime))
          name* (apa/module-name (:specs sepa))]
      (apa/write! dir (apa/generate sepa config))
      (let [tc (apa/typecheck! dir name*)]
        (is (:ok? tc) (:out tc)))
      (let [r (#'apa/outcome dir (#'apa/run! dir ["check" "--init=Init" "--next=Next" "--inv=IndInv" "--length=0" (str name* ".tla")]))]
        (is (:ok? r) (:out r))))))
