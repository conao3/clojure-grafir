(ns ^:no-doc grafir.sqlite.core
  "SQLite root reads and serial mutation resolvers for existing tables."
  (:require
    [clojure.string :as str]
    [grafir.adapter :as adapter]
    [grafir.schema.core :as schema])
  (:import
    (java.sql
      Connection
      DriverManager
      ResultSet)))


(set! *warn-on-reflection* true)


(defn open
  "Open a caller-owned SQLite connection. The default database lives until close."
  (^Connection [] (open ":memory:"))
  (^Connection [path] (DriverManager/getConnection (str "jdbc:sqlite:" path))))


(defn- identifier
  [x]
  (when-not (and (or (string? x) (simple-keyword? x))
                 (re-matches #"[a-zA-Z_][a-zA-Z_0-9]*" (name x)))
    (throw (ex-info "Invalid SQLite identifier" {:identifier x})))
  (str "[" (name x) "]"))


(defn- table-info
  [{:keys [sqlite/table fields]}]
  (let [columns (into (sorted-map)
                      (for [[k {:keys [type resolve batch-resolve]}] fields
                            :when (not (or resolve batch-resolve))]
                        (let [scalar (schema/unwrap-type type)]
                          (when (or (schema/list-type? type)
                                    (not (#{:Int :String :Boolean :Float :ID} scalar)))
                            (throw (ex-info "Expected a SQLite scalar column" {:field k})))
                          [k scalar])))]
    (when-not (contains? columns :id)
      (throw (ex-info "SQLite tables require an id field" {})))
    (when-not (apply distinct? (map #(str/lower-case (name %)) (keys columns)))
      (throw (ex-info "Duplicate SQLite column" {})))
    {:table (identifier table)
     :columns columns
     :projection (str/join ", " (map identifier (keys columns)))}))


(defn- read-row
  [^ResultSet rs columns]
  (reduce-kv (fn [row k scalar]
               (let [v (.getObject rs ^String (name k))]
                 (assoc row k (if (and (= scalar :Boolean) (some? v))
                                (not (zero? v))
                                v))))
             {} columns))


(defn- execute!
  [{:keys [sqlite/connection]} columns [sql & params]]
  (when-not (instance? Connection connection)
    (throw (ex-info "Expected :sqlite/connection in the request context" {})))
  (with-open [stmt (.prepareStatement ^Connection connection ^String sql)]
    (doseq [[i v] (map-indexed vector params)]
      (.setObject stmt (inc i) v))
    (with-open [rs (.executeQuery stmt)]
      (loop [rows []]
        (if (.next rs)
          (recur (conj rows (read-row rs columns)))
          rows)))))


(def ^:private pagination #{:limit :offset})


(defn- select-step
  [{:keys [args field-max cardinality target-type-def] :as step}]
  (let [{:keys [table projection columns]} (:adapter-meta target-type-def)
        filters (sort (remove pagination (keys args)))
        limit (if (= :one cardinality) 1 (min field-max (or (:limit args) field-max)))
        sql (str "SELECT " projection " FROM " table
                 (when (seq filters)
                   (str " WHERE " (str/join " AND " (map #(str (identifier %) " IS ?") filters))))
                 " ORDER BY [id] LIMIT ? OFFSET ?")]
    (assoc (select-keys step [:step/id :step/level :step/depends-on])
           :step/kind :sqlite/select
           :sqlite/sql (into [sql] (concat (map args filters) [limit (or (:offset args) 0)]))
           :sqlite/cardinality cardinality
           :sqlite/columns columns)))


(def adapter
  "Register under :sqlite and bind Query fields with :adapter :sqlite."
  (reify adapter/DataSourceAdapter
    (compile-type [_ _ type-def _] (table-info type-def))

    (compile-field
      [_ parent field {:keys [type args]} {:keys [all-types]}]
      (let [target (get all-types (schema/unwrap-type type))
            {:keys [columns]} (table-info target)]
        (when-not (= :Query parent)
          (throw (ex-info "SQLite reads require a Query field" {:field field})))
        (doseq [[k arg] args]
          (let [expected (if (pagination k)
                           (when (schema/list-type? type) :Int)
                           (get columns k))]
            (when (or (nil? expected) (schema/list-type? (:type arg))
                      (not= expected (schema/unwrap-type (:type arg))))
              (throw (ex-info "Invalid SQLite argument" {:argument k})))))
        nil))

    (validate-plan-field
      [_ _ args {:keys [masked-fields]}]
      (when (some masked-fields (cons :id (remove pagination (keys args))))
        (throw (ex-info "Cannot filter or order by a masked SQLite field" {})))
      (doseq [k pagination
              :let [v (get args k)]
              :when (some? v)]
        (when-not (nat-int? v)
          (throw (ex-info "Negative SQLite pagination argument" {:argument k})))))

    (plan-step [_ step] (select-step step))

    (execute-step
      [_ ctx {:keys [sqlite/sql sqlite/cardinality sqlite/columns]} _]
      (let [rows (execute! ctx columns sql)]
        (if (= :one cardinality) (first rows) rows)))))


(defn- write-sql
  [{:keys [table columns projection]} op args]
  (let [ks (sort (keys args))
        changes (remove #{:id} ks)
        id (:id args)]
    (when-not (and (seq ks) (every? columns ks)
                   (or (= op :insert) (some? id))
                   (or (not= op :update) (seq changes))
                   (or (not= op :delete) (empty? changes)))
      (throw (ex-info "Invalid SQLite mutation arguments" {:operation op})))
    (let [[sql params]
          (case op
            :insert [(str "INSERT INTO " table " (" (str/join ", " (map identifier ks))
                          ") VALUES (" (str/join ", " (repeat (count ks) "?")) ")")
                     (map args ks)]
            :update [(str "UPDATE " table " SET "
                          (str/join ", " (map #(str (identifier %) " = ?") changes))
                          " WHERE [id] = ?")
                     (concat (map args changes) [id])]
            :delete [(str "DELETE FROM " table " WHERE [id] = ?") [id]])]
      (into [(str sql " RETURNING " projection)] params))))


(defn mutation
  "Build a resolver for :insert, :update or :delete from the raw object definition.
   Declare writable columns as mutation arguments. Updates and deletes require id."
  [op type-def]
  (when-not (#{:insert :update :delete} op)
    (throw (ex-info "Unknown SQLite mutation" {:operation op})))
  (let [info (table-info type-def)]
    (fn [ctx args _]
      (first (execute! ctx (:columns info) (write-sql info op args))))))
