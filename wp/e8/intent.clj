;; E8: the voucha kernel as a library inside the broker's transaction, on the site's PostgreSQL copy.
;;
;; Modes (first argument):
;;   prepare            migrate the kernel's tables into the wordpress database, store the SEPA artifact, create tree E8
;;   run <kill>         in ONE transaction: a site write (a shop_order row in wp_posts, as the WooCommerce participant
;;                      would make it) and the kernel's event submission (the intent beside it); <kill> is
;;                      between (exit before the commit), after (exit right after the commit) or none
;;   drain              let the kernel process what was submitted, print the nodes it made
;;   check              count the site rows and the kernel's events for tree E8
;; Run from /src: clojure -M:dev wp/e8/intent.clj <mode> [kill]
(require '[voucha.db :as db] '[voucha.migrate :as migrate] '[voucha.kernel :as kernel] '[voucha.compiler :as compiler]
         '[voucha.repo.artifact :as artifact] '[voucha.profiles.file-batch-transaction :as fbt] '[voucha.example.batch :as app])
(def url "jdbc:postgresql://127.0.0.1:5433/wordpress?user=postgres")
(def ds (db/pool {:jdbc-url url :max-pool-size 2}))
(def tree "E8")
(def tag (str "bed e8 " (System/currentTimeMillis)))
(let [[mode kill] *command-line-args*]
  (case mode
    "prepare"
    (do (migrate/migrate! ds)
        (let [a (compiler/compile-definition fbt/definition)]
          (db/in-tx [tx ds]
            (artifact/insert! tx a)
            (when-not (db/execute-one! tx ["SELECT 1 FROM execution_tree WHERE tree_id = ?" tree])
              (kernel/create-tree! tx {:tree-id tree :artifact-id (:artifact-id a) :root-node-id "F1" :root-node-type "File"}))))
        (println "prepared: kernel tables migrated into the wordpress database, tree E8 created"))

    "run"
    (do (db/in-tx [tx ds]
          ;; 1. the site's write, as the WooCommerce participant would issue it
          (db/execute! tx ["INSERT INTO wp_posts (post_author, post_date, post_date_gmt, post_content, post_title, post_excerpt, post_status, comment_status, ping_status, post_password, post_name, to_ping, pinged, post_modified, post_modified_gmt, post_content_filtered, post_parent, guid, menu_order, post_type, post_mime_type, comment_count) VALUES (1, now(), now(), '', ?, '', 'wc-processing', 'closed', 'closed', '', ?, '', '', now(), now(), '', 0, '', 0, 'shop_order', '', 0)" tag (str "bed-e8-" (System/currentTimeMillis))])
          (when (= kill "between") (println "exit between the writes, before the commit") (flush) (System/exit 137))
          ;; 2. the kernel's record in the same transaction: the first event of the file process
          (kernel/submit-event! tx {:tree-id tree :target-node-id "F1" :event-type "FileReceived"
                                    :payload {:name tag :batches [{:batch-id "B1" :transactions [{:tx-id "T1" :amount 5 :payment-type "SCT"}]}]}}))
        (when (= kill "after") (println "exit right after the commit") (flush) (System/exit 137))
        (println "committed: site row and kernel event in one transaction"))

    "drain"
    (let [outcomes (kernel/drain! ds {:handlers app/handlers :event {:max-attempts 3}})
          nodes (db/execute! ds ["SELECT node_id, node_type, local_state FROM state_node WHERE tree_id = ? ORDER BY node_id" tree])]
      (println "drained" (count outcomes) "events; nodes:" (mapv (juxt :node_id :node_type :local_state) nodes)))

    "check"
    (let [posts (:n (db/execute-one! ds ["SELECT COUNT(*) AS n FROM wp_posts WHERE post_title LIKE 'bed e8 %'"]))
          events (:n (db/execute-one! ds ["SELECT COUNT(*) AS n FROM event_log WHERE tree_id = ?" tree]))]
      (println (str "site rows " posts ", kernel events " events)))))
(System/exit 0)
