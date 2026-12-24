(ns grafir.pg.exec
  "PostgreSQL JDBC execution layer for grafir-pg.

   Executes planned :pg/root-select and :pg/batch-select steps over next.jdbc,
   supports caller-supplied transactions (:pg/tx) for atomic post-mutation reads,
   provides REPEATABLE READ READ ONLY consistent read snapshots, propagates
   statement timeouts, decodes typed rows, and masks low-level SQLException /
   PSQLException details."
  (:require
    [grafir.pg.sql :as pg-sql]
    [grafir.pg.sql.cursor :as pg-sql-cursor]
    [grafir.pg.types :as types]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs])
  (:import
    (java.sql
      Connection
      SQLException)))


(set! *warn-on-reflection* true)


(defn mask-db-error!
  "Throws a masked ex-info for a database failure. The GraphQL response never
   sees table names, constraint names, SQL text, or driver internals, while
   the original SQLException stays attached as the cause (with its SQLState in
   ex-data) so the :on-error hook can observe it."
  ([]
   (mask-db-error! nil))
  ([^SQLException e]
   (throw (ex-info "Database query failed"
                   (cond-> {:grafir/error :db-error
                            :grafir/error-kind :database
                            :grafir/public? false}
                     (some? e) (assoc :sql-state (.getSQLState e)))
                   e))))


(defn- validate-timeout-ms!
  [timeout-ms]
  (when (some? timeout-ms)
    (when-not (and (int? timeout-ms) (pos? timeout-ms))
      (throw (ex-info (str "Invalid :timeout-ms: expected positive integer, got " (pr-str timeout-ms))
                      {:grafir/error :invalid-timeout
                       :timeout-ms timeout-ms})))
    (long timeout-ms)))


(def owned-tx-key
  "exec-ctx key marking a :pg/tx opened by grafir-pg itself (for example a
   consistent read snapshot) whose statement_timeout is updated per step."
  :grafir.pg/owned-tx?)


