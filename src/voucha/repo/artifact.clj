(ns voucha.repo.artifact
  "Persistence for compiled, content-addressed execution artifacts (design 34)."
  (:require [voucha.codec :as codec]
            [voucha.db :as db]))

(defn insert!
  "Store a compiled artifact. Idempotent: the artifact_id is its content hash,
  so re-storing identical specs is a no-op."
  [conn {:keys [artifact-id profile-name profile-version specs]}]
  (db/execute-one!
   conn
   ["INSERT INTO execution_artifact (artifact_id, profile_name, profile_version, specs)
     VALUES (?, ?, ?, ?)
     ON CONFLICT (artifact_id) DO NOTHING"
    artifact-id profile-name profile-version (codec/canonical-edn specs)])
  artifact-id)

;; Fetched artifacts by id. An artifact is immutable and content-addressed -- its id
;; is the hash of its specs -- so once fetched and decoded it can be kept for the
;; life of the process, and a cached id needs no database round trip at all.
;; Without this the kernel transferred and re-parsed the whole profile's EDN on
;; every event (T6 benchmark: half the cost of processing an event).
(defonce ^:private cache (atom {}))

(defn fetch
  [conn artifact-id]
  (or (get @cache artifact-id)
      (when-let [row (db/execute-one!
                      conn
                      ["SELECT artifact_id, profile_name, profile_version, specs
                        FROM execution_artifact WHERE artifact_id = ?" artifact-id])]
        (let [a {:artifact-id (:artifact_id row)
                 :profile-name (:profile_name row)
                 :profile-version (:profile_version row)
                 :specs (codec/read-edn (:specs row))}]
          (swap! cache assoc artifact-id a)
          a))))
