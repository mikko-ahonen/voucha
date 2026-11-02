(ns voucha.subprocess-test
  "A checker runs under a deadline: stopped when it runs out, with what it
  printed so far."
  (:require [clojure.test :refer [deftest is]]
            [voucha.subprocess :as subprocess]))

(deftest a-process-that-finishes-in-time-reports-its-exit-and-output
  (let [r (subprocess/run! "." ["sh" "-c" "echo hello; exit 3"] {:timeout-ms 5000})]
    (is (= 3 (:exit r)))
    (is (= "hello\n" (:out r)))
    (is (false? (:timed-out? r)))))

(deftest a-process-that-overruns-is-stopped-and-says-so
  (let [t0 (System/currentTimeMillis)
        r (subprocess/run! "." ["sh" "-c" "echo started; sleep 30; echo late"] {:timeout-ms 500})]
    (is (true? (:timed-out? r)))
    (is (nil? (:exit r)))
    (is (< (- (System/currentTimeMillis) t0) 10000) "stopped at the deadline, not at the process's end")))

(deftest without-a-deadline-it-waits
  (is (= 0 (:exit (subprocess/run! "." ["true"] {})))))
