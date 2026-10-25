(ns voucha.db
  "Datasource construction and the kernel transaction boundary.

  The kernel performs all runtime-owned writes inside one database transaction
  and never performs external I/O there (design 52)."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)))

(def default-opts
  {:builder-fn rs/as-unqualified-lower-maps})

(defn pool
  "Build a pooled datasource. `spec` is {:jdbc-url .. :username .. :password ..}."
  ^HikariDataSource [{:keys [jdbc-url username password max-pool-size connection-timeout-ms]
                      :or {max-pool-size 10}}]
  (let [cfg (doto (HikariConfig.)
              (.setJdbcUrl jdbc-url)
              (.setMaximumPoolSize max-pool-size))]
    (when connection-timeout-ms (.setConnectionTimeout cfg (long connection-timeout-ms)))
    (when username (.setUsername cfg username))
    (when password (.setPassword cfg password))
    (HikariDataSource. cfg)))

(defn close-pool!
  [^HikariDataSource ds]
  (.close ds))

(defmacro in-tx
  "Run `body` with `tx-sym` bound to a transactional connection.

  This is the kernel transaction. Nothing inside it may call external systems."
  [[tx-sym ds] & body]
  `(jdbc/with-transaction [~tx-sym ~ds]
     ~@body))

(defn execute!
  ([conn sql] (jdbc/execute! conn sql default-opts))
  ([conn sql opts] (jdbc/execute! conn sql (merge default-opts opts))))

(defn execute-one!
  ([conn sql] (jdbc/execute-one! conn sql default-opts))
  ([conn sql opts] (jdbc/execute-one! conn sql (merge default-opts opts))))
