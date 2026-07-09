(ns voucha.migrate
  "Schema migrations. The database owns durable storage; the platform owns
  execution semantics (design 43)."
  (:require [migratus.core :as migratus]))

(defn config
  [datasource]
  {:store :database
   :migration-dir "migrations"
   :db {:datasource datasource}})

(defn migrate!
  [datasource]
  (migratus/migrate (config datasource)))

(defn rollback!
  [datasource]
  (migratus/rollback (config datasource)))