(defn parse-pg-timeout-ms
  "Parses a PostgreSQL statement_timeout setting string (such as \"0\", \"50ms\",
   \"2s\", \"1min\", \"1h\", \"1d\", \"500us\", or bare milliseconds \"50\") into
   positive whole milliseconds, or nil when disabled (0) or unparseable."
  [s]
  (when (string? s)
    (when-let [[_ num-str unit] (re-matches #"\s*(\d+)\s*(us|ms|s|min|h|d)?\s*" s)]
      (let [n (Long/parseLong num-str)
            ms (case (or unit "ms")
                 "us" (max 1 (long (Math/ceil (/ (double n) 1000.0))))
                 "ms" n
                 "s" (* n 1000)
                 "min" (* n 60000)
                 "h" (* n 3600000)
                 "d" (* n 86400000))]
        (when (pos? n)
          ms)))))


(defn- set-local-statement-timeout!
  [^Connection conn ^long timeout-ms]
  (jdbc/execute-one! conn ["SELECT set_config('statement_timeout', ?, true)" (str timeout-ms)]))


(defn with-consistent-read
  "Executes (f tx) inside a PostgreSQL REPEATABLE READ READ ONLY transaction
   snapshot on datasource. Propagates optional :timeout-ms via transaction-local
   set_config('statement_timeout', ?, true). Masks SQLException /
   PSQLException failures, keeping the original exception as the cause."
  ([datasource f]
   (with-consistent-read datasource nil f))
  ([datasource opts f]
   (let [timeout-ms (validate-timeout-ms! (:timeout-ms opts))]
     (try
       (jdbc/with-transaction [tx datasource]
                              (jdbc/execute! tx ["SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"])
                              (when (some? timeout-ms)
                                (set-local-statement-timeout! tx (long timeout-ms)))
                              (f tx))
       (catch SQLException e
         (mask-db-error! e))))))


(defn- jdbc-opts
  [timeout-ms]
  (cond-> {:builder-fn rs/as-unqualified-maps}
    (some? timeout-ms)
    (assoc :timeout (max 1 (long (Math/ceil (/ (double timeout-ms) 1000.0)))))))


(defn- run-statement
  [^Connection conn sql-vec timeout-ms on-statement]
  (let [sql (first sql-vec)
        bound-params (mapv #(types/bind-jdbc-param conn %) (rest sql-vec))]
    (when on-statement (on-statement))
    (jdbc/execute! conn (into [sql] bound-params) (jdbc-opts timeout-ms))))


(defn- run-with-scoped-timeout
  "Runs sql-vec on a caller-owned open transaction with statement_timeout set
   to min(existing positive timeout, timeout-ms) for this statement only: the
   previous transaction-local value is restored afterwards, so the caller's
   later statements never inherit grafir's budget and a shorter caller timeout
   is never widened."
  [^Connection conn sql-vec timeout-ms on-statement]
  (let [previous (:v (jdbc/execute-one! conn ["SELECT current_setting('statement_timeout') AS v"]
                                        {:builder-fn rs/as-unqualified-maps}))
        prev-ms (parse-pg-timeout-ms previous)
        eff-ms (if prev-ms (min (long prev-ms) (long timeout-ms)) (long timeout-ms))]
    (set-local-statement-timeout! conn eff-ms)
    (try
      (run-statement conn sql-vec eff-ms on-statement)
      (finally
        (try
          (jdbc/execute-one! conn ["SELECT set_config('statement_timeout', ?, true)" (str previous)])
          (catch SQLException _
            ;; The transaction is already aborted: its local settings end with it.
            nil))))))


(defn- run-on-connection
  [^Connection conn sql-vec timeout-ms owned-tx? on-statement]
  (cond
    (nil? timeout-ms)
    (run-statement conn sql-vec nil on-statement)

    owned-tx?
    (do
      (set-local-statement-timeout! conn (long timeout-ms))
      (run-statement conn sql-vec timeout-ms on-statement))

    (not (.getAutoCommit conn))
    (run-with-scoped-timeout conn sql-vec timeout-ms on-statement)

    :else
    ;; A caller-supplied autocommit connection: SET LOCAL would not apply
    ;; outside a transaction, so rely on the JDBC statement timeout.
    (run-statement conn sql-vec timeout-ms on-statement)))


(defn- run-on-datasource
  [datasource sql-vec timeout-ms on-statement]
  (if (nil? timeout-ms)
    (with-open [conn (jdbc/get-connection datasource)]
      (run-statement conn sql-vec nil on-statement))
    ;; A short transaction scopes set_config(..., true) statement_timeout to this
    ;; statement, so the pooled connection never keeps the setting.
    (jdbc/with-transaction [tx datasource]
                           (set-local-statement-timeout! tx (long timeout-ms))
                           (run-statement tx sql-vec timeout-ms on-statement))))


(defn execute-sql
  "Executes a parameterized [sql & params] vector against connectable (either an
   existing java.sql.Connection such as :pg/tx or a DataSource).
   Masks SQLException / PSQLException into a safe ex-info whose cause is the
   original exception."
  ([connectable sql-vec]
   (execute-sql connectable sql-vec nil))
  ([connectable sql-vec opts]
   (when-not connectable
     (throw (ex-info "Missing PostgreSQL datasource or transaction connection"
                     {:grafir/error :missing-datasource})))
   (let [timeout-ms (validate-timeout-ms! (:timeout-ms opts))]
     (try
       (if (instance? Connection connectable)
         (run-on-connection connectable sql-vec timeout-ms (true? (:owned-tx? opts)) (:on-statement opts))
         (run-on-datasource connectable sql-vec timeout-ms (:on-statement opts)))
       (catch SQLException e
         (mask-db-error! e))))))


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


(defn- canonical-parent-key
  "Returns the typed representation of parent key k for key-type (for example
   a java.util.UUID for a UUID string returned by a Clojure resolver), or
   ::invalid when k cannot be a value of key-type and so matches no row."
  [key-type k]
  (try
    (types/decode-value key-type k)
    (catch Exception _
      ::invalid)))


(defn- bind-parent-keys
  [sql-vec parent-key-type parent-keys]
  (let [arr-param (types/pg-array parent-key-type parent-keys)]
    (mapv (fn [item]
            (if (= :$parent-keys item)
              arr-param
              item))
          sql-vec)))


(defn- strip-cursor-keys
  [row]
  (dissoc row pg-sql/cursor-value-key pg-sql/cursor-pk-key))


(defn build-connection
  "Builds a Relay-style connection value from rows fetched with LIMIT n + 1:
   the first n rows become edges (each with an opaque cursor over the active
   sort value and primary key) and pageInfo reports whether more rows exist."
  [rows {:keys [page-size has-previous? shared-cursor-column?]}]
  (let [n (long page-size)
        pk-key (if shared-cursor-column? pg-sql/cursor-value-key pg-sql/cursor-pk-key)
        page (take n rows)
        edges (mapv (fn [row]
                      {:node (strip-cursor-keys row)
                       :cursor (pg-sql-cursor/encode-cursor {:v (get row pg-sql/cursor-value-key)
                                                             :pk (get row pk-key)})})
                    page)]
    {:edges edges
     :pageInfo {:hasNextPage (> (count rows) n)
                :hasPreviousPage (boolean has-previous?)
                :startCursor (:cursor (first edges))
                :endCursor (:cursor (peek edges))}}))


(defn execute-step
  "Executes a planned :pg/root-select or :pg/batch-select step.

   Uses (:pg/tx exec-ctx) when present so post-mutation selection sets observe
   uncommitted writes atomically (and consistent read snapshots span every
   level); otherwise uses (:pg/datasource exec-ctx) or (:datasource exec-ctx).

   Returns decoded typed rows for :pg/root-select (single map if :cardinality
   is :one), or a map {parent-key [child-rows...]} (or {parent-key child-row}
   for :one) for :pg/batch-select. A connection step (:pg/connection) returns
   a connection value ({:edges [...] :pageInfo {...}}) in place of the rows."
  [exec-ctx step parent-rows]
  (let [connectable (or (:pg/tx exec-ctx)
                        (:pg/datasource exec-ctx)
                        (:datasource exec-ctx))
        timeout-ms (or (:timeout-ms exec-ctx)
                       (:pg/timeout-ms exec-ctx)
                       (:timeout-ms step))
        sql-opts {:timeout-ms timeout-ms
                  :on-statement (:grafir/on-statement exec-ctx)
                  :owned-tx? (and (some? (:pg/tx exec-ctx))
                                  (true? (get exec-ctx owned-tx-key)))}
        field-types (or (:pg/field-types step) {})
        cardinality (or (:pg/cardinality step) :many)
        connection (:pg/connection step)]
    (case (:step/kind step)
      :pg/root-select
      (let [raw-rows (execute-sql connectable (:pg/sql step) sql-opts)
            decoded (mapv #(types/decode-row % field-types) raw-rows)]
        (cond
          (some? connection) (build-connection decoded connection)
          (= :one cardinality) (first decoded)
          :else decoded))

      :pg/batch-select
      ;; Parent keys may come from Clojure resolvers in a different
      ;; representation than the decoded key column (a UUID string versus a
      ;; java.util.UUID): keys bind and group by their canonical typed value,
      ;; and the result map is keyed by each exact parent key value.
      (let [key-field (or (:pg/parent-key-field step) :id)
            key-type (:pg/parent-key-type step)
            parent-keys (dedupe-parent-keys parent-rows key-field)
            canonical (into {} (map (fn [pk] [pk (canonical-parent-key key-type pk)])) parent-keys)
            sql-keys (into [] (comp (map canonical) (remove #(= ::invalid %)) (distinct)) parent-keys)
            grouped (if (empty? sql-keys)
                      {}
                      (let [sql-vec (bind-parent-keys (:pg/sql step) key-type sql-keys)
                            raw-rows (execute-sql connectable sql-vec sql-opts)
                            decode-map (assoc field-types :_grafir_parent_key key-type)]
                        (reduce (fn [acc raw-row]
                                  (let [row (types/decode-row raw-row decode-map)
                                        pk (:_grafir_parent_key row)]
                                    (update acc pk (fnil conj []) (dissoc row :_grafir_parent_key))))
                                {}
                                raw-rows)))
            rows-for (fn [pk] (get grouped (get canonical pk) []))]
        (if (empty? parent-keys)
          {}
          (cond
            (some? connection)
            (let [connections (into {}
                                    (keep (fn [pk]
                                            (when-let [rows (get grouped pk)]
                                              [pk (build-connection rows connection)])))
                                    sql-keys)
                  empty-connection (build-connection [] connection)]
              (into {} (map (fn [pk] [pk (get connections (get canonical pk) empty-connection)]))
                    parent-keys))

            (= :one cardinality)
            (into {} (map (fn [pk] [pk (first (rows-for pk))])) parent-keys)

            :else
            (into {} (map (fn [pk] [pk (rows-for pk)])) parent-keys))))

      (throw (ex-info (str "Unsupported grafir-pg step kind: " (pr-str (:step/kind step)))
                      {:grafir/error :unsupported-step-kind
                       :step/kind (:step/kind step)})))))
