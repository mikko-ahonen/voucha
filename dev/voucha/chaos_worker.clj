(ns voucha.chaos-worker
  "One worker process of the chaos harness (test plan T0 §6.4).

  A role, a worker id, a database URL and a spec file holding the workload and
  runtime config. Runs its role's loop forever, until killed. Roles:

    kernel      -- `kernel/drain!`: processes events
    dispatcher  -- `dispatcher/run-once!`: effects, reclaim, timeouts, outbox
    rail        -- the simulated outside world: answers IP sends per the script

  The controller kills workers two ways. `--kill-at <point> [--kill-on-hit n]`
  arms a Fault-tier `kill!` (Runtime.halt) at a named seam, for deterministic
  crash-at-a-point drills; a plain destroyForcibly from the controller is the
  random-time kill. Either way the process dies without any cleanup path --
  exactly a real crash.

  Run as `java -cp <classpath> clojure.main -m voucha.chaos-worker
  <jdbc-url> <role> <id> <spec-file> [--kill-at :effect/after-call --kill-on-hit 1]`."
  (:require [clojure.edn :as edn]
            [voucha.db :as db]
            [voucha.debug :as debug]
            [voucha.dispatcher :as dispatcher]
            [voucha.kernel :as kernel]
            [voucha.workload :as workload]))

(def ^:private default-poll-ms 50)

(defn- arm-kill! [flags]
  (let [{:strs [--kill-at --kill-on-hit]} (apply hash-map flags)]
    (when --kill-at
      (debug/kill! (keyword (subs --kill-at 1))
                   :on-hit (when --kill-on-hit (Long/parseLong --kill-on-hit))))))

(defn -main
  [& [jdbc-url role worker-id spec-file & flags]]
  (let [{:keys [workload config]} (edn/read-string (slurp spec-file))
        ds (db/pool {:jdbc-url jdbc-url :max-pool-size 4})
        rt (workload/runtime workload config)
        poll (get-in rt [:dispatcher :poll-interval-ms] default-poll-ms)
        step (case role
               "kernel" #(kernel/drain! ds rt)
               "dispatcher" #(dispatcher/run-once! ds rt)
               "rail" #(workload/deliver-ip-callbacks! ds workload)
               (throw (ex-info (str "unknown role " role) {})))]
    (arm-kill! flags)
    (println "READY" role worker-id) (flush)
    (while true
      (try (step)
           (catch Exception e
             (binding [*out* *err*] (println "worker error:" role worker-id (ex-message e)))))
      (Thread/sleep (long poll)))))
