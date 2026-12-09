(ns grafir.pg.types
  "PostgreSQL type mapping, safe SQL identifier validation, parameter encoding,
   and typed JDBC row decoding.

   All SQL identifiers are strictly validated against ^[a-zA-Z_][a-zA-Z0-9_]*$
   and double-quoted. Unknown PostgreSQL types are rejected at compile time."
  (:require
    [clojure.data.json :as json])
  (:import
    (java.sql
      Array
      Connection
      Timestamp)
    (java.time
      Instant
      OffsetDateTime
      ZoneOffset)
    (java.util
      Date
      UUID)
    (org.postgresql.util
      PGobject)))


(def ^:private ident-re #"^[a-zA-Z_][a-zA-Z0-9_]*$")


(def scalar-pg-types
  "Deterministic registry of supported scalar PostgreSQL types."
  {:uuid {:sql "uuid"
          :array-elem "uuid"
          :graphql :ID}
   :timestamptz {:sql "timestamptz"
                 :array-elem "timestamptz"
                 :graphql :String}
   :numeric {:sql "numeric"
             :array-elem "numeric"
             :graphql :Float}
   :jsonb {:sql "jsonb"
           :array-elem "jsonb"
           :graphql :String}
   :text {:sql "text"
          :array-elem "text"
          :graphql :String}
   :varchar {:sql "varchar"
             :array-elem "varchar"
             :graphql :String}
   :int4 {:sql "int4"
          :array-elem "int4"
          :graphql :Int}
   :int8 {:sql "int8"
          :array-elem "int8"
          :graphql :Int}
   :float8 {:sql "float8"
            :array-elem "float8"
            :graphql :Float}
   :bool {:sql "bool"
          :array-elem "bool"
          :graphql :Boolean}})


(defn valid-ident?
  "Returns true if x (string or unqualified keyword) is a safe SQL identifier."
  [x]
  (let [s (cond
            (string? x) x
            (and (keyword? x) (nil? (namespace x))) (name x)
            :else nil)]
    (and (string? s)
         (boolean (re-matches ident-re s)))))


(defn validate-ident!
  "Validates that x is a safe SQL identifier, returning its string name.
   Throws ex-info on any invalid or potentially injectable identifier."
  [x]
  (when-not (valid-ident? x)
    (throw (ex-info (str "Invalid SQL identifier: " (pr-str x))
                    {:grafir/error :invalid-sql-ident
                     :ident x})))
  (if (keyword? x) (name x) x))


(defn quote-ident
  "Validates and double-quotes a single SQL identifier."
  [x]
  (str "\"" (validate-ident! x) "\""))


(defn quote-table
  "Validates and quotes a table identifier or {:schema ... :table ...} map."
  [table-spec]
  (if (map? table-spec)
    (let [{:keys [schema table]} table-spec]
      (when-not table
        (throw (ex-info (str "Missing :table in table specification: " (pr-str table-spec))
                        {:grafir/error :invalid-sql-ident
                         :ident table-spec})))
      (if schema
        (str (quote-ident schema) "." (quote-ident table))
        (quote-ident table)))
    (quote-ident table-spec)))


(defn quote-qualified
  "Validates and quotes an alias-or-table qualified column reference."
  [qualifier col]
  (if qualifier
    (str (quote-ident qualifier) "." (quote-ident col))
    (quote-ident col)))


(defn validate-pg-type!
  "Validates a PostgreSQL type specification at compile time.
   Accepts scalar type keywords (:uuid, :timestamptz, :numeric, :jsonb, :text,
   :varchar, :int4, :int8, :float8, :bool), [:array elem-type], and
   [:pg-enum enum-name]. Throws ex-info for unknown or malformed types."
  [pg-type]
  (cond
    (keyword? pg-type)
    (if (contains? scalar-pg-types pg-type)
      pg-type
      (throw (ex-info (str "Unsupported PostgreSQL type: " (pr-str pg-type))
                      {:grafir/error :unknown-pg-type
                       :pg-type pg-type})))

    (vector? pg-type)
    (let [[tag arg & extra] pg-type]
      (when (seq extra)
        (throw (ex-info (str "Invalid composite PostgreSQL type: " (pr-str pg-type))
                        {:grafir/error :unknown-pg-type
                         :pg-type pg-type})))
      (case tag
        :array
        (do
          (when (and (vector? arg) (= :array (first arg)))
            (throw (ex-info (str "Nested PostgreSQL arrays are not supported: " (pr-str pg-type))
                            {:grafir/error :unknown-pg-type
                             :pg-type pg-type})))
          (validate-pg-type! arg)
          pg-type)

        :pg-enum
        (do
          (validate-ident! arg)
          pg-type)

        (throw (ex-info (str "Unsupported PostgreSQL type constructor: " (pr-str pg-type))
                        {:grafir/error :unknown-pg-type
                         :pg-type pg-type}))))

    :else
    (throw (ex-info (str "Unsupported PostgreSQL type: " (pr-str pg-type))
                    {:grafir/error :unknown-pg-type
                     :pg-type pg-type}))))


(defn pg-type-sql
  "Returns the validated SQL type name for casts and unnest expressions."
  [pg-type]
  (validate-pg-type! pg-type)
  (cond
    (keyword? pg-type)
    (get-in scalar-pg-types [pg-type :sql])

    (= :array (first pg-type))
    (str (pg-type-sql (second pg-type)) "[]")

    (= :pg-enum (first pg-type))
    (quote-ident (second pg-type))))


(defn pg-array-element-type-name
  "Returns the JDBC Connection.createArrayOf type name for an array element type."
  [elem-type]
  (validate-pg-type! elem-type)
  (cond
    (keyword? elem-type)
    (get-in scalar-pg-types [elem-type :array-elem])

    (= :pg-enum (first elem-type))
    (validate-ident! (second elem-type))

    :else
    (throw (ex-info (str "Invalid PostgreSQL array element type: " (pr-str elem-type))
                    {:grafir/error :unknown-pg-type
                     :pg-type elem-type}))))


(defn pg-type->graphql-type
  "Deterministically maps a validated PostgreSQL type to a GraphQL type expression."
  [pg-type]
  (validate-pg-type! pg-type)
  (cond
    (keyword? pg-type)
    (get-in scalar-pg-types [pg-type :graphql])

    (= :array (first pg-type))
    [:list (pg-type->graphql-type (second pg-type))]

    (= :pg-enum (first pg-type))
    (keyword (validate-ident! (second pg-type)))))


(defn pg-array
  "Constructs a typed array parameter wrapper for offline SQL plans and JDBC binding."
  [elem-type values]
  (validate-pg-type! elem-type)
  {::array? true
   :elem-type elem-type
   :values (vec values)})


(defn pg-array?
  "Returns true if x is a typed PostgreSQL array parameter wrapper."
  [x]
  (and (map? x) (true? (::array? x))))


(defn- ->uuid
  [v]
  (cond
    (instance? UUID v) v
    (string? v) (try
                  (UUID/fromString v)
                  (catch IllegalArgumentException e
                    (throw (ex-info (str "Invalid UUID value: " (pr-str v))
                                    {:grafir/error :invalid-pg-value
                                     :pg-type :uuid
                                     :value v}
                                    e))))
    :else (throw (ex-info (str "Expected UUID or UUID string, got: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type :uuid
                           :value v}))))


(defn- ->offset-date-time
  [v]
  (cond
    (instance? OffsetDateTime v) v
    (instance? Instant v) (.atOffset ^Instant v ZoneOffset/UTC)
    (instance? Timestamp v) (.atOffset (.toInstant ^Timestamp v) ZoneOffset/UTC)
    (instance? Date v) (.atOffset (.toInstant ^Date v) ZoneOffset/UTC)
    (string? v) (try
                  (OffsetDateTime/parse v)
                  (catch Exception _
                    (try
                      (.atOffset (Instant/parse v) ZoneOffset/UTC)
                      (catch Exception e
                        (throw (ex-info (str "Invalid timestamptz value: " (pr-str v))
                                        {:grafir/error :invalid-pg-value
                                         :pg-type :timestamptz
                                         :value v}
                                        e))))))
    :else (throw (ex-info (str "Expected Instant, OffsetDateTime, or ISO-8601 string, got: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type :timestamptz
                           :value v}))))


(defn- ->instant
  [v]
  (cond
    (instance? Instant v) v
    (instance? OffsetDateTime v) (.toInstant ^OffsetDateTime v)
    (instance? Timestamp v) (.toInstant ^Timestamp v)
    (instance? Date v) (.toInstant ^Date v)
    (string? v) (try
                  (Instant/parse v)
                  (catch Exception _
                    (.toInstant (OffsetDateTime/parse v))))
    :else (throw (ex-info (str "Cannot decode timestamptz value: " (pr-str v))
                          {:grafir/error :invalid-pg-value
                           :pg-type :timestamptz
                           :value v}))))


(defn- ->pg-jsonb
  [v]
  (if (instance? PGobject v)
    v
    (doto (PGobject.)
      (.setType "jsonb")
      (.setValue (json/write-str v)))))


(defn- ->pg-enum
  [enum-name v]
  (let [en (validate-ident! enum-name)
        s (cond
            (keyword? v) (name v)
            (string? v) v
            :else (throw (ex-info (str "Expected keyword or string for PG enum " en)
                                  {:grafir/error :invalid-pg-value
                                   :pg-type [:pg-enum enum-name]
                                   :value v})))]
    (doto (PGobject.)
      (.setType en)
      (.setValue s))))


(defn encode-param
  "Encodes a Clojure value for PostgreSQL JDBC binding according to pg-type.
   When conn (java.sql.Connection) is provided, [:array elem-type] values are
   converted using Connection.createArrayOf; otherwise a typed pg-array wrapper
   is returned for later binding."
  ([pg-type value]
   (encode-param nil pg-type value))
  ([^Connection conn pg-type value]
   (validate-pg-type! pg-type)
   (if (nil? value)
     nil
     (cond
       (keyword? pg-type)
       (case pg-type
         :uuid (->uuid value)
         :timestamptz (->offset-date-time value)
         :numeric (bigdec value)
         :jsonb (->pg-jsonb value)
         (:text :varchar) (str value)
         :int4 (int value)
         :int8 (long value)
         :float8 (double value)
         :bool (boolean value))

       (= :pg-enum (first pg-type))
       (->pg-enum (second pg-type) value)

       (= :array (first pg-type))
       (let [elem-type (second pg-type)
             elems (if (pg-array? value) (:values value) value)]
         (if conn
           (let [encoded (into-array Object
                                     (map (fn [e]
                                            (cond
                                              (nil? e) nil
                                              (= :pg-enum (when (vector? elem-type) (first elem-type)))
                                              (if (keyword? e) (name e) (str e))
                                              :else (encode-param conn elem-type e)))
                                          elems))]
             (.createArrayOf conn (pg-array-element-type-name elem-type) encoded))
           (pg-array elem-type elems)))))))


(defn bind-jdbc-param
  "Converts a planned SQL parameter (including pg-array wrappers) into a
   JDBC-ready parameter using the active java.sql.Connection."
  [^Connection conn param]
  (if (pg-array? param)
    (encode-param conn [:array (:elem-type param)] (:values param))
    param))


(defn decode-value
  "Decodes a single JDBC column value into a typed Clojure value according to pg-type.
   Never passes through raw JSON strings or PGobject instances."
  [pg-type value]
  (validate-pg-type! pg-type)
  (if (nil? value)
    nil
    (cond
      (keyword? pg-type)
      (case pg-type
        :uuid (->uuid value)
        :timestamptz (->instant value)
        :numeric (if (instance? BigDecimal value) value (bigdec value))
        :jsonb (let [raw (cond
                           (instance? PGobject value) (.getValue ^PGobject value)
                           (string? value) value
                           :else nil)]
                 (if (some? raw)
                   (json/read-str raw :key-fn keyword)
                   value))
        (:text :varchar) (str value)
        (:int4 :int8) (long value)
        :float8 (double value)
        :bool (boolean value))

      (= :pg-enum (first pg-type))
      (let [s (cond
                (instance? PGobject value) (.getValue ^PGobject value)
                (keyword? value) (name value)
                (string? value) value
                :else (str value))]
        (keyword s))

      (= :array (first pg-type))
      (let [elem-type (second pg-type)
            raw-elems (cond
                        (instance? Array value) (seq (.getArray ^Array value))
                        (.isArray (class value)) (seq value)
                        (sequential? value) value
                        :else (throw (ex-info (str "Expected SQL Array or sequential value, got: " (pr-str value))
                                              {:grafir/error :invalid-pg-value
                                               :pg-type pg-type
                                               :value value})))]
        (mapv #(decode-value elem-type %) raw-elems)))))


(defn decode-row
  "Decodes a JDBC result row map into a plain Clojure map with typed values
   according to field-type-map ({field-kw pg-type})."
  [row field-type-map]
  (when (some? row)
    (reduce-kv
      (fn [acc k v]
        (if-let [pg-type (get field-type-map k)]
          (assoc acc k (decode-value pg-type v))
          (assoc acc k v)))
      {}
      row)))
