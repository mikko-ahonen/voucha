(ns voucha.export-p-test
  "D15: the P export is derived from the artifact, complete over its states and
  events, deterministic, and stamped with the artifact it came from."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [voucha.compiler :as compiler]
            [voucha.export-p :as export-p]
            [voucha.profiles.file-batch-transaction :as fbt]))

(def ^:private artifact (compiler/compile-definition fbt/definition))
(def ^:private src (export-p/generate artifact))

(deftest the-export-names-every-machine-state-and-event
  (doseq [[nt spec] (get-in artifact [:specs :node-types])]
    (is (str/includes? src (str "machine " nt " {")) nt)
    (doseq [s (:states spec)]
      (is (re-find (re-pattern (str "state " s " \\{")) src) (str nt "." s))))
  (doseq [e (get-in artifact [:specs :events])]
    (is (str/includes? src (str "event e" e ";")) e)))

(deftest every-transition-is-an-on-goto-and-the-initial-state-is-marked-start
  (doseq [{:keys [node-type from on to]} (get-in artifact [:specs :transitions])]
    (is (str/includes? src (format "on e%s goto %s;" on to)) (str node-type "." from " on " on)))
  (doseq [[nt {:keys [initial-state]}] (get-in artifact [:specs :node-types])]
    (is (str/includes? src (str "start state " initial-state " {")) nt)))

(deftest the-export-is-deterministic-and-stamped
  (is (= src (export-p/generate artifact)))
  (is (str/includes? src (str "artifact " (:artifact-id artifact))))
  (testing "a different definition exports a different, differently stamped model"
    (let [other (compiler/compile-definition (assoc-in fbt/definition [:profile :version] "v-export"))]
      (is (not= src (export-p/generate other)))
      (is (str/includes? (export-p/generate other) (:artifact-id other))))))
