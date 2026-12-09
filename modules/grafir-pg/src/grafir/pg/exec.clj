(ns grafir.pg.exec
  "PostgreSQL JDBC execution layer for grafir-pg.

   Executes planned :pg/root-select and :pg/batch-select steps over next.jdbc,
   supports caller-supplied transactions (:pg/tx) for atomic post-mutation reads,
   provides REPEATABLE READ READ ONLY consistent read snapshots, propagates
   statement timeouts, decodes typed rows, and masks low-level SQLException /
   PSQLException details."
  (:require
    [grafir.pg.types :as types]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs])
  (:import
    (java.sql
      Connection
      SQLException)))


(defn mask-db-error!
  "Throws a masked ex-info for database failures without leaking table names,
   constraint names, SQL text, or driver internals."
  []
  (throw (ex-info "Database query failed"
                  {:grafir/error-kind :database
                   :grafir/public? false})))


(defn- validate-timeout-ms!
  [timeout-ms]
  (when (some? timeout-ms)
    (when-not (and (int? timeout-ms) (pos? timeout-ms))
      (throw (ex-info (str "Invalid :timeout-ms: expected positive integer, got " (pr-str timeout-ms))
                      {:grafir/error :invalid-timeout
                       :timeout-ms timeout-ms})))
    (long timeout-ms)))


(defn- apply-local-statement-timeout!
  [^Connection conn timeout-ms]
  (when (and (some? timeout-ms) (not (.getAutoCommit conn)))
    (jdbc/execute! conn [(str "SET LOCAL statement_timeout = " (long timeout-ms))])))


(defn with-consistent-read
  "Executes (f tx) inside a PostgreSQL REPEATABLE READ READ ONLY transaction
   snapshot on datasource. Propagates optional :timeout-ms via SET LOCAL
   statement_timeout. Masks SQLException / PSQLException failures."
  ([datasource f]
   (with-consistent-read datasource nil f))
  ([datasource opts f]
   (let [timeout-ms (validate-timeout-ms! (:timeout-ms opts))]
     (try
       (jdbc/with-transaction [tx datasource]
                              (jdbc/execute! tx ["SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"])
                              (when (some? timeout-ms)
                                (jdbc/execute! tx [(str "SET LOCAL statement_timeout = " timeout-ms)]))
                              (f tx))
       (catch SQLException _
         (mask-db-error!))))))


(defn- run-on-connection
  [^Connection conn sql-vec timeout-ms]
  (let [sql (first sql-vec)
        bound-params (mapv #(types/bind-jdbc-param conn %) (rest sql-vec))
        jdbc-opts (cond-> {:builder-fn rs/as-unqualified-maps}
                    (some? timeout-ms)
                    (assoc :timeout (max 1 (long (Math/ceil (/ (double timeout-ms) 1000.0))))))]
    (apply-local-statement-timeout! conn timeout-ms)
    (jdbc/execute! conn (into [sql] bound-params) jdbc-opts)))


(defn execute-sql
  "Executes a parameterized [sql & params] vector against connectable (either an
   existing java.sql.Connection such as :pg/tx or a DataSource).
   Masks SQLException / PSQLException into a safe ex-info."
  ([connectable sql-vec]
   (execute-sql connectable sql-vec nil))
  ([connectable sql-vec opts]
   (when-not connectable
     (throw (ex-info "Missing PostgreSQL datasource or transaction connection"
                     {:grafir/error :missing-datasource})))
   (let [timeout-ms (validate-timeout-ms! (:timeout-ms opts))]
     (try
       (if (instance? Connection connectable)
         (run-on-connection connectable sql-vec timeout-ms)
         (with-open [conn (jdbc/get-connection connectable)]
           (run-on-connection conn sql-vec timeout-ms)))
       (catch SQLException _
         (mask-db-error!))))))


(defn- dedupe-parent-keys
  [parent-rows key-field]
  (loop [rows parent-rows
         seen #{}
         acc []]
    (if (empty? rows)
      acc
      (let [k (get (first rows) key-field)]
        (if (or (nil? k) (contains? seen k))
          (recur (rest rows) seen acc)
          (recur (rest rows) (conj seen k) (conj acc k)))))))


(defn- bind-parent-keys
  [sql-vec parent-key-type parent-keys]
  (let [arr-param (types/pg-array parent-key-type parent-keys)]
    (mapv (fn [item]
            (if (= :$parent-keys item)
              arr-param
              item))
          sql-vec)))


(defn execute-step
  "Executes a planned :pg/root-select or :pg/batch-select step.

   Uses (:pg/tx exec-ctx) when present so post-mutation selection sets observe
   uncommitted writes atomically; otherwise uses (:pg/datasource exec-ctx) or
   (:datasource exec-ctx).

   Returns decoded typed rows for :pg/root-select (single map if :cardinality
   is :one), or a map {parent-key [child-rows...]} (or {parent-key child-row}
   for :one) for :pg/batch-select."
  [exec-ctx step parent-rows]
  (let [connectable (or (:pg/tx exec-ctx)
                        (:pg/datasource exec-ctx)
                        (:datasource exec-ctx))
        timeout-ms (or (:timeout-ms exec-ctx)
                       (:pg/timeout-ms exec-ctx)
                       (:timeout-ms step))
        field-types (or (:pg/field-types step) {})
        cardinality (or (:pg/cardinality step) :many)]
    (case (:step/kind step)
      :pg/root-select
      (let [raw-rows (execute-sql connectable (:pg/sql step) {:timeout-ms timeout-ms})
            decoded (mapv #(types/decode-row % field-types) raw-rows)]
        (if (= :one cardinality)
          (first decoded)
          decoded))

      :pg/batch-select
      (let [key-field (or (:pg/parent-key-field step) :id)
            key-type (:pg/parent-key-type step)
            parent-keys (dedupe-parent-keys parent-rows key-field)]
        (if (empty? parent-keys)
          {}
          (let [sql-vec (bind-parent-keys (:pg/sql step) key-type parent-keys)
                raw-rows (execute-sql connectable sql-vec {:timeout-ms timeout-ms})
                decode-map (assoc field-types :_grafir_parent_key key-type)
                decoded-rows (mapv #(types/decode-row % decode-map) raw-rows)
                grouped (reduce (fn [acc row]
                                  (let [pk (:_grafir_parent_key row)
                                        clean-row (dissoc row :_grafir_parent_key)]
                                    (update acc pk (fnil conj []) clean-row)))
                                {}
                                decoded-rows)]
            (if (= :one cardinality)
              (into {} (map (fn [pk] [pk (first (get grouped pk))])) parent-keys)
              (into {} (map (fn [pk] [pk (get grouped pk [])])) parent-keys)))))

      (throw (ex-info (str "Unsupported grafir-pg step kind: " (pr-str (:step/kind step)))
                      {:grafir/error :unsupported-step-kind
                       :step/kind (:step/kind step)})))))
